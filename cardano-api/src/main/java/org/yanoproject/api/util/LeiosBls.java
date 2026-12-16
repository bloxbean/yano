package org.yanoproject.api.util;

import com.bloxbean.cardano.client.util.HexUtil;
import supranational.blst.BLST_ERROR;
import supranational.blst.P1_Affine;
import supranational.blst.P2_Affine;

import java.util.Arrays;

/** W49 uses uncompressed registration bytes and signs the compressed key. */
public final class LeiosBls {
    private static final String PROOF = "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_";

    private LeiosBls() {}

    public static P2_Affine verifyPossession(String publicKey, String possession) {
        byte[] vk = HexUtil.decodeHexString(publicKey);
        if (vk.length != 192 || possession == null) throw new IllegalArgumentException("Missing w49 key or proof");
        byte[] proof = HexUtil.decodeHexString(possession);
        if (proof.length != 96) throw new IllegalArgumentException("Wrong proof length");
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
        if (!Arrays.equals(key.serialize(), vk) || !Arrays.equals(pop.serialize(), proof)
                || key.is_inf() || !key.in_group() || pop.is_inf() || !pop.in_group()
                || pop.core_verify(key, true, key.compress(), PROOF) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid BLS proof of possession");
        return key;
    }
}
