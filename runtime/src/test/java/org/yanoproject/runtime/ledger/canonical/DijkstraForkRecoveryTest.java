package org.yanoproject.runtime.ledger.canonical;

import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.ProtocolVersion;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.actions.HardForkInitiationAction;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.ChainBlockReader;
import org.yanoproject.api.archive.EpochArchiveStagingSink;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.phase2.ForecastHorizon;
import org.yanoproject.ledger.scripteval.phase2.JulcScriptPhaseEvaluator;
import org.yanoproject.ledgerstate.EpochBoundaryProcessor;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.yanoproject.runtime.chain.DijkstraBlockTransition;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/** Real, empty W49a fork blocks on a sparse ledger with a pending PV12 hard fork. */
class DijkstraForkRecoveryTest {
    private static final String PARENT = "9a546f98215433f49e13d09b70f0146a82670f57256c07ef0cb414757e1c3c94";
    private static final String CHILD = "70632ec964aec93cbb5dc3bf117d55653271b026fab4aaa9546b938cf1d679de";
    private static final Point POINT = new Point(194381, PARENT);
    private static final GovActionId FORK = new GovActionId("f1".repeat(32), 0);

    private static TickingTestNode open(Path path) throws Exception {
        var node = new TickingTestNode(path, TickingTestNode.baseParams(21_600, 0, 11), 1, true, true);
        var eras = new EraProvider() {
            @Override public Integer resolveFirstEpochOrNull(int era) {
                if (era == Era.Dijkstra.getValue()) return 9;
                return era <= Era.Conway.getValue() ? 0 : null;
            }
        };
        node.accounts.setEraProvider(eras);
        node.tracker.setEraProvider(eras);
        node.governanceEpoch.setEraProvider(eras);
        node.tracker.setDijkstraUpgrade(DijkstraGenesis.load(Path.of(DijkstraForkRecoveryTest.class
                .getResource("/dijkstra/musashi-w49a-genesis.json").toURI()).toString()));
        return node;
    }

    private static DefaultUtxoStore utxos(TickingTestNode node) {
        var store = new DefaultUtxoStore(node.chain, LoggerFactory.getLogger(DijkstraForkRecoveryTest.class),
                Map.of("yano.utxo.enabled", true));
        node.gate.installSnapshotSource(new RocksCanonicalSnapshotSource(node::db, () -> node.accounts,
                () -> store, node.accounts::getProtocolParameters, () -> false));
        node.gate.refreshTip();
        return store;
    }

    private static byte[] block(int n) throws Exception {
        try (var in = DijkstraForkRecoveryTest.class.getResourceAsStream("/dijkstra/musashi-w49/block-" + n + ".cbor")) {
            return in.readAllBytes();
        }
    }

    private static void prepare(TickingTestNode node, DefaultUtxoStore store) throws Exception {
        node.finalizeParams(7);
        node.tracker.applyEnactedParamChange(8, ProtocolParamUpdate.builder()
                .maxBlockExMem(BigInteger.valueOf(72_000_000)).maxBlockExSteps(BigInteger.valueOf(20_000_000_000L)).build());
        var bytes = block(9726);
        var raw = RawBlock.of(bytes);
        var header = raw.rawHeader();
        assertThat(HexUtil.encodeHexString(header.hash())).isEqualTo(PARENT);
        var event = new BlockAppliedEvent(Era.Conway, header.slot(), header.blockNumber(), PARENT,
                Block.builder().era(Era.Conway).build());
        node.gate.runWrite(() -> {
            node.chain.forceStoreBlockHeader(header.hash(), 9726L, header.slot(), raw.header().bytes());
            node.chain.forceStoreBlock(header.hash(), 9726L, header.slot(), bytes);
            node.accounts.applyBlock(event);
            store.applyBlock(event);
        });
        node.writeGovernance((governance, batch, ops) -> {
            governance.storeProposal(FORK, new GovActionRecord(BigInteger.ZERO, "e0" + "11".repeat(28), 7, 13,
                    GovActionType.HARD_FORK_INITIATION_ACTION, null, null,
                    new HardForkInitiationAction(null, new ProtocolVersion(12, 0)), node.epochStartSlot(7) + 1), batch, ops);
            governance.storePendingEnactment(FORK, batch, ops);
        });
    }

    private static void startTick(TickingTestNode node) {
        node.accounts.prepareEpochBoundary(8, 9, 194421, 9727);
        node.accounts.setBoundaryStarted(new EpochArchiveStagingSink.Boundary(8, 9, 194421, 9727));
        node.accounts.setBoundaryStep(9, EpochBoundaryProcessor.STEP_REWARDS);
    }

    private static void commit(TickingTestNode node, DefaultUtxoStore store) throws Exception {
        var parent = LeiosVoteFixture.read(9726).rawHeader();
        var bytes = block(9727);
        var raw = RawBlock.of(bytes);
        var header = raw.rawHeader();
        assertThat(HexUtil.encodeHexString(header.hash())).isEqualTo(CHILD);
        node.chain.storeBlockHeader(header.hash(), 9727L, header.slot(), raw.header().bytes());
        var slots = new SlotConfig(1000, 0, Instant.parse("2026-12-03T00:00:00Z").toEpochMilli());
        var env = new ValidationEnv(header.slot(), 9, 12, 0, NetworkId.TESTNET, slots, new byte[32]);
        var evaluator = new JulcScriptPhaseEvaluator(ForecastHorizon.of(() -> 6480, node.params.getEpochSlotCalc()));
        var transition = new DijkstraBlockTransition(new JavaLedgerValidationEngine(evaluator), LeiosVoteFixture::musashiEpoch);
        assertThat(transition.checkAndCommit(node.chain, node.accounts, store, parent, bytes, null, env)).isEmpty();
        assertThat(node.chain.getBlock(header.hash())).isEqualTo(bytes);
        assertThat(node.gate.tip().blockHash()).isEqualTo(CHILD);
        assertThat(node.gate.tip().ledgerEpoch()).isEqualTo(9);
        assertThat(store.getLastAppliedBlock()).isEqualTo(9727);
        assertThat(node.accounts.getLatestAppliedSlot()).isEqualTo(header.slot());
        assertThat(node.accounts.getPoolBlockCounts(9)).hasSize(1);
    }

    // The child process deliberately leaves the database open. Its exit code distinguishes
    // each completed assertion sequence from a startup error or an unexpected exception.
    public static void main(String[] args) throws Exception {
        var dir = Path.of(args[0]);
        try (var node = open(dir); var store = utxos(node)) {
            switch (args[1]) {
                case "tick" -> {
                    prepare(node, store);
                    startTick(node);
                    Runtime.getRuntime().halt(41);
                }
                case "commit" -> {
                    assertThat(node.accounts.getBoundaryStep(9)).isEqualTo(EpochBoundaryProcessor.STEP_REWARDS);
                    assertThat(node.gate.tip().blockHash()).isEqualTo(PARENT);
                    node.gate.runWrite(node.boundary::recoverInterruptedBoundary);
                    commit(node, store);
                    Runtime.getRuntime().halt(42);
                }
                case "rollback" -> {
                    assertThat(node.gate.tip().blockHash()).isEqualTo(CHILD);
                    assertThat(store.getLastAppliedBlock()).isEqualTo(9727);
                    assertThat(node.accounts.getLatestAppliedSlot()).isEqualTo(194421);
                    assertThat(node.tracker.getProtocolMajor(9)).isEqualTo(12);
                    assertThat(node.accounts.getBoundaryStep(9)).isEqualTo(EpochBoundaryProcessor.STEP_COMPLETE);
                    assertThat(node.accounts.leiosStakeForVotingEpoch(10).committeeSize()).isPositive();
                    assertThat(node.governance.isPendingEnactment(FORK)).isFalse();
                    node.gate.runWrite(() -> node.chain.rollbackTo(POINT));
                    Runtime.getRuntime().halt(43);
                }
                default -> throw new IllegalArgumentException(args[1]);
            }
        }
    }

    private static void interrupt(Path dir, String phase, int expected) throws Exception {
        var log = dir.resolveSibling(phase + ".log");
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var classpath = System.getProperty("yano.test.runtime-classpath", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java.toString(), "-Xmx512m", "-XX:ActiveProcessorCount=2",
                "-cp", classpath, DijkstraForkRecoveryTest.class.getName(), dir.toString(), phase)
                .directory(dir.getParent().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            if (!child.waitFor(90, TimeUnit.SECONDS))
                fail("Child timed out during " + phase + "\n" + Files.readString(log));
            if (child.exitValue() != expected)
                fail("Child exit " + child.exitValue() + " during " + phase + "\n" + Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    @Test
    void resumeAfterRewardsAndRollbackTheFirstDijkstraBlock(@TempDir Path path) throws Exception {
        var db = path.resolve("chain");
        interrupt(db, "tick", 41);
        interrupt(db, "commit", 42);
        interrupt(db, "rollback", 43);
        try (var node = open(db); var store = utxos(node)) {
            assertThat(node.gate.tip().blockHash()).isEqualTo(PARENT);
            assertThat(node.accounts.getLatestAppliedSlot()).isEqualTo(194421);
            assertThat(store.getLastAppliedBlock()).isEqualTo(9727);
            // A chain-first rollback can only rewind these projections. A forward read
            // would reapply transactions from a branch we already abandoned.
            var reader = new ChainBlockReader() {
                @Override public ChainTip getLocalTip() { return node.chain.getTip(); }
                @Override public byte[] getBlockByNumber(long number) { throw new AssertionError(number); }
                @Override public Era getBlockEra(long number) { throw new AssertionError(number); }
            };
            node.gate.runWrite(() -> {
                node.accounts.reconcile(reader);
                store.reconcile(node.chain);
            });
            assertThat(node.gate.tip().blockHash()).isEqualTo(PARENT);
            assertThat(store.getLastAppliedBlock()).isEqualTo(9726);
            assertThat(node.accounts.getLatestAppliedSlot()).isEqualTo(POINT.getSlot());
            assertThat(node.accounts.getPoolBlockCounts(9)).isEmpty();
            assertThat(node.tracker.getProtocolMajor(8)).isEqualTo(11);
            assertThatThrownBy(() -> node.accounts.leiosStakeForVotingEpoch(10)).isInstanceOf(IllegalStateException.class);
            assertThat(node.governance.isPendingEnactment(FORK)).isTrue();
            assertThat(node.gate.tip().ledgerEpoch()).isEqualTo(8);
            assertThat(node.tracker.getResolvedParams(9)).isNull();
            assertThat(node.chain.getBlock(HexUtil.decodeHexString(CHILD))).isNull();
        }
        try (var node = open(db); var store = utxos(node)) {
            assertThat(node.gate.tip().blockHash()).isEqualTo(PARENT);
            assertThat(node.governance.isPendingEnactment(FORK)).isTrue();
            startTick(node);
            node.gate.runWrite(node.boundary::recoverInterruptedBoundary);
            commit(node, store);
        }
    }
}
