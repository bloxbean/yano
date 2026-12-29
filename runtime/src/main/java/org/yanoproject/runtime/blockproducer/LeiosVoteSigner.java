package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.yanoproject.runtime.chain.DijkstraFollower;
import org.yanoproject.runtime.chain.DirectRocksDBChainState;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteOptions;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.LongToIntFunction;

/**
 * Leios signing key and voting journal. A producer must separately establish ledger validity, chain selection and
 * the voting window. Keep the journal outside all chain checkpoints and rollback operations.
 */
@Slf4j
final class LeiosVoteSigner implements AutoCloseable {
    // blst's Java from_bendian imports the bytes without rejecting non-canonical secret scalars.
    private static final byte[] BLS_SCALAR_ORDER = HexUtil.decodeHexString(
            "73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001");
    private static final byte CUTOFF_VERSION = 2;
    private static final int CUTOFF_OFFSET = 1 + 32; // Version followed by the genesis hash.
    private static final int RECORD_BYTES = Long.BYTES + 32;
    private final RocksDB journal;
    private final InstantSource clock;
    private final long excludedThrough;
    private boolean closed;

    static {
        RocksDB.loadLibrary();
    }

    /** Explicit initialization only. Restarting must never silently recreate lost voting history. */
    static LeiosVoteSigner initialize(Path path, byte[] genesisHash, InstantSource clock) throws RocksDBException {
        return new LeiosVoteSigner(path, genesisHash, clock, OptionalLong.of(-1));
    }

    static LeiosVoteSigner reopen(Path path, byte[] genesisHash, InstantSource clock) throws RocksDBException {
        return new LeiosVoteSigner(path, genesisHash, clock, OptionalLong.empty());
    }

    private LeiosVoteSigner(Path path, byte[] genesisHash, InstantSource clock, OptionalLong enrollment)
            throws RocksDBException {
        boolean initialize = enrollment.isPresent();
        if (genesisHash.length != 32) throw new IllegalArgumentException("Invalid genesis hash");
        this.clock = clock;
        try (var options = new Options().setCreateIfMissing(initialize).setErrorIfExists(initialize)) {
            journal = RocksDB.open(options, path.toString());
        }
        try {
            byte[] identity = {1};
            if (initialize) {
                // Persist the cutoff with the identity in one synchronous write, before any vote.
                excludedThrough = enrollment.getAsLong();
                byte[] record = excludedThrough < 0 ? genesisHash : ByteBuffer.allocate(CUTOFF_OFFSET + Long.BYTES)
                        .put(CUTOFF_VERSION).put(genesisHash).putLong(excludedThrough).array();
                try (var options = new WriteOptions().setSync(true)) {
                    journal.put(options, identity, record);
                }
            } else {
                excludedThrough = readCutoff(journal.get(identity), genesisHash);
            }
            if (excludedThrough >= 0)
                log.info("Leios voting journal excludes announcement slots through {}", excludedThrough);
        } catch (RocksDBException | RuntimeException failure) {
            journal.close();
            throw failure;
        }
    }

    private static long readCutoff(byte[] record, byte[] genesisHash) {
        // Original journals store just the genesis hash. Older binaries reject the extended identity.
        if (Arrays.equals(record, genesisHash)) return -1;
        if (record == null || record.length != CUTOFF_OFFSET + Long.BYTES || record[0] != CUTOFF_VERSION
                || !Arrays.equals(record, 1, CUTOFF_OFFSET, genesisHash, 0, genesisHash.length))
            throw new IllegalStateException("Missing or mismatched voting journal identity");
        long cutoff = ByteBuffer.wrap(record).getLong(CUTOFF_OFFSET);
        if (cutoff < 0) throw new IllegalStateException("Invalid voting journal cutoff");
        return cutoff;
    }

    static SecretKey readKey(Path path) {
        try {
            var envelope = new ObjectMapper().readTree(path.toFile());
            var hex = envelope.path("cborHex").asText();
            if (!"BlsSigningKey_bls12-381-BLS-Signature-Minimal-Signature-Size".equals(envelope.path("type").asText())
                    || !hex.matches("5820[0-9A-Fa-f]{64}"))
                throw new IllegalArgumentException("Expected cardano-cli BLS signing key");
            byte[] raw = HexUtil.decodeHexString(hex.substring(4));
            var secret = new SecretKey();
            try {
                if (Arrays.equals(raw, new byte[32]) || Arrays.compareUnsigned(raw, BLS_SCALAR_ORDER) >= 0)
                    throw new IllegalArgumentException("Invalid BLS signing key");
                secret.from_bendian(raw);
                if (!Arrays.equals(secret.to_bendian(), raw) || new P2(secret).is_inf())
                    throw new IllegalArgumentException("Invalid BLS signing key");
                return secret;
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot read BLS signing key");
        }
    }

    static LeiosVoteSigner open(DirectRocksDBChainState chain, Path journal, byte[] genesisHash,
                                SlotClock slots, InstantSource clock) {
        try {
            var enrollment = chain.claimVotingJournal(Files.notExists(journal));
            if (enrollment.isEmpty()) return reopen(journal, genesisHash, clock);
            if (enrollment.getAsLong() < 0) return initialize(journal, genesisHash, clock);
            // A lagging node may catch up to an election that was already open when the key was installed.
            long cutoff = Math.max(enrollment.getAsLong(), slots.slotAt(clock.millis()));
            return new LeiosVoteSigner(journal, genesisHash, clock, OptionalLong.of(cutoff));
        } catch (RocksDBException failure) {
            throw new IllegalStateException("Cannot open Leios voting journal", failure);
        }
    }

    LeiosCommittee.Vote validateAndVote(DijkstraFollower ledger, String pool, SecretKey key, LeiosCommittee committee,
                                        Window window, RawBlock parent, List<byte[]> transactions, ProtocolParamUpdate params)
            throws RocksDBException {
        try (var section = BlockProducerHelper.enterCanonicalWrite(ledger.chain())) {
            section.markUnchanged();
            var header = parent.rawHeader();
            var head = ledger.chain().getHeaderTip();
            if (head == null || !Arrays.equals(head.getBlockHash(), header.hash()))
                throw new IllegalStateException("Announcer is no longer the selected header");
            ledger.transition().validateForVote(ledger, header, transactions);
            var result = vote(pool, key, committee, ledger.accounts().getParamTracker().getEpochSlotCalc()::slotToEpoch,
                    window, parent, transactions, params);
            ledger.chain().offerVote(header.hash(), committee.encodeVote(header.hash(), result), window.diffuseUntil(params));
            return result;
        }
    }

    record Window(Instant opens, Instant closes) {
        static Window at(Instant onset, ProtocolParamUpdate params) {
            var opens = onset.plusMillis(Math.multiplyExact(3L, params.getLeiosAnnouncementPeriodLength()));
            return new Window(opens, opens.plusMillis(params.getLeiosVotePeriodLength()));
        }

        Instant diffuseUntil(ProtocolParamUpdate params) {
            return closes.plusMillis(params.getLeiosDiffusionPeriodLength());
        }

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
        if (slot <= excludedThrough) throw new IllegalStateException("Voting slot at or before enrollment");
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
