package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.GovActionKind;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Dijkstra UTXOW and SUBUTXOW use the original UTxO and the parent's phase-2 flag. */
record DijkstraWitnessNeeds(Set<String> keys, Set<String> scripts) {
    static DijkstraWitnessNeeds resolve(RawTxBody body, Map<TxInRef, UtxoEntry> inputs, LedgerView view, boolean valid) {
        var keys = new TreeSet<String>();
        var scripts = new TreeSet<String>();
        for (var input : body.inputs()) {
            var entry = inputs.get(TxInRef.from(input));
            WitnessNeeds.paymentKeyHash(entry).ifPresentOrElse(keys::add,
                    () -> WitnessNeeds.paymentScriptHash(entry).ifPresent(scripts::add));
        }
        for (var input : body.collateral().orElse(List.of())) {
            WitnessNeeds.paymentKeyHash(inputs.get(TxInRef.from(input))).ifPresent(keys::add);
        }
        for (var policy : body.mint()) scripts.add(HexUtil.encodeHexString(policy.policyId()));
        for (var proposal : body.proposalProcedures().orElse(List.of())) {
            var action = proposal.govAction();
            if (action.kind() == GovActionKind.PARAMETER_CHANGE || action.kind() == GovActionKind.TREASURY_WITHDRAWALS)
                action.policyHash().map(HexUtil::encodeHexString).ifPresent(scripts::add);
        }
        for (var guard : body.guards().orElse(List.of())) {
            var target = guard.isScript() ? scripts : keys;
            target.add(HexUtil.encodeHexString(guard.hash()));
        }
        for (var withdrawal : body.withdrawals()) {
            byte[] account = withdrawal.rewardAccount();
            var target = (account[0] & 0x10) == 0 ? keys : scripts;
            target.add(WitnessNeeds.rewardCredentialHash(account));
        }
        body.votingProcedures().ifPresent(procedures -> {
            for (var votes : procedures.voters()) {
                var voter = votes.voter();
                switch (voter.kind()) {
                    case COMMITTEE_HOT_KEY_HASH, DREP_KEY_HASH, STAKING_POOL_KEY_HASH ->
                            keys.add(HexUtil.encodeHexString(voter.hash()));
                    case COMMITTEE_HOT_SCRIPT_HASH, DREP_SCRIPT_HASH ->
                            scripts.add(HexUtil.encodeHexString(voter.hash()));
                }
            }
        });
        for (var cert : body.certificates()) {
            if (cert.kind() == CertKind.POOL_REGISTRATION || cert.kind() == CertKind.POOL_RETIREMENT) {
                keys.add(HexUtil.encodeHexString(cert.poolKeyHash()));
                if (valid && cert.kind() == CertKind.POOL_REGISTRATION && !cert.poolOwners().isEmpty()
                        && ownersRequired(cert, view)) {
                    cert.poolOwners().forEach(owner -> keys.add(HexUtil.encodeHexString(owner)));
                }
            } else {
                var target = cert.credential().isScript() ? scripts : keys;
                target.add(HexUtil.encodeHexString(cert.credential().hash()));
            }
        }
        return new DijkstraWitnessNeeds(keys, scripts);
    }

    // Dijkstra/UTxO.hs poolOwnersWitnessRequired compares against the latest signed update.
    private static boolean ownersRequired(RawCertificate cert, LedgerView view) {
        var state = view.pool(PoolId.of(cert.poolKeyHash())).orElseThrowUnavailable();
        if (state.isEmpty()) return true;
        var pool = state.get();
        var latest = pool.futureParams() != null ? pool.futureParams() : pool.params();
        if (latest == null) throw new LedgerStateUnavailableException("Missing parameters for " + pool.id());
        try {
            // Normalize only the freshly decoded registration. The original state is shared.
            var proposed = (PoolRegistration) Certificate.from(cert);
            proposed.setBlsKey(latest.getBlsKey());
            var margin = proposed.getMargin();
            var previous = latest.getMargin();
            if (!margin.getNumerator().multiply(previous.getDenominator())
                    .equals(previous.getNumerator().multiply(margin.getDenominator()))) return true;
            proposed.setMargin(previous);
            // Active stake pool state stores the credential. Pending parameters retain the network too.
            if (pool.futureParams() == null) {
                var account = proposed.getRewardAccount();
                proposed.setRewardAccount(account.substring(0, 1) + latest.getRewardAccount().substring(1, 2)
                        + account.substring(2));
            }
            return !proposed.equals(latest);
        } catch (CborDeserializationException e) {
            throw new TxDecodingException("Invalid Dijkstra pool registration", e);
        }
    }
}
