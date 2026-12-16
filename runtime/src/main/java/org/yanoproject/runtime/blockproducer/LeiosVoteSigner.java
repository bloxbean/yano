package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteOptions;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongToIntFunction;

/**
 * Isolated W49 signer. A producer must separately establish ledger validity, chain selection and
 * the voting window. Keep the journal outside all chain checkpoints and rollback operations.
 */
final class LeiosVoteSigner implements AutoCloseable {
    private static final int RECORD_BYTES = Long.BYTES + 32;
    private final RocksDB journal;
    private final InstantSource clock;
    private boolean closed;

    static {
        RocksDB.loadLibrary();
    }

    /** Explicit initialization only. Restarting must never silently recreate lost voting history. */
    static LeiosVoteSigner initialize(Path path, byte[] genesisHash, InstantSource clock) throws RocksDBException {
        return new LeiosVoteSigner(path, genesisHash, clock, true);
    }

    static LeiosVoteSigner reopen(Path path, byte[] genesisHash, InstantSource clock) throws RocksDBException {
        return new LeiosVoteSigner(path, genesisHash, clock, false);
    }

    private LeiosVoteSigner(Path path, byte[] genesisHash, InstantSource clock, boolean initialize) throws RocksDBException {
        if (genesisHash.length != 32) throw new IllegalArgumentException("Invalid genesis hash");
        this.clock = clock;
        try (var options = new Options().setCreateIfMissing(initialize).setErrorIfExists(initialize)) {
            journal = RocksDB.open(options, path.toString());
        }
        try {
            byte[] identity = {1};
            if (initialize) {
                try (var options = new WriteOptions().setSync(true)) {
                    journal.put(options, identity, genesisHash);
                }
            } else if (!Arrays.equals(journal.get(identity), genesisHash)) {
                throw new IllegalStateException("Missing or mismatched voting journal identity");
            }
        } catch (RocksDBException | RuntimeException failure) {
            journal.close();
            throw failure;
        }
    }

    record Window(Instant opens, Instant closes) {
        void check(InstantSource clock) {
            var now = clock.instant();
            if (now.isBefore(opens) || !now.isBefore(closes))
                throw new IllegalStateException("Outside voting window");
        }
    }

    synchronized LeiosCommittee.Vote vote(String pool, SecretKey secret,
                                         LeiosCommittee committee, LongToIntFunction epochAt, Window window,
                                         RawBlock parent, List<byte[]> transactions, ProtocolParamUpdate params)
            throws RocksDBException {
        if (closed) throw new IllegalStateException("Closed voting journal");
        window.check(clock);
        var header = DijkstraBody.read(parent).verifiedHeader();
        var announcement = header.ebReferencesAnnouncement().orElseThrow();
        var hash = header.hash();
        var slot = header.slot();
        if (slot < 0) throw new IllegalArgumentException("Invalid voting point");
        committee.requireVoter(epochAt.applyAsInt(slot), pool, new P2(secret).serialize());
        var refs = EndorserCandidate.references(transactions, params);
        if (refs.span().length() != announcement.size() || !Arrays.equals(refs.hash(), announcement.hash()))
            throw new IllegalArgumentException("Candidate does not match announcement");

        // Reserve by network and pool, never by signing key or fork. A missed vote is safer than a second vote.
        byte[] id = HexUtil.decodeHexString(pool);
        byte[] previous = journal.get(id);
        if (previous != null) {
            if (previous.length != RECORD_BYTES) throw new IllegalStateException("Invalid voting history");
            long last = ByteBuffer.wrap(previous).getLong();
            if (last < 0) throw new IllegalStateException("Invalid voting history");
            if (last >= slot) throw new IllegalStateException("Voting slot already reserved");
        }
        window.check(clock);
        try (var options = new WriteOptions().setSync(true)) {
            journal.put(options, id, ByteBuffer.allocate(RECORD_BYTES).putLong(slot).put(hash).array());
        }
        window.check(clock);
        var signature = new P1().hash_to(hash, LeiosCommittee.SIGNATURE_DOMAIN).sign_with(secret).compress();
        window.check(clock);
        return new LeiosCommittee.Vote(pool, signature);
    }

    @Override
    public synchronized void close() {
        closed = true;
        journal.close();
    }
}
