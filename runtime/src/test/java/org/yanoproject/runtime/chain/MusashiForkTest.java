package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.events.api.Event;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.config.RuntimeOptions;
import org.yanoproject.api.config.YanoConfig;
import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.EpochTransitionEvent;
import org.yanoproject.api.events.GenesisBlockEvent;
import org.yanoproject.api.events.PostEpochTransitionEvent;
import org.yanoproject.api.events.PreEpochTransitionEvent;
import org.yanoproject.api.events.UtxoStateAppliedEvent;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.EpochBoundaryProcessor;
import org.yanoproject.runtime.events.PropagatingEventBus;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.genesis.ShelleyGenesisParser;
import org.yanoproject.runtime.ledger.LedgerStateSubsystem;
import org.yanoproject.runtime.ledger.canonical.ForkProcess;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.utxo.UtxoEventHandler;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.musashiEpoch;

/** Start from W49a genesis. Each child exits without closing its RocksDB handles. */
@EnabledIfEnvironmentVariable(named = "YANO_MUSASHI_HISTORY", matches = ".+")
class MusashiForkTest {
    private static final String PARENT = "9a546f98215433f49e13d09b70f0146a82670f57256c07ef0cb414757e1c3c94";
    private static final String CHILD = "70632ec964aec93cbb5dc3bf117d55653271b026fab4aaa9546b938cf1d679de";
    private static final String OUTPUTS = "80f21db2528c84947755aab8e9b64fe0e0f9adfecefbc9b152d8dbc7d3c7c171";
    private static final Path ROOT = Path.of(System.getenv("YANO_MUSASHI_HISTORY"));

    private static final class Node implements AutoCloseable {
        final DirectRocksDBChainState chain;
        final PropagatingEventBus bus = new PropagatingEventBus();
        final DefaultUtxoStore utxo;
        final LedgerStateSubsystem ledger;
        final DefaultAccountStateStore accounts;
        int epoch;

        Node(Path dir) throws Exception {
            var log = LoggerFactory.getLogger(MusashiForkTest.class);
            var config = YanoConfig.builder().protocolMagic(164L).enableServer(false).enableClient(false)
                    .shelleyGenesisFile(ROOT.resolve("shelley-genesis.json").toString())
                    .alonzoGenesisFile(ROOT.resolve("alonzo-genesis.json").toString())
                    .conwayGenesisFile(ROOT.resolve("conway-genesis.json").toString())
                    .useRocksDB(true).rocksDBPath(dir.toString()).build();
            var options = new RuntimeOptions(null, null, Map.of(
                    YanoPropertyKeys.AccountState.ENABLED, true,
                    YanoPropertyKeys.Ledger.ADAPOT_ENABLED, true,
                    YanoPropertyKeys.Ledger.GOVERNANCE_ENABLED, true,
                    YanoPropertyKeys.Ledger.EPOCH_PARAMS_TRACKING_ENABLED, true,
                    YanoPropertyKeys.Ledger.REWARDS_ENABLED, true,
                    YanoPropertyKeys.EpochSnapshot.AMOUNTS_ENABLED, true));
            chain = new DirectRocksDBChainState(dir.toString());
            utxo = new DefaultUtxoStore(chain, log, Map.of("yano.utxo.enabled", true));
            new UtxoEventHandler(bus, utxo);
            var genesisHash = Blake2bUtil.blake2bHash256(Files.readAllBytes(ROOT.resolve("shelley-genesis.json")));
            ledger = new LedgerStateSubsystem(config, options, chain, bus, log, chain, chain, chain, chain,
                    () -> utxo, () -> utxo, () -> genesisHash, null);
            ledger.setDijkstraUpgrade(DijkstraGenesis.load(Path.of(getClass()
                    .getResource("/dijkstra/musashi-w49a-genesis.json").toURI()).toString()));
            accounts = (DefaultAccountStateStore) ledger.accountStateStore();
            var gate = chain.canonicalStateGate();
            gate.configureLedgerEpochReader(() -> RocksCanonicalSnapshotSource.completedBoundaryEpoch(accounts));
            gate.configureEpochCalculator(LeiosVoteFixture::musashiEpoch);
            gate.installSnapshotSource(new RocksCanonicalSnapshotSource(chain.rocks()::db, () -> accounts,
                    () -> utxo, accounts::getProtocolParameters, () -> false));
            if (chain.getTip() == null) {
                var genesis = ShelleyGenesisParser.parse(ROOT.resolve("shelley-genesis.json").toFile());
                utxo.initializeFreshFullStateGenesis(genesis.initialFunds(), 164, Map.of(), Map.of(), 0, 0, "00".repeat(32));
                accounts.markPointerIndexFromGenesis();
            }
            gate.runWrite(() -> ledger.completeStartupRecovery(() -> utxo.reconcile(chain)));
            if (chain.getTip() != null) epoch = musashiEpoch(chain.getTip().getSlot());
        }

        void publish(Event event, long slot, long number, String hash) {
            bus.publish(event, EventMetadata.builder().origin("musashi").slot(slot).blockNo(number).blockHash(hash).build(),
                    PublishOptions.builder().build());
        }

        void cross(int next, long slot, long number, String hash) {
            publish(new PreEpochTransitionEvent(epoch, next, slot, number), slot, number, hash);
            publish(new EpochTransitionEvent(epoch, next, slot, number), slot, number, hash);
            publish(new PostEpochTransitionEvent(epoch, next, slot, number), slot, number, hash);
            epoch = next;
            assertEquals(EpochBoundaryProcessor.STEP_COMPLETE, accounts.getBoundaryStep(next));
            assertNull(ledger.epochBoundaryProcessor().getLastVerificationError());
        }

        boolean visit(byte[] bytes, byte[] hash, long slot) {
            var raw = RawBlock.of(bytes);
            var header = raw.rawHeader();
            long number = header.blockNumber();
            var hex = HexUtil.encodeHexString(hash);
            assertEquals(slot, header.slot());
            assertArrayEquals(hash, header.hash());
            assertEquals(number, chain.getTip() == null ? 0 : chain.getTip().getBlockNumber() + 1);
            assertArrayEquals(chain.getTip() == null ? null : chain.getTip().getBlockHash(), header.prevHash().orElse(null));
            var block = BlockSerializer.INSTANCE.deserialize(bytes);
            assertEquals(Era.Conway, block.getEra());
            var event = new BlockAppliedEvent(Era.Conway, slot, number, hex, block);
            chain.canonicalStateGate().runWrite(() -> {
                chain.storeBlockHeader(hash, number, slot, raw.header().bytes());
                chain.storeBlock(hash, number, slot, bytes);
                if (number == 0) ledger.handleEraTransition(event);
                int next = musashiEpoch(slot);
                if (next != epoch) cross(next, slot, number, hex);
                publish(event, slot, number, hex);
                if (number == 0) {
                    var issuer = HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(header.issuerVkey()));
                    publish(new GenesisBlockEvent(Era.Conway, 0, slot, number, hex,
                            ledger.currentGenesisBootstrapData(), issuer), slot, number, hex);
                }
            });
            return number == 9726;
        }

        void checkAccounts(int count, String expected) throws Exception {
            var registered = new TreeSet<>(accounts.getAllRegisteredCredentials());
            assertEquals(count, registered.size());
            var digest = MessageDigest.getInstance("SHA-256");
            for (var id : registered) {
                var parts = id.split(":");
                int kind = Integer.parseInt(parts[0]);
                var reward = accounts.getRewardBalance(kind, parts[1]).orElseThrow();
                var pool = accounts.getDelegatedPool(kind, parts[1]).orElse("-");
                digest.update((id + " " + reward + " " + pool + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            assertEquals(expected, HexUtil.encodeHexString(digest.digest()));
        }

        void checkPoint(boolean child) throws Exception {
            var number = child ? 9727L : 9726L;
            var slot = child ? 194421L : 194381L;
            var current = child ? 9 : 8;
            var hash = child ? CHILD : PARENT;
            assertEquals(number, chain.getTip().getBlockNumber());
            assertEquals(hash, HexUtil.encodeHexString(chain.getTip().getBlockHash()));
            assertEquals(slot, accounts.getLatestAppliedSlot());
            assertEquals(slot, utxo.getLastAppliedSlot());
            assertEquals(current, chain.canonicalStateGate().tip().ledgerEpoch());
            assertEquals(child ? 12 : 11, accounts.getParamTracker().getProtocolMajor(current));
            assertEquals(EpochBoundaryProcessor.STEP_COMPLETE, accounts.getBoundaryStep(current));
            MusashiUtxoReplay.compare(utxo, number, 11032, OUTPUTS);
            if (!child) {
                assertNull(accounts.getParamTracker().getResolvedParams(9));
                checkAccounts(568, "407fad7d35f3404e0961d8b01a57e92df5b8807012d0801c2253839fc96358ba");
            }
            assertEquals(BigInteger.valueOf(child ? 28_136_000_000L : 128_136_000_000L),
                    accounts.depositObligations().total());
            var pots = accounts.getAdaPotTracker().getAdaPot(current).orElseThrow();
            assertEquals(BigInteger.valueOf(child ? 70_670_877_417_329L : 62_696_089_571_070L), pots.treasury());
            assertEquals(BigInteger.valueOf(child ? 14_929_160_898_235_537L : 14_937_161_157_090_193L), pots.reserves());
        }

        void tick() {
            chain.setEraStartSlot(Era.Dijkstra.getValue(), 194421);
            chain.canonicalStateGate().runWrite(() -> cross(9, 194421, 9727, CHILD));
        }

        void commit() throws Exception {
            var parent = RawBlock.of(chain.getBlockByNumber(9726L)).rawHeader();
            var bytes = LeiosVoteFixture.bytes(9727);
            var raw = RawBlock.of(bytes);
            var header = raw.rawHeader();
            chain.storeBlockHeader(header.hash(), 9727L, header.slot(), raw.header().bytes());
            var engine = new JavaLedgerValidationEngine(new MusashiLedgerReplay.ExecutionCounter());
            var transition = new DijkstraBlockTransition(engine, LeiosVoteFixture::musashiEpoch);
            assertTrue(transition.checkAndCommit(chain, accounts, utxo, parent, bytes, null,
                    MusashiLedgerReplay.environment(header)).isEmpty());
            checkPoint(true);
        }

        @Override
        public void close() {
            ledger.close();
            bus.close();
            utxo.close();
            chain.close();
        }
    }

    public static void main(String[] args) throws Exception {
        try (var node = new Node(Path.of(args[0]))) {
            switch (args[1]) {
                case "publish" -> {
                    node.bus.subscribe(UtxoStateAppliedEvent.class, context -> {
                        if (context.event().blockAppliedEvent().blockNumber() == 9726) {
                            assertEquals(9726, node.utxo.getLastAppliedBlock());
                            assertTrue(node.accounts.getLatestAppliedSlot() < 194381);
                            Runtime.getRuntime().halt(51);
                        }
                    }, SubscriptionOptions.builder().build());
                    MusashiHistoryTest.readImmutable(ROOT.resolve("history"), node::visit);
                }
                case "boundary" -> {
                    node.checkPoint(false);
                    node.ledger.epochBoundaryProcessor().setAutoCheckpoint(9, epoch -> {
                        assertEquals(9, epoch);
                        assertEquals(12, node.accounts.getParamTracker().getProtocolMajor(9));
                        Runtime.getRuntime().halt(52);
                    });
                    node.tick();
                }
                case "commit" -> {
                    node.commit();
                    Runtime.getRuntime().halt(53);
                }
                case "rollback" -> {
                    node.checkPoint(true);
                    node.chain.canonicalStateGate().runWrite(() -> node.chain.rollbackTo(new Point(194381, PARENT)));
                    Runtime.getRuntime().halt(54);
                }
                default -> throw new IllegalArgumentException(args[1]);
            }
            fail("Expected an abrupt exit during " + args[1]);
        }
    }

    @Test
    void replayThroughFork(@TempDir Path root) throws Exception {
        var path = root.resolve("chain");
        ForkProcess.interrupt(MusashiForkTest.class, path, "publish", 51);
        ForkProcess.interrupt(MusashiForkTest.class, path, "boundary", 52);
        ForkProcess.interrupt(MusashiForkTest.class, path, "commit", 53);
        ForkProcess.interrupt(MusashiForkTest.class, path, "rollback", 54);
        try (var node = new Node(path)) {
            node.checkPoint(false);
            node.tick();
            node.commit();
        }
    }
}
