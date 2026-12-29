package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.*;

class LeiosStakeSnapshotTest {
    private static final String POOL = "11".repeat(28);
    private static final String ACCOUNT = "22".repeat(28);
    private static final String KEYLESS = "33".repeat(28);
    private static final String RETIRED = "44".repeat(28);
    private static final EpochParamProvider GENESIS = new EpochParamProvider() {
        @Override public BigInteger getKeyDeposit(long epoch) { return ZERO; }
        @Override public BigInteger getPoolDeposit(long epoch) { return ZERO; }
        @Override public long getEpochLength() { return 100; }
        @Override public long getMaxKESEvolutions() { return 3; }
        @Override public long getSlotsPerKESPeriod() { return 34; }
    };

    private DefaultAccountStateStore open(TestRocksDBHelper rocks) {
        var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(),
                LoggerFactory.getLogger(getClass()), true, GENESIS);
        store.setBalanceMode("full-scan");
        store.setEraProvider(new EraProvider() {
            @Override public boolean isEraOrLater(int epoch, int era) {
                return era == Era.Dijkstra.getValue() && epoch >= 9;
            }
        });
        var tracker = new EpochParamTracker(GENESIS, true);
        tracker.applyEnactedParamChange(10, ProtocolParamUpdate.builder().leiosCommitteeSize(2).build());
        store.setParamTracker(tracker);
        return store;
    }

    // W49 SnapSpec uses the public Shelley genesis values from EpochParamProvider.
    @Test
    void mainnetKeyAgeRoundsUpBeforeTheTwoEpochActivationDelay() {
        var mainnet = new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long epoch) { return ZERO; }
            @Override public BigInteger getPoolDeposit(long epoch) { return ZERO; }
        };
        assertThat(LeiosStakeSnapshot.maxKeyAge(mainnet)).isEqualTo(21);
    }

    @Test
    void resumedBoundarySealsGovernanceChangesBeforeExposingSeats(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            store.createAndCommitDelegationSnapshot(9, Map.of());
            store.setBoundaryStep(10, EpochBoundaryProcessor.STEP_GOVERNANCE);
            store.getParamTracker().applyEnactedParamChange(10, ProtocolParamUpdate.builder().leiosCommitteeSize(3).build());
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(11)).hasMessageContaining("Incomplete Leios boundary");
            store.completeDijkstraBoundary(10);
            assertThat(store.leiosStakeForVotingEpoch(11).committeeSize()).isEqualTo(3);
            assertThat(store.getBoundaryStep(10)).isEqualTo(EpochBoundaryProcessor.STEP_COMPLETE);
        }
    }

    @Test
    void firstDijkstraTickFreezesTheMarkForTheNextVotingEpoch(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            store.getParamTracker().applyEnactedParamChange(9, ProtocolParamUpdate.builder().leiosCommitteeSize(2).build());
            rocks.db().put(rocks.cfState(), accountKey(0, ACCOUNT), AccountStateCborCodec.encodeStakeAccount(ZERO, ZERO));
            rocks.db().put(rocks.cfState(), poolDelegKey(0, ACCOUNT), AccountStateCborCodec.encodePoolDelegation(POOL, 8, 0, 0));
            rocks.db().put(rocks.cfState(), poolDepositKey(POOL), pool(null, null));
            rocks.db().put(rocks.cfState(), poolParamsHistKey(POOL, 10), pool(null, null));
            store.createAndCommitDelegationSnapshot(8, Map.of());
            store.completeDijkstraBoundary(9);
        }
        try (var rocks = TestRocksDBHelper.create(path)) {
            var snapshot = open(rocks).leiosStakeForVotingEpoch(10);
            assertThat(snapshot.committeeSize()).isEqualTo(2);
            assertThat(snapshot.pools()).extracting(LeiosStakeSnapshot.Candidate::poolId).containsExactly(POOL);
        }
    }

    @Test
    void currentCommitteeRequiresDelegatorsButNotPositiveStake(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            var db = rocks.db();
            var state = rocks.cfState();
            db.put(state, accountKey(0, ACCOUNT), AccountStateCborCodec.encodeStakeAccount(ZERO, ZERO));
            db.put(state, poolDelegKey(0, ACCOUNT), AccountStateCborCodec.encodePoolDelegation(POOL, 9, 0, 0));
            db.put(state, poolDepositKey(POOL), pool(null, null));
            db.put(state, poolParamsHistKey(POOL, 10), pool(null, null));
            db.put(state, poolDepositKey(KEYLESS), pool("bb", 9));
            db.put(state, poolParamsHistKey(KEYLESS, 10), pool("bb", 9));
            store.createAndCommitDelegationSnapshot(9, Map.of());

            var seats = store.leiosStakeForVotingEpoch(11).pools();
            assertThat(seats).extracting(LeiosStakeSnapshot.Candidate::poolId).containsExactly(POOL);
            assertThat(seats.getFirst().stake()).isZero();
        }
    }

    @Test
    void frozenSetUsesItsOwnParametersStakeAndActiveKeys(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            var db = rocks.db();
            var state = rocks.cfState();
            db.put(state, accountKey(0, ACCOUNT), AccountStateCborCodec.encodeStakeAccount(ONE, ZERO));
            db.put(state, poolDelegKey(0, ACCOUNT), AccountStateCborCodec.encodePoolDelegation(POOL, 10, 0, 0));
            db.put(state, poolDepositKey(POOL), pool("bb", 9));
            db.put(state, poolParamsHistKey(POOL, 10), pool("aa", 8));
            db.put(state, poolParamsHistKey(POOL, 12), pool("bb", 9));
            rocks.db().put(rocks.cfState(), accountKey(0, KEYLESS), AccountStateCborCodec.encodeStakeAccount(ZERO, ZERO));
            rocks.db().put(rocks.cfState(), poolDelegKey(0, KEYLESS), AccountStateCborCodec.encodePoolDelegation(KEYLESS, 8, 0, 0));
            db.put(state, poolDepositKey(KEYLESS), pool(null, null));
            db.put(state, poolParamsHistKey(KEYLESS, 11), pool(null, null));
            db.put(state, poolDepositKey(RETIRED), pool(null, null));
            db.put(state, poolRetireKey(RETIRED), AccountStateCborCodec.encodePoolRetirement(10));

            var balances = Map.of(new UtxoBalanceAggregator.CredentialKey(0, ACCOUNT), BigInteger.TEN);
            store.createAndCommitDelegationSnapshot(7, balances);
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(9)).hasMessageContaining("Missing Leios mark");
            store.createAndCommitDelegationSnapshot(9, balances);
            assertThat(store.readEpochDelegSnapshotPage(9, null, 100).rows()).hasSize(2);

            db.delete(state, poolParamsHistKey(POOL, 10));
            store.getParamTracker().applyEnactedParamChange(11, ProtocolParamUpdate.builder().leiosCommitteeSize(1).build());
            store.createAndCommitDelegationSnapshot(10, balances);
            var next = store.leiosStakeForVotingEpoch(12);
            assertThat(next.committeeSize()).isOne();
            assertThat(next.pools().getFirst().registration().blsPublicKey()).isEqualTo("bb".repeat(192));
            var snapshot = open(rocks).leiosStakeForVotingEpoch(11);
            assertThat(snapshot.votingEpoch()).isEqualTo(11);
            assertThat(snapshot.maxKeyAge()).isEqualTo(4);
            assertThat(snapshot.committeeSize()).isEqualTo(2);
            assertThat(snapshot.pools()).extracting(LeiosStakeSnapshot.Candidate::poolId).containsExactly(POOL, KEYLESS);
            assertThat(snapshot.pools().getFirst().stake()).isEqualTo(BigInteger.valueOf(11));
            assertThat(snapshot.pools().getFirst().registration().blsPublicKey()).isEqualTo("aa".repeat(192));
            assertThat(snapshot.pools().getLast().stake()).isZero();
            assertThatThrownBy(() -> LeiosStakeSnapshot.decode(snapshot.encode(), 12)).hasMessageContaining("voting epoch");
        }
    }

    @Test
    void missingHistoryCannotBorrowFutureKeysOrLeaveAReadablePartialGeneration(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            rocks.db().put(rocks.cfState(), accountKey(0, ACCOUNT), AccountStateCborCodec.encodeStakeAccount(ZERO, ZERO));
            rocks.db().put(rocks.cfState(), poolDelegKey(0, ACCOUNT), AccountStateCborCodec.encodePoolDelegation(POOL, 8, 0, 0));
            rocks.db().put(rocks.cfState(), poolDepositKey(POOL), pool("aa", 9));
            assertThatThrownBy(() -> store.createAndCommitDelegationSnapshot(9, Map.of()))
                    .hasRootCauseMessage("Missing active registration for pool " + POOL);
            assertThatThrownBy(() -> store.leiosStakeForVotingEpoch(11)).hasMessageContaining("Missing completed");
            rocks.db().put(rocks.cfState(), poolParamsHistKey(POOL, 11), pool("aa", 9));
            store.createAndCommitDelegationSnapshot(9, Map.of());
            assertThat(store.leiosStakeForVotingEpoch(11).pools()).hasSize(1);
        }
    }

    @Test
    void defaultSpoVoteUsesTheRewardAccountBeforePoolUpdate(@TempDir Path path) throws Exception {
        try (var rocks = TestRocksDBHelper.create(path)) {
            var store = open(rocks);
            var db = rocks.db();
            var state = rocks.cfState();
            String pending = "55".repeat(28);
            db.put(state, accountKey(0, ACCOUNT), AccountStateCborCodec.encodeStakeAccount(ONE, ZERO));
            db.put(state, poolDelegKey(0, ACCOUNT), AccountStateCborCodec.encodePoolDelegation(POOL, 8, 0, 0));
            db.put(state, drepDelegKey(0, ACCOUNT), AccountStateCborCodec.encodeDRepDelegation(2, null, 8, 0, 0));
            db.put(state, drepDelegKey(0, pending), AccountStateCborCodec.encodeDRepDelegation(3, null, 9, 0, 0));
            db.put(state, poolParamsHistKey(POOL, 10), registration(ACCOUNT));
            db.put(state, poolParamsHistKey(POOL, 12), registration(pending));
            db.put(state, poolDepositKey(POOL), registration(pending));

            // Re-registration in epoch 9. The new account first affects the mark taken at the end of 10.
            store.getParamTracker().finalizeEpoch(11);
            store.createAndCommitDelegationSnapshot(9, Map.of());
            assertThat(store.resolvePoolStakeForEpoch(9).poolDRepDelegations()).containsEntry(POOL, 2);
            store.createAndCommitDelegationSnapshot(10, Map.of());
            assertThat(store.resolvePoolStakeForEpoch(10).poolDRepDelegations()).containsEntry(POOL, 3);
        }
    }

    private static byte[] registration(String account) {
        return AccountStateCborCodec.encodePoolRegistration(new PoolRegistrationData(
                ZERO, ZERO, ONE, ZERO, ZERO, "e0" + account, Set.of(), null, null, null, null));
    }

    private static byte[] pool(String key, Integer epoch) {
        return AccountStateCborCodec.encodePoolRegistration(new PoolRegistrationData(
                ZERO, ZERO, ONE, ZERO, ZERO, "", Set.of(), null,
                key == null ? null : key.repeat(192), key == null ? null : "ac".repeat(96), epoch));
    }
}
