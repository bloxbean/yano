package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import supranational.blst.BLST_ERROR;
import supranational.blst.P1_Affine;
import supranational.blst.P2;
import supranational.blst.P2_Affine;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.LongToIntFunction;

/** Musashi w49. Ledger 7e72138b and cardano-base 3446787a, Cardano.Crypto.Leios.
 * Stake includes all active pools, even if they cannot sign or fall outside the committee. */
public final class LeiosCommittee {
    private static final String SIGN = "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_";
    private static final String PROOF = "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_";

    private record Seat(BigInteger stake, P2_Affine key) {}

    private final int epoch;
    private final List<Seat> seats;
    private final BigInteger total;

    public LeiosCommittee(LeiosStakeSnapshot snapshot) {
        this(snapshot.votingEpoch(), snapshot.maxKeyAge(), snapshot.committeeSize(), snapshot.pools());
    }

    LeiosCommittee(int epoch, int maxKeyAge, int size, List<Candidate> active) {
        if (size < 0 || size > 65535 || maxKeyAge < 0 || epoch < 0)
            throw new IllegalArgumentException("Malformed committee");
        this.epoch = epoch;
        var pools = new HashSet<String>();
        var keys = new HashSet<String>();
        var sum = BigInteger.ZERO;
        for (var pool : active) {
            if (!pool.poolId().matches("[0-9a-f]{56}") || !pools.add(pool.poolId()) || pool.stake().signum() < 0)
                throw new IllegalArgumentException("Invalid or duplicate pool");
            var key = pool.registration().blsPublicKey();
            if (key != null && !keys.add(HexUtil.encodeHexString(HexUtil.decodeHexString(key))))
                throw new IllegalArgumentException("Duplicate BLS ownership");
            sum = sum.add(pool.stake());
        }
        total = sum;
        seats = active.stream().sorted(Comparator.comparing(Candidate::stake).reversed()
                .thenComparing(Candidate::poolId)).limit(size)
                .map(pool -> new Seat(pool.stake(), votingKey(pool.registration(), epoch, maxKeyAge))).toList();
    }

    private static P2_Affine votingKey(PoolRegistrationData pool, int epoch, int maxAge) {
        if (pool.blsPublicKey() == null) return null;
        var since = pool.blsRegisteredIn();
        if (since == null || since < 0 || since > epoch) throw new IllegalArgumentException("Invalid key epoch");
        if (epoch - since >= maxAge) return null;
        byte[] vk = HexUtil.decodeHexString(pool.blsPublicKey());
        if (vk.length != 192 || pool.blsProof() == null) throw new IllegalArgumentException("Missing w49 key or proof");
        byte[] proof = HexUtil.decodeHexString(pool.blsProof());
        if (proof.length != 96) throw new IllegalArgumentException("Wrong proof length");
        var key = new P2_Affine(vk);
        var pop = new P1_Affine(proof);
        if (!Arrays.equals(key.serialize(), vk) || !Arrays.equals(pop.serialize(), proof)
                || key.is_inf() || !key.in_group() || pop.is_inf() || !pop.in_group()
                || pop.core_verify(key, true, key.compress(), PROOF) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid BLS proof of possession");
        return key;
    }

    public void verify(RawBlock parent, RawBlock child, ProtocolParamUpdate params,
                       long slotMs, LongToIntFunction epochAt) {
        var announcing = DijkstraBody.read(parent).header();
        var certifying = DijkstraBody.read(child).header();
        if (announcing.ebReferencesAnnouncement().isEmpty()
                || !Arrays.equals(announcing.hash(), certifying.prevHash().orElseThrow())
                || certifying.blockNumber() != announcing.blockNumber() + 1)
            throw new IllegalArgumentException("Wrong announcing block");
        if (epochAt.applyAsInt(announcing.slot()) != epoch || epochAt.applyAsInt(certifying.slot()) != epoch)
            throw new IllegalArgumentException("Announcement and certificate must share the committee epoch");
        checkTiming(announcing.slot(), certifying.slot(), params, slotMs);
        var cert = child.leiosCertificate().orElseThrow();
        verifySigners(cert.signers(), cert.signature(), announcing.hash(), params);
    }

    static void checkTiming(long announcement, long current, ProtocolParamUpdate params, long slotMs) {
        long a = params.getLeiosAnnouncementPeriodLength();
        long v = params.getLeiosVotePeriodLength();
        long d = params.getLeiosDiffusionPeriodLength();
        if (slotMs <= 0 || a < 0 || v < 0 || d < 0) throw new IllegalArgumentException("Invalid Leios periods");
        long delay = Math.addExact(Math.multiplyExact(3, a), Math.addExact(v, d));
        if (current <= announcement || current < Math.addExact(announcement, Math.ceilDiv(delay, slotMs)))
            throw new IllegalArgumentException("Leios certificate too early");
    }

    void verifySigners(byte[] bits, byte[] signature, byte[] message, ProtocolParamUpdate params) {
        if (bits.length != (seats.size() + 7) / 8) throw new IllegalArgumentException("Malformed signer bitmap");
        var weight = BigInteger.ZERO;
        P2 aggregate = null;
        for (int i = 0; i < seats.size(); i++) {
            if ((bits[i / 8] & (0x80 >>> (i % 8))) == 0) continue;
            var seat = seats.get(i);
            if (seat.key() == null) throw new IllegalArgumentException("Signer without key");
            weight = weight.add(seat.stake());
            aggregate = aggregate == null ? new P2(seat.key()) : aggregate.add(seat.key());
        }
        var q = params.getLeiosQuorumStakeThreshold();
        if (q.getDenominator().signum() <= 0 || q.getNumerator().signum() < 0
                || total.signum() <= 0 || weight.multiply(q.getDenominator()).compareTo(total.multiply(q.getNumerator())) < 0)
            throw new IllegalArgumentException("Insufficient quorum weight");
        if (aggregate == null || aggregate.is_inf() || signature.length != 48 || message.length != 32)
            throw new IllegalArgumentException("Invalid aggregate or signature");
        var sig = new P1_Affine(signature);
        if (sig.is_inf() || !sig.in_group() || !Arrays.equals(sig.compress(), signature)
                || sig.core_verify(aggregate.to_affine(), true, message, SIGN) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid Leios signature");
    }
}
