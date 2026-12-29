package org.yanoproject.ledger.rules.view.model;

import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.BlsProof;

/** Keys reserved by one pool. A pending registration never releases the active keys. */
public record PoolKeys(String activeVrf, String activeBls, String pendingVrf, String pendingBls) {
    public PoolKeys {
        activeVrf = HexStrings.normalize(activeVrf, "active VRF", HexStrings.HASH32);
        if (pendingVrf != null) pendingVrf = HexStrings.normalize(pendingVrf, "pending VRF", HexStrings.HASH32);
        if (activeBls != null) activeBls = HexStrings.normalize(activeBls, "active BLS", BlsProof.KEY_BYTES);
        if (pendingBls != null) pendingBls = HexStrings.normalize(pendingBls, "pending BLS", BlsProof.KEY_BYTES);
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
