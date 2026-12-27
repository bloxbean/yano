package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.GovActionKind;
import com.bloxbean.cardano.client.transaction.raw.RawCertificate;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.raw.RawWithdrawal;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.conway.failure.PurposeItem;
import org.yanoproject.ledger.rules.conway.tx.RawVoter;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds.NeededScript;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Dijkstra UTXOW and SUBUTXOW use the original UTxO and the parent's phase-2 flag. */
record DijkstraWitnessNeeds(Set<String> keys, List<NeededScript> purposes) {
    Set<String> scripts() {
        var hashes = new TreeSet<String>();
        for (var purpose : purposes) hashes.add(purpose.hash());
        return hashes;
    }

    static DijkstraWitnessNeeds resolve(RawTxBody body, Map<TxInRef, UtxoEntry> inputs, LedgerView view, boolean valid) {
        var keys = new TreeSet<String>();
        var purposes = new ArrayList<NeededScript>();
        // Index full collections before filtering out keys or native scripts. A hash may serve several purposes.
        var spending = body.inputs().stream().map(TxInRef::from).sorted().toList();
        for (int i = 0; i < spending.size(); i++) {
            var ref = spending.get(i);
            var entry = inputs.get(ref);
            var key = WitnessNeeds.paymentKeyHash(entry);
            if (key.isPresent()) keys.add(key.get());
            else {
                var hash = WitnessNeeds.paymentScriptHash(entry);
                if (hash.isPresent()) purposes.add(new NeededScript(i, new PurposeItem.Spending(ref), hash.get()));
            }
        }
        for (var input : body.collateral().orElse(List.of())) {
            WitnessNeeds.paymentKeyHash(inputs.get(TxInRef.from(input))).ifPresent(keys::add);
        }
        var withdrawals = body.withdrawals().stream().sorted(Comparator.comparing(
                RawWithdrawal::rewardAccount, WitnessNeeds::compareAccounts)).toList();
        for (int i = 0; i < withdrawals.size(); i++) {
            var account = withdrawals.get(i).rewardAccount();
            var hash = WitnessNeeds.rewardCredentialHash(account);
            if ((account[0] & 0x10) == 0) keys.add(hash);
            else purposes.add(new NeededScript(i, new PurposeItem.Rewarding(HexUtil.encodeHexString(account)), hash));
        }
        var certs = body.certificates();
        for (int i = 0; i < certs.size(); i++) {
            var cert = certs.get(i);
            if (cert.kind() == CertKind.POOL_REGISTRATION || cert.kind() == CertKind.POOL_RETIREMENT) {
                keys.add(HexUtil.encodeHexString(cert.poolKeyHash()));
                if (valid && cert.kind() == CertKind.POOL_REGISTRATION && !cert.poolOwners().isEmpty()
                        && ownersRequired(cert, view)) {
                    cert.poolOwners().forEach(owner -> keys.add(HexUtil.encodeHexString(owner)));
                }
            } else {
                var hash = HexUtil.encodeHexString(cert.credential().hash());
                if (cert.credential().isScript())
                    purposes.add(new NeededScript(i, new PurposeItem.Untyped(WitnessNeeds.CERT, cert.kind().name()), hash));
                else keys.add(hash);
            }
        }
        var policies = body.mint().stream().map(policy -> HexUtil.encodeHexString(policy.policyId())).sorted().toList();
        for (int i = 0; i < policies.size(); i++) {
            var hash = policies.get(i);
            purposes.add(new NeededScript(i, new PurposeItem.Minting(hash), hash));
        }
        var voters = body.votingProcedures().stream().flatMap(votes -> votes.voters().stream())
                .map(votes -> RawVoter.of(votes.voter())).sorted().toList();
        for (int i = 0; i < voters.size(); i++) {
            var voter = voters.get(i);
            var hash = HexUtil.encodeHexString(voter.hash());
            if (voter.isScript()) purposes.add(new NeededScript(i, new PurposeItem.Voting(voter), hash));
            else keys.add(hash);
        }
        var proposals = body.proposalProcedures().orElse(List.of());
        for (int i = 0; i < proposals.size(); i++) {
            var action = proposals.get(i).govAction();
            if (action.kind() == GovActionKind.PARAMETER_CHANGE || action.kind() == GovActionKind.TREASURY_WITHDRAWALS) {
                var policy = action.policyHash();
                if (policy.isPresent()) purposes.add(new NeededScript(i, new PurposeItem.Untyped(WitnessNeeds.PROPOSING,
                        action.kind().name()), HexUtil.encodeHexString(policy.get())));
            }
        }
        var guards = body.guards().orElse(List.of());
        for (int i = 0; i < guards.size(); i++) {
            var guard = guards.get(i);
            var hash = HexUtil.encodeHexString(guard.hash());
            if (guard.isScript()) purposes.add(new NeededScript(i, new PurposeItem.Untyped(WitnessNeeds.GUARDING, hash), hash));
            else keys.add(hash);
        }
        return new DijkstraWitnessNeeds(keys, purposes);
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
