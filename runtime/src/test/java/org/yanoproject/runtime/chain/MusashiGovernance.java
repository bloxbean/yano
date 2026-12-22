package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawProposal;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.serializers.governance.GovActionSerializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.yanoproject.ledgerstate.governance.GovernanceStateStore;
import org.yanoproject.ledgerstate.governance.GovernanceStateStore.CredentialKey;
import org.yanoproject.ledgerstate.governance.epoch.DRepDistributionCalculator.DRepDistKey;
import org.yanoproject.ledgerstate.governance.epoch.GovernanceEpochProcessor;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.yanoproject.ledgerstate.governance.ratification.RatificationEngine;
import org.yanoproject.ledgerstate.governance.ratification.VoteTallyCalculator;
import org.yanoproject.runtime.genesis.ConwayGenesisData;
import org.yanoproject.runtime.genesis.ConwayGenesisParser;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bloxbean.cardano.client.util.HexUtil.encodeHexString;
import static org.junit.jupiter.api.Assertions.*;
import static org.yanoproject.runtime.chain.MusashiHistoryTest.credential;
import static org.yanoproject.runtime.chain.MusashiHistoryTest.rewardAccount;

/** W49a has one registered DRep, a fixed committee and at most one proposal open at a time. */
final class MusashiGovernance {
    private final ConwayGenesisData genesis;
    private final BigDecimal quorum;
    private final Map<CredentialKey, CommitteeMemberRecord> members = new HashMap<>();
    private final Map<String, DRepDistKey> delegations = new HashMap<>();
    private final Map<DRepDistKey, Integer> expiry = new HashMap<>();
    private final Map<GovActionType, GovActionId> roots = new HashMap<>();
    private final Map<Integer, GovActionType> enacted = new HashMap<>();
    private final RocksDB db;
    private final GovernanceStateStore store;
    private GovActionId id;
    private GovActionRecord record;
    private RawProposal proposal;
    private boolean ratified;
    private int dormant;

    MusashiGovernance(Path file, RocksDB db) throws IOException {
        this.db = db;
        store = new GovernanceStateStore(db, db.getDefaultColumnFamily());
        genesis = ConwayGenesisParser.parse(file.toFile());
        var committee = new ObjectMapper().readTree(file.toFile()).required("committee");
        var ratio = committee.required("threshold");
        quorum = ratio.required("numerator").decimalValue()
                .divide(ratio.required("denominator").decimalValue(), MathContext.DECIMAL128);
        committee.required("members").fields().forEachRemaining(entry -> {
            var parts = entry.getKey().split("-");
            var key = new CredentialKey(parts[0].equals("keyHash") ? 0 : 1, parts[1]);
            members.put(key, CommitteeMemberRecord.noHotKey(entry.getValue().intValue()));
        });
    }

    DRepDistKey voteDelegation(String credential) {
        return delegations.get(credential);
    }

    int expiry(String credential) {
        var parts = credential.split("-");
        return expiry.get(new DRepDistKey(parts[0].equals("keyHash") ? 0 : 1, parts[1]));
    }

    void certificate(RawCertificate cert, int epoch) {
        switch (cert.kind()) {
            case AUTH_COMMITTEE_HOT_CERT, RESIGN_COMMITTEE_COLD_CERT -> {
                var cold = cert.credential();
                var key = new CredentialKey(cold.isScript() ? 1 : 0, encodeHexString(cold.hash()));
                var member = members.get(key);
                assertNotNull(member);
                if (cert.kind() == CertKind.AUTH_COMMITTEE_HOT_CERT) {
                    var hot = cert.hotCredential();
                    members.put(key, member.withHotKey(hot.isScript() ? 1 : 0, encodeHexString(hot.hash())));
                } else members.put(key, member.asResigned());
            }
            case VOTE_DELEG_CERT, STAKE_VOTE_DELEG_CERT, VOTE_REG_DELEG_CERT, STAKE_VOTE_REG_DELEG_CERT -> {
                var rep = cert.drep();
                var hash = switch (rep.kind()) {
                    case ABSTAIN -> "abstain";
                    case NO_CONFIDENCE -> "no_confidence";
                    default -> encodeHexString(rep.hash());
                };
                delegations.put(credential(cert), new DRepDistKey(rep.kind().ordinal(), hash));
            }
            case STAKE_DEREGISTRATION, UNREG_CERT -> delegations.remove(credential(cert));
            case REG_DREP_CERT, UPDATE_DREP_CERT, UNREG_DREP_CERT -> {
                var key = cert.credential();
                var rep = new DRepDistKey(key.isScript() ? 1 : 0, encodeHexString(key.hash()));
                if (cert.kind() == CertKind.UNREG_DREP_CERT) {
                    expiry.remove(rep);
                    delegations.values().removeIf(rep::equals);
                } else expiry.put(rep, epoch + genesis.dRepActivity() - dormant);
            }
            default -> { }
        }
    }

    void apply(String tx, RawTxBody body, Era era, long slot, int epoch) throws RocksDBException {
        for (var submitted : body.proposalProcedures().orElse(List.of())) {
            assertNull(proposal, "Overlapping proposals in the W49a archive");
            var raw = submitted.govAction();
            var action = GovActionSerializer.INSTANCE.read(raw);
            var previous = raw.previousActionId().orElse(null);
            id = new GovActionId(tx, 0);
            proposal = submitted;
            assertEquals(genesis.govActionDeposit(), proposal.deposit());
            record = new GovActionRecord(proposal.deposit(), encodeHexString(proposal.rewardAccount()), epoch,
                    epoch + genesis.govActionLifetime(), action.getType(),
                    previous == null ? null : encodeHexString(previous.transactionId()),
                    previous == null ? null : previous.index(), action, slot, 0, era,
                    encodeHexString(raw.span().bytes()), null);
        }
        var procedures = body.votingProcedures();
        if (procedures.isEmpty()) return;
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            for (var votes : procedures.get().voters()) {
                var voter = votes.voter();
                int role = voter.kind().ordinal();
                var hash = encodeHexString(voter.hash());
                if (role == 2 || role == 3) {
                    var key = new DRepDistKey(role - 2, hash);
                    assertNotNull(expiry.replace(key, epoch + genesis.dRepActivity() - dormant));
                }
                for (var vote : votes.votes()) {
                    var target = vote.getKey();
                    assertEquals(id, new GovActionId(encodeHexString(target.transactionId()), target.index()));
                    store.storeVote(id.getTransactionId(), id.getGov_action_index(), role, hash,
                            vote.getValue().vote(), batch, new ArrayList<>(), null);
                }
            }
            db.write(options, batch);
        }
    }

    RawProposal enact(int epoch) {
        if (!ratified) return null;
        roots.put(record.actionType(), id);
        enacted.put(epoch, record.actionType());
        var refund = proposal;
        proposal = null;
        record = null;
        id = null;
        ratified = false;
        return refund;
    }

    void ratify(int epoch, int major, Map<String, BigInteger> stake, Map<String, BigInteger> poolStake,
                Map<String, String> poolRewards, Map<String, String> pools, BigInteger treasury) throws RocksDBException {
        if (epoch == 0) return;
        if (proposal == null) {
            dormant++;
            return;
        }
        expiry.replaceAll((key, value) -> value + dormant);
        dormant = 0;
        // The captured DRep voted on every action and was active at each decision.
        assertEquals(1, expiry.size());
        assertTrue(expiry.values().iterator().next() >= epoch);
        // W49 computeDRepDistr adds the proposal deposit to both delegations.
        var account = rewardAccount(proposal.rewardAccount());
        var recipient = pools.get(account);
        if (recipient != null) poolStake.computeIfPresent(recipient, (k, amount) -> amount.add(record.deposit()));
        var dist = new HashMap<DRepDistKey, BigInteger>();
        delegations.forEach((key, rep) -> {
            var amount = stake.getOrDefault(key, BigInteger.ZERO);
            if (key.equals(account)) amount = amount.add(record.deposit());
            dist.merge(rep, amount, BigInteger::add);
        });
        assertEquals(BigInteger.valueOf(1_000_000_000_000L), dist.get(expiry.keySet().iterator().next()));
        var defaults = new HashMap<String, Integer>();
        poolRewards.forEach((pool, reward) -> {
            var rep = delegations.get(reward);
            if (rep != null) defaults.put(pool, rep.drepType());
        });
        var calculator = new VoteTallyCalculator();
        var votes = store.getVotesForProposal(id.getTransactionId(), id.getGov_action_index());
        assertEquals(record.actionType() == GovActionType.NEW_CONSTITUTION ? 4 : 17, votes.size());
        // CLI MARK weights plus the return account's delegated deposit at the same boundary.
        if (epoch == 8 || epoch == 56) {
            var tally = calculator.computeSPOTally(votes, poolStake, defaults, record.actionType(), false);
            assertEquals(BigInteger.valueOf(epoch == 8 ? 51_456_966_660_348L : 458_091_199_304_364L),
                    tally.totalStake());
            assertEquals(BigInteger.valueOf(epoch == 8 ? 42_352_491_252_213L : 299_600_263_794_667L),
                    tally.yesStake());
        }
        var engine = new RatificationEngine(store, calculator);
        var drep = genesis.drepVotingThresholds();
        var result = engine.evaluateAll(Map.of(id, record), dist, expiry.keySet(), poolStake, defaults,
                members, quorum, roots, epoch, major, genesis.committeeMinSize(), genesis.committeeMaxTermLength(),
                "NORMAL", treasury, GovernanceEpochProcessor.buildDRepThresholdMap(false, drep, true),
                GovernanceEpochProcessor.buildSPOThresholdMap(genesis.poolVotingThresholds(), true), drep).getFirst();
        assertFalse(result.isExpired(), result::decisionReason);
        ratified = result.isRatified();
    }

    void compare(JsonNode ppups, JsonNode state, int epoch) {
        assertNull(proposal, "Unreturned governance deposit");
        var expected = ppups.required("nextRatifyState").required("nextEnactState").required("prevGovActionIds");
        var actions = Map.of("Constitution", GovActionType.NEW_CONSTITUTION, "HardFork",
                GovActionType.HARD_FORK_INITIATION_ACTION, "PParamUpdate", GovActionType.PARAMETER_CHANGE_ACTION);
        actions.forEach((purpose, type) -> {
            var root = expected.required(purpose);
            assertEquals(new GovActionId(root.required("txId").asText(), root.required("govActionIx").intValue()),
                    roots.get(type), purpose);
        });
        assertEquals(state.required("numDormantEpochs").intValue(), dormant);
        expiry.forEach((key, value) -> {
            var name = (key.drepType() == 0 ? "keyHash-" : "scriptHash-") + key.drepHash();
            assertEquals(state.required("dreps").required(name).required("expiry").intValue(), value);
        });
        var schedule = new HashMap<>(Map.of(2, GovActionType.NEW_CONSTITUTION, 9,
                GovActionType.HARD_FORK_INITIATION_ACTION, 14, GovActionType.PARAMETER_CHANGE_ACTION));
        if (epoch >= 57) schedule.put(57, GovActionType.PARAMETER_CHANGE_ACTION);
        assertEquals(schedule, enacted);
    }
}
