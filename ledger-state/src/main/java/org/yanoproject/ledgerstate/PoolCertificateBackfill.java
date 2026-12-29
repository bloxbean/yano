package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.client.transaction.raw.CertKind;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;
import org.slf4j.Logger;
import org.yanoproject.api.ChainBlockReader;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.yanoproject.ledgerstate.DefaultAccountStateStore.PREFIX_POOL_DEPOSIT;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.historicalPoolRegistration;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolDepositKey;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolParamsHistKey;
import static org.yanoproject.ledgerstate.DefaultAccountStateStore.poolRegSlotKey;

/** Restore the original certificates needed for Dijkstra owner checks on pre-upgrade databases. */
final class PoolCertificateBackfill {
    private PoolCertificateBackfill() {}

    private record Target(byte[] historyKey, PoolRegistrationData data, boolean live) {}

    static void restore(RocksDB db, ColumnFamilyHandle state, ChainBlockReader chain, ChainTip tip,
                        EpochSlotCalc epochs, Logger log) throws RocksDBException {
        int epoch = epochs.slotToEpoch(tip.getSlot());
        // Fresh registrations activate at E+2, updates at E+3. Group by issue slot range
        // so even a busy epoch is read at most once for all its updates.
        record Range(long start, long end) {}
        var missing = new HashMap<Range, Map<String, Target>>();
        try (var pools = db.newIterator(state); var history = db.newIterator(state)) {
            for (pools.seek(new byte[]{PREFIX_POOL_DEPOSIT}); pools.isValid(); pools.next()) {
                byte[] key = pools.key();
                if (key[0] != PREFIX_POOL_DEPOSIT) break;
                String pool = HexUtil.encodeHexString(Arrays.copyOfRange(key, 1, key.length));
                var slot = db.get(state, poolRegSlotKey(pool));
                if (slot == null) continue;
                long first = ByteBuffer.wrap(slot).getLong();
                int latest = db.get(state, poolParamsHistKey(pool, epoch + 3)) == null ? epoch + 2 : epoch + 3;
                for (int at = epoch + 2; at <= latest; at++) {
                    var data = historicalPoolRegistration(history, pool, at).orElse(null);
                    if (data == null || data.certificateCbor() != null) continue;
                    byte[] row = history.key();
                    int active = ByteBuffer.wrap(row).getInt(row.length - Integer.BYTES);
                    // Genesis pools have no on-chain registration. Do not use history
                    // belonging to a retired lifecycle of the same pool.
                    if (active < epochs.slotToEpoch(first) + 2) continue;
                    Range range = active == epochs.slotToEpoch(first) + 2
                            ? new Range(first, first + 1)
                            : new Range(epochs.epochToStartSlot(active - 3), epochs.epochToStartSlot(active - 2));
                    boolean live = at == latest;
                    if (live && !data.equals(AccountStateCborCodec.decodePoolRegistration(pools.value())))
                        throw new IllegalStateException("Pool history disagrees with live registration for " + pool);
                    missing.computeIfAbsent(range, ignored -> new HashMap<>()).put(pool, new Target(row, data, live));
                }
            }
            pools.status();
            history.status();
        }
        if (missing.isEmpty()) return;
        int total = missing.values().stream().mapToInt(Map::size).sum();
        log.info("Restoring {} historical pool certificates for Dijkstra", total);
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            for (var entry : missing.entrySet()) {
                var range = entry.getKey();
                var targets = entry.getValue();
                // Last valid registration wins, including within a transaction. Never
                // search past a gap in retained bodies and substitute a stale certificate.
                long height = lastBefore(chain, tip.getBlockNumber(), range.end());
                while (!targets.isEmpty() && height >= 0) {
                    var ref = chain.getCanonicalBlockReference(height);
                    if (ref.isEmpty() || ref.get().slot() < range.start() || ref.get().slot() >= range.end()) break;
                    byte[] bytes = chain.getBlockByNumber(height--);
                    if (bytes == null) break;
                    collect(RawBlock.of(bytes), targets, batch, state);
                }
            }
            db.write(options, batch);
        }
        int unresolved = missing.values().stream().mapToInt(Map::size).sum();
        log.info("Restored {} historical pool certificates", total - unresolved);
        if (unresolved > 0)
            log.warn("{} pool certificates unavailable. Replay from genesis to enable complete Dijkstra owner checks", unresolved);
    }

    private static long lastBefore(ChainBlockReader chain, long tip, long slot) {
        long low = 1, high = tip + 1;
        while (low < high) {
            long mid = low + (high - low) / 2;
            var ref = chain.getCanonicalBlockReference(mid);
            if (ref.isEmpty()) return -1;
            if (ref.get().slot() < slot) low = mid + 1;
            else high = mid;
        }
        return low - 1;
    }

    private static void collect(RawBlock block, Map<String, Target> targets, WriteBatch batch,
                                ColumnFamilyHandle state) throws RocksDBException {
        var bodies = block.transactionBodies().items();
        var invalid = block.invalidTxIndexes();
        for (int i = bodies.size() - 1; i >= 0; i--) {
            if (Arrays.binarySearch(invalid, i) >= 0) continue;
            var field = bodies.get(i).field(4);
            if (field.isEmpty()) continue;
            for (var cert : field.get().untagIf(258).items().reversed()) {
                if (cert.get(0).asLong() != CertKind.POOL_REGISTRATION.tag()) continue;
                String pool = HexUtil.encodeHexString(cert.get(1).byteString());
                Target match = targets.remove(pool);
                if (match == null) continue;
                var d = match.data();
                byte[] value = AccountStateCborCodec.encodePoolRegistration(new PoolRegistrationData(
                        d.deposit(), d.marginNum(), d.marginDen(), d.cost(), d.pledge(), d.rewardAccount(),
                        d.owners(), d.vrfKeyHash(), d.blsPublicKey(), d.blsProof(), d.blsRegisteredIn(),
                        HexUtil.encodeHexString(cert.bytes())));
                batch.put(state, match.historyKey(), value);
                if (match.live()) batch.put(state, poolDepositKey(pool), value);
            }
        }
    }
}
