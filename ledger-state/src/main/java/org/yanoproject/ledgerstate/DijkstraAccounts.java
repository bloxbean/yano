package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.AccountBalanceInterval;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import org.yanoproject.api.chain.BlockTransactions;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

/** Read starting balances before any member of the batch mutates state. */
final class DijkstraAccounts {
    private DijkstraAccounts() {}

    record Account(int type, String hash) {
        static Account parse(String address, int network) {
            if (!address.matches("[ef][01][0-9a-f]{56}") || address.charAt(1) - '0' != network)
                throw new IllegalArgumentException("Invalid reward address or network");
            return new Account(address.charAt(0) == 'e' ? 0 : 1, address.substring(2));
        }
    }

    interface Balance<E extends Exception> {
        BigInteger get(Account account) throws E;
    }

    static <E extends Exception> void check(BlockTransactions.Entry effect, int network, boolean legacyParent,
                                             Balance<E> balance) throws E {
        if (effect.first()) {
            Map<String, BigInteger> withdrawals = new HashMap<>();
            var children = effect.parent().getSubTransactions();
            if (children != null) for (var child : children) {
                starting(child.getBody(), network, balance, withdrawals, true);
            }
            // Dijkstra/Rules/Entities.hs (df89a076), validateWithdrawalsAgainstOriginalAccounts.
            // LEDGER already checked a legacy parent against the balance after its children.
            starting(effect.parent(), network, balance, withdrawals, !legacyParent);
            for (var entry : withdrawals.entrySet()) {
                var original = balance.get(Account.parse(entry.getKey(), network));
                if (original == null || original.compareTo(entry.getValue()) < 0)
                    throw new IllegalArgumentException("Batch withdrawal exceeds starting balance");
            }
        }
        intervals(effect.body().getAccountBalanceIntervals(), network, balance);
    }

    private static <E extends Exception> void starting(TransactionBody body, int network,
            Balance<E> balance, Map<String, BigInteger> total, boolean includeWithdrawals) throws E {
        intervals(body.getStartingAccountBalanceIntervals(), network, balance);
        if (includeWithdrawals && body.getWithdrawals() != null) body.getWithdrawals().forEach((address, amount) -> {
            if (amount.signum() < 0) throw new IllegalArgumentException("Negative withdrawal");
            total.merge(address, amount, BigInteger::add);
        });
    }

    private static <E extends Exception> void intervals(Map<String, AccountBalanceInterval> intervals,
            int network, Balance<E> balance) throws E {
        if (intervals == null) return;
        for (var entry : intervals.entrySet()) {
            var value = balance.get(Account.parse(entry.getKey(), network));
            var interval = entry.getValue();
            var exact = interval.getExact();
            var lo = interval.getInclusiveLower();
            var hi = interval.getExclusiveUpper();
            if (value == null || (exact == null && lo == null && hi == null)
                    || (exact != null && (!exact.equals(value) || lo != null || hi != null))
                    || (lo != null && value.compareTo(lo) < 0) || (hi != null && value.compareTo(hi) >= 0))
                throw new IllegalArgumentException("Account missing or balance outside requested interval");
        }
    }

    static BigInteger update(BigInteger reward, BigInteger amount, boolean debit) {
        if (reward == null || amount.signum() < 0 || (debit && reward.compareTo(amount) < 0))
            throw new IllegalArgumentException("Unregistered account or invalid reward amount");
        var result = debit ? reward.subtract(amount) : reward.add(amount);
        if (result.bitLength() > 64) throw new IllegalArgumentException("Reward balance overflow");
        return result;
    }
}
