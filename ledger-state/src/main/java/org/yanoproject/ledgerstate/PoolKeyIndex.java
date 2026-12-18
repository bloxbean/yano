package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** A registration block's view of active and pending keys. Each pool counts at most once per key. */
final class PoolKeyIndex {
    private final int blsBytes;

    PoolKeyIndex(int blsBytes) {
        this.blsBytes = blsBytes;
    }

    private final Map<String, Set<String>> owners = new HashMap<>();
    private final Map<String, PoolRegistrationData> active = new HashMap<>();

    void load(String pool, PoolRegistrationData current, PoolRegistrationData latest) {
        active.put(pool, current);
        add(pool, current);
        add(pool, latest);
    }

    PoolRegistrationData active(String pool) {
        return active.get(pool);
    }

    void register(String pool, PoolRegistrationData previous, PoolRegistrationData next) {
        var current = active.get(pool);
        String vrf = normalize(next.vrfKeyHash(), 32);
        if (vrf == null) throw new IllegalArgumentException("Missing pool VRF key hash");
        requireAvailable(pool, vrf);
        requireAvailable(pool, normalize(next.blsPublicKey(), blsBytes));
        if (current == null) {
            active.put(pool, next);
        } else if (previous != null) {
            releasePending(pool, previous.vrfKeyHash(), current.vrfKeyHash(), 32);
            releasePending(pool, previous.blsPublicKey(), current.blsPublicKey(), blsBytes);
        }
        add(pool, next);
    }

    private void requireAvailable(String pool, String key) {
        var held = owners.get(key);
        if (held != null && (held.size() != 1 || !held.contains(pool)))
            throw new IllegalArgumentException("Pool key already registered by another pool");
    }

    private void add(String pool, PoolRegistrationData data) {
        reserve(pool, normalize(data.vrfKeyHash(), 32));
        reserve(pool, normalize(data.blsPublicKey(), blsBytes));
    }

    private void reserve(String pool, String key) {
        if (key != null) owners.computeIfAbsent(key, ignored -> new HashSet<>()).add(pool);
    }

    private void releasePending(String pool, String pending, String current, int length) {
        if (pending == null || pending.equalsIgnoreCase(current)) return;
        String key = normalize(pending, length);
        var held = owners.get(key);
        if (held == null || !held.remove(pool)) throw new IllegalStateException("Missing pending key owner");
        if (held.isEmpty()) owners.remove(key);
    }

    private static String normalize(String key, int bytes) {
        if (key == null) return null;
        if (key.length() != 2 * bytes) throw new IllegalArgumentException("Invalid pool key length");
        return HexUtil.encodeHexString(HexUtil.decodeHexString(key));
    }
}
