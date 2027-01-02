package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.network.server.LocalNodeServer;
import com.bloxbean.cardano.yaci.core.network.server.N2CProviders;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.kernel.Subsystem;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Owns the local node-to-client socket server. It is separate from the node-to-node server and runs whenever a
 * socket path is configured. A provider left {@code null} switches its mini-protocol off.
 */
public final class LocalServeSubsystem implements Subsystem {
    private static final Logger log = LoggerFactory.getLogger(LocalServeSubsystem.class);
    private static final int PROVIDER_THREADS = 16;
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(3);

    private final Path socketPath;
    private final ChainState chain;
    private final LocalStateProvider state;
    private final LocalTxSubmissionProvider submit;
    private final YanoTxMonitorProvider monitor;
    private final Function<N2CProviders, LocalNodeServer> serverFactory;

    private LocalNodeServer server;
    private ExecutorService providerExecutor;

    /**
     * @param socketPath the Unix socket to listen on; {@code null} keeps the server off
     */
    public LocalServeSubsystem(Path socketPath,
                               long protocolMagic,
                               ChainState chain,
                               LocalStateProvider state,
                               LocalTxSubmissionProvider submit,
                               YanoTxMonitorProvider monitor) {
        this(socketPath, chain, state, submit, monitor,
                providers -> new LocalNodeServer(socketPath, protocolMagic, providers));
    }

    /** @param serverFactory builds the socket server over the providers; tests substitute a failing one */
    LocalServeSubsystem(Path socketPath,
                        ChainState chain,
                        LocalStateProvider state,
                        LocalTxSubmissionProvider submit,
                        YanoTxMonitorProvider monitor,
                        Function<N2CProviders, LocalNodeServer> serverFactory) {
        this.socketPath = socketPath;
        this.chain = Objects.requireNonNull(chain, "chain");
        this.state = state;
        this.submit = submit;
        this.monitor = monitor;
        this.serverFactory = Objects.requireNonNull(serverFactory, "serverFactory");
    }

    @Override
    public String name() {
        return "serve-local";
    }

    @Override
    public synchronized void start() {
        if (socketPath == null || server != null) {
            return;
        }
        AtomicInteger threads = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(PROVIDER_THREADS, task -> {
            Thread thread = new Thread(task, "n2c-provider-" + threads.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        LocalNodeServer local =
                serverFactory.apply(new N2CProviders(new ServedChain(chain), state, submit, monitor, executor));
        try {
            if (monitor != null) {
                monitor.start();
            }
            local.start();
        } catch (RuntimeException e) {
            if (monitor != null) {
                monitor.stop();
            }
            executor.shutdownNow();
            throw e;
        }
        providerExecutor = executor;
        server = local;
        log.info("Local node-to-client server listening on {}", socketPath);
    }

    @Override
    public synchronized void stop() {
        LocalNodeServer local = server;
        if (local == null) {
            return;
        }
        server = null;
        ExecutorService executor = providerExecutor;
        providerExecutor = null;
        try {
            local.shutdown();
        } finally {
            try {
                if (monitor != null) {
                    monitor.stop();
                }
            } finally {
                drain(executor);
            }
        }
    }

    /**
     * Lets the queued work finish before the pool goes: closing the connections queues each held snapshot's release
     * on this pool, and a release dropped here would never run.
     */
    private static void drain(ExecutorService executor) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(DRAIN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Local node-to-client provider calls still running after {}; interrupting them",
                        DRAIN_TIMEOUT);
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stop();
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    /** Wakes the clients waiting at the tip; a no-op while the server is off. */
    public synchronized void notifyNewDataAvailable() {
        if (server != null) {
            server.notifyNewDataAvailable();
        }
    }

    /**
     * The chain as the local socket serves it: a point counts only while its block body is stored, so a client that
     * asks for a pruned point gets IntersectNotFound instead of an intersection it cannot be served from. Read-only.
     */
    private record ServedChain(ChainState chain) implements ChainState {
        @Override
        public boolean hasPoint(Point point) {
            return chain.hasPoint(point)
                    && (point.getHash() == null || chain.hasBlock(HexUtil.decodeHexString(point.getHash())));
        }

        @Override
        public byte[] getBlock(byte[] blockHash) {
            return chain.getBlock(blockHash);
        }

        @Override
        public boolean hasBlock(byte[] blockHash) {
            return chain.hasBlock(blockHash);
        }

        @Override
        public byte[] getBlockHeader(byte[] blockHash) {
            return chain.getBlockHeader(blockHash);
        }

        @Override
        public byte[] getBlockByNumber(Long blockNumber) {
            return chain.getBlockByNumber(blockNumber);
        }

        @Override
        public byte[] getBlockHeaderByNumber(Long blockNumber) {
            return chain.getBlockHeaderByNumber(blockNumber);
        }

        @Override
        public Point findNextBlock(Point currentPoint) {
            return chain.findNextBlock(currentPoint);
        }

        @Override
        public Point findNextBlockHeader(Point currentPoint) {
            return chain.findNextBlockHeader(currentPoint);
        }

        @Override
        public List<Point> findBlocksInRange(Point from, Point to) {
            return chain.findBlocksInRange(from, to);
        }

        @Override
        public Point findLastPointAfterNBlocks(Point from, long batchSize) {
            return chain.findLastPointAfterNBlocks(from, batchSize);
        }

        @Override
        public Point getFirstBlock() {
            return chain.getFirstBlock();
        }

        @Override
        public Long getBlockNumberBySlot(Long slot) {
            return chain.getBlockNumberBySlot(slot);
        }

        @Override
        public Long getSlotByBlockNumber(Long blockNumber) {
            return chain.getSlotByBlockNumber(blockNumber);
        }

        @Override
        public ChainTip getTip() {
            return chain.getTip();
        }

        @Override
        public ChainTip getHeaderTip() {
            return chain.getHeaderTip();
        }

        @Override
        public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {
            throw readOnly();
        }

        @Override
        public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) {
            throw readOnly();
        }

        @Override
        public void rollbackTo(Long slot) {
            throw readOnly();
        }

        private static UnsupportedOperationException readOnly() {
            return new UnsupportedOperationException("the local socket serves the chain read-only");
        }
    }
}
