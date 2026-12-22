package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDB;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.archive.CanonicalProjectionContributor;
import org.yanoproject.api.archive.ProjectionCfNames;
import org.yanoproject.api.archive.ProjectionStagingWriter;
import org.yanoproject.api.chain.ChainPoint;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.ByronBlockProjectionEvent;
import org.yanoproject.archive.api.ArchiveNetworkIdentity;
import org.yanoproject.archive.api.projection.ProjectionIdentity;
import org.yanoproject.archive.api.projection.ProjectionSectionType;
import org.yanoproject.archive.core.dataset.TransactionFact;
import org.yanoproject.archive.core.projection.CanonicalProjectionCollector;
import org.yanoproject.archive.core.projection.ForkProcess;
import org.yanoproject.archive.core.projection.ProjectionChunking;
import org.yanoproject.archive.core.projection.ProjectionFactCodec;
import org.yanoproject.archive.core.projection.ProjectionOutboxStore;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DijkstraAtomicCommitTest {
    private static final ChainPoint PARENT = new ChainPoint(1, 10, "11".repeat(32));
    private static final ChainPoint CHILD = new ChainPoint(2, 20, "22".repeat(32));
    private static final byte[] HASH = HexUtil.decodeHexString(CHILD.blockHash());
    private static final byte[] COMPANION = {3, 4};

    private static final Set<ProjectionSectionType> SECTIONS = Set.of(ProjectionSectionType.TRANSACTION,
            ProjectionSectionType.UTXO_HISTORY, ProjectionSectionType.ACCOUNT_EVENT);

    private static BlockAppliedEvent event(ChainPoint point, TransactionBody... transactions) {
        var header = HeaderBody.builder().blockNumber(point.blockNumber()).slot(point.slot()).build();
        var block = Block.builder().era(Era.Dijkstra).header(BlockHeader.builder().headerBody(header).build())
                .transactionBodies(List.of(transactions)).build();
        return new BlockAppliedEvent(Era.Dijkstra, point.slot(), point.blockNumber(), point.blockHash(), block);
    }

    private static DefaultAccountStateStore accounts(DirectRocksDBChainState chain) {
        var rocks = chain.rocks();
        return new DefaultAccountStateStore(rocks.db(), rocks::handle,
                LoggerFactory.getLogger(DijkstraAtomicCommitTest.class), true);
    }

    private static ProjectionOutboxStore outbox(DirectRocksDBChainState chain) {
        var rocks = chain.rocks();
        return new ProjectionOutboxStore(rocks::db, rocks::handle);
    }

    private static CanonicalProjectionCollector collector(ProjectionOutboxStore outbox) {
        var identity = new ProjectionIdentity(new ArchiveNetworkIdentity(164, "a0aac062"), "test", 1, SECTIONS);
        return new CanonicalProjectionCollector(outbox, identity, LeiosVoteFixture::musashiEpoch, slot -> slot);
    }

    private static List<TransactionFact> facts(ProjectionOutboxStore store, long height, byte[] hash) {
        var envelope = store.readEnvelope(height, SECTIONS).orElseThrow();
        assertThat(envelope.header().blockHash()).isEqualTo(hash);
        var chunks = envelope.section(ProjectionSectionType.TRANSACTION).orElseThrow().chunks();
        return ProjectionFactCodec.decodeTransactions(ProjectionChunking.join(chunks));
    }

    @Test
    void configuredGenesisAndPv12HeaderCannotSelectTheForkAlone(@TempDir Path dir) throws Exception {
        try (var chain = new DirectRocksDBChainState(dir.toString())) {
            var store = accounts(chain);
            var first = RawBlock.of(LeiosVoteFixture.bytes(9727));
            var gate = chain.canonicalStateGate();
            Runnable prepare = () -> DijkstraBlockTransition.prepareFork(chain, store, first);
            assertThatThrownBy(prepare::run).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("write section");
            assertThatThrownBy(() -> gate.runWrite(prepare)).isInstanceOf(LedgerStateUnavailableException.class)
                    .hasMessageContaining("Missing Dijkstra genesis");
            var tracker = new EpochParamTracker(null, true);
            tracker.setDijkstraUpgrade(DijkstraGenesis.load(Path.of(getClass()
                    .getResource("/dijkstra/musashi-w49a-genesis.json").toURI()).toString()));
            store.setParamTracker(tracker);
            assertThatThrownBy(() -> gate.runWrite(prepare)).isInstanceOf(LedgerStateUnavailableException.class)
                    .hasMessageContaining("selected ledger point");
            assertThat(chain.getEraStartSlot(Era.Dijkstra.getValue())).isEmpty();
            assertThat(chain.getTip()).isNull();
        }
    }

    @Test
    void certifiedArchiveReplayKeepsEveryEndorsedIdInOrder(@TempDir Path dir) throws Exception {
        var parent = LeiosVoteFixture.bytes(31395);
        var child = LeiosVoteFixture.bytes(31396);
        var header = LeiosVoteFixture.read(31396).rawHeader();
        var transactions = LeiosVoteFixture.transactions31396();
        var companion = EndorserData.prepare(parent, child, LeiosVoteFixture.references31396(), transactions);
        var block = EndorserData.assemble(child, companion);
        var event = new BlockAppliedEvent(Era.Dijkstra, header.slot(), header.blockNumber(),
                HexUtil.encodeHexString(header.hash()), block);
        try (var chain = new DirectRocksDBChainState(dir.toString())) {
            var store = outbox(chain);
            var collector = collector(store);
            for (int attempt = 0; attempt < 2; attempt++) {
                // Replay the callback once before rolling back the chain point.
                for (int delivery = 0; delivery < 2; delivery++) {
                    store.commit(writer -> collector.contributeBlock(event, writer));
                }
                var facts = facts(store, 31396, header.hash());
                assertThat(facts).hasSize(236);
                for (int i = 0; i < facts.size(); i++) {
                    assertThat(facts.get(i).txIndex()).isEqualTo(i);
                    assertThat(facts.get(i).txHash()).isEqualTo(RawTx.of(transactions.get(i)).txId());
                }
                collector.rollbackFrom(31396);
                assertThat(store.blockIdentity(31396)).isEmpty();
            }
        }
    }

    private record InterruptedCollector(CanonicalProjectionCollector collector) implements CanonicalProjectionContributor {
        @Override public boolean enabled() { return true; }
        @Override public void rollbackFrom(long from) { collector.rollbackFrom(from); }
        @Override public void contributeByronBlock(ByronBlockProjectionEvent event, ProjectionStagingWriter writer) {
            throw new AssertionError();
        }

        @Override
        public void contributeBlock(BlockAppliedEvent event, ProjectionStagingWriter writer) {
            collector.contributeBlock(event, (cf, key, value) -> {
                writer.put(cf, key, value);
                if (ProjectionCfNames.PROJ_SECTION.equals(cf)) Runtime.getRuntime().halt(61);
            });
        }
    }

    public static void main(String[] args) throws Exception {
        try (var chain = new DirectRocksDBChainState(args[0]); var utxos = MusashiUtxoReplay.open(chain);
             var batch = new WriteBatch()) {
            var state = accounts(chain);
            var collector = collector(outbox(chain));
            if (args[1].equals("staging")) {
                chain.forceStoreBlock(HexUtil.decodeHexString(PARENT.blockHash()), 1L, 10L, new byte[]{0});
                state.applyBlock(event(PARENT));
                utxos.applyBlock(event(PARENT));
                utxos.setProjectionContributor(new InterruptedCollector(collector));
            } else {
                utxos.setProjectionContributor(collector);
            }
            var sub = TransactionBody.builder().txHash("33".repeat(32)).build();
            var tx = TransactionBody.builder().txHash("44".repeat(32)).fee(BigInteger.TEN)
                    .subTransactions(List.of(SubTransaction.builder().body(sub).build())).build();
            var child = event(CHILD, tx);
            var db = (RocksDB) chain.getDb();
            chain.stageBody(batch, HASH, 2, 20, new byte[]{1}, COMPANION);
            state.stageDijkstraBlock(db, batch, PARENT, child, BigInteger.TEN);
            utxos.applyDijkstraBlock(db, batch, PARENT, child);
            Runtime.getRuntime().halt(62);
        }
    }

    @Test
    void interruptedArchiveStagingAndCommittedOutboxRecoverWithTheLedger(@TempDir Path root) throws Exception {
        Path dir = root.resolve("chain");
        ForkProcess.interrupt(getClass(), dir, "staging", 61);
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var store = outbox(chain);
            assertThat(store.blockIdentity(2)).isEmpty();
            assertThat(store.identityCursor()).isEqualTo(-1);
            for (var section : SECTIONS) assertThat(store.contributorCursor(section)).isEqualTo(-1);
            assertThat(chain.companion(HASH)).isNull();
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(1);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(1);
            assertThat(accounts(chain).getLatestAppliedSlot()).isEqualTo(10);
        }
        ForkProcess.interrupt(getClass(), dir, "committed", 62);
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var store = outbox(chain);
            assertThat(store.projectionCaptureFailureCount()).isZero();
            assertThat(store.identityCursor()).isEqualTo(2);
            for (var section : SECTIONS) assertThat(store.contributorCursor(section)).isEqualTo(2);
            var facts = facts(store, 2, HASH);
            assertThat(facts).extracting(TransactionFact::txIndex).containsExactly(0, 1);
            assertThat(facts).extracting(f -> HexUtil.encodeHexString(f.txHash()))
                    .containsExactly("33".repeat(32), "44".repeat(32));
            assertThat(chain.companion(HASH)).isEqualTo(COMPANION);
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(2);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(2);
            assertThat(accounts(chain).getEpochFees(0)).isEqualTo(BigInteger.TEN);
        }
    }

    @Test
    void failureAtLastProjectionLeavesNoPartialBodyCompanionFeeOrCursor(@TempDir Path dir) throws Exception {
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var db = (RocksDB) chain.getDb();
            var state = accounts(chain);
            chain.forceStoreBlock(HexUtil.decodeHexString(PARENT.blockHash()), 1L, 10L, new byte[]{0});
            state.applyBlock(event(PARENT));
            utxos.applyBlock(event(PARENT));
            var spend = TransactionBody.builder().txHash("33".repeat(32)).inputs(Set.of(
                    TransactionInput.builder().transactionId("44".repeat(32)).index(1).build())).build();
            var child = event(CHILD, spend);
            try (var batch = new WriteBatch()) {
                chain.stageBody(batch, HASH, 2, 20, new byte[]{1}, COMPANION);
                state.stageDijkstraBlock(db, batch, PARENT, child, BigInteger.TEN);
                assertThatThrownBy(() -> utxos.applyDijkstraBlock(db, batch, PARENT, child))
                        .hasRootCauseMessage("Missing checked input " + "44".repeat(32) + ":1");
            }
        }
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var db = (RocksDB) chain.getDb();
            var state = accounts(chain);
            assertThat(chain.getBlock(HASH)).isNull();
            assertThat(chain.companion(HASH)).isNull();
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(1);
            assertThat(state.getEpochFees(0)).isZero();
            assertThat(state.getLatestAppliedSlot()).isEqualTo(10);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(1);
            try (var batch = new WriteBatch()) {
                chain.stageBody(batch, HASH, 2, 20, new byte[]{1}, COMPANION);
                state.stageDijkstraBlock(db, batch, PARENT, event(CHILD), BigInteger.TEN);
                utxos.applyDijkstraBlock(db, batch, PARENT, event(CHILD));
            }
        }
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain);
             var batch = new WriteBatch()) {
            var state = accounts(chain);
            assertThat(chain.getBlock(HASH)).containsExactly(1);
            assertThat(chain.companion(HASH)).isEqualTo(COMPANION);
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(2);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(2);
            assertThat(state.getLatestAppliedSlot()).isEqualTo(20);
            assertThat(state.getEpochFees(0)).isEqualTo(BigInteger.TEN);
            var fork = new ChainPoint(2, 20, "ff".repeat(32));
            var next = event(new ChainPoint(3, 30, "33".repeat(32)));
            var db = (RocksDB) chain.getDb();
            assertThatThrownBy(() -> state.stageDijkstraBlock(db, batch, fork, next, BigInteger.ONE))
                    .hasMessageContaining("Account cursor");
            assertThatThrownBy(() -> utxos.applyDijkstraBlock(db, batch, fork, next))
                    .hasMessageContaining("UTxO cursor");
        }
    }
}
