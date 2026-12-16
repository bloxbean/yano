package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainsyncAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.p2p.connection.DefaultRelayConnectionManager;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.peer.PeerSession;
import org.yanoproject.runtime.peer.PeerSessionCallbacks;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.sync.validation.ShelleyHeaderView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Opt-in wire qualification. No node, consensus state or ledger is started. */
final class MusashiSyncTest {
    private static final Point START = new Point(655205L, "1f246918d375e967f7a6645e8c7d9905080dfbdb8706803fb26ad1b274c32afb");

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    void verifiesHistoricalEndorsementFromTheLiveRelay(@TempDir Path dir) throws Exception {
        var parent = LeiosVoteFixture.read(14498).rawHeader();
        var start = new Point(parent.slot(), HexUtil.encodeHexString(parent.hash()));
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            new Session().run(db, start, 1);
            // This isolated pair has no predecessor data. It may be verified, never used as a ledger checkpoint.
            assertThat(db.getTip()).isNull();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    void liveRangeRestartAndReplay(@TempDir Path dir) throws Exception {
        byte[] last;
        byte[] companion;
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            new Session().run(db, START, 4);
            assertThat(db.getTip().getBlockNumber()).isEqualTo(31399);
            last = db.getTip().getBlockHash();
            companion = db.companion(last);
            assertThat(db.readCertifiedBlock(last).getTransactionBodies()).hasSize(1518);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            assertThat(db.readCertifiedBlock(last).getTransactionBodies()).hasSize(1518);
            new Session().run(db, tip(db), 2);
            assertThat(db.getTip().getBlockNumber()).isEqualTo(31401);
            db.rollbackTo(655242L);
            assertThat(db.companion(last)).isNull();
            new Session().run(db, tip(db), 1);
            assertThat(db.getTip().getBlockHash()).isEqualTo(last);
            assertThat(db.companion(last)).isEqualTo(companion);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    @EnabledIfSystemProperty(named = "yano.localYaci", matches = "true")
    void supervisedPeerRestartAndReplay(@TempDir Path dir) throws Exception {
        byte[] hash;
        byte[] companion;
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            new Session().run(db, START, 2);
            follow(db, 31432);
            hash = RawBlock.of(db.getBlockByNumber(31399L)).rawHeader().hash();
            companion = db.companion(hash);
            assertThat(db.readCertifiedBlock(hash).getTransactionBodies()).hasSize(1518);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            assertThat(db.companion(hash)).isEqualTo(companion);
            long resumed = db.getTip().getBlockNumber() + 1;
            follow(db, resumed);
            db.rollbackTo(655242L);
            assertThat(db.companion(hash)).isNull();
            follow(db, 31401);
            assertThat(db.companion(hash)).isEqualTo(companion);
        }
    }

    private void follow(DirectRocksDBChainState db, long target) throws Exception {
        var done = new CompletableFuture<Long>();
        var point = tip(db);
        var endpoint = new PeerEndpoint("leios-node.play.dev.cardano.org", 3001, 164);
        var manager = new DefaultRelayConnectionManager(10, 5, LoggerFactory.getLogger(getClass()));
        var session = PeerSession.followLeiosData(endpoint, db, new PeerSessionCallbacks() {
            @Override public void resumeBodyFetchOnHeaderFlow() {}
            @Override public void updateSyncProgress(long slot, long number) {
                if (number >= target) done.complete(number);
            }
            @Override public void notifyServerNewBlockStored() {
                done.completeExceptionally(new AssertionError("Unexpected server notification"));
            }
            @Override public void onIntersectionFound() {}
            @Override public void maybeFastTransitionToSteadyState(Tip remoteTip) {}
            @Override public void handleChainSyncRollback(Point to) {
                if (!point.equals(to)) done.completeExceptionally(new AssertionError("Unexpected rollback " + to));
            }
            @Override public void onPeerDisconnected() {
                done.completeExceptionally(new AssertionError("Disconnected"));
            }
        }, manager.wrapPeerClientFactory(DefaultPeerClientFactory.supervisedLeios()));
        try {
            assertThat(manager.snapshot().establishedConnectionCount()).isOne();
            assertThat(done.get(75, TimeUnit.SECONDS)).isEqualTo(target);
        } finally {
            assertThat(session.stop()).isTrue();
        }
        assertThat(manager.snapshot().outboundConnectionCount()).isZero();
        assertThat(db.getTip().getBlockNumber()).isGreaterThanOrEqualTo(target);
    }

    private static Point tip(DirectRocksDBChainState db) {
        return new Point(db.getTip().getSlot(), HexUtil.encodeHexString(db.getTip().getBlockHash()));
    }

    // Each connection owns its callbacks. All waits and database operations run on the test thread.
    private static final class Session {
        private final BlockfetchAgent blocks = new BlockfetchAgent();
        private final PipelinedLeiosFetchAgent leios = new PipelinedLeiosFetchAgent();
        private final ArrayBlockingQueue<Object> events = new ArrayBlockingQueue<>(8);
        private record Forward(Point point, BlockHeader decoded, byte[] header) {}
        private record Endorsed(byte[] refs, List<byte[]> txs) {}

        private Object next() throws Exception {
            var result = events.poll(20, TimeUnit.SECONDS);
            if (result == null) throw new TimeoutException("Peer stalled");
            if (result instanceof Exception error) throw error;
            return result;
        }

        private byte[] fetch(Point point) throws Exception {
            blocks.requestRange(point, point);
            byte[] block = (byte[]) next();
            if (next() != blocks) throw new IllegalStateException("Expected end of BlockFetch batch");
            DijkstraBody.verify(block, point.getHash());
            if (RawBlock.of(block).rawHeader().slot() != point.getSlot()) throw new IllegalArgumentException("Wrong slot");
            return block;
        }

        private Endorsed resolve(byte[] parent) throws Exception {
            var header = RawBlock.of(parent).rawHeader();
            var announcement = header.ebReferencesAnnouncement().orElseThrow();
            var point = new LeiosPoint(header.slot(), announcement.hash());
            if (announcement.size() > 1_000_000) throw new IllegalArgumentException("Oversized announcement");
            var refs = leios.fetchBlock(point, announcement.size()).get(20, TimeUnit.SECONDS).getCbor();
            var raw = RawEbReferences.of(refs);
            if (refs.length != announcement.size() || !Arrays.equals(raw.hash(), announcement.hash()))
                throw new IllegalArgumentException("Invalid references");
            return fetchTransactions(point, refs, batches(raw));
        }

        private Endorsed fetchTransactions(LeiosPoint point, byte[] refs, List<TxsBatch> batches) throws Exception {
            var txs = new ArrayList<byte[]>();
            var replies = leios.fetchBlockTxs(point, batches);
            for (int i = 0; i < replies.size(); i++) {
                var reply = new MsgLeiosBlockTxs(replies.get(i).get(20, TimeUnit.SECONDS)).getTransactions();
                assertThat(reply.stream().mapToLong(tx -> tx.length).sum()).isEqualTo(batches.get(i).expectedBytes());
                txs.addAll(reply);
            }
            return new Endorsed(refs, txs);
        }

        // Resource ceilings for this bounded wire test. Each bitmap uses absolute positions in the EB.
        private static List<TxsBatch> batches(RawEbReferences raw) {
            var batches = new ArrayList<TxsBatch>();
            var indices = new ArrayList<Integer>();
            long bytes = 0;
            long total = 0;
            int index = 0;
            for (var entry : raw.entries()) {
                long size = entry.size();
                total = Math.addExact(total, size);
                if (size <= 0 || size > 500_000 || total > 16_000_000)
                    throw new IllegalArgumentException("Oversized endorser payload");
                if (bytes + size > 500_000) {
                    batches.add(new TxsBatch(LeiosTxBitmap.fromIndices(indices), bytes));
                    bytes = 0;
                    indices.clear();
                }
                bytes += size;
                indices.add(index++);
            }
            if (!indices.isEmpty()) batches.add(new TxsBatch(LeiosTxBitmap.fromIndices(indices), bytes));
            return batches;
        }

        private void verifyEpoch14(byte[] parent, byte[] child) throws Exception {
            var eb = resolve(parent);
            assertThat(eb.txs()).hasSize(1533);
            assertThat(eb.txs().stream().mapToLong(tx -> tx.length).sum()).isEqualTo(1_994_332L);
            assertThat(RawBlock.of(child).rawHeader().hash()).isEqualTo(LeiosVoteFixture.read(14499).rawHeader().hash());
            var data = EndorserData.prepare(parent, child, eb.refs(), eb.txs());
            var committee = new LeiosCommittee(LeiosVoteFixture.epoch14Snapshot());
            var params = LeiosVoteFixture.epoch14Parameters();
            EndorserData.verifyEnvelope(child, data, committee, params, 1000, slot -> (int) (slot / 21600));
            var shortLimit = ProtocolParamUpdate.builder().maxEndorserBlockTxsSize(1_994_331L)
                    .maxEndorserBlockReferencesSize(params.getMaxEndorserBlockReferencesSize())
                    .maxEndorserBlockExMem(params.getMaxEndorserBlockExMem())
                    .maxEndorserBlockExSteps(params.getMaxEndorserBlockExSteps()).build();
            assertThatThrownBy(() -> EndorserData.verifyEnvelope(child, data, committee, shortLimit, 1000,
                    slot -> (int) (slot / 21600))).hasMessageContaining("transaction byte");
        }

        private void run(DirectRocksDBChainState db, Point start, int count) throws Exception {
            var handshake = new HandshakeAgent(N2NVersionTableConstant.forLeiosFetch(164));
            var sync = new ChainsyncAgent(new Point[]{start});
            var client = new TCPNodeClient("leios-node.play.dev.cardano.org", 3001,
                    DefaultPeerClientFactory.supervisedNodeClientConfig(), handshake, new KeepAliveAgent(), sync, blocks, leios);
            handshake.addListener(new HandshakeAgentListener() {
                public void handshakeOk() { events.add(handshake.getProtocolVersion().getVersionNumber()); }
            });
            sync.addListener(new ChainSyncAgentListener() {
                public void intersactFound(Tip tip, Point point) { events.add(point); }
                public void intersactNotFound(Tip tip) { events.add(new IllegalStateException("Checkpoint unavailable")); }
                public void rollbackward(Tip tip, Point point) { events.add(point); }
                public void rollforward(Tip tip, BlockHeader header, byte[] bytes) {
                    var body = header.getHeaderBody();
                    events.add(new Forward(new Point(body.getSlot(), body.getBlockHash()), header, bytes));
                }
            });
            blocks.addListener(new BlockfetchAgentListener() {
                public void blockFound(Block block) { events.add(blocks.getBlockBytes()); }
                public void batchDone() { events.add(blocks); }
                public void noBlockFound(Point from, Point to) { events.add(new IllegalStateException("Missing " + from)); }
                public void onParsingError(BlockParseRuntimeException error) { events.add(error); }
            });
            try {
                client.start();
                if (((Number) next()).longValue() != 16) throw new IllegalStateException("V16 required");
                sync.sendNextMessage();
                if (!start.equals(next())) throw new IllegalStateException("Wrong intersection");
                byte[] parent = db.getTip() == null ? fetch(start) : db.getBlock(db.getTip().getBlockHash());
                sync.sendNextMessage();
                assertThat(next()).isEqualTo(start); // initial RollBackward to the intersection
                while (count > 0) {
                    sync.sendNextMessage();
                    var event = next();
                    assertThat(event).isInstanceOf(Forward.class);
                    var forward = (Forward) event;
                    var child = fetch(forward.point());
                    var raw = RawBlock.of(child);
                    var header = raw.rawHeader();
                    var previous = RawBlock.of(parent).rawHeader();
                    if (!Arrays.equals(header.prevHash().orElseThrow(), previous.hash())
                            || header.blockNumber() != previous.blockNumber() + 1 || header.slot() <= previous.slot())
                        throw new IllegalStateException("Broken chain");
                    var view = ShelleyHeaderView.from(forward.decoded(), forward.header());
                    assertThat(view.headerArrayBytes()).isEqualTo(raw.header().bytes());
                    // The pinned announcing parent is itself a certifier with no predecessor in
                    // this range. Verify the first pair, then bootstrap at the first standalone RB.
                    if (header.blockNumber() == 14499) {
                        verifyEpoch14(parent, child);
                    } else if (header.blockNumber() == 31396) {
                        var eb = resolve(parent);
                        var data = EndorserData.prepare(parent, child, eb.refs(), eb.txs());
                        assertThat(EndorserData.assemble(child, data).getTransactionBodies()).hasSize(236);
                        try (var in = getClass().getResourceAsStream("/dijkstra/musashi-w49/block-31396.cbor")) {
                            assertThat(child).isEqualTo(in.readAllBytes());
                        }
                    } else if (db.getTip() == null) {
                        assertThat(header.blockNumber()).isEqualTo(31397);
                        assertThat(raw.txCount()).isEqualTo(68);
                        db.forceStoreBlockHeader(header.hash(), header.blockNumber(), header.slot(), forward.header());
                        db.forceStoreBlock(header.hash(), header.blockNumber(), header.slot(), child);
                    } else {
                        db.storeBlockHeader(header.hash(), header.blockNumber(), header.slot(), forward.header());
                        if (raw.leiosCertificate().isPresent()) {
                            var eb = resolve(parent);
                            db.storeCertifiedBlock(child, eb.refs(), eb.txs());
                        } else {
                            db.storeBlock(header.hash(), header.blockNumber(), header.slot(), child);
                        }
                    }
                    sync.confirmBlock(forward.point());
                    parent = child;
                    count--;
                }
            } finally {
                client.shutdown();
            }
        }
    }
}
