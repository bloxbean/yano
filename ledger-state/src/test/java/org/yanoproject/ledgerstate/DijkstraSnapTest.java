package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.archive.EpochArchiveStagingSink;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.UtxoBalanceAggregator.CredentialKey;
import org.yanoproject.ledgerstate.governance.GovernanceBlockProcessor;
import org.yanoproject.ledgerstate.governance.epoch.DRepDistributionCalculator;
import org.yanoproject.ledgerstate.governance.epoch.DRepExpiryCalculator;
import org.yanoproject.ledgerstate.governance.epoch.GovernanceEpochProcessor;
import org.yanoproject.ledgerstate.governance.model.DRepStateRecord;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.yanoproject.ledgerstate.governance.ratification.EnactmentProcessor;
import org.yanoproject.ledgerstate.governance.ratification.ProposalDropService;
import org.yanoproject.ledgerstate.governance.ratification.RatificationEngine;
import org.yanoproject.ledgerstate.governance.ratification.VoteTallyCalculator;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;

import java.math.BigInteger;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.*;

/** Replay the W49 post-reward boundary through POOLREAP, SNAP, governance and credits with the node's RocksDB stores. */
class DijkstraSnapTest {
    private static final HexFormat HEX = HexFormat.of();

    record Account(int kind, String hash, BigInteger deposit, BigInteger reward, String pool, BigInteger stake,
                   Integer drep, String delegate) {}
    record DRep(int kind, String hash, int expiry, BigInteger deposit) {}
    record Pool(String id, BigInteger deposit, String address, Integer retire) {}
    record Proposal(String tx, int index, BigInteger deposit, String address, String prev, Integer prevIndex,
                    int start, int end, String action, boolean enact, boolean drop) {}
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    record Delegation(BigInteger amount, String pool) {}
    record Case(String name, DijkstraRewardUpdate update, int epoch, long slot, int size, long kes, long periods, List<Account> accounts,
                List<Pool> pools, List<Proposal> proposals, int markEpoch, int committee, int age,
                Map<String, Delegation> stake, Map<String, BigInteger> totals,
                Map<String, BigInteger> balances, List<String> remaining, List<DRep> dreps,
                Map<String, BigInteger> drepVotes, Map<String, BigInteger> spoVotes) {}

    record Genesis(long kes, long periods) implements EpochParamProvider {
        @Override public BigInteger getKeyDeposit(long epoch) { return ZERO; }
        @Override public BigInteger getPoolDeposit(long epoch) { return ZERO; }
        @Override public int getProtocolMajor(long epoch) { return 12; }
        @Override public long getEpochLength() { return 4320; }
        @Override public long getMaxKESEvolutions() { return periods; }
        @Override public long getSlotsPerKESPeriod() { return kes; }
    }

    private static final class InterruptedAfterSnapshot extends RuntimeException {}

    @Test
    void compareEveryMark(@TempDir Path path) throws Exception {
        compare(path, false);
    }

    @Test
    void recoverAfterSnapshot(@TempDir Path path) throws Exception {
        compare(path, true);
    }

    private void compare(Path path, boolean interrupt) throws Exception {
        Case[] cases;
        try (var input = new GZIPInputStream(getClass().getResourceAsStream("/dijkstra/w49-snap.json.gz"))) {
            var bytes = input.readAllBytes();
            assertThat(HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                    .isEqualTo("5f11f7c4ba4c1b365c4245e27b4f61b28c4d1863bcc1c0a284c62b46a376a090");
            cases = new ObjectMapper().readValue(bytes, Case[].class);
        }
        assertThat(cases).hasSize(946);
        try (var rocks = TestRocksDBHelper.create(path)) {
            var rewards = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            // Reuse one scan executor per KES configuration. Clear persistent state between signals.
            var processors = new HashMap<Genesis, EpochBoundaryProcessor>();
            int checked = 0;
            for (var row : cases) {
                if (interrupt && !row.name().startsWith("Implementation-SNAP/")) continue;
                try {
                    var genesis = new Genesis(row.kes(), row.periods());
                    var processor = processors.computeIfAbsent(genesis, params ->
                            new EpochBoundaryProcessor(null, rewards, null, params, 1L,
                                    NetworkConfig.builder().shelleyStartEpoch(0).build()));
                    replay(rocks, rewards, processor, genesis, row, interrupt);
                    checked++;
                } catch (Exception | AssertionError e) {
                    throw new AssertionError(row.name(), e);
                }
            }
            assertThat(checked).isEqualTo(interrupt ? 30 : 946);
        }
    }

    private void replay(TestRocksDBHelper rocks, EpochRewardCalculator rewards, EpochBoundaryProcessor processor,
                        Genesis genesis, Case row, boolean interrupt) throws Exception {
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            // Every signal has an independent pre-state, including boundary recovery metadata.
            for (var cf : List.of(rocks.cfState(), rocks.cfDelta(), rocks.cfSnapshot(),
                    rocks.cf(AccountStateCfNames.ACCT_BOUNDARY_DELTA))) {
                try (var it = rocks.db().newIterator(cf)) {
                    for (it.seekToFirst(); it.isValid(); it.next()) batch.delete(cf, it.key());
                    it.status();
                }
            }
            rocks.db().write(options, batch);
        }
        var balances = new HashMap<CredentialKey, BigInteger>();
        var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(),
                LoggerFactory.getLogger(getClass()), true, genesis) {
            @Override public Map<CredentialKey, BigInteger> aggregateUtxoBalances(int epoch) { return balances; }

            @Override public void setBoundaryStep(int epoch, int step) {
                super.setBoundaryStep(epoch, step);
                if (interrupt && step == EpochBoundaryProcessor.DIJKSTRA_SNAPSHOT) throw new InterruptedAfterSnapshot();
            }
        };
        store.setBalanceMode("full-scan");
        var era = new EraProvider() {
            @Override public boolean isEraOrLater(int epoch, int era) {
                return era <= com.bloxbean.cardano.yaci.core.model.Era.Dijkstra.getValue();
            }
        };
        store.setEraProvider(era);
        var tracker = new EpochParamTracker(genesis, true);
        tracker.applyEnactedParamChange(row.epoch() + 1, ProtocolParamUpdate.builder().leiosCommitteeSize(row.size()).build());
        store.setParamTracker(tracker);
        var gov = rocks.governanceStore();
        store.setGovernanceBlockProcessor(new GovernanceBlockProcessor(gov, genesis));
        var distribution = new DRepDistributionCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), gov);
        var governance = new GovernanceEpochProcessor(rocks.db(), rocks.cfState(), rocks.cfDelta(), gov,
                distribution, new DRepExpiryCalculator(), new RatificationEngine(gov, new VoteTallyCalculator()),
                new EnactmentProcessor(gov, tracker), new ProposalDropService(), genesis, tracker, null,
                store::resolvePoolStakeForEpoch, store.asRewardRestStore(), null);
        governance.setEraProvider(era);
        governance.setBoundaryDeltaWriter(store::commitBoundaryDelta);
        processor.setSnapshotCreator(store);
        processor.setGovernanceEpochProcessor(governance);
        seed(rocks, row, balances);
        rewards.setLedgerStateProvider(store);
        rewards.setAccountStateStore(store);
        int next = row.epoch() + 1;
        // The Imp signal has a slot and no block number. Archive writing is disabled.
        var boundary = new EpochArchiveStagingSink.Boundary(row.epoch(), next, row.slot(), 0);
        processor.setBoundaryCoordinates(boundary);
        if (interrupt) store.setBoundaryStarted(boundary);
        store.setBoundaryStep(next, EpochBoundaryProcessor.STEP_REWARDS);
        if (interrupt) {
            assertThatThrownBy(() -> processor.processEpochBoundary(row.epoch(), next))
                    .isInstanceOf(InterruptedAfterSnapshot.class);
            assertThat(store.getBoundaryStep(next)).isEqualTo(EpochBoundaryProcessor.DIJKSTRA_SNAPSHOT);
            processor.recoverInterruptedBoundary();
        } else {
            processor.processEpochBoundary(row.epoch(), next);
            store.handlePostEpochTransition(row.epoch(), next);
        }
        assertThat(store.getBoundaryStep(next)).isEqualTo(EpochBoundaryProcessor.STEP_COMPLETE);
        var balancesAfter = new HashMap<String, BigInteger>();
        for (var account : row.accounts()) {
            var value = rocks.db().get(rocks.cfState(), accountKey(account.kind(), account.hash()));
            balancesAfter.put(account.kind() + account.hash(), AccountStateCborCodec.decodeStakeAccount(value).reward());
        }
        assertThat(balancesAfter).isEqualTo(row.balances());
        assertThat(store.getSpendableRewardRest(next)).isEmpty();
        assertThat(gov.getAllActiveProposals().keySet().stream()
                .map(id -> id.getTransactionId() + "#" + id.getGov_action_index()).sorted().toList())
                .isEqualTo(row.remaining());
        var spo = new HashMap<>(store.resolvePoolStakeForEpoch(row.epoch()).poolStakes());
        spo.values().removeIf(ZERO::equals);
        assertThat(spo).as("SPO voting stake").isEqualTo(row.spoVotes());
        var dreps = new HashMap<String, BigInteger>();
        gov.getDRepDistribution(next).forEach((key, amount) -> dreps.put(key.credType() + key.hash(), amount));
        // Virtual DReps participate in the tally but have no persisted credential.
        var allVotes = new HashMap<String, BigInteger>();
        distribution.calculate(row.epoch(), balances, Map.of()).forEach((key, amount) ->
                allVotes.put(key.drepType() + (key.drepType() < 2 ? key.drepHash() : ""), amount));
        assertThat(allVotes).as("DRep voting stake after credit").isEqualTo(row.drepVotes());
        allVotes.remove("2");
        allVotes.remove("3");
        assertThat(dreps).as("DRep voting stake before credit").isEqualTo(allVotes);
        var mark = store.leiosStakeForVotingEpoch(next + 1);
        assertThat(mark.votingEpoch()).isEqualTo(row.markEpoch() + 1);
        assertThat(mark.committeeSize()).isEqualTo(row.committee());
        assertThat(mark.maxKeyAge()).isEqualTo(row.age());
        var totals = new HashMap<String, BigInteger>();
        for (var candidate : mark.pools()) assertThat(totals.put(candidate.poolId(), candidate.stake())).isNull();
        assertThat(totals).isEqualTo(row.totals());
        var page = store.readEpochDelegSnapshotPage(row.epoch(), null, row.accounts().size() + 1);
        assertThat(page.nextKey()).isNull();
        var active = new HashMap<String, Delegation>();
        for (var stake : page.rows()) {
            if (stake.amount().signum() != 0) active.put(stake.credentialType() + HEX.formatHex(stake.credentialHash()),
                    new Delegation(stake.amount(), stake.poolHash()));
        }
        assertThat(active).isEqualTo(row.stake());
    }

    private void seed(TestRocksDBHelper rocks, Case row, Map<CredentialKey, BigInteger> balances) throws Exception {
        var credits = row.update().calculate(row.epoch());
        var state = rocks.cfState();
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            for (var a : row.accounts()) {
                balances.put(new CredentialKey(a.kind(), a.hash()), a.stake());
                batch.put(state, accountKey(a.kind(), a.hash()), AccountStateCborCodec.encodeStakeAccount(
                        a.reward().add(credits.getOrDefault(a.kind() + a.hash(), ZERO)), a.deposit()));
                if (a.drep() != null) batch.put(state, drepDelegKey(a.kind(), a.hash()),
                        AccountStateCborCodec.encodeDRepDelegation(a.drep(), a.delegate(), 0, 0, 0));
                if (a.pool() != null) batch.put(state, poolDelegKey(a.kind(), a.hash()),
                        AccountStateCborCodec.encodePoolDelegation(a.pool(), 0, 0, 0));
            }
            for (var pool : row.pools()) {
                var registration = AccountStateCborCodec.encodePoolRegistration(new PoolRegistrationData(
                        pool.deposit(), ZERO, ONE, ZERO, ZERO, pool.address(), Set.of(), null));
                batch.put(state, poolDepositKey(pool.id()), registration);
                batch.put(state, poolRegSlotKey(pool.id()), new byte[Long.BYTES]);
                batch.put(state, poolParamsHistKey(pool.id(), row.epoch()), registration);
                if (pool.retire() != null) batch.put(state, poolRetireKey(pool.id()),
                        AccountStateCborCodec.encodePoolRetirement(pool.retire()));
            }
            var gov = rocks.governanceStore();
            var delta = new ArrayList<DeltaOp>();
            for (var drep : row.dreps()) {
                gov.storeDRepState(drep.kind(), drep.hash(), new DRepStateRecord(drep.deposit(), null, null,
                        0, null, drep.expiry(), true, 0, 12, null, false), batch, delta);
            }
            for (var proposal : row.proposals()) {
                var id = new GovActionId(proposal.tx(), proposal.index());
                var action = GovActionSerializer.INSTANCE.deserialize(HEX.parseHex(proposal.action()), Era.Dijkstra);
                gov.storeProposal(id, new GovActionRecord(proposal.deposit(), proposal.address(), proposal.start(),
                        proposal.end(), action.getType(), proposal.prev(), proposal.prevIndex(), action, 0,
                        Era.Dijkstra, proposal.action()), batch, delta);
                if (proposal.enact()) gov.storePendingEnactment(id, batch, delta);
                if (proposal.drop()) gov.storePendingDrop(id, batch, delta);
            }
            rocks.db().write(options, batch);
        }
    }
}
