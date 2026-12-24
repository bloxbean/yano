package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.runtime.ledger.canonical.CanonicalLedgerView;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import org.yanoproject.runtime.ledger.canonical.TickedLedgerView;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.validation.ValidationEnvFactory;

import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

/** Shared by successive supervised sessions. All durable cursors belong to the canonical store. */
public record DijkstraFollower(DirectRocksDBChainState chain, DefaultAccountStateStore accounts,
                               DefaultUtxoStore utxos, DijkstraBlockTransition transition,
                               ValidationEnvFactory environments) {

    /** Bootstrap an empty ranking block through the ordinary genesis event handlers.
     * A transaction or certification requires a checked parent and must never take this path. */
    public void storeGenesis(RawBlock raw, byte[] bytes, byte[] references, List<byte[]> endorsed) {
        storeGenesis(raw, bytes, references, endorsed, null);
    }

    private void storeGenesis(RawBlock raw, byte[] bytes, byte[] references, List<byte[]> endorsed, byte[] localHeader) {
        if (!chain.canonicalStateGate().isWriteHeldByCurrentThread())
            throw new IllegalStateException("Missing canonical write section");
        var tracker = accounts.getParamTracker();
        if (tracker == null || !tracker.startsInDijkstra())
            throw new IllegalStateException("Direct Dijkstra start requires PV12 genesis");
        var body = DijkstraBody.read(raw);
        var header = body.verifiedHeader();
        byte[] selected = chain.getBlockHeaderByNumber(0L);
        boolean ready = localHeader == null
                ? selected != null && Arrays.equals(chain.getBlockHeader(header.hash()), selected)
                : selected == null && chain.getHeaderTip() == null;
        if (!ready || chain.getTip() != null || header.blockNumber() != 0 || header.prevHash().isPresent()
                || tracker.getEpochSlotCalc().slotToEpoch(header.slot()) != 0
                || raw.txCount() != 0 || raw.leiosCertificate().isPresent() || references != null || !endorsed.isEmpty()
                || body.size() > tracker.getMaxBlockSize(0) || raw.header().length() > tracker.getMaxBlockHeaderSize(0))
            throw new IllegalArgumentException("Expected selected empty Dijkstra genesis block");
        chain.storeDijkstraGenesis(header.hash(), header.slot(), bytes, localHeader);
    }

    /** Do not tick a Conway boundary locally when the selected governance state enacts a hard fork.
     * The first Dijkstra block goes through the same checked peer transition as on a follower. */
    public boolean canForgeConway(long parentSlot, long slot) {
        if (chain.getEraStartSlot(Era.Conway.value).orElse(Long.MAX_VALUE) > parentSlot) return false;
        var epochs = accounts.getParamTracker().getEpochSlotCalc();
        if (epochs.slotToEpoch(slot) == epochs.slotToEpoch(parentSlot)) return true;
        try (var snapshot = chain.canonicalStateGate().acquireSnapshot(SnapshotPurpose.BLOCK_BUILD).require("Conway parent");
             var base = CanonicalLedgerView.over(snapshot);
             var ticked = TickedLedgerView.of(base, slot)) {
            return snapshot.tip().slot() == parentSlot && ticked.mode() == TickedLedgerView.Mode.TICKED
                    && !ticked.boundaryPreview().require("Conway boundary").hardForkEnacted();
        }
    }

    /** A following producer leaves the transition block to its upstream. Never forge on a Conway parent. */
    public boolean canExtendDijkstra(long parentSlot) {
        var start = chain.getEraStartSlot(Era.Dijkstra.getValue());
        return start.isPresent() && start.getAsLong() <= parentSlot;
    }

    /** A private producer selects its own header only after validation, in the body write batch. */
    public BlockAppliedEvent commitDevnetBlock(byte[] bytes, byte[] hash) {
        return commitDevnetBlock(bytes, hash, null, List.of());
    }

    public BlockAppliedEvent commitDevnetBlock(byte[] bytes, byte[] hash, byte[] references, List<byte[]> endorsed) {
        if (!chain.canonicalStateGate().isWriteHeldByCurrentThread())
            throw new IllegalStateException("Missing canonical write section");
        var raw = DijkstraBody.verify(bytes, HexUtil.encodeHexString(hash));
        var wrapped = ShelleyHeaderEnvelope.encode(raw.era(), raw.header().bytes());
        var tip = chain.getTip();
        if (tip == null) {
            storeGenesis(raw, bytes, references, endorsed, wrapped);
            return null;
        }
        if (!canExtendDijkstra(tip.getSlot()))
            throw new IllegalArgumentException("Dijkstra production requires a selected Dijkstra parent");
        var previous = chain.getBlock(tip.getBlockHash());
        var data = companion(raw, previous, bytes, references, endorsed);
        return transition.commit(chain, accounts, utxos, RawBlock.of(previous).rawHeader(), bytes, data,
                environments, wrapped).event();
    }

    /** A completed epoch tick can precede its first body across preemption or restart. */
    public boolean boundaryComplete(int epoch) {
        return RocksCanonicalSnapshotSource.completedBoundaryEpoch(accounts) == epoch;
    }

    public BlockAppliedEvent apply(RawBlock raw, byte[] bytes, byte[] references, List<byte[]> endorsed,
                                   BiConsumer<Long, Long> tick) {
        if (!chain.canonicalStateGate().isWriteHeldByCurrentThread())
            throw new IllegalStateException("Missing canonical write section");
        var header = raw.rawHeader();
        var tip = chain.getTip();
        if (tip == null || tip.getBlockNumber() + 1 != header.blockNumber() || tip.getSlot() >= header.slot()
                || !Arrays.equals(tip.getBlockHash(), header.prevHash().orElseThrow())
                || chain.getBlockHeader(header.hash()) == null
                || !Arrays.equals(chain.getBlockHeader(header.hash()), chain.getBlockHeaderByNumber(header.blockNumber())))
            throw new IllegalArgumentException("Expected selected Dijkstra successor");
        var previous = chain.getBlock(tip.getBlockHash());
        var parent = RawBlock.of(previous).rawHeader();
        byte[] companion = companion(raw, previous, bytes, references, endorsed);
        var start = chain.getEraStartSlot(Era.Dijkstra.getValue());
        if (start.isEmpty()) DijkstraBlockTransition.prepareFork(chain, accounts, raw);
        else if (start.getAsLong() > tip.getSlot() && start.getAsLong() != header.slot())
            throw new IllegalStateException("Inconsistent Dijkstra fork point");

        // A crash can leave a completed tick with the old body cursor. Do not re-run an epoch.
        int epoch = accounts.getParamTracker().getEpochSlotCalc().slotToEpoch(header.slot());
        if (epoch > 0 && !boundaryComplete(epoch))
            tick.accept(header.slot(), header.blockNumber());
        return transition.commit(chain, accounts, utxos, parent, bytes, companion, environments).event();
    }

    private static byte[] companion(RawBlock raw, byte[] previous, byte[] bytes, byte[] references, List<byte[]> endorsed) {
        if (raw.leiosCertificate().isPresent() != (references != null) || references == null && !endorsed.isEmpty())
            throw new IllegalArgumentException("Endorser data disagrees with certificate");
        return references == null ? null : EndorserData.prepare(previous, bytes, references, endorsed);
    }
}
