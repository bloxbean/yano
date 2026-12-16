package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.io.IOException;
import java.util.Set;

import static java.math.BigInteger.*;

public final class LeiosVoteFixture {
    private LeiosVoteFixture() {}

    public static RawBlock read(int n) throws IOException {
        try (var stream = LeiosVoteFixture.class.getResourceAsStream("/dijkstra/musashi-w49/block-" + n + ".cbor")) {
            return RawBlock.of(stream.readAllBytes());
        }
    }

    public static SecretKey secret(int id) {
        var key = new SecretKey();
        byte[] seed = new byte[32];
        seed[0] = (byte) id;
        key.keygen(seed);
        return key;
    }

    public static P1 sign(byte[] message, SecretKey key) {
        return new P1().hash_to(message, "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(key);
    }

    public static Candidate candidate(String id, SecretKey key, SecretKey prover) {
        var vk = key == null ? null : new P2(key);
        var proof = vk == null ? null : new P1().hash_to(vk.compress(),
                "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(prover);
        return new Candidate(id.repeat(28), ONE, new PoolRegistrationData(ZERO, ZERO, ONE, ZERO, ZERO, "",
                Set.of(), null, vk == null ? null : HexUtil.encodeHexString(vk.serialize()),
                proof == null ? null : HexUtil.encodeHexString(proof.serialize()), 5));
    }
}
