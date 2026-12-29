package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.cardanofoundation.rewards.calculation.domain.RetiredPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.archive.EpochArchiveStagingSink;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.api.governance.GovernanceAnchor;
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
import java.util.HashSet;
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
    record DRep(int kind, String hash, int expiry, BigInteger deposit, GovernanceAnchor anchor) {}
    record Pool(String id, BigInteger deposit, String address, Integer retire) {}
    record Proposal(String tx, int index, BigInteger deposit, String address, String prev, Integer prevIndex,
                    int start, int end, String action, GovernanceAnchor anchor, Integer enactOrder, boolean drop) {}
    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    record Delegation(BigInteger amount, String pool) {}
    record Case(String name, DijkstraRewardUpdate update, DijkstraRatification governance,
                int epoch, long slot, int size, long kes, long periods, List<Account> accounts,
                List<Pool> pools, List<Proposal> proposals, int markEpoch, int committee, int age,
                Map<String, Delegation> stake, Map<String, BigInteger> totals,
                Map<String, BigInteger> balances, Map<String, GovernanceAnchor> remaining, List<DRep> dreps,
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
                    .isEqualTo("f6029d7267b68dd3a61b138b7f42d4899126e13933786bc0609344dc57d18a72");
            cases = new ObjectMapper().readValue(bytes, Case[].class);
        }
        assertThat(cases).hasSize(946);
        try (var rocks = TestRocksDBHelper.create(path)) {
            var rewards = new EpochRewardCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), true);
            // Reuse one scan executor per KES configuration. Clear persistent state between signals.
            var pots = new AdaPotTracker(rocks.db(), rocks.cfState(), true, BigInteger.valueOf(45_000_000_000_000_000L));
            var processors = new HashMap<Genesis, EpochBoundaryProcessor>();
            int checked = 0;
            for (var row : cases) {
                if (interrupt && !row.name().startsWith("Implementation-SNAP/")) continue;
                try {
                    var genesis = new Genesis(row.kes(), row.periods());
                    var processor = processors.computeIfAbsent(genesis, params ->
                            new EpochBoundaryProcessor(pots, rewards, null, params, 1L,
                                    NetworkConfig.builder().shelleyStartEpoch(0).build()));
                    replay(rocks, pots, rewards, processor, genesis, row, interrupt);
                    checked++;
                } catch (Exception | AssertionError e) {
                    throw new AssertionError(row.name(), e);
                }
            }
            assertThat(checked).isEqualTo(interrupt ? 30 : 946);
        }
    }

    private void replay(TestRocksDBHelper rocks, AdaPotTracker pots, EpochRewardCalculator rewards, EpochBoundaryProcessor processor,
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
        tracker.applyEnactedParamChange(row.epoch() + 1, row.governance().parameters(row.size()));
        store.setParamTracker(tracker);
        var gov = rocks.governanceStore();
        store.setGovernanceBlockProcessor(new GovernanceBlockProcessor(gov, genesis));
        var distribution = new DRepDistributionCalculator(rocks.db(), rocks.cfState(), rocks.cfSnapshot(), gov);
        var update = row.update();
        var retiring = new HashSet<RetiredPool>();
        for (var pool : row.pools()) {
            if (pool.retire() == null || pool.retire() != row.epoch() + 1) continue;
            var reward = EpochRewardCalculator.extractCredKeyFromRewardAddress(pool.address(), pool.id());
            retiring.add(RetiredPool.builder().poolId(pool.id()).rewardAddress(reward.replace(":", ""))
                    .depositAmount(pool.deposit()).build());
        }
        var registered = new HashSet<String>();
        for (var a : row.accounts()) registered.add(a.kind() + a.hash());
        var calculated = update.calculate(row.epoch(), retiring, registered, DijkstraRewardUpdate.IMP);
        pots.storeAdaPot(row.epoch(), new AccountStateCborCodec.AdaPot(update.treasury(), update.reserves(),
                ZERO, update.fees(), ZERO, ZERO, ZERO, ZERO));
        pots.storeAdaPot(row.epoch() + 1, new AccountStateCborCodec.AdaPot(calculated.treasury(),
                calculated.reserves(), ZERO, ZERO, ZERO, ZERO, ZERO, ZERO));
        var governance = new GovernanceEpochProcessor(rocks.db(), rocks.cfState(), rocks.cfDelta(), gov,
                distribution, new DRepExpiryCalculator(), new RatificationEngine(gov, new VoteTallyCalculator()),
                new EnactmentProcessor(gov, tracker), new ProposalDropService(), genesis, tracker, pots,
                store::resolvePoolStakeForEpoch, store.asRewardRestStore(), null);
        governance.setEraProvider(era);
        governance.setBoundaryDeltaWriter(store::commitBoundaryDelta);
        processor.setSnapshotCreator(store);
        processor.setGovernanceEpochProcessor(governance);
        seed(rocks, row, balances, calculated.credits());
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
        var remaining = new HashMap<String, GovernanceAnchor>();
        gov.getAllActiveProposals().forEach((id, record) ->
                remaining.put(id.getTransactionId() + "#" + id.getGov_action_index(), record.anchor()));
        assertThat(remaining).as("surviving proposals and anchors").isEqualTo(row.remaining());
        for (var drep : row.dreps()) {
            var stored = gov.getDRepState(drep.kind(), drep.hash()).orElseThrow();
            assertThat(stored.anchorUrl()).isEqualTo(drep.anchor() == null ? null : drep.anchor().url());
            assertThat(stored.anchorHash()).isEqualTo(drep.anchor() == null ? null : drep.anchor().dataHash());
        }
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
        var enacted = gov.getPendingEnactments().stream().map(DijkstraRatification::id).toList();
        var dropped = gov.getPendingDrops().stream().map(DijkstraRatification::id).sorted().toList();
        assertThat(enacted).as("ordered ratifications").isEqualTo(row.governance().ratified());
        assertThat(dropped).as("expired proposals").isEqualTo(row.governance().expired());
        var pot = pots.getAdaPot(next).orElseThrow();
        assertThat(pot.treasury()).as("final treasury").isEqualTo(row.governance().treasury());
        assertThat(pot.reserves()).as("final reserves").isEqualTo(row.governance().reserves());
        var mark = store.leiosStakeForVotingEpoch(next + 1);
        assertThat(mark.votingEpoch()).isEqualTo(row.markEpoch() + 1);
        assertThat(mark.committeeSize()).isEqualTo(row.committee());
        assertThat(mark.maxKeyAge()).isEqualTo(row.age());
        var totals = new HashMap<String, BigInteger>();
        for (var candidate : mark.pools()) assertThat(totals.put(candidate.poolId(), candidate.stake())).isNull();
        // The W49 export includes every registered pool. Ledger #6381 limits the mark
        // to pools with a delegator, even when that delegator has zero stake.
        var expected = new HashMap<>(row.totals());
        var delegates = row.accounts().stream().map(Account::pool).toList();
        expected.entrySet().removeIf(entry -> entry.getValue().signum() == 0 && !delegates.contains(entry.getKey()));
        assertThat(totals).isEqualTo(expected);
        var page = store.readEpochDelegSnapshotPage(row.epoch(), null, row.accounts().size() + 1);
        assertThat(page.nextKey()).isNull();
        var active = new HashMap<String, Delegation>();
        for (var stake : page.rows()) {
            if (stake.amount().signum() != 0) active.put(stake.credentialType() + HEX.formatHex(stake.credentialHash()),
                    new Delegation(stake.amount(), stake.poolHash()));
        }
        assertThat(active).isEqualTo(row.stake());
    }

    private void seed(TestRocksDBHelper rocks, Case row, Map<CredentialKey, BigInteger> balances,
                      Map<String, BigInteger> credits) throws Exception {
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
            row.governance().seed(gov, row.epoch(), batch, delta);
            for (var drep : row.dreps()) {
                gov.storeDRepState(drep.kind(), drep.hash(), new DRepStateRecord(drep.deposit(),
                        drep.anchor() == null ? null : drep.anchor().url(),
                        drep.anchor() == null ? null : drep.anchor().dataHash(),
                        0, null, drep.expiry(), true, 0, 12, null, false), batch, delta);
            }
            // W49 exports the ordered proposal sequence, without per-transaction slots.
            // Use one slot to make a hash-order fallback observable.
            int order = 0;
            for (var proposal : row.proposals()) {
                var id = new GovActionId(proposal.tx(), proposal.index());
                var action = GovActionSerializer.INSTANCE.deserialize(HEX.parseHex(proposal.action()), Era.Dijkstra);
                gov.storeProposal(id, new GovActionRecord(proposal.deposit(), proposal.address(), proposal.start(),
                        proposal.end(), action.getType(), proposal.prev(), proposal.prevIndex(), action, row.slot(), order++,
                        Era.Dijkstra, proposal.action(), proposal.anchor()), batch, delta);
                if (proposal.enactOrder() != null) gov.storePendingEnactment(id, proposal.enactOrder(), batch, delta);
                if (proposal.drop()) gov.storePendingDrop(id, batch, delta);
            }
            rocks.db().write(options, batch);
        }
    }
}
