package org.yanoproject.api.util;

import com.bloxbean.cardano.client.util.HexUtil;
import supranational.blst.BLST_ERROR;
import supranational.blst.P1_Affine;
import supranational.blst.P2_Affine;

import java.util.Arrays;

/** Dijkstra pool registration proof of possession (cardano-node 12.0.1). */
public final class BlsProof {
    public static final int KEY_BYTES = 192;
    private static final String DOMAIN = "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_";

    private BlsProof() {}

    public static P2_Affine verifyPossession(String publicKey, String possession) {
        if (publicKey == null || possession == null) throw new IllegalArgumentException("Missing BLS key or proof");
        byte[] vk = HexUtil.decodeHexString(publicKey);
        if (vk.length != KEY_BYTES) throw new IllegalArgumentException("Wrong BLS key length");
        byte[] proof = HexUtil.decodeHexString(possession);
        if (proof.length != KEY_BYTES / 2) throw new IllegalArgumentException("Wrong proof length");
        P2_Affine key;
        P1_Affine pop;
        try {
            key = new P2_Affine(vk);
            pop = new P1_Affine(proof);
        } catch (RuntimeException e) {
            // blst-java reports point decoding errors as plain RuntimeException.
            if (e.getMessage() == null || !e.getMessage().startsWith("BLST_ERROR:")) throw e;
            throw new IllegalArgumentException("Invalid BLS point encoding", e);
        }
        if (!Arrays.equals(key.serialize(), vk)
                || !Arrays.equals(pop.serialize(), proof)
                || key.is_inf() || !key.in_group() || pop.is_inf() || !pop.in_group()
                || pop.core_verify(key, true, key.compress(), DOMAIN) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid BLS proof of possession");
        return key;
    }
}
