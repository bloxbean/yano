package org.yanoproject.api.util;

import com.bloxbean.cardano.client.util.HexUtil;
import supranational.blst.BLST_ERROR;
import supranational.blst.P1_Affine;
import supranational.blst.P2_Affine;

import java.util.Arrays;

/** Genesis-specific Dijkstra rules. All profiles sign the compressed public key. */
public enum DijkstraProfile {
    W49(192, "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"),
    // cardano-crypto-class 2.6.0.0 minSigPoPDST, only for the pinned 11.2 testnet.
    DIJKSTRA_11_2(96, "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"),
    // cardano-ledger #6362 retains the W49 proof format and permits legacy zero withdrawals.
    W51(W49.keyBytes, W49.domain),
    CURRENT(W49.keyBytes, W49.domain);

    /** Node 11.3 and later use definite native keys, the forecast check and legacy zero withdrawals. */
    public boolean supportsNode11_3Rules() {
        return this == W51 || this == CURRENT;
    }

    private final int keyBytes;
    private final String domain;

    DijkstraProfile(int keyBytes, String domain) {
        this.keyBytes = keyBytes;
        this.domain = domain;
    }

    public int keyBytes() {
        return keyBytes;
    }

    public P2_Affine verifyPossession(String publicKey, String possession) {
        if (publicKey == null || possession == null) throw new IllegalArgumentException("Missing BLS key or proof");
        byte[] vk = HexUtil.decodeHexString(publicKey);
        if (vk.length != keyBytes) throw new IllegalArgumentException("Wrong BLS key length");
        byte[] proof = HexUtil.decodeHexString(possession);
        if (proof.length != keyBytes / 2) throw new IllegalArgumentException("Wrong proof length");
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
        boolean compressed = this == DIJKSTRA_11_2;
        if (!Arrays.equals(compressed ? key.compress() : key.serialize(), vk)
                || !Arrays.equals(compressed ? pop.compress() : pop.serialize(), proof)
                || key.is_inf() || !key.in_group() || pop.is_inf() || !pop.in_group()
                || pop.core_verify(key, true, key.compress(), domain) != BLST_ERROR.BLST_SUCCESS)
            throw new IllegalArgumentException("Invalid BLS proof of possession");
        return key;
    }
}
