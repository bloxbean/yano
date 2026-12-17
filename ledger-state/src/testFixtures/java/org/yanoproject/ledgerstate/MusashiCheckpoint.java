package org.yanoproject.ledgerstate;

import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.math.BigInteger;
import java.util.Map;

/** Sparse ledger checkpoint for the captured epoch 30 differential, never a node bootstrap. */
public final class MusashiCheckpoint {
    private MusashiCheckpoint() {}

    public static void seed(RocksDB db, ColumnFamilyHandle state, ColumnFamilyHandle snapshots,
                            LeiosStakeSnapshot committee, Map<String, BigInteger> scriptDeposits)
            throws RocksDBException {
        int epoch = committee.votingEpoch() - 2;
        try (var batch = new WriteBatch(); var options = new WriteOptions()) {
            for (var entry : scriptDeposits.entrySet()) {
                batch.put(state, DefaultAccountStateStore.accountKey(1, entry.getKey()),
                        AccountStateCborCodec.encodeStakeAccount(BigInteger.ZERO, entry.getValue()));
            }
            batch.put(snapshots, LeiosStakeSnapshot.key(epoch), committee.encode());
            batch.put(state, DefaultAccountStateStore.snapshotGenerationKey(epoch),
                    DefaultAccountStateStore.completedGeneration(0));
            db.write(options, batch);
        }
    }
}
