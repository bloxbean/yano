package org.yanoproject.ledgerstate.governance.model;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import com.bloxbean.cardano.yaci.core.model.governance.actions.GovAction;

import org.yanoproject.api.governance.GovernanceAnchor;

import java.math.BigInteger;

/**
 * Stored governance action proposal state in RocksDB (prefix 0x60).
 * <p>
 * The {@code govAction} field holds the fully parsed governance action object
 * (e.g., {@code TreasuryWithdrawalsAction}, {@code ParameterChangeAction}).
 * Core models are already parsed by yaci's CBOR deserializer — no additional parsing needed.
 *
 * @param deposit           Proposal deposit amount (lovelace)
 * @param returnAddress     Reward account hex for deposit refund
 * @param proposedInEpoch   Epoch when the proposal was submitted
 * @param expiresAfterEpoch Epoch after which the proposal expires (proposedInEpoch + govActionLifetime)
 * @param actionType        Type of governance action
 * @param prevActionTxHash  Previous action tx hash in the chain (null if none)
 * @param prevActionIndex   Previous action index (null if none)
 * @param govAction         The parsed governance action (concrete type per actionType)
 * @param proposalSlot      Slot when the proposal was submitted (for ordering)
 * @param anchor            Proposal metadata for Dijkstra, absent on older records
 * @param effectIndex       Dijkstra block effect index, including sub-transactions
 */
public record GovActionRecord(
        BigInteger deposit,
        String returnAddress,
        int proposedInEpoch,
        int expiresAfterEpoch,
        GovActionType actionType,
        String prevActionTxHash,
        Integer prevActionIndex,
        GovAction govAction,
        long proposalSlot,
        int effectIndex,
        Era sourceEra,
        String originalActionHex,
        GovernanceAnchor anchor
) {
    public GovActionRecord(BigInteger deposit, String returnAddress, int proposedInEpoch, int expiresAfterEpoch,
                           GovActionType actionType, String prevActionTxHash, Integer prevActionIndex,
                           GovAction govAction, long proposalSlot) {
        this(deposit, returnAddress, proposedInEpoch, expiresAfterEpoch, actionType, prevActionTxHash,
                prevActionIndex, govAction, proposalSlot, 0, Era.Conway, null, null);
    }

    public GovActionRecord {
        if (effectIndex < 0 || (sourceEra != Era.Dijkstra && effectIndex != 0)) {
            throw new IllegalArgumentException("Invalid governance effect index");
        }
        if (sourceEra != Era.Conway && sourceEra != Era.Dijkstra) {
            throw new IllegalArgumentException("Unsupported governance source era " + sourceEra);
        }
        if (sourceEra == Era.Dijkstra && (originalActionHex == null || govAction == null)) {
            throw new IllegalArgumentException("Missing Dijkstra governance action");
        }
        if (govAction != null && govAction.getType() != actionType) {
            throw new IllegalArgumentException("Stored governance action type mismatch");
        }
    }
}
