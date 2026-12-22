package org.yanoproject.runtime.server;

import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.network.server.AgentFactory;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.VersionTable;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.peersharing.PeerSharingServerAgent;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionConfig;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.slf4j.Logger;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.p2p.connection.RelayConnectionInfo;
import org.yanoproject.p2p.connection.RelayConnectionManager;
import org.yanoproject.p2p.governor.PeerStoreEntry;
import org.yanoproject.p2p.peersharing.RelayPeerSharingProvider;
import org.yanoproject.p2p.tx.diffusion.TxDiffusion;
import org.yanoproject.runtime.chain.EndorserStore;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.handlers.YaciTxSubmissionHandler;
import org.yanoproject.runtime.kernel.Subsystem;
import org.yanoproject.runtime.kernel.SubsystemHealth;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.tx.TransactionAdmission;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * Owns the N2N server lifecycle and transaction-submission handler.
 */
public final class ServeSubsystem implements Subsystem {
    private final boolean appOnly;
    private final EraBoundary boundary;
    private boolean requested;
    private final int serverPort;
    private final long protocolMagic;
    private final ChainState chainState;
    private final TransactionAdmission transactionAdmission;
    private ProtocolParamUpdate leios;
    private LongUnaryOperator slotToUnixTime;
    private final boolean blockProducerMode;
    private final Supplier<TxDiffusion> txDiffusionSupplier;
    private final boolean relayAutoDiscovery;
    private final String advertisedHost;
    private final int advertisedPort;
    private final boolean allowPrivateRelayAddresses;
    private final Supplier<List<PeerStoreEntry>> peerStoreSupplier;
    private final RelayConnectionManager relayConnectionManager;
    private final Logger log;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile NodeServer nodeServer;
    private volatile YaciTxSubmissionHandler txSubmissionHandler;
    private volatile Thread serverThread;
    private volatile List<AgentFactory> appLayerAgentFactories = List.of();

    public ServeSubsystem(int serverPort,
                          long protocolMagic,
                          ChainState chainState,
                          TransactionAdmission transactionAdmission,
                          boolean blockProducerMode,
                          Logger log) {
        this(serverPort, protocolMagic, chainState, transactionAdmission, blockProducerMode, null, log);
    }

    public ServeSubsystem(int serverPort,
                          long protocolMagic,
                          ChainState chainState,
                          TransactionAdmission transactionAdmission,
                          boolean blockProducerMode,
                          Supplier<TxDiffusion> txDiffusionSupplier,
                          Logger log) {
        this(serverPort, protocolMagic, chainState, transactionAdmission, blockProducerMode,
                txDiffusionSupplier, false, null, 0, false, null, log);
    }

    public ServeSubsystem(int serverPort,
                          long protocolMagic,
                          ChainState chainState,
                          TransactionAdmission transactionAdmission,
                          boolean blockProducerMode,
                          Supplier<TxDiffusion> txDiffusionSupplier,
                          boolean relayAutoDiscovery,
                          String advertisedHost,
                          int advertisedPort,
                          boolean allowPrivateRelayAddresses,
                          Supplier<List<PeerStoreEntry>> peerStoreSupplier,
                          Logger log) {
        this(serverPort, protocolMagic, chainState, transactionAdmission, blockProducerMode,
                txDiffusionSupplier, relayAutoDiscovery, advertisedHost, advertisedPort,
                allowPrivateRelayAddresses, peerStoreSupplier, null, log);
    }

    public ServeSubsystem(int serverPort,
                          long protocolMagic,
                          ChainState chainState,
                          TransactionAdmission transactionAdmission,
                          boolean blockProducerMode,
                          Supplier<TxDiffusion> txDiffusionSupplier,
                          boolean relayAutoDiscovery,
                          String advertisedHost,
                          int advertisedPort,
                          boolean allowPrivateRelayAddresses,
                          Supplier<List<PeerStoreEntry>> peerStoreSupplier,
                          RelayConnectionManager relayConnectionManager,
                          Logger log) {
        this(serverPort, protocolMagic, chainState, transactionAdmission, blockProducerMode,
                txDiffusionSupplier, relayAutoDiscovery, advertisedHost, advertisedPort,
                allowPrivateRelayAddresses, peerStoreSupplier, relayConnectionManager, log, false);
    }

    public static ServeSubsystem appOnly(int serverPort, long networkMagic, Logger log) {
        return new ServeSubsystem(serverPort, networkMagic, null, null, false, null,
                false, null, 0, false, null, null, log, true);
    }

    private ServeSubsystem(int serverPort, long protocolMagic, ChainState chainState,
                           TransactionAdmission transactionAdmission, boolean blockProducerMode,
                           Supplier<TxDiffusion> txDiffusionSupplier, boolean relayAutoDiscovery,
                           String advertisedHost, int advertisedPort, boolean allowPrivateRelayAddresses,
                           Supplier<List<PeerStoreEntry>> peerStoreSupplier,
                           RelayConnectionManager relayConnectionManager, Logger log, boolean appOnly) {
        this.appOnly = appOnly;
        this.boundary = appOnly ? null : CanonicalStateGate.of(chainState).eraBoundary();
        this.serverPort = serverPort;
        this.protocolMagic = protocolMagic;
        this.chainState = appOnly ? null : Objects.requireNonNull(chainState, "chainState");
        this.transactionAdmission = appOnly ? null
                : Objects.requireNonNull(transactionAdmission, "transactionAdmission");
        this.blockProducerMode = blockProducerMode;
        this.txDiffusionSupplier = txDiffusionSupplier;
        this.relayAutoDiscovery = relayAutoDiscovery;
        this.advertisedHost = advertisedHost;
        this.advertisedPort = advertisedPort > 0 ? advertisedPort : serverPort;
        this.allowPrivateRelayAddresses = allowPrivateRelayAddresses;
        this.peerStoreSupplier = peerStoreSupplier != null ? peerStoreSupplier : List::of;
        this.relayConnectionManager = relayConnectionManager;
        this.log = Objects.requireNonNull(log, "log");
    }

    @Override
    public String name() {
        return "serve";
    }

    /**
     * Install app-layer (protocol 100+) server agent factories. When set, the
     * server also advertises the app-layer handshake version (V100) so app-chain
     * peers can negotiate it; plain Cardano peers are unaffected. Must be called
     * before {@link #start()}.
     */
    public synchronized void enableAppLayer(List<AgentFactory> agentFactories) {
        if (running.get()) throw new IllegalStateException("Register protocols before server startup");
        this.appLayerAgentFactories = agentFactories != null ? List.copyOf(agentFactories) : List.of();
    }

    /** Install only after checking genesis, storage and the validation engine, before opening the listener. */
    public synchronized void configureLeios(DijkstraGenesis.Upgrade upgrade, LongUnaryOperator slotToUnixTime) {
        if (running.get()) throw new IllegalStateException("Configure Leios before server startup");
        this.slotToUnixTime = Objects.requireNonNull(slotToUnixTime);
        leios = !appOnly && upgrade.dijkstraProfile(protocolMagic) != DijkstraProfile.DIJKSTRA_11_2
                ? upgrade.parameters() : null;
    }

    static VersionTable supportedVersions(long magic, int peerSharing, boolean app) {
        var table = app ? N2NVersionTableConstant.v11AndAboveWithAppLayer(magic, false, peerSharing, false)
                : N2NVersionTableConstant.v11AndAbove(magic, false, peerSharing, false);
        // A future Yaci default must not imply Yano can answer LeiosNotify/Fetch or V16 TxSubmission.
        for (long version : List.copyOf(table.getVersionDataMap().keySet())) {
            if (version > N2NVersionTableConstant.PROTOCOL_V15 && version < N2NVersionTableConstant.PROTOCOL_V100)
                table.remove(version);
        }
        return table;
    }

    private NodeServer createServer() {
        if (appOnly) {
            if (appLayerAgentFactories.isEmpty()) {
                throw new IllegalStateException("App-only server requires app protocol registrations");
            }
            return NodeServer.appOnly(serverPort, protocolMagic, appLayerAgentFactories);
        }
            logStartTip();

            TxDiffusion txDiffusion = txDiffusionSupplier != null ? txDiffusionSupplier.get() : null;
            txSubmissionHandler = new YaciTxSubmissionHandler(transactionAdmission, blockProducerMode, txDiffusion);
            TxSubmissionConfig txSubmissionConfig = TxSubmissionConfig.builder()
                    .batchSize(10)
                    .useBlockingMode(true)
                    .build();

            RelayPeerSharingProvider peerSharingProvider = new RelayPeerSharingProvider(
                    relayAutoDiscovery,
                    advertisedHost,
                    advertisedPort,
                    allowPrivateRelayAddresses,
                    peerStoreSupplier,
                    relayConnectionManager != null
                            ? () -> relayConnectionManager.snapshot().connections()
                            : List::of,
                    true,
                    log);
            int peerSharing = relayAutoDiscovery ? 1 : 0;
            List<AgentFactory> appFactories = appLayerAgentFactories;
            VersionTable versionTable = supportedVersions(protocolMagic, peerSharing, !appFactories.isEmpty());
            List<AgentFactory> agentFactories = new ArrayList<>();
            if (relayAutoDiscovery) {
                agentFactories.add(() -> new PeerSharingServerAgent(peerSharingProvider::peers));
            }
            if (leios != null) {
                var store = (EndorserStore) chainState;
                // Each tagged transaction adds at most seven bytes. Each EB reference
                // includes a 32-byte hash, so the references limit covers that overhead.
                int refs = Math.addExact(Math.toIntExact(leios.getMaxEndorserBlockReferencesSize()), 16);
                int txs = Math.addExact(Math.toIntExact(leios.getMaxEndorserBlockTxsSize()), refs);
                agentFactories.add(() -> new LeiosNotifyResponder(store, Thread::startVirtualThread, refs, slotToUnixTime));
                agentFactories.add(() -> new LeiosFetchResponder(store, Thread::startVirtualThread, refs, txs));
                N2NVersionTableConstant.withV16(versionTable);
            }
            agentFactories.addAll(appFactories);
            if (!appFactories.isEmpty()) {
                log.info("App-layer server agents enabled ({} factory/factories)", appFactories.size());
            }
            return new NodeServer(serverPort,
                    versionTable,
                    chainState,
                    txSubmissionHandler,
                    txSubmissionConfig,
                    agentFactories);
    }

    @Override
    public synchronized void start() {
        requested = true;
        if (boundary != null) {
            boundary.onReadinessChange(this::readinessChanged);
            if (!boundary.ready()) {
                log.warn("Cardano server paused: {}", boundary.reason());
                return;
            }
        }
        if (running.get()) {
            return;
        }
        Thread existingThread = serverThread;
        if (existingThread != null && existingThread.isAlive()) {
            throw new IllegalStateException("NodeServer is still stopping");
        }

        try {
            log.info("Starting NodeServer on port {}...", serverPort);
            log.info("Protocol magic: {}", protocolMagic);
            NodeServer server = createServer();
            if (relayConnectionManager != null) {
                server.setConnectionListener(relayConnectionManager.yaciServerConnectionListener());
            }
            nodeServer = server;

            Thread thread = new Thread(() -> {
                try {
                    server.start();
                } catch (Exception e) {
                    if (running.get()) {
                        log.error("NodeServer failed", e);
                    } else {
                        log.debug("NodeServer stopped", e);
                    }
                } finally {
                    running.set(false);
                    if (nodeServer == server) {
                        nodeServer = null;
                    }
                    if (serverThread == Thread.currentThread()) {
                        serverThread = null;
                    }
                }
            });
            thread.setDaemon(false);
            thread.setName("YanoServer");
            serverThread = thread;
            running.set(true);
            thread.start();

            Thread.sleep(2000);
            if (!running.get()) {
                nodeServer = null;
                serverThread = null;
                throw new IllegalStateException("NodeServer failed during startup");
            }

            log.info("NodeServer started successfully on port {}", serverPort);
            log.info("Server is ready to accept {} connections",
                    appOnly ? "standalone application-ledger" : "Cardano node");
            if (relayAutoDiscovery) {
                log.info("Relay peer-sharing enabled (advertised endpoint: {}:{})",
                        advertisedHost != null && !advertisedHost.isBlank() ? advertisedHost : "<none>",
                        advertisedPort);
            }
        } catch (Exception e) {
            running.set(false);
            nodeServer = null;
            serverThread = null;
            log.error("Failed to start NodeServer", e);
            throw new RuntimeException("Failed to start server", e);
        }
    }

    @Override
    public synchronized void stop() {
        stopAndAwait(Duration.ofSeconds(10));
    }

    private void readinessChanged() {
        // No server join, bind or startup sleep on the ledger or rollback thread.
        Thread.startVirtualThread(() -> {
            synchronized (this) {
                if (!requested) return;
                if (boundary.ready()) {
                    if (!running.get()) start();
                } else {
                    log.warn("Pausing Cardano server: {}", boundary.reason());
                    shutdown(Duration.ofSeconds(10));
                }
            }
        });
    }

    public synchronized boolean stopAndAwait(Duration timeout) {
        requested = false;
        if (boundary != null) boundary.onReadinessChange(null);
        return shutdown(timeout);
    }

    private boolean shutdown(Duration timeout) {
        boolean wasRunning = running.get();
        NodeServer server = nodeServer;
        Thread thread = serverThread;
        if (!wasRunning && server == null && thread == null) {
            return true;
        }
        running.set(false);
        if (server != null) {
            try {
                server.shutdown();
            } catch (Exception e) {
                log.warn("Error stopping NodeServer", e);
            }
        }
        boolean stopped = awaitServerThreadExit(thread, timeout);
        if (wasRunning && stopped) {
            if (nodeServer == server) {
                nodeServer = null;
            }
            if (serverThread == thread) {
                serverThread = null;
            }
            log.info("NodeServer stopped");
        } else if (wasRunning) {
            log.warn("NodeServer stop requested but server thread did not exit within timeout");
        } else if (stopped) {
            if (nodeServer == server) {
                nodeServer = null;
            }
            if (serverThread == thread) {
                serverThread = null;
            }
        }
        return stopped;
    }

    @Override
    public void close() {
        stop();
    }

    public boolean isRunning() {
        return running.get() && (boundary == null || boundary.ready());
    }

    public boolean isRelayAutoDiscoveryEnabled() {
        return relayAutoDiscovery;
    }

    public String advertisedHost() {
        return advertisedHost;
    }

    public int advertisedPort() {
        return advertisedPort;
    }

    public NodeServer server() {
        return isRunning() ? nodeServer : null;
    }

    public boolean notifyNewDataAvailable() {
        NodeServer server = server();
        if (server == null) {
            return false;
        }
        try {
            server.notifyNewDataAvailable();
            return true;
        } catch (Exception e) {
            log.warn("Error notifying server agents", e);
            return false;
        }
    }

    private boolean awaitServerThreadExit(Thread thread, Duration timeout) {
        if (thread == null || thread == Thread.currentThread()) {
            return true;
        }
        try {
            Duration effectiveTimeout = timeout != null ? timeout : Duration.ofSeconds(10);
            thread.join(Math.max(1L, effectiveTimeout.toMillis()));
            if (thread.isAlive()) {
                log.warn("NodeServer thread did not stop within {}ms", effectiveTimeout.toMillis());
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for NodeServer thread to stop", e);
            return false;
        }
    }

    @Override
    public SubsystemHealth health() {
        if (boundary != null && !boundary.ready()) return SubsystemHealth.down(name(), boundary.reason());
        return isRunning()
                ? SubsystemHealth.up(name())
                : SubsystemHealth.down(name(), "stopped");
    }

    private void logStartTip() {
        ChainTip tip = chainState.getTip();
        if (tip != null) {
            log.info("Server starting with tip: slot={}, blockNumber={}, hash={}",
                    tip.getSlot(), tip.getBlockNumber(), HexUtil.encodeHexString(tip.getBlockHash()));
            try {
                Point firstBlock = chainState.getFirstBlock();
                log.info("First block available: {}", firstBlock);
            } catch (Exception e) {
                log.warn("Error checking first block", e);
            }
        } else if (blockProducerMode) {
            log.info("Server starting with empty chain state - block producer will create genesis block");
        } else {
            log.info("ChainSync peers can intersect at origin and wait for the first block");
        }
    }
}
