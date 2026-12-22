package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.config.YaciConfig;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.events.api.Event;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.config.RuntimeOptions;
import org.yanoproject.api.config.YanoConfig;
import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.EpochTransitionEvent;
import org.yanoproject.api.events.GenesisBlockEvent;
import org.yanoproject.api.events.PostEpochTransitionEvent;
import org.yanoproject.api.events.PreEpochTransitionEvent;
import org.yanoproject.api.events.UtxoStateAppliedEvent;
import org.yanoproject.archive.core.projection.ForkProcess;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.phase2.ForecastHorizon;
import org.yanoproject.ledger.scripteval.phase2.JulcScriptPhaseEvaluator;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.EpochBoundaryProcessor;
import org.yanoproject.ledgerstate.governance.ConwayGenesisGovernance;
import org.yanoproject.runtime.config.NetworkGenesisValuesFactory;
import org.yanoproject.runtime.events.PropagatingEventBus;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.BodyFetchManager;
import org.yanoproject.runtime.PipelineDataListener;
import org.yanoproject.runtime.peer.PeerSessionCallbacks;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import org.yanoproject.runtime.genesis.ShelleyGenesisParser;
import org.yanoproject.runtime.ledger.LedgerStateSubsystem;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.utxo.UtxoEventHandler;
import org.yanoproject.runtime.validation.shadowsync.PreBlockState;
import org.yanoproject.runtime.validation.shadowsync.SyncBlock;
import org.yanoproject.runtime.validation.shadowsync.SyncBlockValidator;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Start from W49a genesis. Each child exits without closing its RocksDB handles. */
@EnabledIfEnvironmentVariable(named = "YANO_MUSASHI_HISTORY", matches = ".+")
class MusashiForkTest {
    private static final String PARENT = "9a546f98215433f49e13d09b70f0146a82670f57256c07ef0cb414757e1c3c94";
    private static final String CHILD = "70632ec964aec93cbb5dc3bf117d55653271b026fab4aaa9546b938cf1d679de";
    private static final String OUTPUTS = "80f21db2528c84947755aab8e9b64fe0e0f9adfecefbc9b152d8dbc7d3c7c171";
    private static final String LIMIT_PROPOSAL = "faa8f006157bccfe73534337594fab0116a4eb666db349e640a935c79757546d";
    private static final String RETURN_KEY = "50041011720526d2ca0a92284ddf363061b7746685b8365ffcbd3ff3";

    private static Path musashiRoot() {
        return Path.of(System.getenv("YANO_MUSASHI_HISTORY"));
    }

    static final class Node implements AutoCloseable {
        final DirectRocksDBChainState chain;
        final PropagatingEventBus bus = new PropagatingEventBus();
        final DefaultUtxoStore utxo;
        final LedgerStateSubsystem ledger;
        final DefaultAccountStateStore accounts;
        final JavaLedgerValidationEngine engine;
        final DijkstraBlockTransition transition;
        final SyncBlockValidator conway = new SyncBlockValidator();
        final SlotConfig slots;
        final EpochSlotCalc epochs;
        int epoch;
        int transactions;
        int certificates;
        int endorsed;

        Node(Path dir) throws Exception {
            this(dir, musashiRoot(), Path.of(MusashiForkTest.class
                    .getResource("/dijkstra/musashi-w49a-genesis.json").toURI()), null);
        }

        Node(Path dir, Path root, Path dijkstra, String expectedHash) throws Exception {
            var log = LoggerFactory.getLogger(MusashiForkTest.class);
            var genesis = ShelleyGenesisParser.parse(root.resolve("shelley-genesis.json").toFile());
            long magic = genesis.networkMagic();
            slots = new SlotConfig((int) Math.round(genesis.slotLength() * 1000), 0,
                    Instant.parse(genesis.systemStart()).toEpochMilli());
            var config = YanoConfig.builder().protocolMagic(magic).enableServer(false).enableClient(false)
                    .dijkstraGenesisFile(dijkstra.toString()).dijkstraGenesisHash(expectedHash)
                    .shelleyGenesisFile(root.resolve("shelley-genesis.json").toString())
                    .alonzoGenesisFile(root.resolve("alonzo-genesis.json").toString())
                    .conwayGenesisFile(root.resolve("conway-genesis.json").toString())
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
            var genesisHash = Blake2bUtil.blake2bHash256(Files.readAllBytes(root.resolve("shelley-genesis.json")));
            ledger = new LedgerStateSubsystem(config, options, chain, bus, log, chain, chain, chain, chain,
                    () -> utxo, () -> utxo, () -> genesisHash, null);
            ledger.setDijkstraUpgrade(DijkstraGenesis.read(config.getDijkstraGenesisFile(), config.getDijkstraGenesisHash()));
            accounts = (DefaultAccountStateStore) ledger.accountStateStore();
            long window = (long) Math.floor(3.0 * genesis.securityParam() / genesis.activeSlotsCoeff());
            epochs = ledger.epochParamProvider().getEpochSlotCalc();
            engine = new JavaLedgerValidationEngine(new JulcScriptPhaseEvaluator(
                    ForecastHorizon.of(() -> window, epochs)));
            transition = new DijkstraBlockTransition(engine, epochs::slotToEpoch);
            var gate = chain.canonicalStateGate();
            gate.configureLedgerEpochReader(() -> RocksCanonicalSnapshotSource.completedBoundaryEpoch(accounts));
            gate.configureEpochCalculator(epochs::slotToEpoch);
            var governance = ConwayGenesisGovernance.load(config.getConwayGenesisFile(),
                    NetworkGenesisValuesFactory.knownInitialTreasury(Math.toIntExact(magic))).orElseThrow();
            gate.installSnapshotSource(new RocksCanonicalSnapshotSource(chain.rocks()::db, () -> accounts,
                    () -> utxo, accounts::getProtocolParameters, () -> false, () -> governance));
            if (chain.getTip() == null) {
                utxo.initializeFreshFullStateGenesis(genesis.initialFunds(), magic, Map.of(), Map.of(), 0, 0, "00".repeat(32));
                accounts.markPointerIndexFromGenesis();
            }
            gate.runWrite(() -> ledger.completeStartupRecovery(() -> utxo.reconcile(chain)));
            if (chain.getTip() != null) epoch = epochs.slotToEpoch(chain.getTip().getSlot());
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
                if (number == 0) ledger.handleEraTransition(event);
                int next = epochs.slotToEpoch(slot);
                if (next != epoch) cross(next, slot, number, hex);
                var parsed = SyncBlock.parse(bytes);
                assertTrue(parsed.body().sizeMatches() && parsed.body().hashMatches());
                if (raw.txCount() > 0) {
                    try (var state = PreBlockState.ofGate(chain::canonicalStateGate).capture(slot).require("parent")) {
                        var env = new ValidationEnv(slot, epoch, accounts.getParamTracker().getProtocolMajor(epoch),
                                0, NetworkId.TESTNET, slots, new byte[32], state.forecastBasisSlot());
                        var result = conway.validate(parsed, state.view(), env, List.of(engine), null);
                        var verdicts = result.engines().getFirst().txs();
                        assertEquals(raw.txCount(), verdicts.size());
                        for (var tx : verdicts) assertEquals(SyncBlockValidator.Kind.AGREED, tx.kind(), tx::toString);
                        assertTrue(result.refScripts().checked() && !result.refScripts().violated(), result.refScripts()::toString);
                        assertTrue(result.exUnits().checked() && !result.exUnits().violated(), result.exUnits()::toString);
                        transactions += verdicts.size();
                    }
                }
                chain.storeBlock(hash, number, slot, bytes);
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

        void tick() throws Exception {
            prepareFork(RawBlock.of(LeiosVoteFixture.bytes(9727)));
        }

        void prepareFork(RawBlock block) {
            var header = block.rawHeader();
            chain.storeBlockHeader(header.hash(), header.blockNumber(), header.slot(), block.header().bytes());
            chain.canonicalStateGate().runWrite(() -> {
                DijkstraBlockTransition.prepareFork(chain, accounts, block);
                cross(epochs.slotToEpoch(header.slot()), header.slot(), header.blockNumber(),
                        HexUtil.encodeHexString(header.hash()));
            });
        }

        void commit() throws Exception {
            assertEquals(0, applyDijkstra(LeiosVoteFixture.bytes(9727), null));
            checkPoint(true);
        }

        void tickDijkstra(RawHeader header) {
            int next = epochs.slotToEpoch(header.slot());
            if (next != epoch) {
                chain.canonicalStateGate().runWrite(() -> cross(next, header.slot(), header.blockNumber(),
                        HexUtil.encodeHexString(header.hash())));
            }
        }

        private PipelineDataListener delivery;

        DijkstraFollower dijkstraLedger() {
            return new DijkstraFollower(chain, accounts, utxo, transition, (slot, view) -> {
                var params = view.protocolParams().require("ledger parameters");
                return new ValidationEnv(slot, epochs.slotToEpoch(slot), params.getProtocolMajorVer(),
                        params.getProtocolMinorVer(), NetworkId.TESTNET, slots, new byte[32]);
            });
        }

        private PipelineDataListener pipeline() {
            var client = DefaultPeerClientFactory.supervisedLeios().create(new PeerEndpoint("localhost", 3001, 164), Point.ORIGIN);
            var manager = new BodyFetchManager(client, chain, bus);
            manager.setEpochParamProvider(accounts.getParamTracker());
            manager.setGenesisBootstrapDataSupplier(ledger::currentGenesisBootstrapData);
            manager.initializePreviousEpoch(epoch);
            manager.setDijkstraFollower(dijkstraLedger());
            var listener = new PipelineDataListener(null, manager, new PeerSessionCallbacks() {
                public void resumeBodyFetchOnHeaderFlow() {}
                public void updateSyncProgress(long slot, long number) {
                    assertEquals(number, chain.getTip().getBlockNumber());
                    assertEquals(number, utxo.getLastAppliedBlock());
                    assertEquals(slot, accounts.getLatestAppliedSlot());
                }
                public void notifyServerNewBlockStored() {}
                public void onIntersectionFound() {}
                public void maybeFastTransitionToSteadyState(Tip tip) {}
                public void handleChainSyncRollback(Point point) { fail("Unexpected rollback"); }
            });
            assertNotNull(listener.leiosParentLookup());
            chain.canonicalStateGate().eraBoundary().checkStoredTip(chain, true);
            return listener;
        }

        int applyDijkstra(byte[] bytes, PreparedStatement eb) throws SQLException {
            if (delivery == null) delivery = pipeline();
            var raw = RawBlock.of(bytes);
            var header = raw.rawHeader();
            var block = BlockSerializer.INSTANCE.deserialize(bytes).toBuilder().cbor(HexUtil.encodeHexString(bytes)).build();
            chain.storeBlockHeader(header.hash(), header.blockNumber(), header.slot(), raw.header().bytes());
            int count = raw.txCount();
            if (raw.leiosCertificate().isPresent()) {
                assertNotNull(eb, "Unexpected certificate before the first endorsement epoch");
                var parent = RawBlock.of(chain.getBlockByNumber(chain.getTip().getBlockNumber())).rawHeader();
                var data = MusashiHistoryTest.readEndorser(eb, parent, accounts.getParamTracker().getResolvedParams(epoch));
                delivery.onCertifiedBlock(block, List.of(), bytes, data.references(), data.transactions());
                count = data.transactions().size();
                certificates++;
                endorsed += count;
            } else {
                delivery.onBlock(Era.Dijkstra, block, List.of());
            }
            assertEquals(header.blockNumber(), chain.getTip().getBlockNumber());
            epoch = epochs.slotToEpoch(header.slot());
            assertNull(ledger.epochBoundaryProcessor().getLastVerificationError());
            return count;
        }

        int commitDijkstra(RawHeader parent, RawBlock raw, byte[] bytes, byte[] companion) {
            var header = raw.rawHeader();
            chain.storeBlockHeader(header.hash(), header.blockNumber(), header.slot(), raw.header().bytes());
            var checked = transition.checkAndCommit(chain, accounts, utxo, parent, bytes, companion,
                    new ValidationEnv(header.slot(), epoch, 12, 0, NetworkId.TESTNET, slots, new byte[32]));
            return checked.size();
        }

        void replayDijkstra() throws Exception {
            assertTrue(MusashiHistoryTest.readImmutable(musashiRoot().resolve("history"), (bytes, hash, slot) -> {
                if (slot <= 194421) return false;
                transactions += applyDijkstra(bytes, null);
                assertArrayEquals(hash, chain.getTip().getBlockHash());
                assertEquals(slot, chain.getTip().getSlot());
                long height = chain.getTip().getBlockNumber();
                if (height == 10780) {
                    assertEquals(185, transactions);
                    checkEpochEnd("e0bcf884504ff8b42343ef8efd9942f3b4065035d64b0fc387217747bf2d7a3c",
                            43_688_000_000L, 39_304_252L, 70_670_877_417_329L, 14_929_160_898_235_537L);
                    MusashiUtxoReplay.compare(utxo, height, 11557, "ae1bc12ff61549f3aec40fb278023c9bb5ffb3d87b6caf2277a616974d0ab6c1");
                    checkAccounts(594, "a7f2ab1d63b69573b834f6465e7795e168a5838bb738acbdc4e3d2fec48689b1");
                } else if (height == 11550) {
                    assertEquals(28_940, transactions);
                    checkEpochEnd("abe46bdd3465bc5dd89973ecc02215dee9c1c11f7a1b3d29747c697afe260521",
                            50_710_000_000L, 18_033_417_635L, 79_628_404_687_899L, 14_920_174_877_734_915L);
                    MusashiUtxoReplay.compare(utxo, height, 131230, "af2328f46ada7efc0d0fc080418a9c026cad8f59f2aad06fad41b11d19e721e5");
                    checkAccounts(605, "84c9c39f6394b46b1a645681f4c46d76c46c8f64b8ae0b50de5404bed0ff4198");
                }
                return height == 12501;
            }));
            assertEquals(53_363, transactions);
        }

        void firstEndorsements() throws Exception {
            var history = musashiRoot().resolve("history");
            try (var db = MusashiHistoryTest.openArchive(history.resolve("leios.imm.db"));
                 var eb = db.prepareStatement(MusashiHistoryTest.ENDORSER)) {
                assertTrue(MusashiHistoryTest.readImmutable(history, (bytes, hash, slot) -> {
                    if (slot <= 259176) return false;
                    transactions += applyDijkstra(bytes, eb);
                    assertArrayEquals(hash, chain.getTip().getBlockHash());
                    assertEquals(slot, chain.getTip().getSlot());
                    long height = chain.getTip().getBlockNumber();
                    if (height == 13430) checkFirstEndorsements();
                    if (height == 14439) checkRatification();
                    return height == 15470;
                }));
            }
            assertEquals(990, certificates);
            assertEquals(657_156, endorsed);
            assertEquals(717_766, transactions);
            checkEpochEnd("940dbc029cdd54672512e2805dd880abfa432b5fab655499958fcbb4b78ffd8d",
                    62_772_000_000L, 570_994_543_584L, 110_332_579_702_208L, 14_889_329_872_935_059L);
            MusashiUtxoReplay.compare(utxo, 15470, 127984, "52dbf0d7ae5bdb109539e128059b83cbae4c5afd1156e94236af58e4e504165d");
            checkAccounts(636, "b09a4d1799eb80165a9fd2537789c367def8413ff33ab18f4f8bf2e851e16ec6");
            var governance = accounts.getGovernanceBlockProcessor().getGovernanceStore();
            assertTrue(governance.getPendingEnactments().isEmpty());
            assertTrue(governance.getAllActiveProposals().isEmpty());
            var action = governance.getLastEnactedAction(GovActionType.PARAMETER_CHANGE_ACTION).orElseThrow();
            assertEquals(LIMIT_PROPOSAL, action.txHash());
            assertEquals(0, action.govActionIndex());
            assertEquals(BigInteger.valueOf(300_000_000_000L), accounts.getRewardBalance(0, RETURN_KEY).orElseThrow());
            checkLimits(308_000, 2_000_000, 12_000_000, 2_160_000_000L, 600_000_000_000L);
        }

        void checkLimits(long references, long transactions, long scripts, long memory, long steps) {
            var params = accounts.getParamTracker().getResolvedParams(epoch);
            assertEquals(references, params.getMaxEndorserBlockReferencesSize());
            assertEquals(transactions, params.getMaxEndorserBlockTxsSize());
            assertEquals(scripts, params.getMaxRefScriptSizePerEndorserBlock());
            assertEquals(BigInteger.valueOf(memory), params.getMaxEndorserBlockExMem());
            assertEquals(BigInteger.valueOf(steps), params.getMaxEndorserBlockExSteps());
        }

        void checkRatification() throws Exception {
            assertEquals(554, certificates);
            assertEquals(105_780, endorsed);
            assertEquals(138_265, transactions);
            checkEpochEnd("96974685bd59afe4659fcb6fcfd778f403af44c6b19e854de76f008a8193d5e8",
                    161_266_000_000L, 51_560_007_937L, 102_626_723_268_971L, 14_897_038_224_979_201L);
            MusashiUtxoReplay.compare(utxo, 14439, 128002, "f110dab75221829c93d8ba81033be2e9e73d56ee513d925085b5e5684f634561");
            checkAccounts(633, "2f9b698576df6e114d83392cffdb26909a8ef55546acef719e67837683ddbfd1");
            var governance = accounts.getGovernanceBlockProcessor().getGovernanceStore();
            var action = new GovActionId(LIMIT_PROPOSAL, 0);
            assertEquals(List.of(action), governance.getPendingEnactments());
            assertEquals(Set.of(action), governance.getAllActiveProposals().keySet());
            assertEquals(BigInteger.valueOf(200_000_000_000L), accounts.getRewardBalance(0, RETURN_KEY).orElseThrow());
            checkLimits(40_000, 260_000, 4_000_000, 720_000_000, 200_000_000_000L);
        }

        void checkFirstEndorsements() throws Exception {
            assertEquals(348, certificates);
            assertEquals(67_084, endorsed);
            assertEquals(86_669, transactions);
            checkEpochEnd("45e22cd2a3f553f2ec3bec3e7798ff298b3c68b60f0f46b5f842962bb86d72aa",
                    156_244_000_000L, 86_647_413_396L, 94_747_372_812_605L, 14_904_979_996_982_108L);
            MusashiUtxoReplay.compare(utxo, 13430, 128000, "b365e963c14b1bdb5b8879b2046db8e26a8f15ae0bf1a510b5527dd0202de4ab");
            checkAccounts(622, "17d735fbae06188790d1118c658519d910c7581677b0aad8ab64d5c0fa8f1435");
        }

        void checkEpochEnd(String hash, long deposits, long fees, long treasury, long reserves) {
            assertEquals(hash, HexUtil.encodeHexString(chain.getTip().getBlockHash()));
            assertEquals(BigInteger.valueOf(deposits), accounts.depositObligations().total());
            assertEquals(BigInteger.valueOf(fees), accounts.getEpochFees(epoch));
            var pots = accounts.getAdaPotTracker().getAdaPot(epoch).orElseThrow();
            assertEquals(BigInteger.valueOf(treasury), pots.treasury());
            assertEquals(BigInteger.valueOf(reserves), pots.reserves());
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
        YaciConfig.INSTANCE.setReturnTxBodyCbor(true);
        try (var node = new Node(Path.of(args[0]))) {
            switch (args[1]) {
                case "publish" -> {
                    node.bus.subscribe(UtxoStateAppliedEvent.class, context -> {
                        if (context.event().blockAppliedEvent().blockNumber() == 9726) {
                            assertEquals(1212, node.transactions);
                            assertEquals(9726, node.utxo.getLastAppliedBlock());
                            assertTrue(node.accounts.getLatestAppliedSlot() < 194381);
                            Runtime.getRuntime().halt(51);
                        }
                    }, SubscriptionOptions.builder().build());
                    MusashiHistoryTest.readImmutable(musashiRoot().resolve("history"), node::visit);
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
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    @EnabledIfEnvironmentVariable(named = "YANO_MUSASHI_RELAY_DB", matches = ".+")
    @Timeout(value = 6, unit = TimeUnit.HOURS)
    void checkedHistory(@TempDir Path root) throws Exception {
        var returnCbor = YaciConfig.INSTANCE.isReturnTxBodyCbor();
        YaciConfig.INSTANCE.setReturnTxBodyCbor(true);
        try (var node = new Node(root.resolve("chain"))) {
            new MusashiHistoryTest().runHistory(root, node);
        } finally {
            YaciConfig.INSTANCE.setReturnTxBodyCbor(returnCbor);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.MINUTES)
    void replayThroughFork(@TempDir Path root) throws Exception {
        var path = root.resolve("chain");
        ForkProcess.interrupt(MusashiForkTest.class, path, "publish", 51);
        ForkProcess.interrupt(MusashiForkTest.class, path, "boundary", 52);
        ForkProcess.interrupt(MusashiForkTest.class, path, "commit", 53);
        ForkProcess.interrupt(MusashiForkTest.class, path, "rollback", 54);
        var returnCbor = YaciConfig.INSTANCE.isReturnTxBodyCbor();
        YaciConfig.INSTANCE.setReturnTxBodyCbor(true);
        try {
            replayAfterRollback(path);
        } finally {
            YaciConfig.INSTANCE.setReturnTxBodyCbor(returnCbor);
        }
    }

    private void replayAfterRollback(Path path) throws Exception {
        try (var node = new Node(path)) {
            node.checkPoint(false);
            node.tick();
            node.commit();
            node.replayDijkstra();
        }
        try (var reopened = new Node(path)) {
            reopened.checkEpochEnd("b886898d95a22d14ac8c4d94b6f64dadb76f9235eabfc15b4c3dc33dad5d0454",
                    54_734_000_000L, 22_763_456_469L, 88_365_003_838_267L, 14_911_392_368_130_623L);
            MusashiUtxoReplay.compare(reopened.utxo, 12501, 127998, "54beee35703b0d46ba793893fefa0316ee20455fec73a81d9adf7e7811083590");
            reopened.checkAccounts(617, "4f0911993e577d1b74ecb7898708de4036d583c489031ba20e2e9269c2e3e6b6");
            reopened.firstEndorsements();
        }
    }
}
