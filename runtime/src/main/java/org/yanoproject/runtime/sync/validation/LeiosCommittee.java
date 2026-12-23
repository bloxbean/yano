package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.transaction.raw.RawLeiosCertificate;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import supranational.blst.BLST_ERROR;
import supranational.blst.P1;
import supranational.blst.P1_Affine;
import supranational.blst.P2;
import supranational.blst.P2_Affine;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.function.LongToIntFunction;
import java.util.stream.Stream;

/** Musashi w49. Ledger 7e72138b and cardano-base 3446787a, Cardano.Crypto.Leios.
 * Stake includes all active pools, even if they cannot sign or fall outside the committee. */
public final class LeiosCommittee {
    public static final String SIGNATURE_DOMAIN = "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_";

    private record Seat(String poolId, BigInteger stake, P2_Affine key) {}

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
        seats = select(active, size)
                .map(pool -> new Seat(pool.poolId(), pool.stake(), votingKey(pool.registration(), epoch, maxKeyAge))).toList();
    }

    static Stream<Candidate> select(List<Candidate> active, int size) {
        return active.stream().sorted(Comparator.comparing(Candidate::stake).reversed()
                .thenComparing(Candidate::poolId)).limit(size);
    }

    private static P2_Affine votingKey(PoolRegistrationData pool, int epoch, int maxAge) {
        if (pool.blsPublicKey() == null) return null;
        var since = pool.blsRegisteredIn();
        if (since == null || since < 0 || since > epoch) throw new IllegalArgumentException("Invalid key epoch");
        if (epoch - since >= maxAge) return null;
        return DijkstraProfile.W49.verifyPossession(pool.blsPublicKey(), pool.blsProof());
    }

    /** Match a local voting key to its eligible seat, including registration age and proof checks. */
    public void requireVoter(int votingEpoch, String poolId, byte[] publicKey) {
        if (votingEpoch != epoch) throw new IllegalArgumentException("Wrong voting epoch");
        if (!eligible(poolId, publicKey)) throw new IllegalArgumentException("Ineligible voting key");
    }

    public boolean eligible(String poolId, byte[] publicKey) {
        return votingPool(publicKey).filter(poolId::equals).isPresent();
    }

    public Optional<String> votingPool(byte[] publicKey) {
        return seats.stream().filter(seat -> seat.key() != null && Arrays.equals(seat.key().serialize(), publicKey))
                .map(Seat::poolId).findFirst();
    }

    public void verify(RawBlock parent, RawBlock child, ProtocolParamUpdate params,
                       long slotMs, LongToIntFunction epochAt) {
        verify(DijkstraBody.read(parent).verifiedHeader(), child, params, slotMs, epochAt);
    }

    /** Verify using the original announcing header retained in a companion after parent-body pruning. */
    public void verify(RawHeader parent, RawBlock child, ProtocolParamUpdate params,
                       long slotMs, LongToIntFunction epochAt) {
        var announcing = DijkstraBody.readHeader(parent.span());
        var certifying = DijkstraBody.read(child).verifiedHeader();
        if (announcing.ebReferencesAnnouncement().isEmpty()
                || !Arrays.equals(announcing.hash(), certifying.prevHash().orElseThrow())
                || certifying.blockNumber() != announcing.blockNumber() + 1)
            throw new IllegalArgumentException("Wrong announcing block");
        checkRound(announcing.slot(), certifying.slot(), params, slotMs, epochAt);
        var cert = child.leiosCertificate().orElseThrow();
        verifySigners(cert.signers(), cert.signature(), announcing.hash(), params);
    }

    /** Vote by registered pool ID. The signed message is always derived from the announcing block. */
    public record Vote(String poolId, byte[] signature) {
        public Vote {
            if (signature.length != 48) throw new IllegalArgumentException("Invalid vote length");
            signature = signature.clone();
        }

        @Override public byte[] signature() { return signature.clone(); }
    }

    /** Consensus 11b9ebb2 Leios.Types.encodeLeiosVote. A seat index is scoped to this committee. */
    public LeiosRawCbor encodeVote(byte[] hash, Vote vote) {
        for (int index = 0; index < seats.size(); index++) {
            var seat = seats.get(index);
            if (!seat.poolId().equals(vote.poolId()) || seat.key() == null) continue;
            verifySignature(vote.signature(), hash, seat.key());
            var fields = new Array();
            fields.add(new ByteString(hash));
            fields.add(new UnsignedInteger(index));
            fields.add(new ByteString(vote.signature()));
            return LeiosRawCbor.of(CborSerializationUtil.serialize(fields));
        }
        throw new IllegalArgumentException("Vote outside committee");
    }

    /** Peer votes are untrusted. Bind each signature to the selected RB and its frozen seat. */
    public Vote decodeVote(byte[] hash, LeiosRawCbor encoded) {
        var fields = CborSpan.of(encoded.getCbor());
        if (hash.length != 32 || fields.majorType() != 4 || fields.size() != 3
                || !Arrays.equals(hash, fields.get(0).byteString()) || fields.get(1).majorType() != 0)
            throw new IllegalArgumentException("Wrong voting point");
        long index = fields.get(1).asLong();
        if (index < 0 || index >= seats.size()) throw new IllegalArgumentException("Invalid voting seat");
        var seat = seats.get((int) index);
        if (seat.key() == null) throw new IllegalArgumentException("Signer without key");
        var vote = new Vote(seat.poolId(), fields.get(2).byteString());
        verifySignature(vote.signature(), hash, seat.key());
        return vote;
    }

    /** Assemble only after validating every vote separately, then apply the follower's quorum and aggregate check. */
    public RawLeiosCertificate certify(RawBlock parent, long slot, List<Vote> votes, ProtocolParamUpdate params,
                                       long slotMs, LongToIntFunction epochAt) {
        var header = DijkstraBody.read(parent).verifiedHeader();
        if (header.ebReferencesAnnouncement().isEmpty()) throw new IllegalArgumentException("No announcement");
        checkRound(header.slot(), slot, params, slotMs, epochAt);
        if (votes.isEmpty() || votes.size() > seats.size()) throw new IllegalArgumentException("Invalid vote count");
        var byPool = new HashMap<String, Vote>();
        for (var vote : votes) {
            if (byPool.put(vote.poolId(), vote) != null) throw new IllegalArgumentException("Duplicate vote");
        }
        byte[] message = header.hash();
        byte[] bits = new byte[(seats.size() + 7) / 8];
        P1 aggregate = null;
        for (int i = 0; i < seats.size(); i++) {
            var seat = seats.get(i);
            var vote = byPool.remove(seat.poolId());
            if (vote == null) continue;
            if (seat.key() == null) throw new IllegalArgumentException("Signer without key");
            var signature = verifySignature(vote.signature(), message, seat.key());
            aggregate = aggregate == null ? new P1(signature) : aggregate.add(signature);
            bits[i / 8] |= (byte) (0x80 >>> (i % 8));
        }
        if (!byPool.isEmpty() || aggregate == null) throw new IllegalArgumentException("Vote outside committee");
        var signature = aggregate.compress();
        verifySigners(bits, signature, message, params);
        return new RawLeiosCertificate(bits, signature);
    }

    void checkRound(long announcement, long current, ProtocolParamUpdate params, long slotMs,
                            LongToIntFunction epochAt) {
        if (epochAt.applyAsInt(announcement) != epoch || epochAt.applyAsInt(current) != epoch)
            throw new IllegalArgumentException("Announcement and certificate must share the committee epoch");
        checkTiming(announcement, current, params, slotMs);
    }

    static void checkTiming(long announcement, long current, ProtocolParamUpdate params, long slotMs) {
        if (current < firstCertificateSlot(announcement, params, slotMs))
            throw new IllegalArgumentException("Leios certificate too early");
    }

    public static long firstCertificateSlot(long announcement, ProtocolParamUpdate params, long slotMs) {
        long a = params.getLeiosAnnouncementPeriodLength();
        long v = params.getLeiosVotePeriodLength();
        long d = params.getLeiosDiffusionPeriodLength();
        if (slotMs <= 0 || a < 0 || v < 0 || d < 0) throw new IllegalArgumentException("Invalid Leios periods");
        long delay = Math.addExact(Math.multiplyExact(3, a), Math.addExact(v, d));
        return Math.addExact(announcement, Math.max(1L, Math.ceilDiv(delay, slotMs)));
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
        if (!quorum(weight, params)) throw new IllegalArgumentException("Insufficient quorum weight");
        if (aggregate == null || aggregate.is_inf() || signature.length != 48 || message.length != 32)
            throw new IllegalArgumentException("Invalid aggregate or signature");
        verifySignature(signature, message, aggregate.to_affine());
    }

    public boolean hasQuorum(Set<String> voters, ProtocolParamUpdate params) {
        var weight = seats.stream().filter(seat -> seat.key() != null && voters.contains(seat.poolId()))
                .map(Seat::stake).reduce(BigInteger.ZERO, BigInteger::add);
        return !voters.isEmpty() && quorum(weight, params);
    }

    private boolean quorum(BigInteger weight, ProtocolParamUpdate params) {
        var q = params.getLeiosQuorumStakeThreshold();
        return q.getDenominator().signum() > 0 && q.getNumerator().signum() >= 0 && total.signum() > 0
                && weight.multiply(q.getDenominator()).compareTo(total.multiply(q.getNumerator())) >= 0;
    }

    private static P1_Affine verifySignature(byte[] signature, byte[] message, P2_Affine key) {
        var sig = new P1_Affine(signature);
        if (sig.is_inf() || !sig.in_group() || !Arrays.equals(sig.compress(), signature)
                || sig.core_verify(key, true, message, SIGNATURE_DOMAIN) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid Leios signature");
        return sig;
    }
}
