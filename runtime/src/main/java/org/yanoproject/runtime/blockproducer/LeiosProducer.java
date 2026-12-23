package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.rocksdb.RocksDBException;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.chain.DijkstraFollower;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongToIntFunction;

/** One outstanding election on the single-writer Dijkstra devnet. Owned by the producer thread. */
@Slf4j
final class LeiosProducer implements AutoCloseable {
    // blst's Java from_bendian imports the bytes without rejecting non-canonical secret scalars.
    private static final byte[] BLS_SCALAR_ORDER = HexUtil.decodeHexString(
            "73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001");
    private final DijkstraFollower ledger;
    private final SignedBlockBuilder writer;
    private final SecretKey key;
    private final byte[] publicKey;
    private final LeiosVoteSigner signer;
    private final LongToIntFunction epochAt;
    private final long genesisMs;
    private final long slotMs;
    private final InstantSource clock;
    private final List<PeerEndpoint> peers;
    private LeiosPeerVotes remote;
    private Round round;
    private LeiosCommittee.Vote vote;

    record Round(RawBlock parent, RawEbReferences refs, List<byte[]> transactions, ProtocolParamUpdate params,
                 LeiosCommittee committee, LeiosVoteSigner.Window window, long firstSlot) {}

    LeiosProducer(DijkstraFollower ledger, SignedBlockBuilder writer, Path keyFile, Path journal, byte[] genesisHash,
                  long genesisMs, long slotMs, InstantSource clock, List<PeerEndpoint> peers) {
        this.peers = List.copyOf(peers);
        this.ledger = ledger;
        this.writer = writer;
        this.genesisMs = genesisMs;
        this.slotMs = slotMs;
        this.clock = clock;
        this.epochAt = ledger.accounts().getParamTracker().getEpochSlotCalc()::slotToEpoch;
        key = readKey(keyFile);
        publicKey = new P2(key).serialize();
        try {
            signer = ledger.chain().getTip() == null
                    ? LeiosVoteSigner.initialize(journal, genesisHash, clock)
                    : LeiosVoteSigner.reopen(journal, genesisHash, clock);
        } catch (RocksDBException failure) {
            throw new IllegalStateException("Cannot open Leios voting journal", failure);
        }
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

    boolean pending() {
        return round != null;
    }

    /** Preserve the ordinary block path before the pool registration reaches the voting snapshot. */
    DevnetBlockBuilder.BlockBuildResult announce(long number, long slot, byte[] previous, List<byte[]> selected) {
        if (selected.isEmpty()) return null;
        int epoch = epochAt.applyAsInt(slot);
        var params = ledger.accounts().getParamTracker().getResolvedParams(epoch);
        long first = LeiosCommittee.firstCertificateSlot(slot, params, slotMs);
        if (epochAt.applyAsInt(first) != epoch) return null;
        var committee = new LeiosCommittee(ledger.accounts().leiosStakeForVotingEpoch(epoch));
        if (!committee.eligible(writer.getIssuerPoolHashHex(), publicKey)) return null;
        var onset = Instant.ofEpochMilli(Math.addExact(genesisMs, Math.multiplyExact(slot, slotMs)));
        long period = params.getLeiosAnnouncementPeriodLength();
        if (clock.instant().isAfter(onset.plusMillis(period))) return null;
        var opens = onset.plusMillis(Math.multiplyExact(3, period));
        var window = new LeiosVoteSigner.Window(opens, opens.plusMillis(params.getLeiosVotePeriodLength()));
        var txs = selected.stream().map(EndorserCandidate::blockTransaction).toList();
        RawEbReferences refs;
        try {
            refs = EndorserCandidate.references(txs, params);
        } catch (IllegalArgumentException exceedsEndorserLimits) {
            return null;
        }
        var result = writer.buildAnnouncingBlock(number, slot, previous, refs);
        round = new Round(RawBlock.of(result.blockCbor()), refs, txs, params, committee, window, first);
        return result;
    }

    /** Wait only on a private single-producer clock. A missed round releases the mempool for ordinary inclusion. */
    boolean waiting(long slot) {
        if (round == null) return false;
        var parent = round.parent().rawHeader();
        var tip = ledger.chain().getTip();
        if (tip == null || !Arrays.equals(tip.getBlockHash(), parent.hash())
                || epochAt.applyAsInt(slot) != epochAt.applyAsInt(parent.slot())) {
            clear();
            return false;
        }
        var now = clock.instant();
        if (vote == null && !now.isBefore(round.window().opens())) {
            if (!now.isBefore(round.window().closes())) return false;
            try (var section = BlockProducerHelper.enterCanonicalWrite(ledger.chain())) {
                section.markUnchanged();
                ledger.transition().validateForVote(ledger, parent, round.transactions());
                vote = signer.vote(writer.getIssuerPoolHashHex(), key, round.committee(), epochAt, round.window(),
                        round.parent(), round.transactions(), round.params());
                ledger.chain().offerVote(parent.hash(), round.committee().encodeVote(parent.hash(), vote));
                log.info("Leios vote signed for slot {}", parent.slot());
            } catch (RocksDBException | RuntimeException failure) {
                vote = null;
                log.warn("Skipping Leios vote at slot {}", parent.slot(), failure);
                return false;
            }
        }
        return slot < round.firstSlot();
    }

    Round candidate() {
        return round;
    }

    DevnetBlockBuilder.BlockBuildResult certify(long slot) {
        if (vote == null) return null;
        var votes = remote.withLocal(vote);
        if (!round.committee().hasQuorum(votes.keySet(), round.params())) {
            log.info("No Leios quorum for slot {}, resuming ordinary inclusion", round.parent().rawHeader().slot());
            return null;
        }
        return writer.buildCertifyingBlock(round.parent(), slot, round.committee(), List.copyOf(votes.values()),
                round.params(), slotMs, epochAt);
    }

    void publish() {
        ledger.chain().offerEndorser(round.parent().rawHeader().hash(), round.refs().span().bytes(), round.transactions());
        remote = new LeiosPeerVotes(round, clock);
        peers.forEach(remote::listen);
    }

    void clear() {
        if (remote != null) remote.close();
        remote = null;
        ledger.chain().clearElection();
        round = null;
        vote = null;
    }

    @Override public void close() {
        clear();
        signer.close();
    }
}
