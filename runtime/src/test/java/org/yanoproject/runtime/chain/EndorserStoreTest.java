package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.network.server.NodeServerSession;
import com.bloxbean.cardano.yaci.core.protocol.Segment;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2NVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgClientDone;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgCanceled;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgDone;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosBlockTxsOffer;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosNotificationRequestNext;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgQuit;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.messages.MsgLeiosVotes;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionListener;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.messges.RequestTxIds;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.messges.RequestTxs;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.messges.TxId;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.ledger.rules.LedgerValidationEngine;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.ValidatedTx;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.tx.HaskellPolicy;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.dijkstra.ExecutionUnitTotal;
import org.yanoproject.ledger.rules.effects.TxEffects;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.blockproducer.ProtocolParamsMapper;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.mempool.MempoolEntry;
import org.yanoproject.runtime.mempool.TxProjection;
import org.yanoproject.runtime.peer.LeiosRangeSync;
import org.yanoproject.runtime.server.LeiosFetchResponder;
import org.yanoproject.runtime.server.LeiosNotifyResponder;
import org.yanoproject.runtime.server.ServeSubsystem;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.tx.TransactionAdmission;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

class EndorserStoreTest {
    private final byte[] parent = fixture("block-31395");
    private final byte[] child = fixture("block-31396");
    private final byte[] parentHash = RawBlock.of(parent).rawHeader().hash();
    private final LeiosPoint point = new LeiosPoint(655205,
            RawBlock.of(parent).rawHeader().ebReferencesAnnouncement().orElseThrow().hash());
    private final MsgLeiosBlockRequest request = new MsgLeiosBlockRequest(point);
    private final byte[] hash = RawBlock.of(child).rawHeader().hash();
    private final byte[] references = LeiosVoteFixture.references31396();
    private final ArrayList<byte[]> txs = new ArrayList<>(LeiosVoteFixture.transactions31396());

    EndorserStoreTest() throws IOException {}

    @Test
    void endorserReferenceMapsMustBeNonemptyAndFitTheLedgerIndex() {
        for (boolean indefinite : List.of(false, true)) {
            for (int count : List.of(0, 65_535, 65_536)) {
                var buffer = ByteBuffer.allocate(5 + 35 * count);
                if (indefinite) buffer.put((byte) 0xbf);
                else buffer.put((byte) 0xba).putInt(count);
                byte[] hash = new byte[32];
                for (int i = 0; i < count; i++) {
                    ByteBuffer.wrap(hash).putInt(i);
                    buffer.put((byte) 0x58).put((byte) 32).put(hash).put((byte) 1);
                }
                if (indefinite) buffer.put((byte) 0xff);
                var refs = RawEbReferences.of(Arrays.copyOf(buffer.array(), buffer.position()));
                if (count == 65_535) assertThat(EndorserData.checkedEntries(refs)).hasSize(count);
                else assertThatThrownBy(() -> EndorserData.checkedEntries(refs))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining(count == 0 ? "Empty" : "65535");
            }
        }
    }

    @Test
    void certifiedBlockPublishesNoPrefixWhenTheSecondLedgerStepExceedsTheBudget() throws Exception {
        var limits = LeiosVoteFixture.enactedParameters();
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        var snapshot = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(
                Files.readString(LeiosVoteFixture.parametersPath()), 30);
        var before = OverlayLedgerView.over(InMemoryLedgerView.builder()
                .protocolParams(ProtocolParamsMapper.fromSnapshot(snapshot)).build());
        var env = new ValidationEnv(655229, 30, 12, 0, NetworkId.TESTNET,
                new SlotConfig(1000, 0, 0), new byte[32]);
        var calls = new ArrayList<Integer>();
        var engine = new LedgerValidationEngine() {
            public String name() { return "budget"; }

            public TxValidationOutcome validate(TxValidationRequest request) {
                int index = calls.size();
                assertThat(request.txCbor()).isEqualTo(txs.get(index));
                assertThat(request.env().currentSlot()).isEqualTo(655205);
                assertThat(request.env().forecastBasisSlot()).isEqualTo(655206);
                calls.add(((OverlayLedgerView) request.view()).layerCount());
                var id = RawTx.of(request.txCbor()).txId();
                var effects = TxEffects.ofChanges(HexFormat.of().formatHex(id), List.of());
                var checked = new ValidatedTx(request.txCbor(), id, 12, 30, new byte[32], true, request.origin());
                var step = new DijkstraChecks.Applied(effects, BigInteger.ZERO, BigInteger.ZERO,
                        limits.getMaxRefScriptSizePerEndorserBlock(), ExecutionUnitTotal.ZERO, false);
                return new TxValidationOutcome.Valid(effects, checked, false, step);
            }
        };
        var transition = new DijkstraBlockTransition(engine, LeiosVoteFixture::musashiEpoch);
        var announcing = RawBlock.of(parent).rawHeader();
        var data = EndorserData.prepare(parent, child, references, txs);
        assertThatThrownBy(() -> transition.check(announcing, child, null, before, env, limits, committee))
                .hasMessageContaining("Missing certified block");
        assertThatThrownBy(() -> transition.check(RawBlock.of(child).rawHeader(), child, data, before, env, limits, committee))
                .hasMessageContaining("does not extend");
        assertThat(calls).isEmpty();
        assertThatThrownBy(() -> transition.check(announcing, child, data, before, env, limits, committee))
                .hasMessageContaining("EbRefScriptsSizeTooBig");
        assertThat(calls).containsExactly(0, 1);
        assertThat(before.layerCount()).isZero();
    }

    // Source ports of the EB reference integrity examples added after W49.
    @Test
    void transactionBytesMustMatchTheAnnouncedCountSizeAndHash() {
        var first = txs.getFirst();
        var changed = first.clone();
        changed[changed.length - 1] ^= 1;
        txs.set(0, changed);
        assertThatThrownBy(() -> EndorserData.prepare(parent, child, references, txs))
                .hasMessageContaining("incorrect endorser transaction 0");
        txs.set(0, new byte[first.length - 1]);
        assertThatThrownBy(() -> EndorserData.prepare(parent, child, references, txs))
                .hasMessageContaining("transaction length");
        txs.removeFirst();
        assertThatThrownBy(() -> EndorserData.prepare(parent, child, references, txs))
                .hasMessageContaining("transaction count");
    }

    @Test
    void exactV16RepliesAndSparseWindows() throws Exception {
        var data = EndorserData.decode(child, EndorserData.prepare(parent, child, references, txs));
        var encoding = MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING;
        assertThat(data.references(point, 9000).serialize()).isEqualTo(fixture("msg-leios-block-d0a14566"));
        var all = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(236), encoding);
        assertThat(data.transactions(all, 310000).serialize()).isEqualTo(fixture("msg-leios-block-txs-d0a14566"));
        var sparse = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.fromIndices(235, 64, 63, 0), encoding);
        var reply = data.transactions(sparse, 310000);
        assertThat(reply.getTransactions()).containsExactly(txs.get(0), txs.get(63), txs.get(64), txs.get(235));
        assertThatThrownBy(() -> data.transactions(sparse, reply.serialize().length - 1)).hasMessageContaining("budget");
        assertThatThrownBy(() -> data.transactions(new MsgLeiosBlockTxsRequest(point,
                LeiosTxBitmap.fromIndices(236), encoding), 310000)).hasMessageContaining("range");
        assertThatThrownBy(() -> data.references(new LeiosPoint(655206, point.getEbHash()), 9000))
                .hasMessageContaining("point");
        assertThatThrownBy(() -> data.transactions(new MsgLeiosBlockTxsRequest(point, all.getBitmap()), 310000))
                .hasMessageContaining("V16");
    }

    private static LeiosFetchResponder responder(EndorserStore store, EmbeddedChannel channel,
                                                  ArrayDeque<Runnable> work, int version) {
        var agent = new LeiosFetchResponder(store, work::add, 9000, 310000);
        agent.setChannel(channel);
        agent.setProtocolVersion(new AcceptVersion(version, new N2NVersionData(164, false, 0, false)));
        return agent;
    }

    private static byte[] response(EmbeddedChannel channel) {
        var out = new ByteArrayOutputStream();
        Segment segment;
        while ((segment = channel.readOutbound()) != null) {
            assertThat(segment.getProtocol()).isEqualTo(0x8000 | 19);
            assertThat(segment.getPayload()).hasSizeLessThanOrEqualTo(65535);
            out.writeBytes(segment.getPayload());
        }
        return out.toByteArray();
    }

    private static ByteBuf frame(int protocol, byte[] bytes) {
        return Unpooled.buffer(8 + bytes.length).writeInt(0).writeShort(protocol)
                .writeShort(bytes.length).writeBytes(bytes);
    }

    private static byte[] muxPayload(EmbeddedChannel channel, int protocol) {
        ByteBuf reply = channel.readOutbound();
        try {
            reply.skipBytes(4);
            assertThat(reply.readUnsignedShort()).isEqualTo(0x8000 | protocol);
            var payload = new byte[reply.readUnsignedShort()];
            reply.readBytes(payload);
            assertThat(reply.readableBytes()).isZero();
            return payload;
        } finally {
            reply.release();
        }
    }

    @Test
    void notifyAndFetchRetainedPairOnOneTcpConnection(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString());
             var worker = Executors.newSingleThreadExecutor()) {
            seedParent(db);
            apply(db);
            var group = new NioEventLoopGroup(1);
            try {
                var server = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override protected void initChannel(SocketChannel channel) {
                                var notify = new LeiosNotifyResponder(db, worker, 9000, slot -> Instant.now().getEpochSecond() - 10);
                                var fetch = new LeiosFetchResponder(db, worker, 9000, 310000);
                                new NodeServerSession(channel, N2NVersionTableConstant.forLeiosFetch(164),
                                        db, null, null, List.of(() -> fetch, () -> notify));
                                notify.offer(point);
                            }
                        }).bind(InetAddress.getLoopbackAddress(), 0).sync().channel();
                var address = (InetSocketAddress) server.localAddress();
                assertThat(LeiosNotifyTest.verifyOffer(address.getAddress().getHostAddress(), address.getPort(), 15))
                        .isEqualTo(point);
            } finally {
                group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
            }
        }
    }

    @Test
    void serverSessionNegotiatesBeforeDispatchingProtocol19(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var channel = new EmbeddedChannel();
            try {
                var work = new ArrayDeque<Runnable>();
                var agent = new LeiosFetchResponder(db, work::add, 9000, 310000);
                var notifications = new LeiosNotifyResponder(db, work::add, 9000, slot -> Instant.now().getEpochSecond() - 10);
                var versions = N2NVersionTableConstant.forLeiosFetch(164);
                new NodeServerSession(channel, versions, db, null, null, List.of(() -> agent, () -> notifications));
                channel.pipeline().fireChannelActive();
                channel.writeInbound(frame(0, new ProposedVersions(versions).serialize()));
                assertThat(agent.getProtocolVersion().getVersionNumber()).isEqualTo(16);
                ByteBuf handshake = channel.readOutbound();
                handshake.release();
                notifications.offer(point);
                channel.writeInbound(frame(18, new MsgLeiosNotificationRequestNext().serialize()));
                assertThat(work).hasSize(1);
                work.remove().run();
                assertThat(muxPayload(channel, 18)).isEqualTo(announcement());
                channel.writeInbound(frame(18, new MsgLeiosNotificationRequestNext().serialize()));
                work.remove().run();
                assertThat(muxPayload(channel, 18)).isEqualTo(new MsgLeiosBlockOffer(point, references.length).serialize());
                channel.writeInbound(frame(19, request.serialize()));
                assertThat(work).hasSize(1);
                work.remove().run();
                assertThat(muxPayload(channel, 19)).isEqualTo(fixture("msg-leios-block-d0a14566"));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void pipelinedRepliesRunOffLoopInOrderAndUseTheResponderMuxFlag(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var channel = new EmbeddedChannel();
            var work = new ArrayDeque<Runnable>();
            var agent = responder(db, channel, work, 16);
            var all = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(236),
                    MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING);
            agent.receiveResponse(channel, agent.deserializeResponse(request.serialize()));
            agent.receiveResponse(channel, agent.deserializeResponse(all.serialize()));
            assertThat(work).hasSize(1);
            assertThat(response(channel)).isEmpty();
            work.remove().run();
            assertThat(response(channel)).isEqualTo(fixture("msg-leios-block-d0a14566"));
            assertThat(work).hasSize(1);
            work.remove().run();
            assertThat(response(channel)).isEqualTo(fixture("msg-leios-block-txs-d0a14566"));
            agent.receiveResponse(new MsgClientDone());
            assertThat(agent.isDone()).isTrue();
            assertThat(channel.isActive()).isTrue();
            channel.finishAndReleaseAll();

            channel = new EmbeddedChannel();
            var stale = responder(db, channel, work, 16);
            stale.receiveResponse(request);
            db.rollbackTo(655205L);
            work.remove().run();
            assertThat(channel.isActive()).isFalse();
            assertThat(response(channel)).isEmpty();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void maximumV16PipelineFitsW51RequestBudget() {
        // ouroboros-consensus 4fd0261f24 limits responder ingress to 1 MB. Charge a mux
        // header for each request and use the largest legal bitmap and slot encoding.
        var largest = new MsgLeiosBlockTxsRequest(new LeiosPoint(Long.MAX_VALUE, new byte[32]),
                LeiosTxBitmap.firstN(17_142), MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING);
        int framedSize = largest.serialize().length + 8;
        assertThat((long) framedSize * PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT).isLessThan(1_000_000);
    }

    @Test
    void responderRejectsLegacyPeersBitmapsQueueOverflowAndLateCompletions() {
        var store = new InMemoryChainState();
        var work = new ArrayDeque<Runnable>();
        for (int version : List.of(15, 16)) {
            var channel = new EmbeddedChannel();
            var agent = responder(store, channel, work, version);
            if (version == 15) agent.receiveResponse(request);
            else agent.receiveResponse(new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(1)));
            assertThat(work).isEmpty();
            assertThat(channel.isActive()).isFalse();
            channel.finishAndReleaseAll();
        }
        var channel = new EmbeddedChannel();
        var agent = responder(store, channel, work, 16);
        for (int i = 0; i < PipelinedLeiosFetchAgent.DEFAULT_MAX_IN_FLIGHT; i++) agent.receiveResponse(request);
        assertThat(work).hasSize(1);
        assertThat(channel.isActive()).isTrue();
        agent.receiveResponse(request);
        assertThat(channel.isActive()).isFalse();
        work.remove().run();
        assertThat(response(channel)).isEmpty();
        channel.finishAndReleaseAll();
    }

    private static LeiosNotifyResponder notifications(EndorserStore store, EmbeddedChannel channel,
                                                        ArrayDeque<Runnable> work, int version) {
        var agent = new LeiosNotifyResponder(store, work::add, 9000, slot -> Instant.now().getEpochSecond() - 10);
        agent.setChannel(channel);
        agent.setProtocolVersion(new AcceptVersion(version, new N2NVersionData(164, false, 0, false)));
        return agent;
    }

    private byte[] announcement() {
        var header = RawBlock.of(parent).header().bytes();
        // [4, [7, #6.24(original Dijkstra header)]]
        return ByteBuffer.allocate(9 + header.length)
                .put(HexFormat.of().parseHex("82048207d81859")).putShort((short) header.length).put(header).array();
    }

    private static byte[] notification(EmbeddedChannel channel) {
        Segment segment = channel.readOutbound();
        assertThat(segment.getProtocol()).isEqualTo(0x8000 | 18);
        return segment.getPayload();
    }

    @Test
    void offersLiveDataThenOneVotePerSessionWithoutCreatingACertificate(@TempDir Path dir) throws Exception {
        var channel = new EmbeddedChannel();
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            assertThatThrownBy(() -> db.offerEndorser(parentHash, references, txs.reversed()))
                    .isInstanceOf(IllegalArgumentException.class);
            db.offerEndorser(parentHash, references, txs);
            assertThat(db.references(request, 9000).getEndorserBlock().getCbor()).isEqualTo(references);
            var work = new ArrayDeque<Runnable>();
            var agent = notifications(db, channel, work, 16);
            for (int i = 0; i < 5; i++) agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            while (!work.isEmpty()) work.remove().run();
            assertThat(notification(channel)).isEqualTo(announcement());
            assertThat(notification(channel)).isEqualTo(new MsgLeiosBlockOffer(point, references.length).serialize());
            assertThat(notification(channel)).isEqualTo(new MsgLeiosBlockTxsOffer(point).serialize());
            assertThat(channel.outboundMessages()).isEmpty();
            var vote = LeiosRawCbor.of(new byte[] { 1 });
            db.offerVote(parentHash, vote, Instant.EPOCH);
            assertThat(db.pendingVote(point)).isEmpty();
            db.offerVote(parentHash, vote, Instant.MAX);
            agent.onNewDataAvailable();
            while (!work.isEmpty()) work.remove().run();
            assertThat(notification(channel)).isEqualTo(new MsgLeiosVotes(List.of(vote)).serialize());
            agent.onNewDataAvailable();
            while (!work.isEmpty()) work.remove().run();
            assertThat(channel.outboundMessages()).isEmpty();
            assertThat(db.getTip().getBlockHash()).isEqualTo(parentHash);
            db.storeBlockHeader(hash, 31396L, 655229L, RawBlock.of(child).header().bytes());
            assertThat(db.pendingVote(point)).isEmpty();
            assertThat(db.pendingEndorser()).isEmpty();
            assertThatThrownBy(() -> db.references(request, 9000)).isInstanceOf(IllegalStateException.class).hasMessageContaining("Missing certifying block");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void replayingAnAbandonedParentCannotReviveItsVote(@TempDir Path dir) throws Exception {
        for (boolean origin : List.of(false, true)) {
            checkWithdrawnVote(dir.resolve(origin ? "origin" : "ancestor"), origin);
        }
    }

    private void checkWithdrawnVote(Path dir, boolean origin) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            db.forceStoreBlockHeader(new byte[32], 31394L, 655204L, new byte[]{1});
            db.forceStoreBlock(new byte[32], 31394L, 655204L, new byte[]{1});
            seedParent(db);
            db.offerEndorser(parentHash, references, txs);
            db.offerVote(parentHash, LeiosRawCbor.of(new byte[]{1}), Instant.MAX);
            assertThat(db.pendingVote(point)).isPresent();
            if (origin) db.rollbackToOrigin();
            else db.rollbackTo(655204L);
            seedParent(db);
            assertThat(db.pendingVote(point)).isEmpty();
            assertThat(db.pendingEndorser()).isEmpty();
        }
    }

    @Test
    void offersOnlyRetainedPairsAndRechecksRollback(@TempDir Path dir) throws Exception {
        var channel = new EmbeddedChannel();
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var work = new ArrayDeque<Runnable>();
            var agent = notifications(db, channel, work, 16);
            agent.offer(new LeiosPoint(point.getSlot(), new byte[32]));
            agent.offer(point);
            assertThat(work).isEmpty();
            var next = new MsgLeiosNotificationRequestNext();
            agent.receiveResponse(channel, agent.deserializeResponse(next.serialize()));
            assertThat(work).hasSize(1);
            work.remove().run();
            assertThat(notification(channel)).isEqualTo(announcement());
            agent.receiveResponse(next);
            work.remove().run();
            assertThat(notification(channel)).isEqualTo(new MsgLeiosBlockOffer(point, references.length).serialize());
            agent.receiveResponse(next);
            db.rollbackTo(point.getSlot());
            work.remove().run();
            assertThat(agent.isDone()).isTrue();
            assertThat(channel.isActive()).isFalse();
            assertThat(channel.outboundMessages()).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void notificationWindowRepliesInOrderAndCancelsOnlyUnusedCredits(@TempDir Path dir) throws Exception {
        var work = new ArrayDeque<Runnable>();
        var channel = new EmbeddedChannel() {
            int depth;
            int maxDepth;

            @Override
            public ChannelFuture writeAndFlush(Object message, ChannelPromise promise) {
                maxDepth = Math.max(maxDepth, ++depth);
                try {
                    return super.writeAndFlush(message, promise);
                } finally {
                    --depth;
                }
            }
        };
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            var agent = notifications(db, channel, work, 16);
            for (int i = 0; i < 1000; ++i) agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            assertThat(work).hasSize(1);
            work.remove().run();
            assertThat(channel.outboundMessages()).isEmpty();
            seedParent(db);
            apply(db);
            agent.onNewDataAvailable();
            while (!work.isEmpty()) work.remove().run();
            assertThat(notification(channel)).isEqualTo(announcement());
            assertThat(notification(channel)).isEqualTo(new MsgLeiosBlockOffer(point, references.length).serialize());
            assertThat(notification(channel)).isEqualTo(new MsgLeiosBlockTxsOffer(point).serialize());
            agent.offer(point);
            agent.onNewDataAvailable();
            while (!work.isEmpty()) work.remove().run();
            assertThat(channel.outboundMessages()).isEmpty();
            agent.receiveResponse(new MsgQuit());
            channel.runPendingTasks();
            assertThat(channel.maxDepth).as("inline completions must not nest writes").isEqualTo(1);
            for (int i = 0; i < 997; ++i) assertThat(notification(channel)).isEqualTo(new MsgCanceled().serialize());
            assertThat(notification(channel)).isEqualTo(new MsgDone().serialize());
            assertThat(agent.isDone()).isTrue();
            assertThat(channel.outboundMessages()).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void cancellationResumesAfterDelayedWritesAndBackpressure() {
        var channel = new EmbeddedChannel() {
            @Override
            public ChannelFuture writeAndFlush(Object message, ChannelPromise promise) {
                return write(message, promise); // The test controls when the write completes.
            }
        };
        try {
            var agent = notifications(new InMemoryChainState(), channel, new ArrayDeque<>(), 16);
            agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            agent.receiveResponse(new MsgQuit());
            assertThat(channel.outboundMessages()).isEmpty();

            var buffer = channel.unsafe().outboundBuffer();
            buffer.setUserDefinedWritability(1, false);
            channel.flush();
            assertThat(notification(channel)).isEqualTo(new MsgCanceled().serialize());
            channel.flush();
            assertThat(channel.outboundMessages()).isEmpty();

            buffer.setUserDefinedWritability(1, true);
            agent.onChannelWritabilityChanged(channel);
            channel.flush();
            assertThat(notification(channel)).isEqualTo(new MsgCanceled().serialize());
            assertThat(agent.isDone()).isFalse();
            channel.flush();
            assertThat(notification(channel)).isEqualTo(new MsgDone().serialize());
            assertThat(agent.isDone()).isTrue();
            assertThat(channel.outboundMessages()).isEmpty();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void staleCertifiedTipRemainsFetchableWithoutAnOffer(@TempDir Path dir) throws Exception {
        var channel = new EmbeddedChannel();
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var agent = new LeiosNotifyResponder(db, Runnable::run, 9000,
                    slot -> Instant.now().getEpochSecond() - 301);
            agent.setChannel(channel);
            agent.setProtocolVersion(new AcceptVersion(16, new N2NVersionData(164, false, 0, false)));
            agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            assertThat(channel.outboundMessages()).isEmpty();
            assertThat(db.references(request, 9000).getEndorserBlock().getCbor()).isEqualTo(references);
            agent.receiveResponse(new MsgQuit());
            channel.runPendingTasks();
            assertThat(notification(channel)).isEqualTo(new MsgCanceled().serialize());
            assertThat(notification(channel)).isEqualTo(new MsgDone().serialize());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void quietNotifyQuitCancelsOnceAndDropsLateCompletions() {
        var work = new ArrayDeque<Runnable>();
        var db = new InMemoryChainState();
        var channel = new EmbeddedChannel();
        var agent = notifications(db, channel, work, 16);
        agent.offer(point);
        agent.receiveResponse(new MsgLeiosNotificationRequestNext());
        agent.receiveResponse(new MsgQuit());
        assertThat(notification(channel)).isEqualTo(new MsgCanceled().serialize());
        assertThat(notification(channel)).isEqualTo(new MsgDone().serialize());
        work.remove().run();
        assertThat(agent.isDone()).isTrue();
        assertThat(channel.isActive()).isTrue();
        assertThat(channel.outboundMessages()).isEmpty();
        channel.finishAndReleaseAll();
        for (int version : List.of(15, 16)) {
            channel = new EmbeddedChannel();
            agent = notifications(db, channel, work, version);
            agent.receiveResponse(new MsgLeiosNotificationRequestNext());
            if (version == 16) {
                for (int i = 1; i < 1000; ++i) agent.receiveResponse(new MsgLeiosNotificationRequestNext());
                assertThat(channel.isActive()).isTrue();
                assertThat(work).hasSize(1);
                agent.receiveResponse(new MsgLeiosNotificationRequestNext());
                work.remove().run(); // Late lookup after the peer exceeded its window.
                assertThat(channel.outboundMessages()).isEmpty();
            }
            assertThat(channel.isActive()).isFalse();
            assertThat(work).isEmpty();
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void rocksRestartAndRollback(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            assertThatThrownBy(() -> db.readCertifiedBlock(parentHash)).hasMessageContaining("Missing");
            apply(db);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            check(db);
            var rocks = (RocksDB) db.getDb();
            var metadata = (ColumnFamilyHandle) db.getColumnFamilyHandle("metadata");
            byte[] key = EndorserData.key(hash);
            byte[] saved = rocks.get(metadata, key);
            rocks.delete(metadata, key);
            assertThatThrownBy(() -> db.references(request, 9000)).hasMessageContaining("Missing");
            assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                    .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class).hasRootCauseMessage("Missing certified block or companion");
            byte[] broken = saved.clone();
            broken[broken.length - 1] ^= 1;
            rocks.put(metadata, key, broken);
            assertThatThrownBy(() -> db.references(request, 9000)).hasMessageContaining("transaction");
            assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                    .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
            rocks.put(metadata, key, saved);
            rewind(db);
        }
    }

    @Test
    void pruneAndRestoreKeepCompanionWithItsCertifier(@TempDir Path dir) throws Exception {
        var committee = new LeiosCommittee(LeiosVoteFixture.epoch30Snapshot());
        var params = LeiosVoteFixture.enactedParameters();
        var snapshot = dir.resolve("snapshot").toString();
        try (var db = new DirectRocksDBChainState(dir.resolve("chain").toString())) {
            seedParent(db);
            apply(db);
            var pruner = new BlockPruner(db, db, 1, 100);
            pruner.pruneOnce();
            assertThat(db.getBlock(parentHash)).isNull();
            check(db);
            assertThat(db.readVerifiedEnvelope(hash, committee, params, 1000, LeiosVoteFixture::musashiEpoch)
                    .getTransactionBodies()).hasSize(236);
            var earlier = new LeiosCommittee(LeiosVoteFixture.epoch14Snapshot());
            assertThatThrownBy(() -> db.readVerifiedEnvelope(hash, earlier, params, 1000, LeiosVoteFixture::musashiEpoch))
                    .hasMessageContaining("epoch");
            db.createSnapshot(snapshot);

            byte[] next = new byte[32];
            db.forceStoreBlockHeader(next, 31397L, 655234L, new byte[]{1});
            db.forceStoreBlock(next, 31397L, 655234L, new byte[]{2});
            pruner.pruneOnce();
            assertThat(db.getBlock(hash)).isNull();
            assertThat(db.companion(hash)).isNull();
            assertThat(db.getBlockHeader(hash)).isNotNull();
            assertThatThrownBy(() -> db.references(request, 9000)).hasMessageContaining("Missing certifying block");
            assertThatThrownBy(() -> db.readVerifiedEnvelope(hash, committee, params, 1000, LeiosVoteFixture::musashiEpoch))
                    .hasMessageContaining("Missing certifying block");
            db.restoreFromSnapshot(snapshot);
            assertThat(db.readVerifiedEnvelope(hash, committee, params, 1000, LeiosVoteFixture::musashiEpoch)
                    .getTransactionBodies()).hasSize(236);
            assertThat(db.getTip().getBlockHash()).isEqualTo(hash);
            assertThat(db.getBlock(parentHash)).isNull();
            check(db);
        }
    }

    @Test
    void ordinaryBodyNeedsNoResolver() throws Exception {
        byte[] inline = fixture("block-31573");
        var block = StoredBlockUtil.decodeCompleteBlock(inline, ignored -> {
            throw new AssertionError("Unexpected EB lookup");
        });
        assertThat(block.getTransactionBodies()).isNotEmpty();
    }

    @Test
    void aCanonicalMutationDuringPointResolutionInvalidatesTheReply() throws Exception {
        var db = new InMemoryChainState() {
            boolean changing;

            @Override public OptionalLong canonicalMutationSequence() {
                return OptionalLong.of(changing ? 2 : 0);
            }

            @Override public Long getBlockNumberBySlot(Long slot) {
                changing = true;
                return super.getBlockNumberBySlot(slot);
            }

            @Override public byte[] getBlockByNumber(Long number) {
                return number == 31395L ? parent : super.getBlockByNumber(number);
            }
        };
        db.storeBlockHeader(parentHash, 31395L, 655205L, RawBlock.of(parent).header().bytes());
        db.storeBlock(parentHash, 31395L, 655205L, new byte[]{0});
        db.storeBlockHeader(hash, 31396L, 655229L, RawBlock.of(child).header().bytes());
        db.storeCertifiedBlock(child, references, txs);
        db.changing = false;
        assertThatThrownBy(() -> db.references(request, 9000)).hasMessageContaining("Chain changed");
    }

    @Test
    void memoryRollback() throws Exception {
        var db = new InMemoryChainState() {
            @Override public byte[] getBlockByNumber(Long number) {
                return number == 31395L ? parent : super.getBlockByNumber(number);
            }
        };
        db.storeBlockHeader(parentHash, 31395L, 655205L, RawBlock.of(parent).header().bytes());
        db.storeBlock(parentHash, 31395L, 655205L, new byte[]{0});
        apply(db);
        rewind(db);
        db.storeBlockHeader(new byte[32], 31396L, 655229L, new byte[]{1});
        assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                .hasRootCauseMessage("Certifying block is outside the selected chain");
    }

    @Test
    void peerExhaustionLeavesTheCertifiedTipResumable(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var first = new PeerEndpoint("one", 3001, 164);
            var second = new PeerEndpoint("two", 3001, 164);
            var wrong = new PeerEndpoint("other", 3001, 1);
            var attempts = new ArrayList<PeerEndpoint>();
            PeerClientFactory unavailable = (endpoint, start) -> {
                assertThat(start).isEqualTo(new Point(655229L, HexFormat.of().formatHex(hash)));
                attempts.add(endpoint);
                throw new IllegalStateException("No connection");
            };
            var timeout = Duration.ofSeconds(2);
            LeiosRangeSync.fetch(db, 31396, List.of(first), unavailable, timeout);
            assertThatThrownBy(() -> LeiosRangeSync.fetch(db, 31397, List.of(first, wrong), unavailable, timeout))
                    .hasMessageContaining("share a network");
            assertThat(attempts).isEmpty();
            assertThatThrownBy(() -> LeiosRangeSync.fetch(db, 31397, List.of(first, first, second), unavailable, timeout))
                    .hasMessageContaining("exhausted").satisfies(failure -> assertThat(failure.getSuppressed()).hasSize(2));
            assertThat(attempts).containsExactly(first, second);
            check(db);
        }
    }

    private void seedParent(DirectRocksDBChainState db) throws Exception {
        db.forceStoreBlockHeader(parentHash, 31395L, 655205L, RawBlock.of(parent).header().bytes());
        // The historical fixture starts at an authenticated predecessor. Its earlier EB
        // is absent. Seed the historical body row directly, never through the new writer.
        db.forceStoreBlock(parentHash, 31395L, 655205L, new byte[]{0});
        ((RocksDB) db.getDb()).put((ColumnFamilyHandle) db.getColumnFamilyHandle("blocks"), parentHash, parent);
    }

    private void apply(EndorserStore db) throws Exception {
        db.storeBlockHeader(hash, 31396L, 655229L, RawBlock.of(child).header().bytes());
        assertThatThrownBy(() -> db.storeBlock(hash, 31396L, 655229L, child))
                .hasMessageContaining("requires endorser data");
        assertThatThrownBy(() -> db.storeCertifiedBlock(child, references, txs.subList(1, txs.size())))
                .hasMessageContaining("count");
        Collections.swap(txs, 0, 1);
        assertThatThrownBy(() -> db.storeCertifiedBlock(child, references, txs))
                .isInstanceOf(IllegalArgumentException.class);
        Collections.swap(txs, 0, 1);
        assertThat(db.getBlock(hash)).isNull();
        assertThat(db.companion(hash)).isNull();
        String expected = HexFormat.of().formatHex(hash);
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655229, null, List.of()))
                .hasMessageContaining("metadata");
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655230, references, txs))
                .hasMessageContaining("metadata");
        db.appendRankingBlock(child, expected, 31396, 655229, references, txs);
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655229, references, txs))
                .hasMessageContaining("selected chain");
        assertThatThrownBy(() -> db.resumeAt(new Point(655205L, expected)))
                .hasMessageContaining("cursor");
        db.resumeAt(new Point(655229L, expected));
        check(db);
    }

    private void rewind(EndorserStore db) throws Exception {
        db.rollbackTo(655205L);
        assertThat(db.companion(hash)).isNull();
        assertThat(db.getBlock(hash)).isNull();
        assertThat(db.getBlockByNumber(31395L)).isEqualTo(parent);
        assertThatThrownBy(() -> db.references(request, 9000)).hasMessageContaining("No selected certifier");
        apply(db);
    }

    private void check(EndorserStore db) throws Exception {
        assertThat(db.getBlock(hash)).isEqualTo(child);
        assertThat(db.references(request, 9000).serialize()).isEqualTo(fixture("msg-leios-block-d0a14566"));
        var all = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(236),
                MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING);
        assertThat(db.transactions(all, 310000).serialize()).isEqualTo(fixture("msg-leios-block-txs-d0a14566"));
        var wrong = new MsgLeiosBlockRequest(new LeiosPoint(point.getSlot(), new byte[32]));
        assertThatThrownBy(() -> db.references(wrong, 9000)).hasMessageContaining("Unknown endorser point");
        var complete = EndorserStore.decodeCompleteBlock(db, db.getBlockByNumber(31396L));
        assertThat(complete.getLeiosEndorserBlock().getTxCount()).isEqualTo(236);
        assertThatThrownBy(() -> StoredBlockUtil.decodeCompleteBlock(child, ignored -> null))
                .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
        assertThatThrownBy(() -> StoredBlockUtil.decodeCompleteBlock(child, ignored -> complete.toBuilder()
                .transactionBodies(List.of()).build())).isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
        assertThat(complete.getTransactionBodies()).hasSize(236);
        String ids = complete.getTransactionBodies().stream().map(tx -> tx.getTxHash())
                .collect(Collectors.joining("\n", "", "\n"));
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(ids.getBytes(StandardCharsets.US_ASCII))))
                .isEqualTo("26cc23b6553f065602a01445e2bf6c3e6122c779be4eb039f74d097c997ae46a");
        var corrupt = db.companion(hash);
        corrupt[corrupt.length - 1] ^= 1;
        assertThatThrownBy(() -> EndorserData.assemble(child, corrupt)).hasMessageContaining("transaction");
        assertThatThrownBy(() -> EndorserData.assemble(child, null)).hasMessageContaining("Missing");
    }

    private static byte[] fixture(String name) throws IOException {
        try (var in = EndorserStoreTest.class.getResourceAsStream("/dijkstra/musashi-w49/" + name + ".cbor")) {
            return in.readAllBytes();
        }
    }

    @Test
    void runningRelayAcceptsV16TransactionsAndServesCertifiedData(@TempDir Path dir) throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var received = new CompletableFuture<byte[]>();
        var admission = new TransactionAdmission() {
            @Override public String admitTransaction(byte[] tx, String origin) {
                received.complete(tx);
                return HexFormat.of().formatHex(RawTx.of(tx).txId());
            }
            @Override public int mempoolSize() { return 0; }
        };
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            apply(db);
            var server = new ServeSubsystem(port, 164, db, admission, false, LoggerFactory.getLogger(getClass()));
            server.configureLeios(DijkstraGenesis.read(Path.of(getClass()
                    .getResource("/dijkstra/musashi-w49a-genesis.json").toURI()).toString(), null),
                    slot -> Instant.now().getEpochSecond() - 10);
            try {
                server.start();
                exchangeTransaction(port, 10);
                assertThat(received.get(5, TimeUnit.SECONDS)).isEqualTo(submission());
                assertThat(LeiosNotifyTest.verifyOffer("127.0.0.1", port, 15)).isEqualTo(point);
            } finally {
                server.stop();
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "YANO_ISOLATED_MUSASHI_PORT", matches = "[0-9]+")
    void submitsHistoricalBodyToIsolatedHaskellPeer() throws Exception {
        // Only the local, disconnected W49a reference. The transaction is already spent.
        int port = Integer.parseInt(System.getenv("YANO_ISOLATED_MUSASHI_PORT"));
        // W49 TxSubmissionLogicV2 waits 60 seconds before the first request.
        exchangeTransaction(port, 120);
    }

    private byte[] submission() {
        return MempoolEntry.submissionBytes(txs.getFirst(), TxBodyType.DIJKSTRA);
    }

    @Test
    void mempoolOmitsOnlyTheBlockValidityFlag() throws Exception {
        var hex = HexFormat.of();
        assertThat(MempoolEntry.submissionBytes(hex.parseHex("84a0a0a10001f5"), TxBodyType.DIJKSTRA))
                .isEqualTo(hex.parseHex("83a0a0a10001"));
        assertThatThrownBy(() -> MempoolEntry.submissionBytes(hex.parseHex("84a0a0f6f4"), TxBodyType.DIJKSTRA))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("phase-2-invalid");
        var block = RawTx.of(txs.getFirst());
        var bytes = submission();
        var wire = RawTx.of(bytes);
        assertThat(wire.span().size()).isEqualTo(3);
        assertThat(wire.txId()).isEqualTo(block.txId());
        assertThat(wire.witnessSet().bytes()).isEqualTo(block.witnessSet().bytes());
        HaskellPolicy.checkDijkstraTransaction(wire);
        assertThat(TxProjection.of(bytes).txHash()).isEqualTo(HexFormat.of().formatHex(block.txId()));
        assertThat(MempoolEntry.submissionBytes(bytes, TxBodyType.DIJKSTRA)).isSameAs(bytes);
        assertThat(MempoolEntry.submissionBytes(txs.getFirst(), TxBodyType.CONWAY)).isSameAs(txs.getFirst());
    }

    private void exchangeTransaction(int port, int timeoutSeconds) throws Exception {
        var tx = submission();
        var id = RawTx.of(txs.getFirst()).txId();
        var requested = new CompletableFuture<List<TxId>>();
        var acknowledged = new CompletableFuture<Integer>();
        var peer = DefaultPeerClientFactory.supervisedLeios().create(
                new PeerEndpoint("127.0.0.1", port, 164), Point.ORIGIN);
        try {
            peer.connect(new BlockChainDataListener() {
                public Function<String, BlockHeader> leiosParentLookup() { return hash -> null; }
            }, new TxSubmissionListener() {
                public void handleRequestTxs(RequestTxs message) { requested.complete(message.getTxIds()); }
                public void handleRequestTxIdsBlocking(RequestTxIds message) { recordAck(message); }
                public void handleRequestTxIdsNonBlocking(RequestTxIds message) { recordAck(message); }
                private void recordAck(RequestTxIds message) {
                    if (message.getAckTxIds() != 0) acknowledged.complete(Short.toUnsignedInt(message.getAckTxIds()));
                }
            });
            assertThat(peer.getProtocolVersion().orElseThrow().getVersionNumber()).isEqualTo(16);
            peer.enableTxSubmission();
            peer.submitTxBytes(HexFormat.of().formatHex(id), tx, TxBodyType.DIJKSTRA);
            assertThat(requested.get(timeoutSeconds, TimeUnit.SECONDS)).containsExactly(new TxId(TxBodyType.DIJKSTRA.getEra(), id));
            assertThat(acknowledged.get(timeoutSeconds, TimeUnit.SECONDS)).isOne();
        } finally {
            peer.stop();
        }
    }
}
