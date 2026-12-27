package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.actions.InfoAction;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.yanoproject.ledgerstate.governance.GovernanceBlockProcessor;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.api.account.LedgerStateProvider;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.events.GenesisBlockEvent;
import org.yanoproject.api.genesis.GenesisBootstrapData;
import org.yanoproject.api.genesis.GenesisDelegation;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.transaction.spec.cert.MultiHostName;
import com.bloxbean.cardano.client.transaction.spec.cert.SingleHostAddr;
import com.bloxbean.cardano.client.transaction.spec.cert.SingleHostName;
import org.yanoproject.api.genesis.GenesisRelay;
import java.net.Inet4Address;
import java.net.Inet6Address;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.genesis.GenesisPool;
import org.yanoproject.api.genesis.ShelleyGenesisBootstrap;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultAccountStateStoreGenesisBootstrapTest {

    private static final String POOL_HASH = "7301761068762f5900bde9eb7c1c15b09840285130f5b0f53606cc57";
    private static final String UNKNOWN_POOL_HASH = "cc".repeat(28);
    private static final String STAKE_HASH = "295b987135610616f3c74e11c94d77b6ced5ccc93a7d719cfb135062";
    private static final String REWARD_HASH = "11a14edf73b08a0a27cb98b2c57eb37c780df18fcfcf6785ed5df84a";
    private static final String VRF_KEY_HASH = "c2b62ffa92ad18ffc117ea3abeb161a68885000a466f9c71db5e4731d6630061";
    private static final String GENESIS_HASH = "aa".repeat(32);
    private static final String ISSUER_VKEY = "113ea03b671f4920210598831952efa2b1709bfd1dd06639c3efab3630ef7257";
    private static final String FUNDED_STAKE_ADDRESS =
            "007290ea8fa9433c1045a4c8473959ad608e6c03a58c7de33bdbd3ce6f295b987135610616f3c74e11c94d77b6ced5ccc93a7d719cfb135062";

    @TempDir
    Path tempDir;

    @Test
    void w49ProposalDepositAffectsForkVotingPowerOnly() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir);
             var batch = new WriteBatch(); var options = new WriteOptions()) {
            var store = store(rocks);
            store.setEraProvider(new EraProvider() {
                @Override public Integer resolveFirstConwayEpochOrNull() { return 0; }
            });
            var tracker = new EpochParamTracker(provider(), true);
            store.setParamTracker(tracker);
            store.handleGenesisBlock(new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload(GENESIS_HASH)));
            var gov = rocks.governanceStore();
            store.setGovernanceBlockProcessor(new GovernanceBlockProcessor(gov, tracker));
            var credential = new UtxoBalanceAggregator.CredentialKey(0, STAKE_HASH);
            var stake = BigInteger.valueOf(1_000);
            store.createAndCommitDelegationSnapshot(7, Map.of(credential, stake));
            var action = new InfoAction();
            var deposit = BigInteger.valueOf(100_000_000_000L);
            gov.storeProposal(new GovActionId(GENESIS_HASH, 0), new GovActionRecord(deposit, "e0" + STAKE_HASH,
                    7, 127, action.getType(), null, null, action, 1), batch, new ArrayList<>());
            rocks.db().write(options, batch);

            tracker.setDijkstraUpgrade(ProtocolParamUpdate.builder().leiosCommitteeSize(900).build());
            tracker.applyEnactedParamChange(7, ProtocolParamUpdate.builder().protocolMajorVer(10).build());
            assertThat(store.resolvePoolStakeForEpoch(7).poolStakes()).containsEntry(POOL_HASH, stake);
            tracker.setDijkstraUpgrade(null);
            tracker.applyEnactedParamChange(7, ProtocolParamUpdate.builder().protocolMajorVer(11).build());
            assertThat(store.resolvePoolStakeForEpoch(7).poolStakes()).containsEntry(POOL_HASH, stake);
            tracker.setDijkstraUpgrade(ProtocolParamUpdate.builder().leiosCommitteeSize(900).build());
            assertThat(store.resolvePoolStakeForEpoch(7).poolStakes()).containsEntry(POOL_HASH, stake.add(deposit));
            var rewards = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            assertThat(rewards.getStakeSnapshot(7).values()).singleElement()
                    .extracting(AccountStateCborCodec.EpochDelegSnapshot::amount).isEqualTo(stake);
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(9)).hasMessageContaining("Missing Leios mark");
        }
    }

    @Test
    void w49ConwayBootstrapSeedsRewardsWithoutCreatingLeiosSeats() throws Exception {
        var event = new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload(GENESIS_HASH));
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            var tracker = new EpochParamTracker(provider(), true);
            tracker.setDijkstraUpgrade(ProtocolParamUpdate.builder().leiosCommitteeSize(900).build());
            store.setParamTracker(tracker);
            store.handleGenesisBlock(event);
            var rewards = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            assertThat(rewards.getStakeSnapshot(-1)).hasSize(1);
            assertThat(rewards.getStakeSnapshot(-2)).isEqualTo(rewards.getStakeSnapshot(-1));
            assertThat(rewards.getStakeSnapshot(-3)).isEqualTo(rewards.getStakeSnapshot(-1));
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(0)).hasMessageContaining("Missing Leios mark");
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(1)).hasMessageContaining("Missing Leios mark");
        }
    }

    @Test
    void dijkstraDirectStartFreezesGenesisMarkSetAndGoAndSeatsTheFirstTwoVotingEpochs() throws Exception {
        var event = new GenesisBlockEvent(Era.Dijkstra, 0, 0, 0, "bb", payload(GENESIS_HASH));
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            assertThatThrownBy(() -> store.handleGenesisBlock(event)).hasMessageContaining("Missing Leios parameters");
            assertThat(store.isPoolRegistered(POOL_HASH)).isFalse();
            var tracker = new EpochParamTracker(provider(), true);
            tracker.setEraProvider(new EraProvider() {
                @Override public boolean isEraOrLater(int epoch, int era) { return true; }
            });
            tracker.setDijkstraUpgrade(ProtocolParamUpdate.builder().leiosCommitteeSize(1000).build());
            store.setParamTracker(tracker);
            store.handleGenesisBlock(event);
            store.handleGenesisBlock(event);
            var rewards = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            assertThat(rewards.getStakeSnapshot(-1)).hasSize(1);
            assertThat(rewards.getStakeSnapshot(-2)).isEqualTo(rewards.getStakeSnapshot(-1));
            assertThat(rewards.getStakeSnapshot(-3)).isEqualTo(rewards.getStakeSnapshot(-1));
        }
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            var stored = store.getPoolRegistrationData(POOL_HASH).orElseThrow();
            var params = PoolRegistration.deserialize(stored.certificateCbor());
            assertThat(params.getOperator()).isEqualTo(HexUtil.decodeHexString(POOL_HASH));
            assertThat(params.getVrfKeyHash()).isEqualTo(HexUtil.decodeHexString(VRF_KEY_HASH));
            assertThat(params.getRewardAccount()).isEqualTo("e0" + REWARD_HASH);
            assertThat(params.getPoolOwners()).isEmpty();
            assertThat(params.getBlsKey()).isNull();
            assertThat(params.getRelays()).containsExactly(
                    new SingleHostAddr(3001, Inet4Address.ofLiteral("192.0.2.1"), (Inet6Address) Inet6Address.ofLiteral("2001:db8::1")),
                    new SingleHostName(3002, "node.example"), new MultiHostName("pool.example"));
            for (int epoch = 0; epoch < 2; epoch++) {
                var frozen = store.leiosStakeForVotingEpoch(epoch);
                assertThat(frozen.votingEpoch()).isEqualTo(epoch);
                assertThat(frozen.committeeSize()).isEqualTo(1000);
                assertThat(frozen.maxKeyAge()).isEqualTo(21);
                assertThat(frozen.pools()).singleElement().satisfies(pool -> {
                    assertThat(pool.poolId()).isEqualTo(POOL_HASH);
                    assertThat(pool.stake()).isEqualTo(1000);
                    assertThat(pool.registration().blsPublicKey()).isNull();
                });
            }
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(-1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(2)).hasMessageContaining("Missing completed");
        }
    }

    @Test
    void emptyDijkstraStakingIsDistinctFromAnUnknownGenesis() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            var tracker = new EpochParamTracker(provider(), true);
            tracker.applyEnactedParamChange(0, ProtocolParamUpdate.builder().leiosCommitteeSize(1).build());
            store.setParamTracker(tracker);
            store.handleGenesisBlock(new GenesisBlockEvent(Era.Dijkstra, 0, 0, 0, "bb", GenesisBootstrapData.empty()));
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(0)).hasMessageContaining("Missing Leios mark");
            store.handleGenesisBlock(new GenesisBlockEvent(Era.Dijkstra, 0, 0, 0, "bb",
                    new GenesisBootstrapData(GENESIS_HASH, ShelleyGenesisBootstrap.empty())));
            assertThat(store.leiosStakeForVotingEpoch(0).pools()).isEmpty();
            assertThat(store.leiosStakeForVotingEpoch(1).pools()).isEmpty();
        }
    }

    @Test
    void genesisStakingBootstrapBooksPoolAndStakeDepositsOnce() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            store.setAdaPotTracker(new AdaPotTracker(rocks.db(), rocks.cfState(), true,
                    BigInteger.valueOf(10_000)));

            var event = new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload(GENESIS_HASH));
            store.handleGenesisBlock(event);

            assertThat(store.isPoolRegistered(POOL_HASH)).isTrue();
            assertThat(store.getPoolDeposit(POOL_HASH)).contains(BigInteger.valueOf(500));
            assertThat(store.getPoolParams(POOL_HASH, 0))
                    .isPresent()
                    .get()
                    .satisfies(params -> {
                        assertThat(params.deposit()).isEqualTo(BigInteger.valueOf(500));
                        assertThat(params.vrfKeyHash()).isEqualTo(VRF_KEY_HASH);
                    });

            assertThat(store.isStakeCredentialRegistered(GenesisDelegation.KEY_HASH, STAKE_HASH)).isTrue();
            assertThat(store.getStakeDeposit(GenesisDelegation.KEY_HASH, STAKE_HASH))
                    .contains(BigInteger.valueOf(2));
            assertThat(store.getDelegatedPool(GenesisDelegation.KEY_HASH, STAKE_HASH))
                    .contains(POOL_HASH);
            assertThat(store.isStakeCredentialRegistered(GenesisDelegation.KEY_HASH, REWARD_HASH)).isFalse();
            var rewardCalculator = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            assertThat(rewardCalculator.getStakeSnapshot(-1))
                    .containsEntry("0:" + STAKE_HASH,
                            new AccountStateCborCodec.EpochDelegSnapshot(POOL_HASH, BigInteger.valueOf(1_000)));

            assertThat(rewardCalculator.getStakeSnapshot(-2)).isEmpty();
            assertThat(rewardCalculator.getStakeSnapshot(-3)).isEmpty();
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(0)).hasMessageContaining("Missing Leios mark");
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(1)).hasMessageContaining("Missing Leios mark");

            // total_dep counts the stake-key deposit only; the pool deposit is summed from the pool record
            var obligations = new LedgerStateProvider.DepositObligations(BigInteger.valueOf(2),
                    BigInteger.valueOf(500), BigInteger.ZERO, BigInteger.ZERO);
            assertThat(store.getTotalDeposited()).isEqualTo(BigInteger.valueOf(2));
            assertThat(store.depositObligations()).isEqualTo(obligations);
            assertThat(store.getAdaPot(0))
                    .isPresent()
                    .get()
                    .satisfies(pot -> {
                        assertThat(pot.deposits()).isEqualTo(BigInteger.valueOf(502));
                        assertThat(pot.depositObligations()).isEqualTo(obligations);
                        assertThat(pot.reserves()).isEqualTo(BigInteger.valueOf(9_000));
                    });

            store.handleGenesisBlock(event);

            assertThat(store.getTotalDeposited()).isEqualTo(BigInteger.valueOf(2));
            assertThat(store.getAdaPot(0).orElseThrow().deposits()).isEqualTo(BigInteger.valueOf(502));
        }
    }

    @Test
    void emptyStakingPayloadDoesNotWriteDepositsOrAdaPot() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            store.setAdaPotTracker(new AdaPotTracker(rocks.db(), rocks.cfState(), true,
                    BigInteger.valueOf(10_000)));

            var payload = new GenesisBootstrapData(GENESIS_HASH, ShelleyGenesisBootstrap.empty());
            store.handleGenesisBlock(new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload));

            assertThat(store.isPoolRegistered(POOL_HASH)).isFalse();
            assertThat(store.getTotalDeposited()).isZero();
            assertThat(store.getAdaPot(0)).isEmpty();
        }
    }

    @Test
    void genesisDelegationToUnregisteredPoolFailsClosed() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            store.setAdaPotTracker(new AdaPotTracker(rocks.db(), rocks.cfState(), true,
                    BigInteger.valueOf(10_000)));

            assertThatThrownBy(() -> store.handleGenesisBlock(
                    new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb",
                            payload(GENESIS_HASH, UNKNOWN_POOL_HASH))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("references unregistered pool");

            assertThat(store.isPoolRegistered(POOL_HASH)).isFalse();
            assertThat(store.getDelegatedPool(GenesisDelegation.KEY_HASH, STAKE_HASH)).isEmpty();
            assertThat(store.getTotalDeposited()).isZero();
            assertThat(store.getAdaPot(0)).isEmpty();
        }
    }

    @Test
    void genesisStakingBootstrapSeedsSlotZeroProducerBlockOnce() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);

            var expectedPool = com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(
                    com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash224(
                            com.bloxbean.cardano.yaci.core.util.HexUtil.decodeHexString(ISSUER_VKEY)));
            assertThat(expectedPool).isEqualTo(POOL_HASH);

            var event = new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb",
                    payload(GENESIS_HASH), POOL_HASH);
            store.handleGenesisBlock(event);

            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(1);

            store.applyBlock(new BlockAppliedEvent(Era.Conway, 0, 0, "bb", block0()));
            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(1);

            store.handleGenesisBlock(event);
            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(1);
        }
    }

    @Test
    void differentGenesisHashAfterBootstrapFailsClosed() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);

            store.handleGenesisBlock(new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload(GENESIS_HASH)));

            assertThatThrownBy(() -> store.handleGenesisBlock(
                    new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload("cc".repeat(32)))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Genesis staking bootstrap marker mismatch");
        }
    }

    @Test
    void emptyStakingPayloadWithDifferentGenesisHashAfterBootstrapFailsClosed() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);

            store.handleGenesisBlock(new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", payload(GENESIS_HASH)));

            var emptyStakingPayload = new GenesisBootstrapData("cc".repeat(32), ShelleyGenesisBootstrap.empty());
            assertThatThrownBy(() -> store.handleGenesisBlock(
                    new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb", emptyStakingPayload)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Genesis staking bootstrap marker mismatch");
        }
    }

    @Test
    void rollbackAndReplayAfterGenesisBootstrapDoesNotDuplicateGenesisState() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = store(rocks);
            store.setAdaPotTracker(new AdaPotTracker(rocks.db(), rocks.cfState(), true,
                    BigInteger.valueOf(10_000)));
            var event = new GenesisBlockEvent(Era.Conway, 0, 0, 0, "bb",
                    payload(GENESIS_HASH), POOL_HASH);

            store.handleGenesisBlock(event);
            store.applyBlock(new BlockAppliedEvent(Era.Conway, 10, 1, "cc", block(10, 1, "cc")));

            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(2);
            assertThat(store.getTotalDeposited()).isEqualTo(BigInteger.valueOf(2));

            store.rollbackToSlot(0);

            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(1);
            assertThat(store.getTotalDeposited()).isEqualTo(BigInteger.valueOf(2));

            store.handleGenesisBlock(event);
            store.applyBlock(new BlockAppliedEvent(Era.Conway, 10, 1, "cc", block(10, 1, "cc")));

            assertThat(store.getPoolBlockCount(0, POOL_HASH)).isEqualTo(2);
            assertThat(store.getTotalDeposited()).isEqualTo(BigInteger.valueOf(2));
            assertThat(store.getAdaPot(0).orElseThrow().deposits()).isEqualTo(BigInteger.valueOf(502));

            var rewardCalculator = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            assertThat(rewardCalculator.getStakeSnapshot(-1))
                    .containsEntry("0:" + STAKE_HASH,
                            new AccountStateCborCodec.EpochDelegSnapshot(POOL_HASH, BigInteger.valueOf(1_000)));
        }
    }

    private static DefaultAccountStateStore store(TestRocksDBHelper rocks) {
        return new DefaultAccountStateStore(
                rocks.db(), rocks.cfSupplier(),
                LoggerFactory.getLogger(DefaultAccountStateStoreGenesisBootstrapTest.class),
                true,
                provider());
    }

    private static GenesisBootstrapData payload(String genesisHash) {
        return payload(genesisHash, POOL_HASH);
    }

    private static GenesisBootstrapData payload(String genesisHash, String delegationPoolHash) {
        var pool = new GenesisPool(
                POOL_HASH,
                VRF_KEY_HASH,
                BigInteger.ZERO,
                BigInteger.valueOf(340),
                BigInteger.ZERO,
                BigInteger.ONE,
                "e0" + REWARD_HASH,
                Set.of(),
                List.of(new GenesisRelay("single host address", "192.0.2.1", 3001, "2001:db8::1"),
                        new GenesisRelay("single host name", "node.example", 3002),
                        new GenesisRelay("multi host name", "pool.example", null)),
                null,
                null);
        var delegation = new GenesisDelegation(STAKE_HASH, delegationPoolHash);
        var shelley = new ShelleyGenesisBootstrap(
                Map.of(FUNDED_STAKE_ADDRESS, BigInteger.valueOf(1_000)),
                BigInteger.valueOf(10_000),
                BigInteger.valueOf(2),
                BigInteger.valueOf(500),
                List.of(pool),
                List.of(delegation));
        return new GenesisBootstrapData(genesisHash, shelley);
    }

    private static EpochParamProvider provider() {
        return new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.valueOf(2);
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.valueOf(500);
            }
        };
    }

    private static Block block0() {
        return block(0, 0, "bb");
    }

    private static Block block(long slot, long blockNumber, String blockHash) {
        return Block.builder()
                .era(Era.Conway)
                .header(BlockHeader.builder()
                        .headerBody(HeaderBody.builder()
                                .slot(slot)
                                .blockNumber(blockNumber)
                                .blockHash(blockHash)
                                .issuerVkey(ISSUER_VKEY)
                                .build())
                        .build())
                .transactionBodies(List.of())
                .invalidTransactions(List.of())
                .build();
    }
}
