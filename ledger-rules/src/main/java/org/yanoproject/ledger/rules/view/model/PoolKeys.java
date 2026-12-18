package org.yanoproject.ledger.rules.view.model;

import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.DijkstraProfile;

/** Keys reserved by one pool. A pending registration never releases the active keys. */
public record PoolKeys(String activeVrf, String activeBls, String pendingVrf, String pendingBls) {
    public PoolKeys {
        activeVrf = HexStrings.normalize(activeVrf, "active VRF", HexStrings.HASH32);
        if (pendingVrf != null) pendingVrf = HexStrings.normalize(pendingVrf, "pending VRF", HexStrings.HASH32);
        if (activeBls != null) activeBls = HexStrings.normalize(activeBls, "active BLS", keyBytes(activeBls));
        if (pendingBls != null) pendingBls = HexStrings.normalize(pendingBls, "pending BLS", keyBytes(pendingBls));
    }

    // The view retains the original bytes. The POOL rule checks the network-specific encoding.
    private static int keyBytes(String key) {
        return key.length() == 2 * DijkstraProfile.DIJKSTRA_11_2.keyBytes()
                ? DijkstraProfile.DIJKSTRA_11_2.keyBytes() : DijkstraProfile.W49.keyBytes();
    }

    public static PoolKeys from(PoolState pool, PoolKeys previous) {
        var future = pool.futureParams();
        if (previous != null && future == null) return previous;
        String active = previous == null ? bls(pool.params()) : previous.activeBls();
        return new PoolKeys(pool.vrfKeyHashHex(), active,
                future == null ? null : HexUtil.encodeHexString(future.getVrfKeyHash()), bls(future));
    }

    private static String bls(PoolRegistration params) {
        return params == null || params.getBlsKey() == null ? null
                : HexUtil.encodeHexString(params.getBlsKey().getPublicKey());
    }

    public boolean holdsVrf(String hash) {
        return hash.equals(activeVrf) || hash.equals(pendingVrf);
    }

    public boolean holdsBls(String key) {
        return key != null && (key.equals(activeBls) || key.equals(pendingBls));
    }
}
