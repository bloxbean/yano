package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.FindIntersect;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.IntersectNotFoundSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.serializers.RollbackwardSerializer;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.ProposedVersions;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgAcquire;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.api.events.MemPoolTransactionReceivedEvent;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.events.PropagatingEventBus;
import org.yanoproject.runtime.ledger.canonical.CanonicalSnapshotSource;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.server.local.EraHistory.EraBoundsInput;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class LocalServeSubsystemTest {
    private static final long MAGIC = 2;
    private static final int CHAIN_SYNC = 5;
    private static final int LOCAL_STATE_QUERY = 7;
    private static final byte[] REQUEST_NEXT = HexUtil.decodeHexString("8100");

    @TempDir
    Path dir;

    private final List<SocketChannel> connections = new ArrayList<>();
    private LocalServeSubsystem subsystem;

    @AfterEach
    void cleanUp() throws IOException {
        for (SocketChannel connection : connections) {
            connection.close();
        }
        if (subsystem != null) {
            subsystem.stop();
        }
    }

    @Test
    void servesChainSyncFromChainState() throws Exception {
        InMemoryChainState chain = new InMemoryChainState();
        byte[][] blocks = new byte[3][];
        for (int n = 1; n <= 3; n++) {
            blocks[n - 1] = storedBlock(n);
            chain.storeBlock(hash(n), (long) n, 10L * n, blocks[n - 1]);
        }
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, null, null, null);
        subsystem.start();

        SocketChannel connection = connect(socket);
        send(connection, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);
        send(connection, REQUEST_NEXT);
        assertThat(RollbackwardSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);

        for (byte[] block : blocks) {
            send(connection, REQUEST_NEXT);
            assertThat(rollForwardBlock(read(connection), block.length)).isEqualTo(block);
        }
    }

    @Test
    void prunedBodyGivesIntersectNotFound() throws Exception {
        InMemoryChainState chain = new InMemoryChainState();
        chain.storeBlockHeader(hash(1), 1L, 10L, storedBlock(1));
        chain.storeBlock(hash(2), 2L, 20L, storedBlock(2));
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, null, null, null);
        subsystem.start();

        SocketChannel connection = connect(socket);
        send(connection, new FindIntersect(new Point[]{new Point(10, HexUtil.encodeHexString(hash(1)))}).serialize());
        assertThat(IntersectNotFoundSerializer.INSTANCE.deserialize(read(connection))).isNotNull();

        send(connection, new FindIntersect(new Point[]{new Point(20, HexUtil.encodeHexString(hash(2)))}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(read(connection)).getPoint().getSlot())
                .isEqualTo(20);
    }

    @Test
    void prunedFirstBlockClosesConnectionOnRequestNext() throws Exception {
        PrunableChain chain = new PrunableChain(2);
        chain.prune(1);
        SocketChannel connection = startAndIntersectAtOrigin(chain);

        send(connection, REQUEST_NEXT);

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server closes the connection").isEqualTo(-1);
    }

    @Test
    void successorPrunedAfterASentBlockClosesConnection() throws Exception {
        PrunableChain chain = new PrunableChain(2);
        SocketChannel connection = startAndIntersectAtOrigin(chain);
        send(connection, REQUEST_NEXT);
        assertThat(rollForwardBlock(read(connection), 7)).isEqualTo(storedBlock(1));
        chain.prune(2);

        send(connection, REQUEST_NEXT);

        assertThat(connection.read(ByteBuffer.allocate(1))).as("the server closes the connection").isEqualTo(-1);
    }

    @Test
    void offWhenSocketPathEmpty() throws Exception {
        subsystem = new LocalServeSubsystem(null, MAGIC, new InMemoryChainState(), null, null, null);
        subsystem.start();

        assertThat(subsystem.isRunning()).isFalse();
        try (var files = Files.list(dir)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void stopCancelsTheTxMonitorWaiters() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PropagatingEventBus bus = new PropagatingEventBus()) {
            InMemoryChainState chain = new InMemoryChainState();
            YanoTxMonitorProvider monitor =
                    new YanoTxMonitorProvider(List::of, chain::getTip, () -> 1024, bus, scheduler);
            subsystem = new LocalServeSubsystem(dir.resolve("n.sock"), MAGIC, chain, null, null, monitor);
            subsystem.start();
            CompletableFuture<MempoolSnapshot> waiter = monitor.changedAfter(monitor.current().version());

            subsystem.stop();

            assertThat(waiter).isCancelled();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void aMonitorThatFailsToStartIsStoppedAgain() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PropagatingEventBus bus = new PropagatingEventBus()) {
            InMemoryChainState chain = new InMemoryChainState();
            YanoTxMonitorProvider monitor = new YanoTxMonitorProvider(() -> {
                throw new IllegalStateException("mempool unavailable");
            }, chain::getTip, () -> 1024, bus, scheduler);
            subsystem = new LocalServeSubsystem(dir.resolve("n.sock"), MAGIC, chain, null, null, monitor);

            assertThatThrownBy(subsystem::start).hasMessage("mempool unavailable");

            assertThat(subsystem.isRunning()).isFalse();
            assertThat(bus.subscribers(MemPoolTransactionReceivedEvent.class)).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void stopReleasesTheSnapshotAClientStillHolds() throws Exception {
        InMemoryChainState chain = new InMemoryChainState();
        chain.storeBlock(hash(1), 1L, 10L, storedBlock(1));
        CanonicalStateGate gate = new CanonicalStateGate(chain::getTip);
        gate.configureEpochCalculator(slot -> 0);
        // the release takes a moment, as freeing a RocksDB snapshot can: stop() must wait for it, not abandon it
        gate.installSnapshotSource(tip -> new CanonicalSnapshotSource.Captured(null, null, null,
                () -> pauseUninterruptibly(Duration.ofMillis(300))));
        gate.refreshTip();
        YanoLocalStateProvider state = new YanoLocalStateProvider(() -> gate, chain,
                new YanoLocalStateProvider.Sources(MAGIC, () -> Instant.EPOCH,
                        () -> new EraBoundsInput(4320, 20000, 432, 86400, 1000, 432, 0.05, Map.of()),
                        epoch -> ProtocolParamUpdate.builder().minFeeA(44).build(), () -> null));
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, state, null, null);
        subsystem.start();
        SocketChannel connection = connect(socket);
        send(connection, LOCAL_STATE_QUERY, new MsgAcquire(null).serialize());
        assertThat(HexUtil.encodeHexString(read(connection))).as("MsgAcquired").isEqualTo("8101");
        assertThat(gate.liveSnapshotCount()).isOne();

        subsystem.stop();

        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void aServerThatFailsToShutDownStillStopsTheMonitorAndThePool() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try (PropagatingEventBus bus = new PropagatingEventBus()) {
            InMemoryChainState chain = new InMemoryChainState();
            YanoTxMonitorProvider monitor =
                    new YanoTxMonitorProvider(List::of, chain::getTip, () -> 1024, bus, scheduler);
            Path socket = dir.resolve("n.sock");
            AtomicReference<ExecutorService> pool = new AtomicReference<>();
            subsystem = new LocalServeSubsystem(socket, chain, null, null, monitor, providers -> {
                pool.set((ExecutorService) providers.providerExecutor());
                return new LocalNodeServer(socket, MAGIC, providers) {
                    @Override
                    public synchronized void shutdown() {
                        super.shutdown();
                        throw new IllegalStateException("shutdown failed");
                    }
                };
            });
            subsystem.start();
            CompletableFuture<MempoolSnapshot> waiter = monitor.changedAfter(monitor.current().version());

            assertThatThrownBy(subsystem::stop).hasMessage("shutdown failed");

            assertThat(subsystem.isRunning()).isFalse();
            assertThat(waiter).isCancelled();
            assertThat(bus.subscribers(MemPoolTransactionReceivedEvent.class)).isEmpty();
            assertThat(pool.get().isShutdown()).isTrue();
        } finally {
            scheduler.shutdownNow();
        }
    }

    private SocketChannel startAndIntersectAtOrigin(ChainState chain) throws IOException {
        Path socket = dir.resolve("n.sock");
        subsystem = new LocalServeSubsystem(socket, MAGIC, chain, null, null, null);
        subsystem.start();
        SocketChannel connection = connect(socket);
        send(connection, new FindIntersect(new Point[]{Point.ORIGIN}).serialize());
        assertThat(IntersectFoundSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);
        send(connection, REQUEST_NEXT);
        assertThat(RollbackwardSerializer.INSTANCE.deserialize(read(connection)).getPoint())
                .isEqualTo(Point.ORIGIN);
        return connection;
    }

    private SocketChannel connect(Path socket) throws IOException {
        SocketChannel channel = SocketChannel.open(UnixDomainSocketAddress.of(socket));
        connections.add(channel);
        send(channel, 0, new ProposedVersions(N2CVersionTableConstant.v17ToV23(MAGIC)).serialize());
        assertThat(read(channel)[1]).as("MsgAcceptVersion").isEqualTo((byte) 1);
        return channel;
    }

    /** Blocks 1..n in slots 10n, whose bodies can be pruned afterwards: the index keeps the point, the body is gone. */
    private static final class PrunableChain implements ChainState {
        private final InMemoryChainState chain = new InMemoryChainState();
        private final Set<String> pruned = ConcurrentHashMap.newKeySet();
        private final ChainState view = (ChainState) Proxy.newProxyInstance(
                ChainState.class.getClassLoader(), new Class<?>[]{ChainState.class}, (proxy, method, args) -> {
                    if ((method.getName().equals("getBlock") || method.getName().equals("hasBlock"))
                            && pruned.contains(HexUtil.encodeHexString((byte[]) args[0]))) {
                        return method.getReturnType() == boolean.class ? (Object) false : null;
                    }
                    try {
                        return method.invoke(chain, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        PrunableChain(int blocks) {
            for (int n = 1; n <= blocks; n++) {
                chain.storeBlock(hash(n), (long) n, 10L * n, storedBlock(n));
            }
        }

        void prune(int n) {
            pruned.add(HexUtil.encodeHexString(hash(n)));
        }

        @Override public void storeBlock(byte[] h, Long n, Long s, byte[] b) { view.storeBlock(h, n, s, b); }
        @Override public byte[] getBlock(byte[] h) { return view.getBlock(h); }
        @Override public boolean hasBlock(byte[] h) { return view.hasBlock(h); }
        @Override public void storeBlockHeader(byte[] h, Long n, Long s, byte[] b) { view.storeBlockHeader(h, n, s, b); }
        @Override public byte[] getBlockHeader(byte[] h) { return view.getBlockHeader(h); }
        @Override public byte[] getBlockByNumber(Long n) { return view.getBlockByNumber(n); }
        @Override public byte[] getBlockHeaderByNumber(Long n) { return view.getBlockHeaderByNumber(n); }
        @Override public Point findNextBlock(Point p) { return view.findNextBlock(p); }
        @Override public Point findNextBlockHeader(Point p) { return view.findNextBlockHeader(p); }
        @Override public List<Point> findBlocksInRange(Point a, Point b) { return view.findBlocksInRange(a, b); }
        @Override public Point findLastPointAfterNBlocks(Point p, long n) { return view.findLastPointAfterNBlocks(p, n); }
        @Override public boolean hasPoint(Point p) { return view.hasPoint(p); }
        @Override public Point getFirstBlock() { return view.getFirstBlock(); }
        @Override public Long getBlockNumberBySlot(Long s) { return view.getBlockNumberBySlot(s); }
        @Override public Long getSlotByBlockNumber(Long n) { return view.getSlotByBlockNumber(n); }
        @Override public void rollbackTo(Long s) { view.rollbackTo(s); }
        @Override public ChainTip getTip() { return view.getTip(); }
        @Override public ChainTip getHeaderTip() { return view.getHeaderTip(); }
    }

    private static void pauseUninterruptibly(Duration pause) {
        long end = System.nanoTime() + pause.toNanos();
        boolean interrupted = false;
        for (long left = pause.toNanos(); left > 0; left = end - System.nanoTime()) {
            try {
                Thread.sleep(Duration.ofNanos(left));
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** An indefinite-length array {@code [6, h'n n n']}: never the canonical form, so a re-encode would show. */
    private static byte[] storedBlock(int n) {
        return new byte[]{(byte) 0x9f, 0x06, 0x43, (byte) n, (byte) n, (byte) n, (byte) 0xff};
    }

    private static byte[] hash(int n) {
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) n);
        return hash;
    }

    /** The stored block inside {@code [2, tag24(bstr(block)), tip]}: 83 02 d8 18 47 then the block. */
    private static byte[] rollForwardBlock(byte[] message, int blockLength) {
        assertThat(HexUtil.encodeHexString(message)).startsWith("8302d81847");
        return Arrays.copyOfRange(message, 5, 5 + blockLength);
    }

    private static void send(SocketChannel channel, byte[] payload) throws IOException {
        send(channel, CHAIN_SYNC, payload);
    }

    private static void send(SocketChannel channel, int protocol, byte[] payload) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(0).putShort((short) protocol).putShort((short) payload.length).put(payload).flip();
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static byte[] read(SocketChannel channel) throws IOException {
        ByteBuffer header = readFully(channel, 8);
        header.getInt();
        header.getShort();
        byte[] payload = new byte[header.getShort() & 0xFFFF];
        readFully(channel, payload.length).get(payload);
        return payload;
    }

    private static ByteBuffer readFully(SocketChannel channel, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(n);
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) {
                throw new IOException("closed before " + n + " bytes were read");
            }
        }
        return buf.flip();
    }
}
