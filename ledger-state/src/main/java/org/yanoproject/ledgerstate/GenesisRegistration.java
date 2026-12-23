package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.UnitInterval;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.genesis.GenesisPool;

import java.util.List;

/** Preserve the initial pool parameters for Dijkstra's comparison against the latest signed update. */
final class GenesisRegistration {
    private GenesisRegistration() {}

    static String certificate(GenesisPool pool) {
        // The bootstrap projection does not preserve both addresses of a dual-stack relay.
        // Never infer an incomplete registration for witness validation.
        if (!pool.relays().isEmpty() || pool.vrfKeyHash() == null || pool.rewardAccount() == null) return null;
        var registration = new PoolRegistration(HexUtil.decodeHexString(pool.poolHash()),
                HexUtil.decodeHexString(pool.vrfKeyHash()), pool.pledge(), pool.cost(),
                new UnitInterval(pool.marginNumerator(), pool.marginDenominator()), pool.rewardAccount(),
                pool.owners(), List.of(), pool.metadataUrl(), pool.metadataHash());
        try {
            return HexUtil.encodeHexString(CborSerializationUtil.serialize(registration.serialize(Era.Conway)));
        } catch (CborSerializationException e) {
            throw new IllegalArgumentException("Invalid genesis registration for " + pool.poolHash(), e);
        }
    }
}
