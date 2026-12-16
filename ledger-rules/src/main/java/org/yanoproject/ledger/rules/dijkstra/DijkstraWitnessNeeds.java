package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.transaction.raw.CertKind;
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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Dijkstra UTXOW and SUBUTXOW use the original UTxO and the parent's phase-2 flag. */
final class DijkstraWitnessNeeds {
    private DijkstraWitnessNeeds() {}

    static Set<String> keys(RawTxBody body, Map<TxInRef, String> paymentKeys, LedgerView view, boolean valid) {
        var needed = new TreeSet<String>();
        Stream.concat(body.inputs().stream(), body.collateral().orElse(List.of()).stream())
                .map(TxInRef::from).map(paymentKeys::get).filter(Objects::nonNull).forEach(needed::add);
        for (var withdrawal : body.withdrawals()) {
            byte[] account = withdrawal.rewardAccount();
            if ((account[0] & 0x10) == 0) needed.add(WitnessNeeds.rewardCredentialHash(account));
        }
        body.votingProcedures().ifPresent(procedures -> {
            for (var votes : procedures.voters()) {
                var voter = votes.voter();
                switch (voter.kind()) {
                    case COMMITTEE_HOT_KEY_HASH, DREP_KEY_HASH, STAKING_POOL_KEY_HASH ->
                            needed.add(HexUtil.encodeHexString(voter.hash()));
                    case COMMITTEE_HOT_SCRIPT_HASH, DREP_SCRIPT_HASH -> { }
                }
            }
        });
        for (var cert : body.certificates()) {
            if (cert.kind() == CertKind.POOL_REGISTRATION || cert.kind() == CertKind.POOL_RETIREMENT) {
                needed.add(HexUtil.encodeHexString(cert.poolKeyHash()));
                if (valid && cert.kind() == CertKind.POOL_REGISTRATION && !cert.poolOwners().isEmpty()
                        && ownersRequired(cert, view)) {
                    cert.poolOwners().forEach(owner -> needed.add(HexUtil.encodeHexString(owner)));
                }
            } else if (!cert.credential().isScript()) {
                needed.add(HexUtil.encodeHexString(cert.credential().hash()));
            }
        }
        return needed;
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
