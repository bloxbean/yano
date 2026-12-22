package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawAccountBalanceInterval;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.governance.VotingProcedures;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.DijkstraProfile;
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
import java.util.TreeMap;

/** Original accounts cap withdrawals. Current accounts reflect all earlier members in ledger order. */
final class DijkstraEntities implements CertificateContext {
    private final ValidationEnv env;
    private final ProtocolParams params;
    private final int network;
    private final Map<CredentialKey, BigInteger> withdrawn = new HashMap<>();
    private IntraTxFold fold;
    private final Map<String, String> excess = new TreeMap<>();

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
        if (!body.withdrawals().isEmpty() || !body.directDeposits().isEmpty()) {
            checkNetworks(body, child, failures);
        }
        intervals(body.accountBalanceIntervals(), fold.current(), child, false, failures);
        if (!child) intervals(body.startingAccountBalanceIntervals(), fold.preState(), false, true, failures);
        if (body.proposalProcedures().isPresent() || body.votingProcedures().isPresent()) {
            fold = fold.step(TxEffectsDeriver.drepActivityChanges(fold.current(), body.proposalProcedures().isPresent(),
                    body.votingProcedures().map(VotingProcedures::from).orElse(null), params, env));
        }
        if (!body.withdrawals().isEmpty() || (!child && !excess.isEmpty())) {
            withdrawals(body, child, legacy, failures);
        }

        var certs = body.certificates();
        for (int i = 0; i < certs.size(); i++) {
            var raw = RawCertificate.accepted(certs.get(i), i);
            try {
                var certificate = Certificate.from(certs.get(i));
                var subject = CertSubject.of(this, raw, certificate);
                int prior = failures.size();
                DijkstraCertificates.check(subject, child, failures);
                if (failures.size() == prior) CertState.advance(this, certificate, true, Era.Dijkstra);
            } catch (CborDeserializationException e) {
                throw new TxDecodingException("Invalid Dijkstra certificate " + i, e);
            }
        }
        if (body.directDeposits().isEmpty()) return;
        var depositsMissing = new TreeMap<String, String>();
        for (var deposit : body.directDeposits()) {
            var key = CertsRule.accountCredential(deposit.rewardAccount());
            if (wrongNetwork(deposit.rewardAccount()) || fold.current().account(key).orElseThrowUnavailable().isEmpty()) {
                depositsMissing.put(HexUtil.encodeHexString(deposit.rewardAccount()), "Coin " + deposit.coin());
                continue;
            }
            fold = fold.step(List.of(new AccountBalanceDelta(key, deposit.coin())));
        }
        report(child, "DirectDepositAccountsMissing", depositsMissing, failures);
    }

    private void checkNetworks(RawTxBody body, boolean child, List<LedgerFailure> failures) {
        var wrong = new TreeMap<String, String>();
        for (var item : body.withdrawals()) {
            if (wrongNetwork(item.rewardAccount())) wrong.put(HexUtil.encodeHexString(item.rewardAccount()), "");
        }
        report(child, "WithdrawalAddressesWithWrongNetwork", wrong, failures);
        wrong.clear();
        for (var item : body.directDeposits()) {
            if (wrongNetwork(item.rewardAccount())) wrong.put(HexUtil.encodeHexString(item.rewardAccount()), "");
        }
        report(child, "DirectDepositAddressesWithWrongNetwork", wrong, failures);
    }

    private void withdrawals(RawTxBody body, boolean child, boolean legacy, List<LedgerFailure> failures) {
        var originalMissing = new TreeMap<String, String>();
        var currentMissing = new TreeMap<String, String>();
        var amountMismatch = new TreeMap<String, String>();
        // cardano-ledger df89a0763f, nonZeroWithdrawalsThatDoNotDrainAccounts.
        boolean allowZero = env.dijkstraProfile() == DijkstraProfile.CURRENT;
        boolean legacyParent = legacy && !child;
        for (var item : body.withdrawals()) {
            byte[] address = item.rewardAccount();
            var key = CertsRule.accountCredential(address);
            var current = fold.current().account(key).orElseThrowUnavailable();
            if (!legacyParent) {
                var original = fold.preState().account(key).orElseThrowUnavailable();
                if (wrongNetwork(address) || original.isEmpty()) {
                    originalMissing.put(HexUtil.encodeHexString(address), "Coin " + item.coin());
                } else if (withdrawn.merge(key, item.coin(), BigInteger::add).compareTo(original.get().rewardBalance()) > 0) {
                    excess.put(HexUtil.encodeHexString(address),
                            "Coin " + withdrawn.get(key) + " exceeds Coin " + original.get().rewardBalance());
                    continue;
                }
            }
            if (wrongNetwork(address) || current.isEmpty()) {
                currentMissing.put(HexUtil.encodeHexString(address), "Coin " + item.coin());
            } else if (legacyParent && (!allowZero || item.coin().signum() != 0)
                    && !item.coin().equals(current.get().rewardBalance())) {
                amountMismatch.put(HexUtil.encodeHexString(address),
                        "Coin " + item.coin() + " expected Coin " + current.get().rewardBalance());
            } else {
                fold = fold.step(List.of(new AccountBalanceDelta(key, item.coin().negate())));
            }
        }
        report(child, "WithdrawalAccountsMissingFromOriginal", originalMissing, failures);
        // ENTITIES aggregates all child withdrawals once, then checks current balances only on success.
        if (!child) report(false, "WithdrawalAmountsExceedingOriginalBalance", excess, failures);
        if (child || failures.isEmpty()) {
            report(child, "WithdrawalAccountsMissing", currentMissing, failures);
            report(child, allowZero ? "WithdrawalPositiveNonDrainingAmountsInLegacyMode"
                    : "WithdrawalAmountsInexactInLegacyMode", amountMismatch, failures);
        }
    }

    private void intervals(List<RawAccountBalanceInterval> intervals, LedgerView state,
                                    boolean child, boolean starting, List<LedgerFailure> failures) {
        if (intervals.isEmpty()) return;
        String suffix = starting ? "StartingAccountBalanceIntervals" : "AccountBalanceIntervals";
        var wrong = new TreeMap<String, String>();
        var missing = new TreeMap<String, String>();
        var outside = new TreeMap<String, String>();
        for (var interval : intervals) {
            var address = HexUtil.encodeHexString(interval.rewardAccount());
            if (wrongNetwork(interval.rewardAccount())) {
                wrong.put(address, "");
                continue;
            }
            var account = state.account(CertsRule.accountCredential(interval.rewardAccount())).orElseThrowUnavailable();
            if (account.isEmpty()) {
                missing.put(address, bounds(interval));
                continue;
            }
            var balance = account.get().rewardBalance();
            if ((interval.exact() != null && !interval.exact().equals(balance))
                    || (interval.lower() != null && interval.lower().compareTo(balance) > 0)
                    || (interval.upper() != null && interval.upper().compareTo(balance) <= 0))
                outside.put(address, "Coin " + balance + " outside " + bounds(interval));
        }
        report(child, "WrongNetworkIn" + suffix, wrong, failures);
        report(child, "MissingAccountsIn" + suffix, missing, failures);
        report(child, "BalancesOutside" + suffix, outside, failures);
    }

    private static String bounds(RawAccountBalanceInterval interval) {
        if (interval.exact() != null) return "exact Coin " + interval.exact();
        return (interval.lower() == null ? "" : "from Coin " + interval.lower())
                + (interval.upper() == null ? "" : " until Coin " + interval.upper());
    }

    private boolean wrongNetwork(byte[] address) {
        return (address[0] & 15) != network;
    }

    private static void report(boolean child, String name, Map<String, String> accounts, List<LedgerFailure> failures) {
        if (accounts.isEmpty()) return;
        failures.add(new LedgerFailure(child ? LedgerRuleName.SUBENTITIES : LedgerRuleName.ENTITIES,
                child ? "Sub" + name : name, LedgerFailure.Phase.PHASE_1, accounts.toString()));
    }
}
