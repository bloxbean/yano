package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.UnitInterval;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.genesis.GenesisPool;
import com.bloxbean.cardano.client.transaction.spec.cert.MultiHostName;
import com.bloxbean.cardano.client.transaction.spec.cert.Relay;
import com.bloxbean.cardano.client.transaction.spec.cert.SingleHostAddr;
import com.bloxbean.cardano.client.transaction.spec.cert.SingleHostName;
import org.yanoproject.api.genesis.GenesisRelay;

import java.net.Inet4Address;
import java.net.Inet6Address;

/** Preserve the initial pool parameters for Dijkstra's comparison against the latest signed update. */
final class GenesisRegistration {
    private GenesisRegistration() {}

    static String certificate(GenesisPool pool) {
        if (pool.vrfKeyHash() == null || pool.rewardAccount() == null) return null;
        var registration = new PoolRegistration(HexUtil.decodeHexString(pool.poolHash()),
                HexUtil.decodeHexString(pool.vrfKeyHash()), pool.pledge(), pool.cost(),
                new UnitInterval(pool.marginNumerator(), pool.marginDenominator()), pool.rewardAccount(),
                pool.owners(), pool.relays().stream().map(GenesisRegistration::relay).toList(),
                pool.metadataUrl(), pool.metadataHash());
        try {
            return HexUtil.encodeHexString(CborSerializationUtil.serialize(registration.serialize(Era.Conway)));
        } catch (CborSerializationException e) {
            throw new IllegalArgumentException("Invalid genesis registration for " + pool.poolHash(), e);
        }
    }

    private static Relay relay(GenesisRelay relay) {
        return switch (relay.type()) {
            case "single host address" -> new SingleHostAddr(relay.port(),
                    relay.host() == null || relay.host().contains(":") ? null : Inet4Address.ofLiteral(relay.host()),
                    relay.ipv6() == null ? null : (Inet6Address) Inet6Address.ofLiteral(relay.ipv6()));
            case "single host name" -> new SingleHostName(relay.port(), relay.host());
            case "multi host name" -> new MultiHostName(relay.host());
            default -> throw new IllegalArgumentException("Unknown genesis relay type " + relay.type());
        };
    }
}
