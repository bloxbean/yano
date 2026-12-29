package org.yanoproject.runtime.chain;

import org.yanoproject.runtime.validation.ValidationEnvFactory;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.yanoproject.api.chain.ChainPoint;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.LedgerValidationEngine;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.runtime.ledger.canonical.CanonicalLedgerView;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import org.yanoproject.runtime.ledger.canonical.TickedLedgerView;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.LongToIntFunction;

/**
 * W49 LEDGERS and EBLEDGERS on the ticked view. The caller owns header consensus, epoch
 * transitions and persistence. No partial result is published if any transaction fails.
 */
public final class DijkstraBlockTransition {
    private final LedgerValidationEngine engine;
    private final LongToIntFunction epochAt;

    public DijkstraBlockTransition(LedgerValidationEngine engine, LongToIntFunction epochAt) {
        this.engine = engine;
        this.epochAt = epochAt;
    }

    public record Checked(Block block, List<DijkstraChecks.Applied> transactions, OverlayLedgerView after) {
        public Checked {
            transactions = List.copyOf(transactions);
        }

        Set<Integer> legacyParents() {
            var indexes = new HashSet<Integer>();
            for (int i = 0; i < transactions.size(); i++) {
                if (transactions.get(i).legacyMode()) indexes.add(i);
            }
            return indexes;
        }
    }

    /**
     * Resolve the first selected Dijkstra block before ticking the boundary. Epoch processing
     * needs the era for SNAP ordering. The preview supplies the pending enactment, while
     * checkAndCommit independently requires the resulting PV12 ledger after the tick.
     * The caller owns header selection, Praos and the canonical write section through the tick.
     */
    public static void prepareFork(DirectRocksDBChainState chain, DefaultAccountStateStore accounts, RawBlock block) {
        var gate = chain.canonicalStateGate();
        if (!gate.isWriteHeldByCurrentThread()) throw new IllegalStateException("Missing canonical write section");
        gate.eraBoundary().requireReady();
        var tracker = accounts.getParamTracker();
        if (tracker == null || !tracker.isEnabled() || !tracker.hasDijkstraUpgrade())
            throw new LedgerStateUnavailableException("Missing Dijkstra genesis or protocol tracking");
        var child = DijkstraBody.read(block).verifiedHeader();
        int era = com.bloxbean.cardano.yaci.core.model.Era.Dijkstra.getValue();
        if (chain.getEraStartSlot(era).isPresent() || block.leiosCertificate().isPresent())
            throw new IllegalArgumentException("Expected the first Dijkstra block without a certificate");
        var tip = chain.getTip();
        if (tip == null || child.blockNumber() != tip.getBlockNumber() + 1 || child.slot() <= tip.getSlot()
                || !Arrays.equals(tip.getBlockHash(), child.prevHash().orElseThrow())
                || chain.getBlockHeader(child.hash()) == null
                || !Arrays.equals(chain.getBlockHeader(child.hash()), chain.getBlockHeaderByNumber(child.blockNumber())))
            throw new LedgerStateUnavailableException("Fork block does not extend the selected ledger point");
        try (var snapshot = gate.captureInWriteSection(SnapshotPurpose.SYNC).require("Conway parent");
             var base = CanonicalLedgerView.over(snapshot);
             var ticked = TickedLedgerView.of(base, child.slot())) {
            var point = snapshot.tip();
            if (point.slot() != tip.getSlot() || !HexUtil.encodeHexString(tip.getBlockHash()).equals(point.blockHash()))
                throw new LedgerStateUnavailableException("Fork preview does not describe the Conway parent");
            var preview = ticked.boundaryPreview().require("Dijkstra fork boundary");
            if (!Integer.valueOf(11).equals(base.protocolParams().require("Conway parameters").getProtocolMajorVer())
                    || !preview.hardForkEnacted()
                    || !Integer.valueOf(12).equals(preview.protocolParams().orElseThrow(
                            () -> new LedgerStateUnavailableException("Missing fork parameters")).protocolMajorVer()))
                throw new LedgerStateUnavailableException("No PV11 to PV12 enactment at the selected boundary");
        }
        chain.setEraStartSlot(era, child.slot());
    }

    /** Call inside the canonical section after completing the epoch tick and before advancing either projection. */
    public Checked check(RawHeader parent, byte[] bytes, byte[] companion, OverlayLedgerView before,
                         ValidationEnv env, DefaultAccountStateStore accounts) {
        int epoch = Math.toIntExact(env.currentEpoch());
        var tracker = accounts.getParamTracker();
        var limits = tracker == null ? null : tracker.getResolvedParams(epoch);
        if (limits == null || !Integer.valueOf(12).equals(limits.getProtocolMajorVer())
                || !Integer.valueOf(env.protocolMinor()).equals(limits.getProtocolMinorVer()))
            throw new LedgerStateUnavailableException("Missing enacted PV12 parameters for epoch " + epoch);
        var committee = companion == null ? null : new LeiosCommittee(accounts.leiosStakeForVotingEpoch(epoch));
        var network = env.withDijkstraProfile(accounts.dijkstraProfile());
        return check(parent, bytes, companion, before, network, limits, committee);
    }

    /**
     * Append to a separately selected header chain after the epoch tick and Praos verification.
     * Capture the ledger under the write lock. Never return a view backed by the closed snapshot.
     */
    public List<DijkstraChecks.Applied> checkAndCommit(
            DirectRocksDBChainState chain, DefaultAccountStateStore accounts, DefaultUtxoStore utxos,
            RawHeader parent, byte[] body, byte[] data, ValidationEnv env) {
        return commit(chain, accounts, utxos, parent, body, data, (slot, ledger) -> env).transactions();
    }

    record Committed(BlockAppliedEvent event, List<DijkstraChecks.Applied> transactions) {}

    Committed commit(DirectRocksDBChainState chain, DefaultAccountStateStore accounts, DefaultUtxoStore utxos,
                     RawHeader parent, byte[] body, byte[] data, ValidationEnvFactory environments) {
        return commit(chain, accounts, utxos, parent, body, data, environments, null);
    }

    Committed commit(DirectRocksDBChainState chain, DefaultAccountStateStore accounts, DefaultUtxoStore utxos,
                     RawHeader parent, byte[] body, byte[] data, ValidationEnvFactory environments, byte[] localHeader) {
        var gate = chain.canonicalStateGate();
        byte[] bytes = body.clone();
        byte[] companion = data == null ? null : data.clone();
        try (var write = gate.enterWrite()) {
            boolean committed = false;
            try {
                gate.eraBoundary().requireReady();
                var header = RawBlock.of(bytes, Era.Dijkstra).rawHeader();
                int epoch = epochAt.applyAsInt(header.slot());
                // Direct genesis initializes epoch zero without a boundary tick. The canonical
                // snapshot below still has to contain the selected parent and effective PV12 parameters.
                if (epoch > 0 && RocksCanonicalSnapshotSource.completedBoundaryEpoch(accounts) != epoch)
                    throw new LedgerStateUnavailableException("Incomplete epoch transition before ranking block");
                var point = new ChainPoint(parent.blockNumber(), parent.slot(), HexUtil.encodeHexString(parent.hash()));
                Checked checked;
                try (var snapshot = gate.captureInWriteSection(SnapshotPurpose.SYNC).require("ticked parent");
                     var ledger = CanonicalLedgerView.over(snapshot)) {
                    var env = environments.create(header.slot(), ledger);
                    var tip = snapshot.tip();
                    if (tip.slot() != point.slot() || !point.blockHash().equals(tip.blockHash())
                            || tip.ledgerEpoch() != epoch || env.currentEpoch() != epoch || env.currentSlot() != header.slot())
                        throw new LedgerStateUnavailableException("Unexpected ticked ledger point");
                    checked = check(parent, bytes, companion, OverlayLedgerView.over(ledger), env, accounts);
                }
                var event = BlockAppliedEvent.committed(header.slot(), header.blockNumber(),
                        HexUtil.encodeHexString(header.hash()), checked.block(), checked.legacyParents());
                var fees = checked.transactions().stream().map(DijkstraChecks.Applied::fee)
                        .reduce(BigInteger.ZERO, BigInteger::add);
                synchronized (chain) {
                    var tip = chain.getTip();
                    var selected = chain.getBlockHeaderByNumber(header.blockNumber());
                    if (tip == null || tip.getBlockNumber() != parent.blockNumber() || tip.getSlot() != parent.slot()
                            || !Arrays.equals(tip.getBlockHash(), parent.hash()))
                        throw new LedgerStateUnavailableException("Ranking block does not extend the ledger tip");
                    if (localHeader != null) {
                        var head = chain.getHeaderTip();
                        if (selected != null || head == null || !Arrays.equals(head.getBlockHash(), parent.hash()))
                            throw new LedgerStateUnavailableException("Devnet header tip differs from ledger tip");
                    } else if (selected == null || !Arrays.equals(selected, chain.getBlockHeader(header.hash())))
                        throw new LedgerStateUnavailableException("Ranking block does not extend the selected point");
                    try (var batch = new WriteBatch()) {
                        var database = (RocksDB) chain.getDb();
                        if (localHeader != null)
                            chain.stageHeader(batch, header.hash(), header.blockNumber(), header.slot(), localHeader);
                        chain.stageBody(batch, header.hash(), header.blockNumber(), header.slot(), bytes, companion);
                        accounts.stageDijkstraBlock(database, batch, point, event, fees);
                        utxos.applyDijkstraBlock(database, batch, point, event);
                        committed = true;
                    } catch (RocksDBException failure) {
                        throw new IllegalStateException("Cannot stage Dijkstra block " + header.blockNumber(), failure);
                    }
                }
                return new Committed(event, checked.transactions());
            } finally {
                if (!committed) write.markUnchanged();
            }
        }
    }

    Checked check(RawHeader parent, byte[] bytes, byte[] companion, OverlayLedgerView before,
                  ValidationEnv env, ProtocolParamUpdate limits, LeiosCommittee committee) {
        var raw = RawBlock.of(bytes, Era.Dijkstra);
        var body = DijkstraBody.read(raw);
        var header = body.verifiedHeader();
        if (header.blockNumber() != Math.addExact(parent.blockNumber(), 1L)
                || header.slot() <= parent.slot() || !Arrays.equals(header.prevHash().orElseThrow(), parent.hash()))
            throw new IllegalArgumentException("Dijkstra block does not extend the ledger point");
        var params = before.protocolParams().require("protocol parameters");
        if (env.currentSlot() != header.slot() || env.currentEpoch() != epochAt.applyAsInt(header.slot())
                || env.protocolMajor() != 12 || !Integer.valueOf(12).equals(params.getProtocolMajorVer())
                || !Integer.valueOf(env.protocolMinor()).equals(params.getProtocolMinorVer()))
            throw new LedgerStateUnavailableException("Expected the ticked PV12 ledger at the ranking block");
        if (params.getMaxBlockSize() == null || params.getMaxBlockHeaderSize() == null)
            throw new LedgerStateUnavailableException("Missing ranking block size limits");
        if (body.size() > params.getMaxBlockSize() || raw.header().length() > params.getMaxBlockHeaderSize())
            throw new IllegalArgumentException("Dijkstra ranking block size limit");

        boolean certified = raw.leiosCertificate().isPresent();
        EndorserData eb = null;
        if (certified) {
            if (companion == null) throw new LedgerStateUnavailableException("Missing certified block companion");
            if (committee == null) throw new LedgerStateUnavailableException("Missing Leios committee");
            eb = EndorserData.verify(bytes, companion, committee, limits, env.slotConfig().getSlotLength(), epochAt);
        } else if (companion != null) {
            throw new IllegalArgumentException("Unexpected endorser data");
        }
        // The announcing slot is the EB's LEDGER slot. LEIOSCERT requires both headers in the same epoch.
        var txEnv = new ValidationEnv(certified ? parent.slot() : header.slot(), env.currentEpoch(), 12,
                env.protocolMinor(), env.networkId(), env.slotConfig(), env.phase2EnvDigest(), parent.slot() + 1, env.dijkstraProfile());
        var endorsed = certified ? eb.transactions() : List.<byte[]>of();
        var block = certified ? eb.assemble(bytes) : BlockSerializer.INSTANCE.deserialize(bytes);
        return validateTransactions(block, header.blockNumber(), before, txEnv, limits, certified,
                certified ? endorsed.size() : raw.txCount(),
                certified ? endorsed::get : i -> raw.transaction(i).bytes());
    }

    /** Run EBLEDGERS against the selected announcer without advancing any projection or accepting a certificate. */
    public void validateForVote(DijkstraFollower follower, RawHeader parent, List<byte[]> transactions) {
        var gate = follower.chain().canonicalStateGate();
        if (!gate.isWriteHeldByCurrentThread()) throw new IllegalStateException("Missing voting section");
        gate.eraBoundary().requireReady();
        try (var snapshot = gate.captureInWriteSection(SnapshotPurpose.SYNC).require("announcing block");
             var ledger = CanonicalLedgerView.over(snapshot)) {
            var tip = snapshot.tip();
            var epoch = epochAt.applyAsInt(parent.slot());
            var accounts = follower.accounts();
            var limits = accounts.getParamTracker().getResolvedParams(epoch);
            var env = follower.environments().create(parent.slot(), ledger);
            if (tip.slot() != parent.slot() || !HexUtil.encodeHexString(parent.hash()).equals(tip.blockHash())
                    || tip.ledgerEpoch() != epoch || env.currentEpoch() != epoch || env.currentSlot() != parent.slot()
                    || limits == null || env.protocolMajor() != 12 || !Integer.valueOf(12).equals(limits.getProtocolMajorVer())
                    || !Integer.valueOf(env.protocolMinor()).equals(limits.getProtocolMinorVer()))
                throw new LedgerStateUnavailableException("Unexpected voting ledger point");
            EndorserLimits.checkTransactions(transactions, limits);
            var txEnv = new ValidationEnv(parent.slot(), epoch, 12, env.protocolMinor(), env.networkId(),
                    env.slotConfig(), env.phase2EnvDigest(), Math.addExact(parent.slot(), 1), accounts.dijkstraProfile());
            validateTransactions(null, parent.blockNumber() + 1, OverlayLedgerView.over(ledger), txEnv, limits,
                    true, transactions.size(), transactions::get);
        }
    }

    private Checked validateTransactions(Block block, long number, OverlayLedgerView before, ValidationEnv txEnv,
                                         ProtocolParamUpdate limits, boolean certified, int count,
                                         IntFunction<byte[]> transaction) {
        var view = before;
        var params = before.protocolParams().require("protocol parameters");
        var applied = new ArrayList<DijkstraChecks.Applied>(count);
        var mem = BigInteger.ZERO;
        var steps = BigInteger.ZERO;
        long references = 0;
        if (!certified && (params.getMaxBlockExMem() == null || params.getMaxBlockExSteps() == null
                || limits.getMaxRefScriptSizePerBlock() == null))
            throw new LedgerStateUnavailableException("Missing ranking block execution limits");
        var maxMem = certified ? null : new BigInteger(params.getMaxBlockExMem());
        var maxSteps = certified ? null : new BigInteger(params.getMaxBlockExSteps());
        for (int i = 0; i < count; i++) {
            byte[] tx = transaction.apply(i);
            var result = engine.validate(TxValidationRequest.dijkstraSync(tx, view, txEnv));
            if (result instanceof TxValidationOutcome.Invalid rejected) {
                String reason = "Block " + number + " transaction " + i + " rejected " + rejected.failures();
                var failure = rejected.failures().getFirst();
                if (failure.rule() == LedgerRuleName.ENGINE
                        && !JavaLedgerValidationEngine.DECODING_FAILURE.equals(failure.constructor()))
                    throw new LedgerStateUnavailableException(reason);
                throw new IllegalArgumentException(reason);
            }
            var step = ((TxValidationOutcome.Valid) result).dijkstra();
            if (step == null) throw new IllegalStateException("Engine omitted Dijkstra effects");
            if (certified) {
                references = EndorserLimits.addReferenceScripts(references, step, limits);
            } else {
                var units = step.units();
                mem = mem.add(units.memory());
                steps = steps.add(units.steps());
                if (mem.compareTo(maxMem) > 0 || steps.compareTo(maxSteps) > 0)
                    throw new IllegalArgumentException("TooManyExUnits");
                references = Math.addExact(references, step.referenceScriptBytes());
                if (references > limits.getMaxRefScriptSizePerBlock())
                    throw new IllegalArgumentException("BodyRefScriptsSizeTooBig");
            }
            view = view.apply(step.effects());
            applied.add(step);
        }
        return new Checked(block, applied, view);
    }
}
