package org.yanoproject.ledgerstate.governance;

import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.VoterType;
import org.yanoproject.ledgerstate.governance.epoch.DRepExpiryCalculator;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.BatchStateOverlay;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.RewardRestCredential;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.DeltaOp;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;
import org.yanoproject.ledgerstate.governance.model.DRepStateRecord;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.yanoproject.ledgerstate.governance.model.ProposalLifecycleRecord;
import org.rocksdb.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/**
 * RocksDB-backed governance state store.
 * Tracks proposals, votes, DRep state, committee members, constitution, and dormant epochs.
 * <p>
 * All writes go through WriteBatch + DeltaOp for rollback support,
 * following the same pattern as DefaultAccountStateStore.
 */
public class GovernanceStateStore {
    private static final Logger log = LoggerFactory.getLogger(GovernanceStateStore.class);

    // Key prefixes for governance state in cfState column family
    static final byte PREFIX_GOV_ACTION = 0x60;
    static final byte PREFIX_VOTE = 0x61;
    static final byte PREFIX_DREP_STATE = 0x62;
    static final byte PREFIX_COMMITTEE_MEMBER = 0x63;
    static final byte PREFIX_CONSTITUTION = 0x64;
    static final byte PREFIX_DORMANT_EPOCHS = 0x65;
    static final byte PREFIX_DREP_DIST = 0x66;
    static final byte PREFIX_EPOCH_PROPOSALS_FLAG = 0x67;
    static final byte PREFIX_EPOCH_DONATIONS = 0x68;
    static final byte PREFIX_LAST_ENACTED = 0x69;
    static final byte PREFIX_RATIFIED_IN_EPOCH = 0x6A;  // Pending enactments: ratified proposals awaiting enact at next boundary
    static final byte PREFIX_COMMITTEE_THRESHOLD = 0x6B;
    static final byte PREFIX_EXPIRED_IN_EPOCH = 0x6C;   // Pending drops: expired proposals awaiting removal at next boundary
    static final byte PREFIX_PROPOSAL_SUBMISSION = 0x6D; // Permanent proposal submission metadata: slot → (epoch, govActionLifetime)
    static final byte PREFIX_NUM_DORMANT_EPOCHS = 0x6E; // Singleton key for cumulative dormant epoch counter (Haskell flush semantics)
    static final byte PREFIX_ERA_FIRST_EPOCH = 0x6F;    // Per-protocol-version first epoch: key = 0x6F + protoMajor(1 byte)
    static final byte PREFIX_COMMITTEE_PRESENT = 0x70;  // Singleton key: 1 = SJust committee, 0 = SNothing committee
    static final byte PREFIX_PROPOSAL_LIFECYCLE = 0x71; // Epoch-pinned proposal lifecycle history
    static final byte PREFIX_PROPOSAL_SNAPSHOT = 0x72;  // Epoch snapshot presence, including empty snapshots
    static final byte PREFIX_DREP_DIST_SNAPSHOT = 0x73; // Epoch snapshot presence, including empty snapshots

    // Delta op types — same values as DefaultAccountStateStore
    private static final byte OP_PUT = 0x01;
    private static final byte OP_DELETE = 0x02;

    private RocksDB db;
    private ColumnFamilyHandle cfState;

    public GovernanceStateStore(RocksDB db, ColumnFamilyHandle cfState) {
        this.db = db;
        this.cfState = cfState;
    }

    /**
     * Refresh RocksDB handles after the underlying database has been restored and reopened.
     */
    public void reinitialize(RocksDB db, ColumnFamilyHandle cfState) {
        this.db = db;
        this.cfState = cfState;
        log.info("GovernanceStateStore reinitialized after snapshot restore");
    }

    // ===== Key builders =====

    /** Key: PREFIX_GOV_ACTION(1) + txHash(32) + govIdx(2 BE) */
    static byte[] govActionKey(String txHash, int govActionIndex) {
        byte[] hashBytes = HexUtil.decodeHexString(txHash);
        byte[] key = new byte[1 + 32 + 2];
        key[0] = PREFIX_GOV_ACTION;
        System.arraycopy(hashBytes, 0, key, 1, 32);
        key[33] = (byte) (govActionIndex >> 8);
        key[34] = (byte) govActionIndex;
        return key;
    }

    static byte[] govActionKey(GovActionId id) {
        return govActionKey(id.getTransactionId(), id.getGov_action_index());
    }

    /** Key: PREFIX_VOTE(1) + txHash(32) + govIdx(2 BE) + voterType(1) + voterHash(28) */
    static byte[] voteKey(String proposalTxHash, int proposalIdx, int voterType, String voterHash) {
        byte[] key = voteKeyPrefix(proposalTxHash, proposalIdx);
        return voteKey(key, voterType, HexUtil.decodeHexString(voterHash));
    }

    private static byte[] voteKey(byte[] action, int voterType, byte[] voterHash) {
        if (action.length != 35 || voterHash.length != 28) throw new IllegalArgumentException("Malformed vote key");
        byte[] key = Arrays.copyOf(action, 64);
        key[0] = PREFIX_VOTE;
        key[35] = (byte) voterType;
        System.arraycopy(voterHash, 0, key, 36, voterHash.length);
        return key;
    }

    /** Prefix for scanning all votes for a specific proposal */
    static byte[] voteKeyPrefix(String proposalTxHash, int proposalIdx) {
        byte[] pHash = HexUtil.decodeHexString(proposalTxHash);
        byte[] prefix = new byte[1 + 32 + 2];
        prefix[0] = PREFIX_VOTE;
        System.arraycopy(pHash, 0, prefix, 1, 32);
        prefix[33] = (byte) (proposalIdx >> 8);
        prefix[34] = (byte) proposalIdx;
        return prefix;
    }

    /** Key: PREFIX_DREP_STATE(1) + credType(1) + credHash(28) */
    static byte[] drepStateKey(int credType, String credHash) {
        byte[] hashBytes = HexUtil.decodeHexString(credHash);
        byte[] key = new byte[1 + 1 + 28];
        key[0] = PREFIX_DREP_STATE;
        key[1] = (byte) credType;
        System.arraycopy(hashBytes, 0, key, 2, Math.min(hashBytes.length, 28));
        return key;
    }

    /** Key: PREFIX_COMMITTEE_MEMBER(1) + credType(1) + coldHash(28) */
    static byte[] committeeMemberKey(int credType, String coldHash) {
        byte[] hashBytes = HexUtil.decodeHexString(coldHash);
        byte[] key = new byte[1 + 1 + 28];
        key[0] = PREFIX_COMMITTEE_MEMBER;
        key[1] = (byte) credType;
        System.arraycopy(hashBytes, 0, key, 2, Math.min(hashBytes.length, 28));
        return key;
    }

    /** Singleton key for constitution */
    static byte[] constitutionKey() {
        return new byte[]{PREFIX_CONSTITUTION};
    }

    /** Singleton key for numDormantEpochs counter */
    static byte[] numDormantEpochsKey() {
        return new byte[]{PREFIX_NUM_DORMANT_EPOCHS};
    }

    /** Key for era first epoch: 0x6F + protoMajor(1 byte) */
    static byte[] eraFirstEpochKey(int protoMajor) {
        return new byte[]{PREFIX_ERA_FIRST_EPOCH, (byte) protoMajor};
    }

    /** Singleton key for dormant epochs set */
    static byte[] dormantEpochsKey() {
        return new byte[]{PREFIX_DORMANT_EPOCHS};
    }

    /** Key: PREFIX_DREP_DIST(1) + epoch(4 BE) + credType(1) + drepHash(28) */
    static byte[] drepDistKey(int epoch, int credType, String drepHash) {
        byte[] hashBytes = HexUtil.decodeHexString(drepHash);
        byte[] key = new byte[1 + 4 + 1 + 28];
        key[0] = PREFIX_DREP_DIST;
        ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        key[5] = (byte) credType;
        System.arraycopy(hashBytes, 0, key, 6, Math.min(hashBytes.length, 28));
        return key;
    }

    /** Prefix for scanning all DRep dist entries for an epoch */
    static byte[] drepDistEpochPrefix(int epoch) {
        byte[] prefix = new byte[1 + 4];
        prefix[0] = PREFIX_DREP_DIST;
        ByteBuffer.wrap(prefix, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        return prefix;
    }

    /** Key: PREFIX_PROPOSAL_LIFECYCLE(1) + epoch(4 BE) + txHash(32) + govIdx(2 BE). */
    static byte[] proposalLifecycleKey(int epoch, GovActionId id) {
        byte[] hash = HexUtil.decodeHexString(id.getTransactionId());
        if (hash.length != 32 || id.getGov_action_index() < 0 || id.getGov_action_index() > 0xFFFF) {
            throw new IllegalArgumentException("invalid governance action id");
        }
        byte[] key = new byte[39];
        key[0] = PREFIX_PROPOSAL_LIFECYCLE;
        ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        System.arraycopy(hash, 0, key, 5, 32);
        key[37] = (byte) (id.getGov_action_index() >>> 8);
        key[38] = id.getGov_action_index().byteValue();
        return key;
    }

    static byte[] proposalLifecycleEpochPrefix(int epoch) {
        byte[] prefix = new byte[5];
        prefix[0] = PREFIX_PROPOSAL_LIFECYCLE;
        ByteBuffer.wrap(prefix, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        return prefix;
    }

    private static byte[] epochSnapshotKey(byte prefix, int epoch) {
        byte[] key = new byte[5];
        key[0] = prefix;
        ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        return key;
    }

    /** Key: PREFIX_EPOCH_PROPOSALS_FLAG(1) + epoch(4 BE) */
    static byte[] epochProposalsFlagKey(int epoch) {
        byte[] key = new byte[1 + 4];
        key[0] = PREFIX_EPOCH_PROPOSALS_FLAG;
        ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        return key;
    }

    /** Key: PREFIX_EPOCH_DONATIONS(1) + epoch(4 BE) */
    static byte[] epochDonationsKey(int epoch) {
        byte[] key = new byte[1 + 4];
        key[0] = PREFIX_EPOCH_DONATIONS;
        ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        return key;
    }

    /** Key: PREFIX_LAST_ENACTED(1) + actionType(1) */
    static byte[] lastEnactedKey(GovActionType type) {
        return new byte[]{PREFIX_LAST_ENACTED, (byte) type.ordinal()};
    }

    /** Singleton key for committee quorum threshold */
    static byte[] committeeThresholdKey() {
        return new byte[]{PREFIX_COMMITTEE_THRESHOLD};
    }

    static byte[] committeePresentKey() {
        return new byte[]{PREFIX_COMMITTEE_PRESENT};
    }

    // ===== Proposal operations =====

    public void storeProposal(GovActionId id, GovActionRecord record,
                              WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = govActionKey(id);
        byte[] prev = db.get(cfState, key);
        byte[] val = GovernanceCborCodec.encodeGovAction(record);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Optional<GovActionRecord> getProposal(GovActionId id) throws RocksDBException {
        byte[] val = db.get(cfState, govActionKey(id));
        return val != null ? Optional.of(GovernanceCborCodec.decodeGovAction(val)) : Optional.empty();
    }

    public Optional<GovActionRecord> getProposal(String txHash, int govIdx) throws RocksDBException {
        byte[] val = db.get(cfState, govActionKey(txHash, govIdx));
        return val != null ? Optional.of(GovernanceCborCodec.decodeGovAction(val)) : Optional.empty();
    }

    /** Voting stake includes deposits of proposals still active after enactment and expiry. */
    public Map<RewardRestCredential, BigInteger> activeProposalDeposits() throws RocksDBException {
        var result = new HashMap<RewardRestCredential, BigInteger>();
        for (var proposal : getAllActiveProposals().values()) {
            var key = DefaultAccountStateStore.rewardRestCredential(proposal.returnAddress(), proposal.deposit());
            if (key != null) result.merge(key, proposal.deposit(), BigInteger::add);
        }
        return result;
    }

    /** Iterate all active proposals. Returns map of GovActionId -> GovActionRecord. */
    public Map<GovActionId, GovActionRecord> getAllActiveProposals() throws RocksDBException {
        Map<GovActionId, GovActionRecord> result = new LinkedHashMap<>();
        byte[] seekKey = new byte[]{PREFIX_GOV_ACTION};

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(seekKey);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 35 || key[0] != PREFIX_GOV_ACTION) break;

                String txHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 1, 33));
                int govIdx = ((key[33] & 0xFF) << 8) | (key[34] & 0xFF);
                GovActionId id = new GovActionId(txHash, govIdx);

                GovActionRecord record = GovernanceCborCodec.decodeGovAction(it.value());
                result.put(id, record);
                it.next();
            }
        }
        return result;
    }

    public void removeProposal(GovActionId id, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = govActionKey(id);
        byte[] prev = db.get(cfState, key);
        if (prev != null) {
            batch.delete(cfState, key);
            deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
        }
    }

    // ===== Vote operations =====

    public void storeVote(String proposalTxHash, int proposalIdx, int voterType, String voterHash,
                          int vote, WriteBatch batch, List<DeltaOp> deltaOps, BatchStateOverlay overlay)
            throws RocksDBException {
        putThrough(voteKey(proposalTxHash, proposalIdx, voterType, voterHash),
                GovernanceCborCodec.encodeVote(vote), batch, deltaOps, overlay);
    }

    void removeDRepVotes(int type, String hash, WriteBatch batch, List<DeltaOp> deltaOps, BatchStateOverlay overlay)
            throws RocksDBException {
        byte[] credential = HexUtil.decodeHexString(hash);
        removeLiveVotes(type, credential, batch, deltaOps, overlay);
        // New proposals and votes in the same block are still in the write batch.
        for (int i = deltaOps.size() - 1; i >= 0; i--) {
            var op = deltaOps.get(i);
            var vote = op.key();
            if (op.opType() == OP_PUT && vote.length == 64 && vote[0] == PREFIX_VOTE && vote[35] == type
                    && Arrays.equals(credential, 0, credential.length, vote, 36, vote.length))
                removeVote(vote, batch, deltaOps, overlay);
        }
    }

    /** Dijkstra POOLREAP runs between blocks, so all live proposals are already durable. */
    public void removePoolVotes(String pool, WriteBatch batch, List<DeltaOp> deltaOps, BatchStateOverlay overlay)
            throws RocksDBException {
        removeLiveVotes(VoterType.STAKING_POOL_KEY_HASH.ordinal(), HexUtil.decodeHexString(pool),
                batch, deltaOps, overlay);
    }

    private void removeLiveVotes(int type, byte[] credential, WriteBatch batch, List<DeltaOp> deltaOps,
                                 BatchStateOverlay overlay) throws RocksDBException {
        // Proposal keys have the same 34-byte action id as vote keys. Probe once per
        // live proposal instead of scanning every voter's choices.
        try (var it = db.newIterator(cfState)) {
            for (it.seek(new byte[]{PREFIX_GOV_ACTION}); it.isValid(); it.next()) {
                var action = it.key();
                if (action[0] != PREFIX_GOV_ACTION) break;
                removeVote(voteKey(action, type, credential), batch, deltaOps, overlay);
            }
            it.status();
        }
    }

    private void removeVote(byte[] key, WriteBatch batch, List<DeltaOp> deltaOps, BatchStateOverlay overlay)
            throws RocksDBException {
        var previous = BatchStateOverlay.readThrough(overlay, db, cfState, key);
        BatchStateOverlay.deleteThrough(overlay, batch, cfState, deltaOps, key, previous);
    }

    /** Get all votes for a proposal, grouped by voter type. */
    public Map<VoterKey, Integer> getVotesForProposal(String txHash, int govIdx) throws RocksDBException {
        Map<VoterKey, Integer> votes = new HashMap<>();
        byte[] prefix = voteKeyPrefix(txHash, govIdx);

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(prefix);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 64 || !startsWith(key, prefix)) break;

                int voterType = key[35] & 0xFF;
                String voterHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 36, 64));
                int vote = GovernanceCborCodec.decodeVote(it.value());
                votes.put(new VoterKey(voterType, voterHash), vote);
                it.next();
            }
        }
        return votes;
    }

    /** Remove all votes for a proposal (when proposal is removed). */
    public void removeVotesForProposal(String txHash, int govIdx,
                                       WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] prefix = voteKeyPrefix(txHash, govIdx);
        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(prefix);
            while (it.isValid()) {
                byte[] key = it.key();
                if (!startsWith(key, prefix)) break;
                byte[] prev = it.value();
                batch.delete(cfState, key);
                deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
                it.next();
            }
        }
    }

    public record VoterKey(int voterType, String voterHash) {}

    // ===== DRep State operations =====

    public void storeDRepState(int credType, String credHash, DRepStateRecord record,
                               WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        storeDRepState(credType, credHash, record, batch, deltaOps, null);
    }

    /**
     * Store a DRep record and, when {@code overlay} is given, record the write in it so later
     * certificates and votes of the same block read it back ({@link #getDRepState(int, String,
     * BatchStateOverlay)}); {@code db.get()} does not see the uncommitted batch.
     */
    public void storeDRepState(int credType, String credHash, DRepStateRecord record,
                               WriteBatch batch, List<DeltaOp> deltaOps,
                               BatchStateOverlay overlay) throws RocksDBException {
        putThrough(drepStateKey(credType, credHash), GovernanceCborCodec.encodeDRepState(record),
                batch, deltaOps, overlay);
    }

    public Optional<DRepStateRecord> getDRepState(int credType, String credHash) throws RocksDBException {
        return getDRepState(credType, credHash, null);
    }

    /**
     * The DRep record as the block being applied sees it: {@code overlay}'s uncommitted value when
     * the block already wrote one, else the committed value.
     */
    public Optional<DRepStateRecord> getDRepState(int credType, String credHash,
                                                  BatchStateOverlay overlay) throws RocksDBException {
        byte[] val = BatchStateOverlay.readThrough(overlay, db, cfState, drepStateKey(credType, credHash));
        return val != null ? Optional.of(GovernanceCborCodec.decodeDRepState(val)) : Optional.empty();
    }

    /** Journal and write a governance record through the block overlay (see {@link BatchStateOverlay}). */
    private void putThrough(byte[] key, byte[] val, WriteBatch batch, List<DeltaOp> deltaOps,
                            BatchStateOverlay overlay) throws RocksDBException {
        byte[] prev = BatchStateOverlay.readThrough(overlay, db, cfState, key);
        BatchStateOverlay.putThrough(overlay, batch, cfState, deltaOps, key, prev, val);
    }

    /**
     * Iterate all DRep state entries (including inactive/deregistered DReps).
     * Inactive DReps are kept for v9 re-registration bug tracking.
     */
    public Map<CredentialKey, DRepStateRecord> getAllDRepStates() throws RocksDBException {
        return getDRepStates(false);
    }

    /**
     * Iterate only active (registered) DRep state entries.
     * Use this for DRep distribution calculation and vote tallying.
     */
    public Map<CredentialKey, DRepStateRecord> getActiveDRepStates() throws RocksDBException {
        return getDRepStates(true);
    }

    private Map<CredentialKey, DRepStateRecord> getDRepStates(boolean activeOnly) throws RocksDBException {
        Map<CredentialKey, DRepStateRecord> result = new LinkedHashMap<>();
        byte[] seekKey = new byte[]{PREFIX_DREP_STATE};

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(seekKey);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 30 || key[0] != PREFIX_DREP_STATE) break;

                int credType = key[1] & 0xFF;
                String credHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 2, 30));
                DRepStateRecord record = GovernanceCborCodec.decodeDRepState(it.value());
                if (!activeOnly || record.active()) {
                    result.put(new CredentialKey(credType, credHash), record);
                }
                it.next();
            }
        }
        return result;
    }

    public void removeDRepState(int credType, String credHash,
                                WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = drepStateKey(credType, credHash);
        byte[] prev = db.get(cfState, key);
        if (prev != null) {
            batch.delete(cfState, key);
            deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
        }
    }

    public record CredentialKey(int credType, String hash) {}

    // ===== Committee Member operations =====

    public void storeCommitteeMember(int credType, String coldHash, CommitteeMemberRecord record,
                                     WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        storeCommitteeMember(credType, coldHash, record, batch, deltaOps, null);
    }

    /** As {@link #storeDRepState(int, String, DRepStateRecord, WriteBatch, List, BatchStateOverlay)}. */
    public void storeCommitteeMember(int credType, String coldHash, CommitteeMemberRecord record,
                                     WriteBatch batch, List<DeltaOp> deltaOps,
                                     BatchStateOverlay overlay) throws RocksDBException {
        putThrough(committeeMemberKey(credType, coldHash), GovernanceCborCodec.encodeCommitteeMember(record),
                batch, deltaOps, overlay);
    }

    public Optional<CommitteeMemberRecord> getCommitteeMember(int credType, String coldHash) throws RocksDBException {
        return getCommitteeMember(credType, coldHash, null);
    }

    /** As {@link #getDRepState(int, String, BatchStateOverlay)}. */
    public Optional<CommitteeMemberRecord> getCommitteeMember(int credType, String coldHash,
                                                              BatchStateOverlay overlay) throws RocksDBException {
        byte[] val = BatchStateOverlay.readThrough(overlay, db, cfState, committeeMemberKey(credType, coldHash));
        return val != null ? Optional.of(GovernanceCborCodec.decodeCommitteeMember(val)) : Optional.empty();
    }

    /** Iterate all committee members. */
    public Map<CredentialKey, CommitteeMemberRecord> getAllCommitteeMembers() throws RocksDBException {
        Map<CredentialKey, CommitteeMemberRecord> result = new LinkedHashMap<>();
        byte[] seekKey = new byte[]{PREFIX_COMMITTEE_MEMBER};

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(seekKey);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 30 || key[0] != PREFIX_COMMITTEE_MEMBER) break;

                int credType = key[1] & 0xFF;
                String coldHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 2, 30));
                CommitteeMemberRecord record = GovernanceCborCodec.decodeCommitteeMember(it.value());
                result.put(new CredentialKey(credType, coldHash), record);
                it.next();
            }
        }
        return result;
    }

    public void removeCommitteeMember(int credType, String coldHash,
                                      WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = committeeMemberKey(credType, coldHash);
        byte[] prev = db.get(cfState, key);
        if (prev != null) {
            batch.delete(cfState, key);
            deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
        }
    }

    /** Remove all committee members (used by NoConfidence enactment). */
    public void clearAllCommitteeMembers(WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] seekKey = new byte[]{PREFIX_COMMITTEE_MEMBER};
        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(seekKey);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 2 || key[0] != PREFIX_COMMITTEE_MEMBER) break;
                byte[] prev = it.value();
                batch.delete(cfState, key);
                deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
                it.next();
            }
        }
    }

    // ===== Committee Threshold =====

    /**
     * Store the committee quorum threshold as a rational number (numerator/denominator).
     * Updated by UpdateCommittee enactment or from Conway genesis.
     */
    public void storeCommitteeThreshold(BigInteger numerator, BigInteger denominator,
                                        WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = committeeThresholdKey();
        byte[] prev = db.get(cfState, key);
        byte[] val = GovernanceCborCodec.encodeCommitteeThreshold(numerator, denominator);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Optional<GovernanceCborCodec.CommitteeThreshold> getCommitteeThreshold() throws RocksDBException {
        byte[] val = db.get(cfState, committeeThresholdKey());
        return val != null ? Optional.of(GovernanceCborCodec.decodeCommitteeThreshold(val)) : Optional.empty();
    }

    // ===== Committee Presence =====

    public void storeCommitteePresent(boolean present, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = committeePresentKey();
        byte[] prev = db.get(cfState, key);
        batch.put(cfState, key, new byte[]{(byte) (present ? 1 : 0)});
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public boolean isCommitteePresent() throws RocksDBException {
        byte[] val = db.get(cfState, committeePresentKey());
        return val == null || val.length == 0 || val[0] != 0;
    }

    // ===== Constitution =====

    public void storeConstitution(GovernanceCborCodec.ConstitutionRecord rec,
                                  WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = constitutionKey();
        byte[] prev = db.get(cfState, key);
        byte[] val = GovernanceCborCodec.encodeConstitution(rec);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Optional<GovernanceCborCodec.ConstitutionRecord> getConstitution() throws RocksDBException {
        byte[] val = db.get(cfState, constitutionKey());
        return val != null ? Optional.of(GovernanceCborCodec.decodeConstitution(val)) : Optional.empty();
    }

    // ===== Dormant Epochs =====

    public void storeDormantEpochs(Set<Integer> epochs,
                                   WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = dormantEpochsKey();
        byte[] prev = db.get(cfState, key);
        byte[] val = GovernanceCborCodec.encodeDormantEpochs(epochs);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Set<Integer> getDormantEpochs() throws RocksDBException {
        byte[] val = db.get(cfState, dormantEpochsKey());
        return val != null ? GovernanceCborCodec.decodeDormantEpochs(val) : new HashSet<>();
    }

    // ===== Cumulative Dormant Epochs Counter (Haskell flush semantics) =====

    public void storeNumDormantEpochs(int count, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = numDormantEpochsKey();
        byte[] prev = db.get(cfState, key);
        byte[] val = new byte[4];
        ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(count);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public int getNumDormantEpochs() throws RocksDBException {
        byte[] val = db.get(cfState, numDormantEpochsKey());
        return val != null ? ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt() : 0;
    }

    // ===== Era First Epoch (per protocol major version) =====

    public void storeEraFirstEpoch(int protoMajor, int epoch, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = eraFirstEpochKey(protoMajor);
        byte[] prev = db.get(cfState, key);
        byte[] val = new byte[4];
        ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public int getEraFirstEpoch(int protoMajor) throws RocksDBException {
        byte[] val = db.get(cfState, eraFirstEpochKey(protoMajor));
        return val != null ? ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt() : -1;
    }

    /** Convenience method for Conway (protocol major version 9) */
    public int getConwayFirstEpoch() throws RocksDBException {
        return getEraFirstEpoch(9);
    }

    // ===== DRep Distribution Snapshot =====

    public void storeDRepDistEntry(int epoch, int credType, String drepHash, BigInteger stake,
                                   WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = drepDistKey(epoch, credType, drepHash);
        byte[] val = GovernanceCborCodec.encodeDRepDistStake(stake);
        byte[] prev = db.get(cfState, key);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public void storeDRepDistributionSnapshotMarker(int epoch, WriteBatch batch,
                                                     List<DeltaOp> deltaOps) throws RocksDBException {
        storeSnapshotMarker(PREFIX_DREP_DIST_SNAPSHOT, epoch, batch, deltaOps);
    }

    public void storeProposalLifecycleSnapshot(int epoch,
                                                Map<GovActionId, ProposalLifecycleRecord> records,
                                                WriteBatch batch, List<DeltaOp> deltaOps)
            throws RocksDBException {
        storeProposalLifecycleEntries(epoch, records, batch, deltaOps);
        storeSnapshotMarker(PREFIX_PROPOSAL_SNAPSHOT, epoch, batch, deltaOps);
    }

    /**
     * Persist lifecycle entries without publishing snapshot availability. Phase 1
     * uses this for crash-safe terminal transitions; Phase 2 completes the full
     * snapshot and writes the marker.
     */
    public void storeProposalLifecycleEntries(int epoch,
                                               Map<GovActionId, ProposalLifecycleRecord> records,
                                               WriteBatch batch, List<DeltaOp> deltaOps)
            throws RocksDBException {
        for (var entry : records.entrySet()) {
            byte[] key = proposalLifecycleKey(epoch, entry.getKey());
            byte[] prev = db.get(cfState, key);
            batch.put(cfState, key, GovernanceCborCodec.encodeProposalLifecycle(entry.getValue()));
            deltaOps.add(new DeltaOp(OP_PUT, key, prev));
        }
    }

    public Map<GovActionId, ProposalLifecycleRecord> getProposalLifecycleSnapshot(int epoch)
            throws RocksDBException {
        Map<GovActionId, ProposalLifecycleRecord> result = new LinkedHashMap<>();
        byte[] prefix = proposalLifecycleEpochPrefix(epoch);
        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(prefix);
            while (it.isValid() && startsWith(it.key(), prefix)) {
                byte[] key = it.key();
                if (key.length != 39) throw new IllegalStateException("invalid proposal lifecycle key");
                String txHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 5, 37));
                int index = ((key[37] & 0xFF) << 8) | (key[38] & 0xFF);
                result.put(new GovActionId(txHash, index),
                        GovernanceCborCodec.decodeProposalLifecycle(it.value()));
                it.next();
            }
        }
        return result;
    }

    public boolean hasProposalLifecycleSnapshot(int epoch) throws RocksDBException {
        return db.get(cfState, epochSnapshotKey(PREFIX_PROPOSAL_SNAPSHOT, epoch)) != null;
    }

    public boolean hasDRepDistributionSnapshot(int epoch) throws RocksDBException {
        return db.get(cfState, epochSnapshotKey(PREFIX_DREP_DIST_SNAPSHOT, epoch)) != null;
    }

    private void storeSnapshotMarker(byte prefix, int epoch, WriteBatch batch,
                                     List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = epochSnapshotKey(prefix, epoch);
        byte[] prev = db.get(cfState, key);
        batch.put(cfState, key, new byte[]{1});
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Map<CredentialKey, BigInteger> getDRepDistribution(int epoch) throws RocksDBException {
        Map<CredentialKey, BigInteger> result = new LinkedHashMap<>();
        byte[] prefix = drepDistEpochPrefix(epoch);

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seek(prefix);
            while (it.isValid()) {
                byte[] key = it.key();
                if (key.length < 34 || !startsWith(key, prefix)) break;

                int credType = key[5] & 0xFF;
                String hash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 6, 34));
                BigInteger stake = GovernanceCborCodec.decodeDRepDistStake(it.value());
                result.put(new CredentialKey(credType, hash), stake);
                it.next();
            }
        }
        return result;
    }

    public Optional<BigInteger> getDRepDistribution(int epoch, int credType, String drepHash) throws RocksDBException {
        byte[] val = db.get(cfState, drepDistKey(epoch, credType, drepHash));
        return val != null ? Optional.of(GovernanceCborCodec.decodeDRepDistStake(val)) : Optional.empty();
    }

    public Optional<Integer> getLatestDRepDistributionEpoch(int maxEpoch) throws RocksDBException {
        byte[] seekKey = new byte[1 + 4 + 1 + 28];
        seekKey[0] = PREFIX_DREP_DIST;
        ByteBuffer.wrap(seekKey, 1, 4).order(ByteOrder.BIG_ENDIAN).putInt(maxEpoch);
        Arrays.fill(seekKey, 5, seekKey.length, (byte) 0xFF);

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seekForPrev(seekKey);
            if (!it.isValid()) return Optional.empty();

            byte[] key = it.key();
            if (key.length < 5 || key[0] != PREFIX_DREP_DIST) return Optional.empty();
            int epoch = ByteBuffer.wrap(key, 1, 4).order(ByteOrder.BIG_ENDIAN).getInt();
            return epoch <= maxEpoch ? Optional.of(epoch) : Optional.empty();
        }
    }

    // ===== Epoch Donations =====

    public void accumulateDonation(int epoch, BigInteger amount,
                                   WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = epochDonationsKey(epoch);
        byte[] prev = db.get(cfState, key);
        BigInteger current = (prev != null) ? GovernanceCborCodec.decodeDonations(prev) : BigInteger.ZERO;
        BigInteger updated = current.add(amount);
        byte[] val = GovernanceCborCodec.encodeDonations(updated);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public BigInteger getEpochDonations(int epoch) throws RocksDBException {
        byte[] val = db.get(cfState, epochDonationsKey(epoch));
        return val != null ? GovernanceCborCodec.decodeDonations(val) : BigInteger.ZERO;
    }

    // ===== Last Enacted Action =====

    public void storeLastEnactedAction(GovActionType type, String txHash, int govActionIndex,
                                       WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = lastEnactedKey(type);
        byte[] prev = db.get(cfState, key);
        byte[] val = GovernanceCborCodec.encodeLastEnactedAction(txHash, govActionIndex);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public Optional<GovernanceCborCodec.LastEnactedAction> getLastEnactedAction(GovActionType type) throws RocksDBException {
        byte[] val = db.get(cfState, lastEnactedKey(type));
        return val != null ? Optional.of(GovernanceCborCodec.decodeLastEnactedAction(val)) : Optional.empty();
    }

    // ===== Epoch Proposals Flag =====

    public void storeEpochHadActiveProposals(int epoch, boolean hadActive,
                                             WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = epochProposalsFlagKey(epoch);
        byte[] prev = db.get(cfState, key);
        byte[] val = new byte[]{(byte) (hadActive ? 1 : 0)};
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, prev));
    }

    public boolean epochHadActiveProposals(int epoch) throws RocksDBException {
        byte[] val = db.get(cfState, epochProposalsFlagKey(epoch));
        return val != null && val[0] == 1;
    }

    // ===== Proposal Submission Metadata (permanent, for v9 DRep bonus) =====

    /**
     * Store proposal submission metadata. This is NEVER deleted — needed for v9 DRep bonus
     * calculation even after the proposal is expired/ratified/removed.
     * Key: PREFIX_PROPOSAL_SUBMISSION + slot(8 BE)
     * Value: epoch(4 BE) + govActionLifetime(4 BE)
     */
    public void storeProposalSubmission(long slot, int epoch, int govActionLifetime,
                                        WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = new byte[9];
        key[0] = PREFIX_PROPOSAL_SUBMISSION;
        ByteBuffer.wrap(key, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(slot);
        byte[] val = new byte[8];
        ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(epoch);
        ByteBuffer.wrap(val, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(govActionLifetime);
        batch.put(cfState, key, val);
        deltaOps.add(new DeltaOp(OP_PUT, key, null));
    }

    /**
     * Find the latest proposal submitted at or before the given slot.
     * Scans PREFIX_PROPOSAL_SUBMISSION entries using seekForPrev.
     */
    public DRepExpiryCalculator.ProposalSubmissionInfo findLatestProposalUpToSlot(long maxSlot)
            throws RocksDBException {
        byte[] seekKey = new byte[9];
        seekKey[0] = PREFIX_PROPOSAL_SUBMISSION;
        ByteBuffer.wrap(seekKey, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(maxSlot);

        try (RocksIterator it = db.newIterator(cfState)) {
            it.seekForPrev(seekKey);
            if (it.isValid()) {
                byte[] key = it.key();
                if (key.length == 9 && key[0] == PREFIX_PROPOSAL_SUBMISSION) {
                    long slot = ByteBuffer.wrap(key, 1, 8).order(ByteOrder.BIG_ENDIAN).getLong();
                    byte[] val = it.value();
                    int epoch = ByteBuffer.wrap(val, 0, 4).order(ByteOrder.BIG_ENDIAN).getInt();
                    int lifetime = ByteBuffer.wrap(val, 4, 4).order(ByteOrder.BIG_ENDIAN).getInt();
                    return new DRepExpiryCalculator.ProposalSubmissionInfo(slot, epoch, lifetime);
                }
            }
        }
        return null;
    }

    // ===== Pending Enactments / Drops (Two-Phase Ratify/Enact) =====

    /**
     * Store a GovActionId as pending enactment (ratified at this boundary, to be enacted at next).
     * Key: PREFIX_RATIFIED_IN_EPOCH(1) + txHash(32) + govIdx(2 BE)
     * Value: legacy presence marker or the zero-based Dijkstra ratification order.
     */
    public void storePendingEnactment(GovActionId id, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        storePendingEnactment(id, null, batch, deltaOps);
    }

    public void storePendingEnactment(GovActionId id, Integer order, WriteBatch batch, List<DeltaOp> deltaOps)
            throws RocksDBException {
        byte[] key = pendingKey(PREFIX_RATIFIED_IN_EPOCH, id);
        byte[] value = order == null ? new byte[]{1} : ByteBuffer.allocate(Integer.BYTES).putInt(order).array();
        batch.put(cfState, key, value);
        deltaOps.add(new DeltaOp(OP_PUT, key, null));
    }

    /**
     * Store a GovActionId as pending drop (expired at this boundary, to be removed at next).
     */
    public void storePendingDrop(GovActionId id, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        byte[] key = pendingKey(PREFIX_EXPIRED_IN_EPOCH, id);
        batch.put(cfState, key, new byte[]{1});
        deltaOps.add(new DeltaOp(OP_PUT, key, null));
    }

    /**
     * Get all pending enactments (ratified proposals from previous boundary).
     */
    public List<GovActionId> getPendingEnactments() throws RocksDBException {
        return getPendingIds(PREFIX_RATIFIED_IN_EPOCH);
    }

    /**
     * Get all pending drops (expired proposals from previous boundary).
     */
    public List<GovActionId> getPendingDrops() throws RocksDBException {
        return getPendingIds(PREFIX_EXPIRED_IN_EPOCH);
    }

    public boolean isPendingEnactment(GovActionId id) throws RocksDBException {
        return db.get(cfState, pendingKey(PREFIX_RATIFIED_IN_EPOCH, id)) != null;
    }

    public boolean isPendingDrop(GovActionId id) throws RocksDBException {
        return db.get(cfState, pendingKey(PREFIX_EXPIRED_IN_EPOCH, id)) != null;
    }

    /**
     * Clear all pending enactments and drops (after processing them).
     */
    public void clearPending(WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        clearPendingByPrefix(PREFIX_RATIFIED_IN_EPOCH, batch, deltaOps);
        clearPendingByPrefix(PREFIX_EXPIRED_IN_EPOCH, batch, deltaOps);
    }

    private byte[] pendingKey(byte prefix, GovActionId id) {
        byte[] txHash = com.bloxbean.cardano.yaci.core.util.HexUtil.decodeHexString(id.getTransactionId());
        byte[] key = new byte[1 + txHash.length + 2];
        key[0] = prefix;
        System.arraycopy(txHash, 0, key, 1, txHash.length);
        int govIdx = id.getGov_action_index();
        key[1 + txHash.length] = (byte) (govIdx >> 8);
        key[1 + txHash.length + 1] = (byte) govIdx;
        return key;
    }

    private List<GovActionId> getPendingIds(byte prefix) throws RocksDBException {
        try (var it = db.newIterator(cfState)) {
            return readPendingIds(it, prefix);
        }
    }

    static List<GovActionId> readPendingIds(RocksIterator it, byte prefix) {
        var legacy = new ArrayList<GovActionId>();
        var ordered = new TreeMap<Integer, GovActionId>();
        for (it.seek(new byte[]{prefix}); it.isValid() && it.key()[0] == prefix; it.next()) {
            byte[] key = it.key();
            byte[] value = it.value();
            if (key.length != 35) throw new IllegalStateException("Invalid pending governance action key");
            String txHash = HexUtil.encodeHexString(Arrays.copyOfRange(key, 1, 33));
            var id = new GovActionId(txHash, Short.toUnsignedInt(ByteBuffer.wrap(key, 33, 2).getShort()));
            if (value.length == 1 && value[0] == 1) {
                legacy.add(id);
            } else if (prefix != PREFIX_RATIFIED_IN_EPOCH || value.length != Integer.BYTES
                    || ordered.put(ByteBuffer.wrap(value).getInt(), id) != null) {
                throw new IllegalStateException("Invalid pending governance action order");
            }
        }
        if (ordered.isEmpty()) return legacy;
        if (!legacy.isEmpty() || ordered.firstKey() != 0 || ordered.lastKey() != ordered.size() - 1) {
            throw new IllegalStateException("Incomplete pending enactment order");
        }
        return new ArrayList<>(ordered.values());
    }

    private void clearPendingByPrefix(byte prefix, WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        try (var it = db.newIterator(cfState)) {
            it.seek(new byte[]{prefix});
            while (it.isValid()) {
                byte[] key = it.key();
                if (key[0] != prefix) break;
                byte[] prev = it.value();
                batch.delete(cfState, key);
                deltaOps.add(new DeltaOp(OP_DELETE, key, prev));
                it.next();
            }
        }
    }

    // ===== Utility =====

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

}
