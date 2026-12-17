package org.yanoproject.ledger.conformance.blueprint;

import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder;
import org.yanoproject.ledger.rules.view.model.AccountState;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.CredentialType;
import org.yanoproject.ledger.rules.view.model.GovActionId;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolKeys;
import org.yanoproject.ledger.rules.view.model.PoolState;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Independent NEWEPOCH projection checks. This does not execute the node's epoch transition. */
final class DijkstraEpochCheck {
    private DijkstraEpochCheck() {}

    private record Epoch(long slot, long number, byte[] previous, byte[] current, BigInteger reserves,
                         BigInteger fees, BigInteger donations, BigInteger reserveDelta, BigInteger feeDelta,
                         Map<PoolId, PoolState> pools, BigInteger treasury, BigInteger deposits,
                         Map<CredentialKey, AccountState> accounts, Map<CredentialKey, BigInteger> instant,
                         Governance governance, Snapshots snapshots, BigInteger treasuryDelta,
                         Map<CredentialKey, BigInteger> rewards, ByteBuffer announcement) {}

    private record Refund(CredentialKey recipient, BigInteger deposit) {}
    private record Enacted(ByteBuffer committee, ByteBuffer constitution, ByteBuffer params, ByteBuffer roots) {}
    private record Governance(Enacted current, ByteBuffer previous, Enacted next, Map<GovActionId, Refund> proposals,
                              Map<CredentialKey, BigInteger> withdrawals) {}
    private record Stake(BigInteger amount, PoolId pool) {}
    private record Snapshots(ByteBuffer mark, ByteBuffer set, ByteBuffer go, long epoch, int size, long age,
                             BigInteger fees) {}

    private static final Pattern KES = Pattern.compile("slotsPerKESPeriod = ([0-9]+).*maxKESEvo = ([0-9]+)");

    private record Registration(PoolKeys keys, Long retirement, BigInteger deposit, List<?> terms) {}

    static String compare(Map<String, byte[]> fields, String globals) {
        var signal = new CborReader(fields.get("signal"));
        long epoch = signal.readUint();
        var before = read(fields.get("before"), true);
        var after = read(fields.get("after"), false);
        if (!signal.atEnd() || epoch != before.number() + 1 || epoch != after.number()
                || after.slot() / 4320 != epoch || after.slot() <= before.slot()) return "epoch signal";
        if (!Arrays.equals(before.current(), after.previous()) || new CborReader(after.current()).readMap() != 0)
            return "block counts";
        if (!Arrays.equals(fields.get("utxo-before"), fields.get("utxo-after"))) return "UTxO changed";
        if (after.donations().signum() != 0) return "donations not cleared";
        if (!before.reserves().subtract(before.reserveDelta()).equals(after.reserves())) return "reserve delta";
        if (!before.fees().subtract(before.feeDelta()).equals(after.fees())) return "fee delta";
        var expected = new HashMap<PoolId, Registration>();
        before.pools().forEach((id, pool) -> {
            if (pool.retiringEpoch() != null && pool.retiringEpoch() == epoch) return;
            var keys = PoolKeys.from(pool, null);
            if (pool.futureParams() != null)
                keys = new PoolKeys(keys.pendingVrf(), keys.pendingBls(), null, null);
            expected.put(id, new Registration(keys, pool.retiringEpoch(), pool.deposit(),
                    FinalStateCheck.poolTerms(pool.futureParams() == null ? pool.params() : pool.futureParams())));
        });
        var observed = new HashMap<PoolId, Registration>();
        after.pools().forEach((id, pool) -> observed.put(id,
                new Registration(PoolKeys.from(pool, null), pool.retiringEpoch(), pool.deposit(),
                        FinalStateCheck.poolTerms(pool.params()))));
        if (!expected.equals(observed)) return "pool keys, terms, deposit or retirement";
        var gov = before.governance();
        var next = after.governance();
        if (!next.current().equals(gov.next()) || !next.previous().equals(gov.current().params()))
            return "governance enactment or previous parameters";
        if (!gov.proposals().entrySet().containsAll(next.proposals().entrySet())) return "unexpected proposal";

        var balances = new HashMap<>(before.accounts());
        var treasury = before.treasury().add(before.treasuryDelta()).add(before.donations());
        var deposits = before.deposits();
        for (var reward : before.rewards().entrySet())
            treasury = treasury.add(credit(balances, reward.getKey(), reward.getValue()));
        for (var pool : before.pools().values()) {
            if (expected.containsKey(pool.id())) continue;
            var params = pool.futureParams() == null ? pool.params() : pool.futureParams();
            treasury = treasury.add(credit(balances, recipient(params.getRewardAccount()), pool.deposit()));
            deposits = deposits.subtract(pool.deposit());
        }
        for (var payment : gov.withdrawals().entrySet()) {
            var amount = payment.getValue();
            treasury = treasury.subtract(amount).add(credit(balances, payment.getKey(), amount));
        }
        for (var proposal : gov.proposals().entrySet()) {
            if (next.proposals().containsKey(proposal.getKey())) continue;
            var refund = proposal.getValue();
            treasury = treasury.add(credit(balances, refund.recipient(), refund.deposit()));
            deposits = deposits.subtract(refund.deposit());
        }
        if (!treasury.equals(after.treasury())) return "treasury after rewards, withdrawals and refunds";
        if (!deposits.equals(after.deposits())) return "deposit pot after refunds";
        for (var entry : balances.entrySet()) {
            var pool = entry.getValue().delegatedPool();
            if (pool != null && !expected.containsKey(pool)) entry.setValue(entry.getValue().withDelegatedPool(null));
        }
        if (!balances.equals(after.accounts())) return "reward distribution or delegation";
        if (!before.announcement().equals(after.announcement())) return "epoch changed EB announcement";
        if (!before.instant().equals(after.instant())) return "UTxO stake changed";
        return snapshots(before, after, globals);
    }

    // Unclaimed rewards and refunds are paid to treasury. An unclaimed withdrawal stays there.
    private static BigInteger credit(Map<CredentialKey, AccountState> accounts, CredentialKey key, BigInteger amount) {
        var account = accounts.get(key);
        if (account == null) return amount;
        accounts.put(key, account.withRewardBalance(account.rewardBalance().add(amount)));
        return BigInteger.ZERO;
    }

    private static CredentialKey recipient(String address) {
        if (address.length() != 58) throw new IllegalArgumentException("Invalid reward address");
        return new CredentialKey(CredentialType.fromTag(HexFormat.fromHexDigits(address, 0, 1) & 1),
                address.substring(2));
    }

    private static String snapshots(Epoch before, Epoch after, String globals) {
        var old = before.snapshots();
        var now = after.snapshots();
        if (!now.set().equals(old.mark()) || !now.go().equals(old.set())) return "set or go rotation";
        var kes = KES.matcher(globals);
        if (!kes.find()) throw new IllegalArgumentException("Missing KES constants");
        long lifetime = Math.multiplyExact(Long.parseLong(kes.group(1)), Long.parseLong(kes.group(2)));
        var params = new CborReader(after.governance().current().params().array());
        params.readArray(54, "W49 parameters");
        for (int i = 0; i < 40; i++) params.skip();
        if (now.epoch() != after.number() || now.size() != params.readInt()
                || now.age() != Math.ceilDiv(lifetime, 4320) + 2 || !now.fees().equals(after.fees()))
            return "mark epoch, committee size, key age or snapshot fees";
        var expected = new HashMap<CredentialKey, Stake>();
        after.accounts().forEach((key, account) -> {
            if (account.delegatedPool() == null) return;
            var stake = account.rewardBalance().add(before.instant().getOrDefault(key, BigInteger.ZERO));
            if (stake.signum() > 0) expected.put(key, new Stake(stake, account.delegatedPool()));
        });
        var mark = new CborReader(now.mark().array());
        mark.readArray(2, "stake snapshot");
        var actual = new HashMap<CredentialKey, Stake>();
        long size = mark.readMap();
        for (long i = 0; mark.hasNext(size, i); i++) {
            var key = NewEpochStateDecoder.credential(mark);
            mark.readArray(2, "stake and delegation");
            actual.put(key, new Stake(mark.readBigInteger(), PoolId.of(mark.readBytes())));
        }
        if (!expected.equals(actual)) return "mark active stake";
        Set<PoolId> pools = new HashSet<>();
        size = mark.readMap();
        for (long i = 0; mark.hasNext(size, i); i++) {
            pools.add(PoolId.of(mark.readBytes()));
            mark.skip();
        }
        return pools.equals(after.pools().keySet()) ? "epoch projection" : "mark pool membership";
    }

    private static Epoch read(byte[] encoded, boolean before) {
        var r = new CborReader(encoded);
        r.readArray(7, "NewEpochState");
        long slot = r.readUint();
        long epoch = r.readUint();
        var previous = r.readRaw();
        var current = r.readRaw();
        r.readArray(4, "EpochState");
        r.readArray(2, "ChainAccountState");
        var treasury = r.readBigInteger();
        var reserves = r.readBigInteger();
        r.readArray(3, "LedgerState");
        r.readArray(3, "CertState");
        r.skip(); // voting
        var pools = NewEpochStateDecoder.dijkstraPoolState(r.readRaw());
        var accounts = NewEpochStateDecoder.dijkstraAccounts(r.readRaw());
        r.readArray(6, "UTxOState");
        r.skip();
        var deposits = r.readBigInteger();
        var fees = r.readBigInteger();
        var governance = governance(r);
        var instant = DijkstraLedgerDecoder.amounts(r);
        var donations = r.readBigInteger();
        var announcement = ByteBuffer.wrap(r.readRaw());
        r.readArray(4, "SnapShots");
        r.readArray(4, "mark");
        var mark = ByteBuffer.wrap(r.readRaw());
        var markEpoch = r.readUint();
        var committeeSize = r.readInt();
        var age = r.readUint();
        r.readArray(2, "set");
        var set = ByteBuffer.wrap(r.readRaw());
        r.skip(); // seated committee
        r.readArray(1, "go");
        var snapshots = new Snapshots(mark, set, ByteBuffer.wrap(r.readRaw()), markEpoch, committeeSize, age,
                r.readBigInteger());
        r.skip(); // non-myopic
        if (r.readStrictMaybeHeader() != before) throw new IllegalArgumentException("Unexpected reward update");
        BigInteger reserveDelta = BigInteger.ZERO;
        BigInteger feeDelta = BigInteger.ZERO;
        BigInteger treasuryDelta = BigInteger.ZERO;
        Map<CredentialKey, BigInteger> rewards = Map.of();
        if (before) {
            r.readArray(2, "PulsingRewUpdate");
            if (r.readInt() != 1) throw new IllegalArgumentException("Incomplete reward update");
            r.readArray(5, "RewardUpdate");
            treasuryDelta = r.readBigInteger();
            // The W49 wire representation negates the reserves and fees deltas.
            reserveDelta = r.readBigInteger();
            rewards = rewards(r);
            feeDelta = r.readBigInteger();
            r.skip();
        }
        r.skip(); // stashed AVVM
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing NewEpochState data");
        return new Epoch(slot, epoch, previous, current, reserves, fees, donations, reserveDelta, feeDelta, pools,
                treasury, deposits, accounts, instant, governance, snapshots, treasuryDelta, rewards, announcement);
    }

    private static Map<CredentialKey, BigInteger> rewards(CborReader r) {
        var result = new HashMap<CredentialKey, BigInteger>();
        long count = r.readMap();
        for (long i = 0; r.hasNext(count, i); i++) {
            var key = NewEpochStateDecoder.credential(r);
            r.readOptionalTag();
            long size = r.readArray();
            for (long j = 0; r.hasNext(size, j); j++) {
                r.readArray(3, "reward");
                r.skip(); // member or leader
                r.skip(); // source pool
                result.merge(key, r.readBigInteger(), BigInteger::add);
            }
        }
        return result;
    }

    private static Governance governance(CborReader r) {
        r.readArray(7, "GovState");
        r.readArray(2, "proposals");
        var roots = ByteBuffer.wrap(r.readRaw());
        var proposals = new HashMap<GovActionId, Refund>();
        long size = r.readArray();
        for (long i = 0; r.hasNext(size, i); i++) {
            r.readArray(7, "action");
            var id = NewEpochStateDecoder.govActionId(r);
            for (int v = 0; v < 3; v++) r.skip();
            r.readArray(4, "procedure");
            var deposit = r.readBigInteger();
            proposals.put(id, new Refund(recipient(r.readBytesHex()), deposit));
            for (int j = 0; j < 4; j++) r.skip(); // action, anchor, proposed and expiry epochs
        }
        var current = new Enacted(ByteBuffer.wrap(r.readRaw()), ByteBuffer.wrap(r.readRaw()),
                ByteBuffer.wrap(r.readRaw()), roots);
        var previous = ByteBuffer.wrap(r.readRaw());
        r.skip(); // future parameters
        r.readArray(2, "DRep pulsing state");
        r.skip(); // distribution
        r.readArray(4, "ratification");
        r.readArray(7, "enactment");
        var committee = ByteBuffer.wrap(r.readRaw());
        var constitution = ByteBuffer.wrap(r.readRaw());
        var params = ByteBuffer.wrap(r.readRaw());
        r.skip(); // previous parameters
        r.skip(); // treasury
        var withdrawals = DijkstraLedgerDecoder.amounts(r);
        var next = new Enacted(committee, constitution, params, ByteBuffer.wrap(r.readRaw()));
        for (int i = 0; i < 3; i++) r.skip(); // enacted, expired, delayed
        return new Governance(current, previous, next, proposals, withdrawals);
    }
}
