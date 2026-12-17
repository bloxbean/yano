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
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosProtocolConstants;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.p2p.connection.DefaultRelayConnectionManager;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.peer.LeiosRangeSync;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.sync.validation.ShelleyHeaderView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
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
    private static final Point START = new Point(655187L, "21283cfc088db09b1b9a66371c5b0553d5f5edd2e7c1bd67e049a3b038f54dda");

    private static Block verifyStored(EndorserStore db, byte[] hash, LeiosCommittee committee) throws Exception {
        return db.readVerifiedEnvelope(hash, committee, LeiosVoteFixture.enactedParameters(),
                1000, LeiosVoteFixture::musashiEpoch);
    }

    private static void verifyRange(EndorserStore db, LeiosCommittee committee) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        var payload = MessageDigest.getInstance("SHA-256");
        var parent = RawBlock.of(db.getBlockByNumber(31394L)).rawHeader();
        digest.update(parent.hash());
        int certificates = 0;
        int transactions = 0;
        for (long number = 31395; number <= 31432; number++) {
            var block = RawBlock.of(db.getBlockByNumber(number));
            var header = block.rawHeader();
            assertThat(header.blockNumber()).isEqualTo(number);
            assertThat(header.prevHash().orElseThrow()).isEqualTo(parent.hash());
            if (block.leiosCertificate().isPresent()) {
                var verified = verifyStored(db, header.hash(), committee);
                int count = verified.getTransactionBodies().size();
                if (number == 31395) assertThat(count).isEqualTo(1223);
                if (number == 31396) assertThat(count).isEqualTo(236);
                var point = new LeiosPoint(parent.slot(), parent.ebReferencesAnnouncement().orElseThrow().hash());
                var refs = db.references(new MsgLeiosBlockRequest(point), 310_000);
                digest.update(payload.digest(refs.getEndorserBlock().getCbor()));
                var txs = MusashiLedgerReplay.endorsed(db, point, count);
                txs.forEach(payload::update);
                digest.update(payload.digest());
                transactions += count;
                certificates++;
            }
            digest.update(header.hash());
            parent = header;
        }
        assertThat(certificates).isEqualTo(17);
        assertThat(transactions).isEqualTo(10485);
        assertThat(HexUtil.encodeHexString(digest.digest()))
                .isEqualTo("df34fcf8f552a64ce80c82658be9ab4819db8a98cd9e8b77ca91b88eb9214306");
    }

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
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            new Session().run(db, START, 5);
            assertThat(db.getTip().getBlockNumber()).isEqualTo(31399);
            verifyOriginalPair(db, committee);
            last = db.getTip().getBlockHash();
            companion = db.companion(last);
            assertThat(verifyStored(db, last, committee).getTransactionBodies()).hasSize(1518);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            assertThat(verifyStored(db, last, committee).getTransactionBodies()).hasSize(1518);
            new Session().run(db, tip(db), 2);
            assertThat(db.getTip().getBlockNumber()).isEqualTo(31401);
            db.rollbackTo(655242L);
            assertThat(db.companion(last)).isNull();
            new Session().run(db, tip(db), 1);
            assertThat(db.getTip().getBlockHash()).isEqualTo(last);
            assertThat(db.companion(last)).isEqualTo(companion);
            assertThat(verifyStored(db, last, committee).getTransactionBodies()).hasSize(1518);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    @EnabledIfSystemProperty(named = "yano.localYaci", matches = "true")
    void supervisedPeerRestartAndReplay(@TempDir Path dir) throws Exception {
        byte[] hash;
        byte[] companion;
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        var checked = dir.resolve("checked");
        dir = dir.resolve("availability");
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            new Session().run(db, MusashiUtxoReplay.START, 1);
            follow(db, MusashiUtxoReplay.LAST);
            verifyRange(db, committee);
            MusashiUtxoReplay.bootstrapAndApply(db, committee);
            if (Boolean.getBoolean("yano.qualifyJulcDijkstra"))
                MusashiAtomicReplay.verify(checked, db);
            hash = RawBlock.of(db.getBlockByNumber(31399L)).rawHeader().hash();
            companion = db.companion(hash);
            assertThat(verifyStored(db, hash, committee).getTransactionBodies()).hasSize(1518);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            assertThat(db.companion(hash)).isEqualTo(companion);
            assertThat(verifyStored(db, hash, committee).getTransactionBodies()).hasSize(1518);
            MusashiUtxoReplay.verifyAfterRestart(db, committee);
            MusashiUtxoReplay.interruptRecovery(db, hash);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            MusashiUtxoReplay.resumeRecovery(db);
            long resumed = db.getTip().getBlockNumber() + 1;
            follow(db, resumed);
            db.rollbackTo(655242L);
            assertThat(db.companion(hash)).isNull();
            follow(db, 31401);
            assertThat(db.companion(hash)).isEqualTo(companion);
            assertThat(verifyStored(db, hash, committee).getTransactionBodies()).hasSize(1518);
        }
    }

    private static void verifyOriginalPair(DirectRocksDBChainState db, LeiosCommittee committee) throws Exception {
        var first = LeiosVoteFixture.read(31395).rawHeader();
        var second = LeiosVoteFixture.read(31396).rawHeader();
        assertThat(verifyStored(db, first.hash(), committee).getTransactionBodies()).hasSize(1223);
        assertThat(verifyStored(db, second.hash(), committee).getTransactionBodies()).hasSize(236);
        var retained = db.companion(second.hash());
        db.rollbackTo(first.slot());
        assertThat(db.companion(second.hash())).isNull();
        assertThat(verifyStored(db, first.hash(), committee).getTransactionBodies()).hasSize(1223);
        new Session().run(db, new Point(first.slot(), HexUtil.encodeHexString(first.hash())), 4);
        assertThat(db.companion(second.hash())).isEqualTo(retained);
        assertThat(verifyStored(db, second.hash(), committee).getTransactionBodies()).hasSize(236);
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    @EnabledIfSystemProperty(named = "yano.localYaci", matches = "true")
    void replacePeerDuringEndorserReply(@TempDir Path dir) throws Exception {
        var first = LeiosVoteFixture.read(31395).rawHeader();
        var relays = Arrays.stream(InetAddress.getAllByName(RELAY.host())).distinct().limit(4).toList();
        assertThat(relays).as("distinct Musashi relay addresses").hasSizeGreaterThanOrEqualTo(2);
        try (var db = new DirectRocksDBChainState(dir.toString());
             var firstBridge = bridge();
             var secondBridge = bridge();
             var thirdBridge = bridge()) {
            new Session().run(db, START, 0);
            var bridges = List.of(firstBridge, secondBridge, thirdBridge);
            var thresholds = List.of(31394L, 31396L, 31408L);
            var peers = new ArrayList<PeerEndpoint>();
            for (var socket : bridges) {
                peers.add(new PeerEndpoint(socket.getInetAddress().getHostAddress(), socket.getLocalPort(), 164));
            }
            peers.add(new PeerEndpoint(relays.get(bridges.size() % relays.size()).getHostAddress(), RELAY.port(), RELAY.protocolMagic()));
            var manager = new DefaultRelayConnectionManager(10, 5, LoggerFactory.getLogger(getClass()));
            var factory = manager.wrapPeerClientFactory(DefaultPeerClientFactory.supervisedLeios());
            var attempts = new ArrayList<PeerEndpoint>();
            var interruptions = new ArrayList<CompletableFuture<Void>>();
            LeiosRangeSync.fetch(db, 31432, peers, (peer, start) -> {
                int attempt = attempts.size();
                attempts.add(peer);
                assertThat(manager.snapshot().outboundConnectionCount()).isZero();
                var tip = db.getTip();
                assertThat(start).isEqualTo(new Point(tip.getSlot(), HexUtil.encodeHexString(tip.getBlockHash())));
                if (attempt > 0) assertThat(tip.getBlockNumber()).isGreaterThanOrEqualTo(thresholds.get(attempt - 1));
                if (attempt == 1) {
                    assertThat(start).isEqualTo(START);
                    assertThat(db.getBlock(first.hash())).isNull();
                    assertThat(db.companion(first.hash())).isNull();
                }
                if (attempt < bridges.size()) {
                    assertThat(tip.getBlockNumber()).isLessThanOrEqualTo(thresholds.get(attempt));
                    var interrupted = new CompletableFuture<Void>();
                    interruptions.add(interrupted);
                    Thread.startVirtualThread(() -> {
                        try {
                            truncateReply(bridges.get(attempt), relays.get(attempt % relays.size()), db, thresholds.get(attempt));
                            interrupted.complete(null);
                        } catch (Throwable failure) {
                            interrupted.completeExceptionally(failure);
                        }
                    });
                }
                return factory.create(peer, start);
            }, Duration.ofMinutes(4));
            for (var interrupted : interruptions) interrupted.get(30, TimeUnit.SECONDS);
            assertThat(attempts).containsExactlyElementsOf(peers);
            assertThat(manager.snapshot().outboundConnectionCount()).isZero();
            var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
            verifyRange(db, committee);
        }
    }

    private static ServerSocket bridge() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    }

    // Cut a transaction segment only once the preceding range is durable.
    private static void truncateReply(ServerSocket listener, InetAddress upstream,
                                      EndorserStore db, long threshold) throws IOException {
        listener.setSoTimeout(30_000);
        try (var client = listener.accept();
             var relay = new Socket(upstream, RELAY.port())) {
            relay.setSoTimeout(30_000);
            Thread.startVirtualThread(() -> {
                try {
                    client.getInputStream().transferTo(relay.getOutputStream());
                } catch (IOException closed) {
                    // Closing the bridge interrupts the other direction as well.
                }
            });
            var in = new DataInputStream(relay.getInputStream());
            var out = client.getOutputStream();
            var header = new byte[8];
            while (true) {
                in.readFully(header);
                var segment = ByteBuffer.wrap(header);
                int protocol = segment.getShort(4) & 0x7fff;
                byte[] payload = new byte[Short.toUnsignedInt(segment.getShort(6))];
                in.readFully(payload);
                out.write(header);
                if (protocol == LeiosProtocolConstants.LEIOS_FETCH_PROTOCOL_ID && payload.length > 2
                        && payload[0] == (byte) 0x82 && payload[1] == 4
                        && db.getTip().getBlockNumber() >= threshold) {
                    out.write(payload, 0, payload.length / 2);
                    return;
                }
                out.write(payload);
            }
        }
    }

    private static final PeerEndpoint RELAY = new PeerEndpoint("leios-node.play.dev.cardano.org", 3001, 164);

    private void follow(DirectRocksDBChainState db, long target) throws Exception {
        follow(db, target, Duration.ofMinutes(4));
    }

    static void follow(DirectRocksDBChainState db, long target, Duration budget) throws Exception {
        var manager = new DefaultRelayConnectionManager(10, 5, LoggerFactory.getLogger(MusashiSyncTest.class));
        LeiosRangeSync.fetch(db, target, List.of(RELAY),
                manager.wrapPeerClientFactory(DefaultPeerClientFactory.supervisedLeios()), budget);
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

        private static void compareReference(Endorsed eb, String references, String transactions) throws Exception {
            var sha = MessageDigest.getInstance("SHA-256");
            assertThat(HexUtil.encodeHexString(sha.digest(eb.refs()))).isEqualTo(references);
            eb.txs().forEach(sha::update);
            assertThat(HexUtil.encodeHexString(sha.digest())).isEqualTo(transactions);
        }

        private void verifyEpoch14(byte[] parent, byte[] child) throws Exception {
            var eb = resolve(parent);
            compareReference(eb, "d5203911259a976d62ac92a37aea0cbb1ef5b37937d64013d6e9afed5b9f97f8",
                    "5567c32412d472a5f7f588d72840c77631836772d8fe22b1ad8e67f7ff233019");
            assertThat(eb.txs()).hasSize(1533);
            assertThat(eb.txs().stream().mapToLong(tx -> tx.length).sum()).isEqualTo(1_994_332L);
            assertThat(RawBlock.of(child).rawHeader().hash()).isEqualTo(LeiosVoteFixture.read(14499).rawHeader().hash());
            var data = EndorserData.prepare(parent, child, eb.refs(), eb.txs());
            var committee = new LeiosCommittee(LeiosVoteFixture.epoch14Snapshot());
            var params = LeiosVoteFixture.enactedParameters();
            EndorserData.verifyEnvelope(child, data, committee, params, 1000, LeiosVoteFixture::musashiEpoch);
            var shortLimit = ProtocolParamUpdate.builder().maxEndorserBlockTxsSize(1_994_331L)
                    .maxEndorserBlockReferencesSize(params.getMaxEndorserBlockReferencesSize())
                    .maxEndorserBlockExMem(params.getMaxEndorserBlockExMem())
                    .maxEndorserBlockExSteps(params.getMaxEndorserBlockExSteps()).build();
            assertThatThrownBy(() -> EndorserData.verifyEnvelope(child, data, committee, shortLimit, 1000,
                    LeiosVoteFixture::musashiEpoch)).hasMessageContaining("transaction byte");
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
                if (db.getTip() == null && (start.equals(START) || start.equals(MusashiUtxoReplay.START))) {
                    var seed = RawBlock.of(parent);
                    var header = seed.rawHeader();
                    assertThat(header.blockNumber()).isEqualTo(start.equals(START) ? 31394 : MusashiUtxoReplay.FIRST);
                    assertThat(seed.leiosCertificate()).isEmpty();
                    db.forceStoreBlockHeader(header.hash(), header.blockNumber(), header.slot(), seed.header().bytes());
                    db.forceStoreBlock(header.hash(), header.blockNumber(), header.slot(), parent);
                }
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
                    if (header.blockNumber() == 14499) {
                        verifyEpoch14(parent, child);
                    } else {
                        if (header.blockNumber() == 31397) assertThat(raw.txCount()).isEqualTo(68);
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
