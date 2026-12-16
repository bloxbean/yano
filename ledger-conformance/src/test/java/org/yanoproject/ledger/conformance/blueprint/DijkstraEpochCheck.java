package org.yanoproject.ledger.conformance.blueprint;

import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolKeys;
import org.yanoproject.ledger.rules.view.model.PoolState;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Independent NEWEPOCH projection checks. This does not execute the node's epoch transition. */
final class DijkstraEpochCheck {
    private DijkstraEpochCheck() {}

    private record Epoch(long slot, long number, byte[] previous, byte[] current, BigInteger reserves,
                         BigInteger fees, BigInteger donations, BigInteger reserveDelta, BigInteger feeDelta,
                         Map<PoolId, PoolState> pools) {}

    private record Registration(PoolKeys keys, Long retirement, BigInteger deposit) {}

    static String compare(Map<String, byte[]> fields) {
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
            expected.put(id, new Registration(keys, pool.retiringEpoch(), pool.deposit()));
        });
        var observed = new HashMap<PoolId, Registration>();
        after.pools().forEach((id, pool) -> observed.put(id,
                new Registration(PoolKeys.from(pool, null), pool.retiringEpoch(), pool.deposit())));
        return expected.equals(observed) ? "epoch projection" : "pool keys, deposit or retirement";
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
        r.skip(); // Treasury also depends on governance enactment and unclaimed refunds.
        var reserves = r.readBigInteger();
        r.readArray(3, "LedgerState");
        r.readArray(3, "CertState");
        r.skip(); // voting
        var pools = NewEpochStateDecoder.dijkstraPoolState(r.readRaw());
        r.skip(); // delegation
        r.readArray(6, "UTxOState");
        r.skip();
        r.skip();
        var fees = r.readBigInteger();
        r.skip();
        r.skip();
        var donations = r.readBigInteger();
        r.skip(); // last EB
        r.skip(); // snapshots
        r.skip(); // non-myopic
        if (r.readStrictMaybeHeader() != before) throw new IllegalArgumentException("Unexpected reward update");
        BigInteger reserveDelta = BigInteger.ZERO;
        BigInteger feeDelta = BigInteger.ZERO;
        if (before) {
            r.readArray(2, "PulsingRewUpdate");
            if (r.readInt() != 1) throw new IllegalArgumentException("Incomplete reward update");
            r.readArray(5, "RewardUpdate");
            r.skip();
            // The W49 wire representation negates the reserves and fees deltas.
            reserveDelta = r.readBigInteger();
            r.skip();
            feeDelta = r.readBigInteger();
            r.skip();
        }
        r.skip(); // stashed AVVM
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing NewEpochState data");
        return new Epoch(slot, epoch, previous, current, reserves, fees, donations, reserveDelta, feeDelta, pools);
    }
}
