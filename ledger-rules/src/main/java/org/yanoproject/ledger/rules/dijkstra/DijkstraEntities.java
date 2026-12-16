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
    private LedgerFailure aggregateFailure;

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

    void apply(RawTxBody body, boolean child, boolean legacy, List<LedgerFailure> failures) {
        for (var item : body.withdrawals()) {
            if (wrongNetwork(item.rewardAccount())) {
                failures.add(failure(child, "WithdrawalAddressesWithWrongNetwork", item.rewardAccount()));
                break;
            }
        }
        for (var item : body.directDeposits()) {
            if (wrongNetwork(item.rewardAccount())) {
                failures.add(failure(child, "DirectDepositAddressesWithWrongNetwork", item.rewardAccount()));
                break;
            }
        }
        intervals(body.accountBalanceIntervals(), fold.current(), child, false, failures);
        if (!child) intervals(body.startingAccountBalanceIntervals(), fold.preState(), false, true, failures);
        if (body.proposalProcedures().isPresent() || body.votingProcedures().isPresent()) {
            fold = fold.step(TxEffectsDeriver.drepActivityChanges(fold.current(), body.proposalProcedures().isPresent(),
                    body.votingProcedures().map(VotingProcedures::from).orElse(null), params, env));
        }
        LedgerFailure originalMissing = null;
        LedgerFailure currentMissing = null;
        LedgerFailure amountMismatch = null;
        for (var item : body.withdrawals()) {
            byte[] address = item.rewardAccount();
            var key = CertsRule.accountCredential(address);
            var current = fold.current().account(key).orElseThrowUnavailable();
            if (child || !legacy) {
                var original = fold.preState().account(key).orElseThrowUnavailable();
                if (wrongNetwork(address) || original.isEmpty()) {
                    originalMissing = failure(child, "WithdrawalAccountsMissingFromOriginal", address);
                } else if (withdrawn.merge(key, item.coin(), BigInteger::add).compareTo(original.get().rewardBalance()) > 0) {
                    aggregateFailure = failure(false, "WithdrawalAmountsExceedingOriginalBalance", address);
                    continue;
                }
            }
            if (wrongNetwork(address) || current.isEmpty()) {
                currentMissing = failure(child, "WithdrawalAccountsMissing", address);
            } else if (legacy && !child && !item.coin().equals(current.get().rewardBalance())) {
                amountMismatch = failure(false, "WithdrawalAmountsInexactInLegacyMode", address);
            } else {
                fold = fold.step(List.of(new AccountBalanceDelta(key, item.coin().negate())));
            }
        }
        if (originalMissing != null) failures.add(originalMissing);
        // ENTITIES aggregates all child withdrawals once, then checks current balances only on success.
        if (!child && aggregateFailure != null) failures.add(aggregateFailure);
        if (child || failures.isEmpty()) {
            if (currentMissing != null) failures.add(currentMissing);
            if (amountMismatch != null) failures.add(amountMismatch);
        }

        var certs = body.certificates();
        for (int i = 0; i < certs.size(); i++) {
            var raw = RawCertificate.accepted(certs.get(i), i);
            try {
                var certificate = Certificate.from(certs.get(i));
                var subject = CertSubject.of(this, raw, certificate);
                int prior = failures.size();
                DijkstraCertificates.check(subject, child, failures);
                if (failures.size() == prior) CertState.advance(this, certificate, true);
            } catch (CborDeserializationException e) {
                throw new TxDecodingException("Invalid Dijkstra certificate " + i, e);
            }
        }
        for (var deposit : body.directDeposits()) {
            var key = CertsRule.accountCredential(deposit.rewardAccount());
            if (wrongNetwork(deposit.rewardAccount()) || fold.current().account(key).orElseThrowUnavailable().isEmpty()) {
                failures.add(failure(child, "DirectDepositAccountsMissing", deposit.rewardAccount()));
                break;
            }
            fold = fold.step(List.of(new AccountBalanceDelta(key, deposit.coin())));
        }
    }

    private void intervals(List<RawAccountBalanceInterval> intervals, LedgerView state,
                                    boolean child, boolean starting, List<LedgerFailure> failures) {
        String suffix = starting ? "StartingAccountBalanceIntervals" : "AccountBalanceIntervals";
        for (var interval : intervals) {
            if (wrongNetwork(interval.rewardAccount())) {
                failures.add(failure(child, "WrongNetworkIn" + suffix, interval.rewardAccount()));
                break;
            }
        }
        LedgerFailure missing = null;
        LedgerFailure outside = null;
        for (var interval : intervals) {
            if (wrongNetwork(interval.rewardAccount())) continue;
            var account = state.account(CertsRule.accountCredential(interval.rewardAccount())).orElseThrowUnavailable();
            if (account.isEmpty()) {
                missing = failure(child, "MissingAccountsIn" + suffix, interval.rewardAccount());
                continue;
            }
            var balance = account.get().rewardBalance();
            if ((interval.exact() != null && !interval.exact().equals(balance))
                    || (interval.lower() != null && interval.lower().compareTo(balance) > 0)
                    || (interval.upper() != null && interval.upper().compareTo(balance) <= 0))
                outside = failure(child, "BalancesOutside" + suffix, interval.rewardAccount());
        }
        if (missing != null) failures.add(missing);
        if (outside != null) failures.add(outside);
    }

    private boolean wrongNetwork(byte[] address) {
        return (address[0] & 15) != network;
    }

    private static LedgerFailure failure(boolean child, String name, byte[] address) {
        return new LedgerFailure(child ? LedgerRuleName.SUBENTITIES : LedgerRuleName.ENTITIES,
                child ? "Sub" + name : name, LedgerFailure.Phase.PHASE_1, HexUtil.encodeHexString(address));
    }
}
