package org.yanoproject.ledgerstate.governance;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.governance.ProposalProcedure;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.api.governance.GovernanceAnchor;
import org.yanoproject.ledgerstate.AccountStateCfNames;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.ledgerstate.governance.model.RatificationResult.Status;
import org.yanoproject.ledgerstate.governance.ratification.EnactmentProcessor;
import org.yanoproject.ledgerstate.governance.ratification.ProposalEvaluationInput;
import org.yanoproject.ledgerstate.governance.ratification.RatificationEngine;
import org.yanoproject.ledgerstate.governance.ratification.VoteTallyCalculator;
import org.slf4j.LoggerFactory;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.DeltaOp;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for GovernanceBlockProcessor — block-level governance processing.
 * Uses real RocksDB to verify donation accumulation and WriteBatch correctness.
 */
class GovernanceBlockProcessorTest {

    @TempDir Path tempDir;
    private TestRocksDBHelper rocks;
    private GovernanceStateStore store;
    private GovernanceBlockProcessor processor;

    private EpochParamProvider paramProvider;

    @BeforeEach
    void setUp() throws Exception {
        rocks = TestRocksDBHelper.create(tempDir);
        store = rocks.governanceStore();
        // paramProvider with dummy values — donations don't need protocol params
        paramProvider = new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long e) { return BigInteger.ZERO; }
            @Override public BigInteger getPoolDeposit(long e) { return BigInteger.ZERO; }
        };
        processor = new GovernanceBlockProcessor(store, paramProvider);
    }

    @AfterEach
    void tearDown() { rocks.close(); }

    private void commit(WriteBatch batch) throws Exception {
        try (var options = new WriteOptions()) {
            rocks.db().write(options, batch);
        }
    }

    @Test
    void keepsExactProposalBytesAndDijkstraFieldsForEnactment() throws Exception {
        // Deliberately non-minimal encoding of 1 to catch re-serialization.
        String raw = "8400f6a3182218011826f6183503f6";
        var action = GovActionSerializer.INSTANCE.deserialize(HexUtil.decodeHexString(raw), Era.Dijkstra);
        var proposal = ProposalProcedure.builder().govAction(action).deposit(BigInteger.ONE).build();
        var tx = TransactionBody.builder().txHash("11".repeat(32))
                .cbor("a114d90102818401581d" + "00".repeat(29) + raw + "826375726c5820" + "ab".repeat(32))
                .proposalProcedures(List.of(proposal)).build();
        var block = Block.builder().era(com.bloxbean.cardano.yaci.core.model.Era.Dijkstra)
                .transactionBodies(List.of(tx)).build();
        try (var batch = new WriteBatch()) {
            processor.processBlock(block, 100L, 3, batch, new ArrayList<>());
            commit(batch);
        }
        var record = rocks.governanceStore().getAllActiveProposals().values().iterator().next();
        assertThat(record.anchor()).isEqualTo(new GovernanceAnchor("url", "ab".repeat(32)));
        assertThat(record.originalActionHex()).isEqualTo(raw);
        assertThat(record.sourceEra()).isEqualTo(Era.Dijkstra);
        var update = EnactmentProcessor.enactedParamUpdate(record);
        assertThat(update.getMaxRefScriptSizePerBlock()).isEqualTo(1L);
        assertThat(update.getMaxPledgeLeverage()).isEmpty();
        assertThat(update.getPerasBootstrapRound()).contains(3L);
    }

    @Test
    void sameSlotProposalsKeepEffectOrderAcrossStorage() throws Exception {
        String raw = "8106";
        var action = GovActionSerializer.INSTANCE.deserialize(HexUtil.decodeHexString(raw), Era.Dijkstra);
        var proposal = ProposalProcedure.builder().govAction(action).deposit(BigInteger.ONE).build();
        var txs = List.of("ff".repeat(32), "00".repeat(32)).stream()
                .map(id -> TransactionBody.builder().txHash(id)
                        .cbor("a114d90102818401581de0" + "00".repeat(28) + raw + "82605820" + "00".repeat(32))
                        .proposalProcedures(List.of(proposal)).build()).toList();
        var block = Block.builder().era(com.bloxbean.cardano.yaci.core.model.Era.Dijkstra)
                .transactionBodies(txs).build();
        try (var batch = new WriteBatch()) {
            processor.processBlock(block, 100L, 3, batch, new ArrayList<>());
            commit(batch);
        }
        for (int i = 0; i < txs.size(); i++) {
            var saved = store.getProposal(new GovActionId(txs.get(i).getTxHash(), 0)).orElseThrow();
            assertThat(saved.proposalSlot()).isEqualTo(100);
            assertThat(saved.effectIndex()).isEqualTo(i);
        }
    }

    @Test
    void conwayProposalRatifiesAcrossForkAndEnactsAfterRestart() throws Exception {
        ratifyRestartAndRollback(Era.Conway, "8400f6a1001863f6", 4);
    }

    @Test
    void dijkstraMixedUpdateEnactsAfterRestartAndRewinds() throws Exception {
        ratifyRestartAndRollback(Era.Dijkstra, "8400f6a4001863182218011826f6183503f6", 5);
    }

    private DefaultAccountStateStore openAccountStore() {
        return new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(),
                LoggerFactory.getLogger(getClass()), true, paramProvider);
    }

    private void ratifyRestartAndRollback(Era era, String raw, int submitted) throws Exception {
        openAccountStore();
        var id = new GovActionId("11".repeat(32), 0);
        var action = GovActionSerializer.INSTANCE.deserialize(HexUtil.decodeHexString(raw), era);
        var proposal = ProposalProcedure.builder().govAction(action).deposit(BigInteger.ONE).build();
        var tx = TransactionBody.builder().txHash(id.getTransactionId())
                .cbor("a114d90102818401581de0" + "00".repeat(28) + raw + "82605820" + "00".repeat(32))
                .proposalProcedures(List.of(proposal)).build();
        var block = Block.builder().era(com.bloxbean.cardano.yaci.core.model.Era.valueOf(era.name()))
                .transactionBodies(List.of(tx)).build();
        var slots = paramProvider.getEpochSlotCalc();
        try (var batch = new WriteBatch()) {
            processor.processBlock(block, slots.epochToStartSlot(submitted), submitted, batch, new ArrayList<>());
            commit(batch);
        }
        var record = store.getProposal(id).orElseThrow();
        var half = new BigDecimal("0.5");
        var input = new ProposalEvaluationInput(id, record,
                new VoteTallyCalculator.DRepTally(BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO),
                new VoteTallyCalculator.CommitteeTally(1, 0, 0),
                new VoteTallyCalculator.SPOTally(BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ONE),
                half, half, half, BigInteger.ZERO);
        assertThat(RatificationEngine.evaluateStateless(input, submitted + 1, false, Map.of(),
                "NORMAL", 1, 10, false)).isEqualTo(Status.RATIFIED);
        assertThat(RatificationEngine.evaluateStateless(input, record.expiresAfterEpoch() + 2, false, Map.of(),
                "NORMAL", 1, 10, false)).isEqualTo(Status.EXPIRED);
        try (var batch = new WriteBatch()) {
            store.storePendingEnactment(id, batch, new ArrayList<>());
            commit(batch);
        }
        rocks.close();
        rocks = TestRocksDBHelper.create(tempDir);
        store = rocks.governanceStore();
        var pending = store.getPendingEnactments().getFirst();
        var recovered = store.getProposal(pending).orElseThrow();
        assertThat(recovered.originalActionHex()).isEqualTo(raw);
        assertThat(recovered.sourceEra()).isEqualTo(era);
        var tracker = new EpochParamTracker(paramProvider, true, rocks.db(), rocks.cf(AccountStateCfNames.EPOCH_PARAMS));
        tracker.setEraProvider(new EraProvider() {
            @Override public Integer resolveFirstEpochOrNull(int value) {
                return value == com.bloxbean.cardano.yaci.core.model.Era.Dijkstra.value ? 5 : 0;
            }
        });
        var account = openAccountStore();
        account.setParamTracker(tracker);
        int epoch = submitted + 2;
        long slot = slots.epochToStartSlot(epoch);
        tracker.finalizeEpoch(epoch - 1);
        var previous = tracker.getResolvedParams(epoch - 1);
        var preview = tracker.previewEpochParams(tracker.capturePreviewBase(epoch),
                List.of(EnactmentProcessor.enactedParamUpdate(recovered)));
        tracker.finalizeEpoch(epoch);
        var delta = new ArrayList<DeltaOp>();
        try (var batch = new WriteBatch()) {
            new EnactmentProcessor(store, tracker).enact(pending, recovered, epoch, batch, delta);
            store.clearPending(batch, delta);
            account.commitBoundaryDelta(slot, DefaultAccountStateStore.PHASE_GOV_ENACT, batch, delta);
            commit(batch);
        }
        assertThat(store.getPendingEnactments()).isEmpty();
        assertThat(store.getLastEnactedAction(recovered.actionType())).isPresent();
        tracker.reloadAfterRollback();
        assertThat(tracker.getResolvedParams(epoch)).isEqualTo(preview);
        assertThat(preview.getMinFeeA()).isEqualTo(99);
        if (era == Era.Dijkstra) {
            assertThat(preview.getMaxRefScriptSizePerBlock()).isEqualTo(1L);
            assertThat(preview.getMaxPledgeLeverage()).isEmpty();
            assertThat(preview.getPerasBootstrapRound()).contains(3L);
        }
        account.rollbackToSlot(slot - 1);
        assertThat(store.getLastEnactedAction(recovered.actionType())).isEmpty();
        assertThat(store.getPendingEnactments()).containsExactly(id);
        assertThat(tracker.getResolvedParams(epoch)).isNull();
        assertThat(tracker.getResolvedParams(epoch - 1)).isEqualTo(previous);
        assertThat(tracker.previewEpochParams(tracker.capturePreviewBase(epoch),
                List.of(EnactmentProcessor.enactedParamUpdate(recovered)))).isEqualTo(preview);
        assertThat(store.getProposal(id).orElseThrow().originalActionHex()).isEqualTo(raw);
    }

    // ===== Donation Accumulation =====

    @Test
    @DisplayName("Single donation in a block is accumulated correctly")
    void singleDonation_accumulated() throws Exception {
        var tx = TransactionBody.builder()
                .txHash("aaaa000000000000000000000000000000000000000000000000000000000000")
                .donation(BigInteger.valueOf(5_000_000))
                .build();
        var block = Block.builder()
                .transactionBodies(List.of(tx))
                .build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block, 101834571L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        assertThat(store.getEpochDonations(239)).isEqualTo(BigInteger.valueOf(5_000_000));
    }

    @Test
    @DisplayName("Multiple donations in SAME block are accumulated correctly (bug fix regression)")
    void multipleDonationsInSameBlock_accumulated() throws Exception {
        // This is the exact scenario that was broken before the fix:
        // Two txs in the same block at slot 101834571 (epoch 239 on preprod)
        // Previously only the last donation survived due to WriteBatch visibility issue.
        var tx1 = TransactionBody.builder()
                .txHash("4f70a86476cee998a9efc546214b9029649759b4bc0fc46b59779681278403e6")
                .donation(BigInteger.valueOf(4_000_000))
                .build();
        var tx2 = TransactionBody.builder()
                .txHash("877ea94b648bf1922fff6dfc16961ffc0b0eaed64e76fe1eb7abfca50f988099")
                .donation(BigInteger.valueOf(5_000_000))
                .build();
        var block = Block.builder()
                .transactionBodies(List.of(tx1, tx2))
                .build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block, 101834571L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        // Both donations must be accumulated: 4M + 5M = 9M
        assertThat(store.getEpochDonations(239)).isEqualTo(BigInteger.valueOf(9_000_000));
    }

    @Test
    @DisplayName("Donations across multiple blocks in same epoch accumulate")
    void donationsAcrossBlocks_accumulate() throws Exception {
        // Block 1: 4M donation
        var block1 = Block.builder()
                .transactionBodies(List.of(TransactionBody.builder()
                        .txHash("aaaa000000000000000000000000000000000000000000000000000000000001")
                        .donation(BigInteger.valueOf(4_000_000)).build()))
                .build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block1, 101834571L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        // Block 2: 2M + 1M donations
        var block2 = Block.builder()
                .transactionBodies(List.of(
                        TransactionBody.builder()
                                .txHash("bbbb000000000000000000000000000000000000000000000000000000000002")
                                .donation(BigInteger.valueOf(2_000_000)).build(),
                        TransactionBody.builder()
                                .txHash("cccc000000000000000000000000000000000000000000000000000000000003")
                                .donation(BigInteger.valueOf(1_000_000)).build()))
                .build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block2, 101904092L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        // Total: 4M + 2M + 1M = 7M
        assertThat(store.getEpochDonations(239)).isEqualTo(BigInteger.valueOf(7_000_000));
    }

    @Test
    @DisplayName("Invalid transactions are skipped — their donations not counted")
    void invalidTx_donationSkipped() throws Exception {
        var validTx = TransactionBody.builder()
                .txHash("aaaa000000000000000000000000000000000000000000000000000000000001")
                .donation(BigInteger.valueOf(5_000_000)).build();
        var invalidTx = TransactionBody.builder()
                .txHash("bbbb000000000000000000000000000000000000000000000000000000000002")
                .donation(BigInteger.valueOf(3_000_000)).build();

        var block = Block.builder()
                .transactionBodies(List.of(validTx, invalidTx))
                .invalidTransactions(List.of(1)) // index 1 is invalid
                .build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block, 101834571L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        // Only 5M from valid tx, not 8M
        assertThat(store.getEpochDonations(239)).isEqualTo(BigInteger.valueOf(5_000_000));
    }

    @Test
    @DisplayName("Block with no donations produces zero epoch donations")
    void noDonations_zeroDonations() throws Exception {
        var tx = TransactionBody.builder()
                .txHash("aaaa000000000000000000000000000000000000000000000000000000000001")
                .build(); // no donation

        var block = Block.builder().transactionBodies(List.of(tx)).build();

        try (WriteBatch batch = new WriteBatch()) {
            processor.processBlock(block, 101834571L, 239, batch, new ArrayList<>());
            commit(batch);
        }

        assertThat(store.getEpochDonations(239)).isEqualTo(BigInteger.ZERO);
    }
}
