package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawAccountBalanceInterval;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.governance.VotingProcedures;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.certs.CertState;
import org.yanoproject.ledger.rules.conway.certs.CertificateContext;
import org.yanoproject.ledger.rules.conway.certs.CertSubject;
import org.yanoproject.ledger.rules.conway.certs.CertsRule;
import org.yanoproject.ledger.rules.conway.tx.RawCertificate;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.effects.IntraTxFold;
import org.yanoproject.ledger.rules.effects.LedgerChange.AccountBalanceDelta;
import org.yanoproject.ledger.rules.effects.TxEffectsDeriver;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.CredentialKey;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Original accounts cap withdrawals. Current accounts reflect all earlier members in ledger order. */
final class DijkstraEntities implements CertificateContext {
    private final ValidationEnv env;
    private final ProtocolParams params;
    private final int network;
    private final Map<CredentialKey, BigInteger> withdrawn = new HashMap<>();
    private IntraTxFold fold;

    DijkstraEntities(RawTx parent, ValidationEnv env, LedgerView view, ProtocolParams params) {
        this.env = env;
        this.params = params;
        network = env.networkId() == NetworkId.MAINNET ? 1 : 0;
        fold = IntraTxFold.start(HexUtil.encodeHexString(parent.txId()), view);
    }

    @Override public LedgerView preState() { return fold.preState(); }
    @Override public ValidationEnv env() { return env; }
    @Override public ProtocolParams params() { return params; }
    @Override public IntraTxFold certState() { return fold; }
    @Override public void certState(IntraTxFold advanced) { fold = advanced; }

    LedgerFailure apply(RawTxBody body, boolean child, boolean legacy) {
        for (var item : body.withdrawals()) {
            if (wrongNetwork(item.rewardAccount()))
                return failure(child, "WithdrawalAddressesWithWrongNetwork", item.rewardAccount());
        }
        for (var item : body.directDeposits()) {
            if (wrongNetwork(item.rewardAccount()))
                return failure(child, "DirectDepositAddressesWithWrongNetwork", item.rewardAccount());
        }
        var problem = intervals(body.accountBalanceIntervals(), fold.current(), child, false);
        if (problem == null && !child)
            problem = intervals(body.startingAccountBalanceIntervals(), fold.preState(), false, true);
        if (problem != null) return problem;
        if (body.proposalProcedures().isPresent() || body.votingProcedures().isPresent()) {
            fold = fold.step(TxEffectsDeriver.drepActivityChanges(fold.current(), body.proposalProcedures().isPresent(),
                    body.votingProcedures().map(VotingProcedures::from).orElse(null), params, env));
        }
        for (var item : body.withdrawals()) {
            byte[] address = item.rewardAccount();
            var key = CertsRule.accountCredential(address);
            if (child || !legacy) {
                var original = fold.preState().account(key).orElseThrowUnavailable();
                if (original.isEmpty()) return failure(child, "WithdrawalAccountsMissingFromOriginal", address);
                var total = withdrawn.merge(key, item.coin(), BigInteger::add);
                // The aggregate belongs to ENTITIES even when the offending member is a child.
                if (total.compareTo(original.get().rewardBalance()) > 0)
                    return failure(false, "WithdrawalAmountsExceedingOriginalBalance", address);
            }
            var current = fold.current().account(key).orElseThrowUnavailable();
            if (current.isEmpty()) return failure(child, "WithdrawalAccountsMissing", address);
            if (legacy && !child && !item.coin().equals(current.get().rewardBalance()))
                return failure(false, "WithdrawalAmountsInexactInLegacyMode", address);
            fold = fold.step(List.of(new AccountBalanceDelta(key, item.coin().negate())));
        }

        var certs = body.certificates();
        for (int i = 0; i < certs.size(); i++) {
            var raw = RawCertificate.accepted(certs.get(i), i);
            try {
                var certificate = Certificate.from(certs.get(i));
                var subject = CertSubject.of(this, raw, certificate);
                problem = DijkstraCertificates.check(subject, child);
                if (problem != null) return problem;
                CertState.advance(this, certificate, true);
            } catch (CborDeserializationException e) {
                throw new TxDecodingException("Invalid Dijkstra certificate " + i, e);
            }
        }
        for (var deposit : body.directDeposits()) {
            var key = CertsRule.accountCredential(deposit.rewardAccount());
            if (fold.current().account(key).orElseThrowUnavailable().isEmpty())
                return failure(child, "DirectDepositAccountsMissing", deposit.rewardAccount());
            fold = fold.step(List.of(new AccountBalanceDelta(key, deposit.coin())));
        }
        return null;
    }

    private LedgerFailure intervals(List<RawAccountBalanceInterval> intervals, LedgerView state,
                                    boolean child, boolean starting) {
        String suffix = starting ? "StartingAccountBalanceIntervals" : "AccountBalanceIntervals";
        for (var interval : intervals) {
            if (wrongNetwork(interval.rewardAccount()))
                return failure(child, "WrongNetworkIn" + suffix, interval.rewardAccount());
        }
        LedgerFailure outside = null;
        for (var interval : intervals) {
            var account = state.account(CertsRule.accountCredential(interval.rewardAccount())).orElseThrowUnavailable();
            if (account.isEmpty()) return failure(child, "MissingAccountsIn" + suffix, interval.rewardAccount());
            var balance = account.get().rewardBalance();
            if ((interval.exact() != null && !interval.exact().equals(balance))
                    || (interval.lower() != null && interval.lower().compareTo(balance) > 0)
                    || (interval.upper() != null && interval.upper().compareTo(balance) <= 0))
                outside = failure(child, "BalancesOutside" + suffix, interval.rewardAccount());
        }
        return outside;
    }

    private boolean wrongNetwork(byte[] address) {
        return (address[0] & 15) != network;
    }

    private static LedgerFailure failure(boolean child, String name, byte[] address) {
        return new LedgerFailure(child ? LedgerRuleName.SUBENTITIES : LedgerRuleName.ENTITIES,
                child ? "Sub" + name : name, LedgerFailure.Phase.PHASE_1, HexUtil.encodeHexString(address));
    }
}
