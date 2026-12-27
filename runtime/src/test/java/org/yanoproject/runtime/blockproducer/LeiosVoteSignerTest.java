package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.model.Era;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.runtime.chain.DirectRocksDBChainState;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import supranational.blst.SecretKey;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.*;

class LeiosVoteSignerTest {
    private static final SlotClock SLOTS = SlotClock.shelleyOnly(0, 1000);
    private static final Instant START = Instant.EPOCH;
    private static final Instant END = START.plusSeconds(4);
    private static final LeiosVoteSigner.Window WINDOW = new LeiosVoteSigner.Window(START, END);
    private final SecretKey key = secret(1);
    private final byte[] network = new byte[32];

    private LeiosCommittee committee(SecretKey active) {
        return new LeiosCommittee(new LeiosStakeSnapshot(30, 374, 1, List.of(candidate("11", active, active))));
    }

    private LeiosCommittee.Vote vote(LeiosVoteSigner signer, SecretKey secret, LeiosCommittee committee,
                                     List<byte[]> transactions) throws Exception {
        return signer.vote("11".repeat(28), secret, committee, LeiosVoteFixture::musashiEpoch, WINDOW,
                read(31395), transactions, enactedParameters());
    }

    @Test
    void existingConwayProducerCanEnrollOnlyOnceEvenAfterOriginRollback(@TempDir Path dir) throws Exception {
        var votes = dir.resolve("votes");
        var db = dir.resolve("chain").toString();
        try (var chain = new DirectRocksDBChainState(db)) {
            chain.forceStoreBlockHeader(network, 0L, 1L, new byte[]{1});
            chain.forceStoreBlock(network, 0L, 1L, Files.readAllBytes(
                    Path.of(getClass().getResource("/dijkstra/testnet-64738.cbor").toURI())));
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START).close();
            chain.rollbackToOrigin();
        }
        try (var chain = new DirectRocksDBChainState(db)) {
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("missing"), network, SLOTS, () -> START))
                    .hasMessageContaining("Cannot open Leios voting journal");
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START).close();
        }
    }

    @Test
    void directDijkstraGenesisCanEnrollOnlyOnceBeforeBlockZero(@TempDir Path dir) throws Exception {
        var db = dir.resolve("chain").toString();
        var votes = dir.resolve("votes");
        try (var chain = new DirectRocksDBChainState(db)) {
            chain.setEraStartSlot(Era.Dijkstra.value, 0);
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START).close();
        }
        try (var chain = new DirectRocksDBChainState(db)) {
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("missing"), network, SLOTS, () -> START))
                    .hasMessageContaining("Cannot open Leios voting journal");
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START).close();
        }
    }

    @Test
    void dijkstraMetadataWithHistoryCannotEnrollAsGenesis(@TempDir Path dir) throws Exception {
        try (var chain = new DirectRocksDBChainState(dir.resolve("transition").toString())) {
            chain.setEraStartSlot(Era.Dijkstra.value, 10);
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("votes"), network, SLOTS, () -> START))
                    .hasMessageContaining("Conway tip");
        }
        try (var chain = new DirectRocksDBChainState(dir.resolve("headers").toString())) {
            chain.setEraStartSlot(Era.Dijkstra.value, 0);
            chain.forceStoreBlockHeader(network, 0L, 1L, new byte[]{1});
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("votes"), network, SLOTS, () -> START))
                    .hasMessageContaining("Conway tip");
        }
    }

    @Test
    void dijkstraBodyWithoutEraStartCannotEnroll(@TempDir Path dir) throws Exception {
        try (var chain = new DirectRocksDBChainState(dir.resolve("chain").toString())) {
            chain.forceStoreBlockHeader(network, 0L, 1L, new byte[]{1});
            chain.forceStoreBlock(network, 0L, 1L, Files.readAllBytes(
                    Path.of(getClass().getResource("/dijkstra/testnet-64739.cbor").toURI())));
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("votes"), network, SLOTS, () -> START))
                    .hasMessageContaining("Conway tip");
        }
    }

    private void storeDijkstraTip(DirectRocksDBChainState chain, byte[] body) {
        var block = RawBlock.of(body);
        var header = block.rawHeader();
        chain.setEraStartSlot(Era.Dijkstra.value, 0);
        chain.forceStoreBlockHeader(header.hash(), header.blockNumber(), header.slot(), block.header().bytes());
        chain.forceStoreBlock(header.hash(), header.blockNumber(), header.slot(), body);
    }

    @Test
    void dijkstraEnrollmentAllowsFutureVoteOnceAndNeverReplacesLostHistory(@TempDir Path dir) throws Exception {
        var votes = dir.resolve("votes");
        var db = dir.resolve("chain").toString();
        var txs = transactions31396();
        try (var chain = new DirectRocksDBChainState(db)) {
            storeDijkstraTip(chain, bytes(9727));
            try (var signer = LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START)) {
                assertThat(vote(signer, key, committee(key), txs)).isNotNull();
            }
            chain.rollbackToOrigin();
        }
        try (var chain = new DirectRocksDBChainState(db)) {
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, dir.resolve("missing"), network, SLOTS, () -> START))
                    .hasMessageContaining("Cannot open Leios voting journal");
            var rotated = secret(2);
            try (var signer = LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START)) {
                assertThatThrownBy(() -> vote(signer, rotated, committee(rotated), txs))
                        .hasMessageContaining("already reserved");
            }
        }
    }

    @Test
    void enrollmentExcludesExistingTipEvenAfterRollbackAndRestart(@TempDir Path dir) throws Exception {
        var votes = dir.resolve("votes");
        var db = dir.resolve("chain").toString();
        try (var chain = new DirectRocksDBChainState(db)) {
            storeDijkstraTip(chain, Files.readAllBytes(
                    Path.of(getClass().getResource("/dijkstra/testnet-64739.cbor").toURI())));
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START).close();
            chain.rollbackToOrigin();
        }
        try (var chain = new DirectRocksDBChainState(db);
             var signer = LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START)) {
            assertThatThrownBy(() -> vote(signer, key, committee(key), transactions31396()))
                    .hasMessageContaining("enrollment");
        }
    }

    @Test
    void laggingProducerExcludesTheCurrentSlotEvenAfterClockCorrection(@TempDir Path dir) throws Exception {
        var votes = dir.resolve("votes");
        var atAnnouncement = START.plusSeconds(read(31395).rawHeader().slot());
        try (var chain = new DirectRocksDBChainState(dir.resolve("chain").toString())) {
            storeDijkstraTip(chain, bytes(9727));
            LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> atAnnouncement).close();
            try (var signer = LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START)) {
                assertThatThrownBy(() -> vote(signer, key, committee(key), transactions31396()))
                        .hasMessageContaining("enrollment");
            }
        }
    }

    @Test
    void headerAheadOfBodyAlsoExcludesItsSlotAndCorruptIdentityFailsClosed(@TempDir Path dir) throws Exception {
        var votes = dir.resolve("votes");
        try (var chain = new DirectRocksDBChainState(dir.resolve("chain").toString())) {
            storeDijkstraTip(chain, bytes(9727));
            var block = read(31395);
            var header = block.rawHeader();
            chain.forceStoreBlockHeader(header.hash(), header.blockNumber(), header.slot(), block.header().bytes());
            try (var signer = LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START)) {
                assertThatThrownBy(() -> vote(signer, key, committee(key), transactions31396()))
                        .hasMessageContaining("enrollment");
            }
            var other = network.clone();
            other[0] = 1;
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, votes, other, SLOTS, () -> START))
                    .hasMessageContaining("identity");
            try (var db = RocksDB.open(votes.toString())) {
                byte[] id = {1};
                var record = db.get(id);
                db.put(id, Arrays.copyOf(record, record.length - 1));
            }
            assertThatThrownBy(() -> LeiosVoteSigner.open(chain, votes, network, SLOTS, () -> START))
                    .hasMessageContaining("identity");
        }
    }

    @Test
    void acceptsOnlyCliBlsSigningEnvelopes(@TempDir Path dir) throws Exception {
        var file = dir.resolve("bls.skey");
        var template = """
                {"type":"BlsSigningKey_bls12-381-BLS-Signature-Minimal-Signature-Size","cborHex":"5820%s"}
                """;
        String bytes = HexFormat.of().formatHex(key.to_bendian());
        Files.writeString(file, template.formatted(bytes));
        assertThat(LeiosVoteSigner.readKey(file).to_bendian()).isEqualTo(key.to_bendian());
        for (var invalid : List.of("00".repeat(32), "ff".repeat(32), "12")) {
            Files.writeString(file, template.formatted(invalid));
            assertThatThrownBy(() -> LeiosVoteSigner.readKey(file)).isInstanceOf(IllegalArgumentException.class);
        }
        Files.writeString(file, template.formatted(bytes).replace("Signing", "Verification"));
        assertThatThrownBy(() -> LeiosVoteSigner.readKey(file)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void onlyAnEligibleCompleteCandidateReservesAndRotationCannotResetIt(@TempDir Path dir) throws Exception {
        var path = dir.resolve("votes");
        var txs = transactions31396();
        var active = committee(key);
        var rotated = secret(2);
        assertThatThrownBy(() -> LeiosVoteSigner.reopen(path, network, () -> START)).isInstanceOf(RocksDBException.class);
        try (var signer = LeiosVoteSigner.initialize(path, network, () -> START)) {
            assertThatThrownBy(() -> LeiosVoteSigner.reopen(path, network, () -> START)).isInstanceOf(RocksDBException.class);
            assertThatThrownBy(() -> vote(signer, rotated, active, txs)).hasMessageContaining("Ineligible");
            assertThatThrownBy(() -> vote(signer, key, active, txs.reversed())).hasMessageContaining("announcement");
            var signed = vote(signer, key, active, txs);
            assertThat(signed.signature()).isEqualTo(sign(read(31395).rawHeader().hash(), key).compress());
            assertThatThrownBy(() -> vote(signer, key, active, txs)).hasMessageContaining("already reserved");
        }
        assertThatThrownBy(() -> LeiosVoteSigner.initialize(path, network, () -> START)).isInstanceOf(RocksDBException.class);
        var other = network.clone();
        other[0] = 1;
        assertThatThrownBy(() -> LeiosVoteSigner.reopen(path, other, () -> START)).hasMessageContaining("identity");
        try (var signer = LeiosVoteSigner.reopen(path, network, () -> START)) {
            assertThatThrownBy(() -> vote(signer, rotated, committee(rotated), txs)).hasMessageContaining("already reserved");
        }
    }

    @Test
    void corruptVoteHistoryIsNeverTreatedAsFresh(@TempDir Path dir) throws Exception {
        var path = dir.resolve("votes");
        var active = committee(key);
        var txs = transactions31396();
        try (var signer = LeiosVoteSigner.initialize(path, network, () -> START)) {
            vote(signer, key, active, txs);
        }
        try (var db = RocksDB.open(path.toString())) {
            var pool = HexFormat.of().parseHex("11".repeat(28));
            var stored = db.get(pool);
            assertThat(stored).endsWith(read(31395).rawHeader().hash());
            db.put(pool, new byte[1]);
        }
        try (var signer = LeiosVoteSigner.reopen(path, network, () -> START)) {
            assertThatThrownBy(() -> vote(signer, key, active, txs)).hasMessageContaining("Invalid voting history");
        }
    }

    @Test
    void deadlineDuringDurableWriteBurnsTheSlotWithoutReleasingAVote(@TempDir Path dir) throws Exception {
        var path = dir.resolve("votes");
        var txs = transactions31396();
        var active = committee(key);
        var reads = new AtomicInteger();
        try (var signer = LeiosVoteSigner.initialize(path, network, () -> reads.incrementAndGet() <= 2 ? START : END)) {
            assertThatThrownBy(() -> vote(signer, key, active, txs)).hasMessageContaining("voting window");
        }
        try (var signer = LeiosVoteSigner.reopen(path, network, () -> START)) {
            assertThatThrownBy(() -> vote(signer, key, active, txs)).hasMessageContaining("already reserved");
        }
        assertThatThrownBy(() -> WINDOW.check(() -> START.minusMillis(1))).hasMessageContaining("voting window");
        assertThatThrownBy(() -> WINDOW.check(() -> END)).hasMessageContaining("voting window");
    }
}
