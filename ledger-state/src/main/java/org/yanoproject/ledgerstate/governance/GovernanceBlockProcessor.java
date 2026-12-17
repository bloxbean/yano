package org.yanoproject.ledgerstate.governance;

import org.yanoproject.api.chain.BlockTransactions;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawProposal;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.certs.*;
import com.bloxbean.cardano.yaci.core.model.governance.*;
import com.bloxbean.cardano.yaci.core.model.governance.actions.*;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.governance.GovernanceAnchor;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.BatchStateOverlay;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.DeltaOp;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;
import org.yanoproject.ledgerstate.governance.model.DRepStateRecord;
import org.yanoproject.ledgerstate.governance.model.GovActionRecord;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.util.*;

/**
 * Processes governance-relevant data from blocks: proposals, votes, DRep certs,
 * committee certs, and donations. Called from DefaultAccountStateStore.applyBlock().
 */
public class GovernanceBlockProcessor {
    private static final Logger log = LoggerFactory.getLogger(GovernanceBlockProcessor.class);

    private final GovernanceStateStore governanceStore;

    /** Get current consecutive dormant epoch count for v10 DRep registration */
    private int getDormantCount() {
        try {
            return governanceStore.getDormantEpochs().size();
        } catch (Exception e) {
            throw new RuntimeException("Failed to read dormant governance epochs", e);
        }
    }
    private final EpochParamProvider paramProvider;

    public GovernanceBlockProcessor(GovernanceStateStore governanceStore, EpochParamProvider paramProvider) {
        this.governanceStore = governanceStore;
        this.paramProvider = paramProvider;
    }

    public GovernanceStateStore getGovernanceStore() {
        return governanceStore;
    }

    /**
     * Refresh the backing governance store after snapshot restore.
     */
    public void reinitialize(org.rocksdb.RocksDB db, org.rocksdb.ColumnFamilyHandle cfState) {
        governanceStore.reinitialize(db, cfState);
    }

    /**
     * Process a block for governance-relevant data: proposals and donations.
     * Votes are handled per transaction via {@link #processVotes}, and DRep and committee certs via the
     * processDRep* and processCommittee* methods, all called from DefaultAccountStateStore.applyBlock().
     */
    public void processBlock(Block block, long slot, int currentEpoch,
                             WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        // Accumulate donations across all txs in the block first, then write once.
        // This avoids WriteBatch visibility issues when multiple txs donate in the same block
        // (db.get reads committed state, not in-flight batch).
        BigInteger blockDonations = BigInteger.ZERO;
        Era sourceEra = block.getEra() == com.bloxbean.cardano.yaci.core.model.Era.Dijkstra
                ? Era.Dijkstra : Era.Conway;

        for (var effect : BlockTransactions.effects(block, block.getEra())) {
            if (effect.invalid()) continue;
            TransactionBody tx = effect.body();

            // 1. Process proposal submissions
            processProposals(tx, sourceEra, slot, currentEpoch, effect.effectIndex(), batch, deltaOps);

            // 2. Accumulate donations
            BigInteger donation = tx.getDonation();
            if (donation != null && donation.signum() > 0) {
                blockDonations = blockDonations.add(donation);
            }
        }

        // Write accumulated donations once per block
        if (blockDonations.signum() > 0) {
            governanceStore.accumulateDonation(currentEpoch, blockDonations, batch, deltaOps);
            log.debug("Accumulated block donations {} in epoch {}", blockDonations, currentEpoch);
        }
    }

    // ===== Proposal Processing =====

    private void processProposals(TransactionBody tx, Era sourceEra, long slot, int currentEpoch, int effectIndex,
                                  WriteBatch batch, List<DeltaOp> deltaOps) throws RocksDBException {
        List<ProposalProcedure> proposals = tx.getProposalProcedures();
        if (proposals == null || proposals.isEmpty()) return;

        var originals = proposalBytes(tx);
        if (!originals.isEmpty() && originals.size() != proposals.size()) {
            throw new IllegalArgumentException("Inconsistent proposal count in " + tx.getTxHash());
        }
        int govActionLifetime = paramProvider.getGovActionLifetime(currentEpoch);

        for (int idx = 0; idx < proposals.size(); idx++) {
            ProposalProcedure pp = proposals.get(idx);
            GovAction action = pp.getGovAction();
            if (action == null) continue;

            // Extract prevGovActionId from action types that support it
            String prevTxHash = null;
            Integer prevIndex = null;
            GovActionId prevId = extractPrevGovActionId(action);
            if (prevId != null) {
                prevTxHash = prevId.getTransactionId();
                prevIndex = prevId.getGov_action_index();
            }

            var original = originals.isEmpty() ? null : RawProposal.of(originals.get(idx), sourceEra);
            var metadata = sourceEra == Era.Dijkstra && original != null ? original.anchor() : null;
            GovActionRecord record = new GovActionRecord(
                    pp.getDeposit() != null ? pp.getDeposit() : BigInteger.ZERO,
                    pp.getRewardAccount() != null ? pp.getRewardAccount() : "",
                    currentEpoch,
                    currentEpoch + govActionLifetime,
                    action.getType(),
                    prevTxHash,
                    prevIndex,
                    action, slot, sourceEra == Era.Dijkstra ? effectIndex : 0, sourceEra,
                    original == null ? null : HexUtil.encodeHexString(original.govAction().span().bytes()),
                    metadata == null ? null : new GovernanceAnchor(metadata.url(), HexUtil.encodeHexString(metadata.dataHash()))
            );

            GovActionId id = new GovActionId(tx.getTxHash(), idx);
            governanceStore.storeProposal(id, record, batch, deltaOps);

            // Store permanent proposal submission metadata (for v9 DRep bonus calculation)
            governanceStore.storeProposalSubmission(slot, currentEpoch, govActionLifetime, batch, deltaOps);

            log.info("GOV_PROPOSAL: stored {}/{} type={} epoch={} expiresAfter={}",
                    tx.getTxHash().substring(0, 8), idx, action.getType(),
                    currentEpoch, record.expiresAfterEpoch());
        }
    }

    private static List<CborSpan> proposalBytes(TransactionBody tx) {
        if (tx.getCbor() == null) return List.of();
        var proposals = CborSpan.of(HexUtil.decodeHexString(tx.getCbor())).field(20).orElseThrow();
        return proposals.untagIf(258).items();
    }

    private GovActionId extractPrevGovActionId(GovAction action) {
        return switch (action) {
            case ParameterChangeAction a -> a.getGovActionId();
            case HardForkInitiationAction a -> a.getGovActionId();
            case NoConfidence a -> a.getGovActionId();
            case UpdateCommittee a -> a.getGovActionId();
            case NewConstitution a -> a.getGovActionId();
            default -> null; // TreasuryWithdrawals, InfoAction don't have prevGovActionId
        };
    }

    // ===== Vote Processing + DRep Interaction Tracking (single pass) =====

    /**
     * Store a valid transaction's votes and refresh its voting DReps' expiry. Called before the
     * transaction's certificates, as Haskell refreshes the expiry (Conway/Rules/Certs.hs:240 at PV 9,
     * Ledger.hs:390 from PV 10), with {@code overlay} holding the block's earlier DRep writes.
     */
    public void processVotes(TransactionBody tx, int currentEpoch,
                             WriteBatch batch, List<DeltaOp> deltaOps,
                             BatchStateOverlay overlay) throws RocksDBException {
        VotingProcedures vp = tx.getVotingProcedures();
        if (vp == null || vp.getVoting() == null) return;

        // Track which DReps we've already updated this tx to avoid redundant writes
        Set<String> updatedDReps = new HashSet<>();

        for (var voterEntry : vp.getVoting().entrySet()) {
            Voter voter = voterEntry.getKey();
            Map<GovActionId, VotingProcedure> votes = voterEntry.getValue();

            if (votes == null) continue;

            // Store each vote record
            for (var voteEntry : votes.entrySet()) {
                GovActionId actionId = voteEntry.getKey();
                VotingProcedure procedure = voteEntry.getValue();

                int voteValue = procedure.getVote().ordinal(); // NO=0, YES=1, ABSTAIN=2

                governanceStore.storeVote(
                        actionId.getTransactionId(),
                        actionId.getGov_action_index(),
                        voter.getType().ordinal(),
                        voter.getHash(),
                        voteValue,
                        batch, deltaOps, overlay
                );
            }

            // Track DRep interaction and refresh expiry when voting.
            // Haskell updateVotingDRepExpiries (Certs.hs) runs for ALL Conway versions (V9/V10+).
            // No active() gate — voting revives expired DReps (Haskell Map.adjust on vsDReps).
            VoterType vType = voter.getType();
            if (vType == VoterType.DREP_KEY_HASH || vType == VoterType.DREP_SCRIPT_HASH) {
                int credType = (vType == VoterType.DREP_KEY_HASH) ? 0 : 1;
                String drepKey = credType + ":" + voter.getHash();

                if (!updatedDReps.contains(drepKey)) {
                    updatedDReps.add(drepKey);
                    Optional<DRepStateRecord> existing =
                            governanceStore.getDRepState(credType, voter.getHash(), overlay);
                    if (existing.isPresent()) {
                        DRepStateRecord rec = existing.get();
                        // Tombstone guard: skip deregistered DReps.
                        // Haskell deletes them from vsDReps; Yano keeps tombstone records.
                        if (!rec.deregistered()) {
                            // Refresh expiry on vote — V9 and V10+ both use computeDRepExpiry.
                            // Yano defers the Haskell per-tx dormant flush to epoch boundaries,
                            // so we subtract numDormant here. At buildActiveDRepKeys time,
                            // numDormant is added back: effective = currentEpoch + drepActivity.
                            // Haskell sets expiry directly (no subtraction) because its CERTS
                            // rule already flushed the counter before processing votes.
                            int drepActivity = paramProvider.getDRepActivity(currentEpoch);
                            int numDormant = governanceStore.getNumDormantEpochs();
                            int newExpiry = currentEpoch + drepActivity - numDormant;
                            DRepStateRecord updated = rec
                                    .withLastInteraction(currentEpoch)
                                    .withExpiry(newExpiry, true);
                            governanceStore.storeDRepState(credType, voter.getHash(), updated, batch, deltaOps,
                                    overlay);
                        }
                    }
                }
            }
        }
    }

    // ===== DRep Certificate Processing (called from DefaultAccountStateStore.processCertificate()) =====

    /**
     * Process DRep registration — create governance-specific DRepStateRecord.
     * Called alongside the existing PREFIX_DREP_REG write in DefaultAccountStateStore.
     */
    public void processDRepRegistration(RegDrepCert cert, long slot, int currentEpoch,
                                        WriteBatch batch, List<DeltaOp> deltaOps,
                                        BatchStateOverlay overlay) throws RocksDBException {
        int credType = credTypeFromCert(cert.getDrepCredential());
        String hash = cert.getDrepCredential().getHash();
        BigInteger deposit = cert.getCoin() != null ? cert.getCoin() : BigInteger.ZERO;

        int protocolVersion = paramProvider.getProtocolMajor(currentEpoch);
        int drepActivity = paramProvider.getDRepActivity(currentEpoch);

        // V10+: subtract pending dormant epochs from initial expiry
        int numDormant = (protocolVersion >= 10) ? governanceStore.getNumDormantEpochs() : 0;
        int initialExpiry = currentEpoch + drepActivity - numDormant;

        // Check for previous deregistration (needed for v9 bonus bug)
        Optional<DRepStateRecord> prevState = governanceStore.getDRepState(credType, hash, overlay);
        Long previousDeregSlot = null;
        if (prevState.isPresent()) {
            // Re-registration: the previous state's registered slot serves as the deregistration reference
            // This handles the v9 bug where re-registration after deregistration affects bonus calculation
            previousDeregSlot = prevState.get().previousDeregistrationSlot();
        }

        String anchorUrl = null;
        String anchorHash = null;
        if (cert.getAnchor() != null) {
            anchorUrl = cert.getAnchor().getAnchor_url();
            anchorHash = cert.getAnchor().getAnchor_data_hash();
        }

        DRepStateRecord record = new DRepStateRecord(
                deposit,
                anchorUrl,
                anchorHash,
                currentEpoch,
                null, // lastInteractionEpoch — none yet
                initialExpiry,
                true,
                slot,
                protocolVersion,
                previousDeregSlot,
                false
        );

        governanceStore.storeDRepState(credType, hash, record, batch, deltaOps, overlay);
        log.debug("DRep registered: credType={} hash={} epoch={} protocolVer={} initialExpiry={}",
                credType, hash.substring(0, Math.min(8, hash.length())), currentEpoch, protocolVersion, initialExpiry);
    }

    /**
     * Process DRep deregistration — record the deregistration slot for v9 bug tracking,
     * then remove the governance DRep state.
     */
    public void processDRepDeregistration(UnregDrepCert cert, long slot, boolean dijkstra,
                                          WriteBatch batch, List<DeltaOp> deltaOps,
                                          BatchStateOverlay overlay) throws RocksDBException {
        int credType = credTypeFromCert(cert.getDrepCredential());
        String hash = cert.getDrepCredential().getHash();

        if (dijkstra) {
            var voter = credType == 0 ? VoterType.DREP_KEY_HASH : VoterType.DREP_SCRIPT_HASH;
            governanceStore.removeDRepVotes(voter.ordinal(), hash, batch, deltaOps, overlay);
        }

        // Store the deregistration slot in case of future re-registration (v9 bug)
        // We store a minimal record with the deregistration slot so that if re-registered,
        // we can track previousDeregistrationSlot. Read through the block overlay: the registration
        // may be earlier in this block (preprod DRep 739701e4…, ADR-056 Phase 7c).
        Optional<DRepStateRecord> existing = governanceStore.getDRepState(credType, hash, overlay);
        if (existing.isPresent()) {
            // Update the record to mark deregistration slot before removing
            DRepStateRecord deregRecord = new DRepStateRecord(
                    existing.get().deposit(),
                    existing.get().anchorUrl(),
                    existing.get().anchorHash(),
                    existing.get().registeredAtEpoch(),
                    existing.get().lastInteractionEpoch(),
                    existing.get().expiryEpoch(),
                    false, // no longer active
                    existing.get().registeredAtSlot(),
                    existing.get().protocolVersionAtRegistration(),
                    slot, // THIS deregistration becomes the previous deregistration for any future re-reg
                    true
            );
            // Keep the record (don't delete) so re-registration can read previousDeregistrationSlot
            governanceStore.storeDRepState(credType, hash, deregRecord, batch, deltaOps, overlay);
        }
    }

    /**
     * Process DRep update — update anchor, track as interaction, and refresh expiry.
     * Haskell GovCert.hs refreshes expiry on ConwayUpdateDRep in all Conway versions.
     */
    public void processDRepUpdate(UpdateDrepCert cert, int currentEpoch,
                                  WriteBatch batch, List<DeltaOp> deltaOps,
                                  BatchStateOverlay overlay) throws RocksDBException {
        int credType = credTypeFromCert(cert.getDrepCredential());
        String hash = cert.getDrepCredential().getHash();

        Optional<DRepStateRecord> existing = governanceStore.getDRepState(credType, hash, overlay);
        if (existing.isPresent()) {
            DRepStateRecord rec = existing.get();
            // Tombstone guard: skip deregistered DReps
            if (rec.deregistered()) {
                return;
            }

            String anchorUrl = null;
            String anchorHash = null;
            if (cert.getAnchor() != null) {
                anchorUrl = cert.getAnchor().getAnchor_url();
                anchorHash = cert.getAnchor().getAnchor_data_hash();
            }

            // Refresh expiry on update.
            // Yano defers the Haskell per-tx dormant flush to epoch boundaries, so we
            // subtract numDormant here. At buildActiveDRepKeys time, numDormant is added
            // back: effective = currentEpoch + drepActivity.
            // Haskell's GovCert.hs sets expiry = currentEpoch + drepActivity directly
            // (no subtraction) because the CERTS rule already flushed before GovCert runs.
            int drepActivity = paramProvider.getDRepActivity(currentEpoch);
            int numDormant = governanceStore.getNumDormantEpochs();
            int newExpiry = currentEpoch + drepActivity - numDormant;
            DRepStateRecord updated = rec
                    .withAnchor(anchorUrl, anchorHash)
                    .withLastInteraction(currentEpoch)
                    .withExpiry(newExpiry, true);
            governanceStore.storeDRepState(credType, hash, updated, batch, deltaOps, overlay);
        }
    }

    // ===== Committee Certificate Processing =====

    /**
     * Process committee hot key authorization — create/update CommitteeMemberRecord.
     * Per Haskell spec, hot key authorizations are stored independently of committee
     * membership. A credential may authorize a hot key before being added to the committee.
     * We always store the hot key so it's available when the member is later enrolled.
     */
    public void processCommitteeHotKeyAuth(AuthCommitteeHotCert cert,
                                           WriteBatch batch, List<DeltaOp> deltaOps,
                                           BatchStateOverlay overlay) throws RocksDBException {
        int coldCt = credTypeFromCert(cert.getCommitteeColdCredential());
        String coldHash = cert.getCommitteeColdCredential().getHash();
        int hotCt = credTypeFromCert(cert.getCommitteeHotCredential());
        String hotHash = cert.getCommitteeHotCredential().getHash();

        Optional<CommitteeMemberRecord> existing = governanceStore.getCommitteeMember(coldCt, coldHash, overlay);
        if (existing.isPresent()) {
            CommitteeMemberRecord updated = existing.get().withHotKey(hotCt, hotHash);
            governanceStore.storeCommitteeMember(coldCt, coldHash, updated, batch, deltaOps, overlay);
        } else {
            // Member not yet in committee — store placeholder with hot key so it's available
            // when UpdateCommittee enactment later adds this member.
            // expiryEpoch=0 ensures this placeholder is never counted as active.
            CommitteeMemberRecord placeholder = new CommitteeMemberRecord(hotCt, hotHash, 0, false);
            governanceStore.storeCommitteeMember(coldCt, coldHash, placeholder, batch, deltaOps, overlay);
            log.debug("Committee hot key auth stored for future member {}:{}",
                    coldCt, coldHash.substring(0, Math.min(8, coldHash.length())));
        }
    }

    /**
     * Process committee resignation.
     */
    public void processCommitteeResignation(ResignCommitteeColdCert cert,
                                            WriteBatch batch, List<DeltaOp> deltaOps,
                                            BatchStateOverlay overlay) throws RocksDBException {
        int coldCt = credTypeFromCert(cert.getCommitteeColdCredential());
        String coldHash = cert.getCommitteeColdCredential().getHash();

        // A potential future member may resign before enrollment (GovCert.hs:197-208); the resignation
        // is stored like a hot-key placeholder (expiryEpoch 0) and kept by the enactment.
        CommitteeMemberRecord resigned = governanceStore.getCommitteeMember(coldCt, coldHash, overlay)
                .map(CommitteeMemberRecord::asResigned)
                .orElseGet(() -> CommitteeMemberRecord.noHotKey(0).asResigned());
        governanceStore.storeCommitteeMember(coldCt, coldHash, resigned, batch, deltaOps, overlay);
    }

    // ===== Utility =====

    private static int credTypeFromCert(com.bloxbean.cardano.yaci.core.model.Credential cred) {
        return cred.getType() == com.bloxbean.cardano.yaci.core.model.certs.StakeCredType.ADDR_KEYHASH ? 0 : 1;
    }
}
