package org.yanoproject.runtime.peer;

import org.yanoproject.runtime.chain.DijkstraFollower;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import com.bloxbean.cardano.yaci.helper.PeerClient;
import com.bloxbean.cardano.yaci.helper.PipelineConfig;
import lombok.extern.slf4j.Slf4j;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.api.genesis.GenesisBootstrapData;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.p2p.peer.PeerHealth;
import org.yanoproject.p2p.peer.PeerRecoveryReason;
import org.yanoproject.p2p.peer.PeerSessionState;
import org.yanoproject.p2p.peer.PeerSessionStatus;
import org.yanoproject.runtime.BodyFetchManager;
import org.yanoproject.runtime.HeaderAppliedEventPublisher;
import org.yanoproject.runtime.HeaderSyncManager;
import org.yanoproject.runtime.PipelineDataListener;
import org.yanoproject.runtime.SyncTipContext;
import org.yanoproject.runtime.apply.LedgerApplyProcessor;
import org.yanoproject.runtime.blockproducer.BackfillPolicy;
import org.yanoproject.runtime.chain.EndorserStore;
import org.yanoproject.runtime.chain.ShelleyHeaderEnvelope;
import org.yanoproject.runtime.config.ResourceProfile;
import org.yanoproject.runtime.sync.validation.BodyValidator;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.HeaderValidator;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Owns the lifecycle of one active upstream peer session.
 *
 * <p>Phase 2 extracts the existing single-peer startup/stop lifecycle without
 * adding recovery decisions. Future phases will add health tracking and
 * supervisor-driven replacement around this object.</p>
 */
@Slf4j
public class PeerSession {
    private final ChainState chainState;
    private final EventBus eventBus;
    private final PeerSessionCallbacks callbacks;
    private final EpochParamProvider epochParamProvider;
    private final PeerHealth peerHealth;
    private final PeerEndpoint endpoint;
    private final PeerClientFactory peerClientFactory;
    private final HeaderValidator headerValidator;
    private final BodyValidator bodyValidator;
    private Supplier<GenesisBootstrapData> genesisBootstrapDataSupplier = GenesisBootstrapData::empty;

    private PeerClient peerClient;
    private HeaderSyncManager headerSyncManager;
    private BodyFetchManager bodyFetchManager;
    private HeaderAppliedEventPublisher headerAppliedEventPublisher;
    private PipelineDataListener pipelineDataListener;
    private LedgerApplyProcessor ledgerApplyProcessor;
    private long ledgerGeneration;

    public PeerSession(String host,
                       int port,
                       long protocolMagic,
                       ChainState chainState,
                       EventBus eventBus,
                       PeerSessionCallbacks callbacks,
                       EpochParamProvider epochParamProvider) {
        this(new PeerEndpoint(host, port, protocolMagic),
                chainState,
                eventBus,
                callbacks,
                epochParamProvider,
                DefaultPeerClientFactory.supervised(),
                HeaderValidator.none(),
                BodyValidator.none());
    }

    public PeerSession(PeerEndpoint endpoint,
                       ChainState chainState,
                       EventBus eventBus,
                       PeerSessionCallbacks callbacks,
                       EpochParamProvider epochParamProvider,
                       PeerClientFactory peerClientFactory) {
        this(endpoint, chainState, eventBus, callbacks, epochParamProvider, peerClientFactory,
                HeaderValidator.none(), BodyValidator.none());
    }

    public PeerSession(PeerEndpoint endpoint,
                       ChainState chainState,
                       EventBus eventBus,
                       PeerSessionCallbacks callbacks,
                       EpochParamProvider epochParamProvider,
                       PeerClientFactory peerClientFactory,
                       HeaderValidator headerValidator) {
        this(endpoint, chainState, eventBus, callbacks, epochParamProvider, peerClientFactory,
                headerValidator, BodyValidator.none());
    }

    public PeerSession(PeerEndpoint endpoint,
                       ChainState chainState,
                       EventBus eventBus,
                       PeerSessionCallbacks callbacks,
                       EpochParamProvider epochParamProvider,
                       PeerClientFactory peerClientFactory,
                       HeaderValidator headerValidator,
                       BodyValidator bodyValidator) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.chainState = Objects.requireNonNull(chainState, "chainState");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.epochParamProvider = epochParamProvider;
        this.peerClientFactory = Objects.requireNonNull(peerClientFactory, "peerClientFactory");
        this.headerValidator = headerValidator != null ? headerValidator : HeaderValidator.none();
        this.bodyValidator = bodyValidator != null ? bodyValidator : BodyValidator.none();
        this.peerHealth = new PeerHealth(endpoint.displayName(), System.currentTimeMillis());
    }

    private DijkstraFollower dijkstra;

    public void setDijkstraFollower(DijkstraFollower follower) {
        dijkstra = follower;
    }

    public void setGenesisBootstrapDataSupplier(Supplier<GenesisBootstrapData> supplier) {
        this.genesisBootstrapDataSupplier = supplier != null ? supplier : GenesisBootstrapData::empty;
        if (bodyFetchManager != null) {
            bodyFetchManager.setGenesisBootstrapDataSupplier(this.genesisBootstrapDataSupplier);
        }
    }

    /** Fetch-only session for an isolated Dijkstra database. Never attach a ledger or a server. */
    public static PeerSession followLeiosData(PeerEndpoint endpoint, EndorserStore store,
                                              PeerSessionCallbacks callbacks, PeerClientFactory factory) {
        var tip = store.getTip();
        if (tip == null) throw new IllegalArgumentException("Missing Dijkstra bootstrap point");
        byte[] bytes = store.getBlock(tip.getBlockHash());
        var start = new Point(tip.getSlot(), HexUtil.encodeHexString(tip.getBlockHash()));
        if (bytes == null) throw new IllegalArgumentException("Missing Dijkstra bootstrap body");
        var raw = DijkstraBody.verify(bytes, start.getHash());
        if (raw.rawHeader().slot() != tip.getSlot() || raw.rawHeader().blockNumber() != tip.getBlockNumber())
            throw new IllegalArgumentException("Inconsistent Dijkstra bootstrap point");
        if (raw.leiosCertificate().isPresent()) store.readCertifiedBlock(tip.getBlockHash());
        var session = new PeerSession(endpoint, store, new SimpleEventBus(), callbacks, null, factory);
        session.startPipelined(start, PipelineConfig.defaultClientConfig(), store);
        return session;
    }

    public void startPipelined(Point startPoint, PipelineConfig pipelineConfig) {
        startPipelined(startPoint, pipelineConfig, null);
    }

    private void startPipelined(Point startPoint, PipelineConfig pipelineConfig, EndorserStore availability) {
        Objects.requireNonNull(startPoint, "startPoint");
        Objects.requireNonNull(pipelineConfig, "pipelineConfig");

        peerHealth.markState(PeerSessionState.STARTING);
        try {
            ensurePeerClient(startPoint);
            long forecastLead = initializePipelineManagers(pipelineConfig, availability != null);

            initializeLedgerApplyProcessor();
            pipelineDataListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    callbacks,
                    peerHealth,
                    ledgerApplyProcessor,
                    ledgerGeneration, availability);
            peerClient.connect(pipelineDataListener, null);
            if (availability != null || dijkstra != null) {
                // V15 can deliver ordinary Dijkstra blocks. Yaci closes the range at a certificate
                // unless V16 was negotiated, before the body cursor or any later block can advance.
                var version = peerClient.getProtocolVersion().orElseThrow(
                        () -> new IllegalStateException("Missing Dijkstra handshake")).getVersionNumber();
                if (!pipelineDataListener.completionRegistered()
                        || (version != N2NVersionTableConstant.PROTOCOL_V15
                        && version != N2NVersionTableConstant.PROTOCOL_V16)) {
                    throw new IllegalStateException("Supervised Dijkstra delivery unavailable on V" + version);
                }
                if (availability != null) availability.resumeAt(startPoint);
            }
            if (availability == null) peerClient.enableTxSubmission();
            boolean batchHeaders = canBatchHeaders(forecastLead);
            peerClient.startHeaderSync(startPoint, batchHeaders);
            log.info("Header sync started with batched requests={}", batchHeaders);

            bodyFetchManager.start();
            log.info("📦 ==> Body fetch manager started for range-based fetching");
            peerHealth.markState(PeerSessionState.RUNNING);
            if (dijkstra != null && !peerClient.isRunning())
                throw new IllegalStateException("Dijkstra peer disconnected during startup");
            log.info("🚀 Pipeline startup complete - HeaderSync and BodyFetch active");
        } catch (RuntimeException e) {
            if (!markStartupFailed() && availability != null) throw new SessionDrainFailure(e);
            throw e;
        }
    }

    public void startSequential(Point startPoint, PipelineConfig pipelineConfig) {
        Objects.requireNonNull(startPoint, "startPoint");
        Objects.requireNonNull(pipelineConfig, "pipelineConfig");

        peerHealth.markState(PeerSessionState.STARTING);
        try {
            ensurePeerClient(startPoint);
            initializePipelineManagers(pipelineConfig, false);

            initializeLedgerApplyProcessor();
            pipelineDataListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    callbacks,
                    peerHealth,
                    ledgerApplyProcessor,
                    ledgerGeneration);
            peerClient.connect(pipelineDataListener, null);
            peerClient.enableTxSubmission();
            peerClient.startSync(startPoint);
            peerHealth.markState(PeerSessionState.RUNNING);
            log.info("📦 ==> Sequential sync started from point: {}", startPoint);
        } catch (RuntimeException e) {
            markStartupFailed();
            throw e;
        }
    }

    public boolean stop() {
        return stop(Duration.ofSeconds(5));
    }

    public boolean stop(Duration ledgerApplyStopTimeout) {
        boolean stopped;
        if (peerHealth.isTerminalFailure()) {
            stopped = stopResources(ledgerApplyStopTimeout);
            peerHealth.markBodyFetchCompleted();
            return stopped;
        }
        peerHealth.markState(PeerSessionState.STOPPING);
        stopped = stopResources(ledgerApplyStopTimeout);
        peerHealth.markBodyFetchCompleted();
        if (stopped) {
            peerHealth.markState(PeerSessionState.STOPPED);
        }
        return stopped;
    }

    public boolean forceStop(Duration ledgerApplyStopTimeout) {
        peerHealth.markState(PeerSessionState.STOPPING);
        stopNetworkResources();
        peerHealth.markBodyFetchCompleted();
        boolean stopped = forceCloseExistingLedgerApplyProcessor(ledgerApplyStopTimeout);
        if (stopped) {
            peerHealth.markState(PeerSessionState.STOPPED);
        } else {
            peerHealth.markTerminalFailure(PeerRecoveryReason.TERMINAL_FAILURE,
                    "LedgerApplyProcessor did not stop after forced shutdown");
        }
        return stopped;
    }

    public boolean quiesceNetworkForRecovery() {
        return quiesceNetworkForRecovery(Duration.ofSeconds(5));
    }

    public boolean quiesceNetworkForRecovery(Duration callbackDrainTimeout) {
        peerHealth.markState(PeerSessionState.STOPPING);
        stopNetworkResources();
        peerHealth.markBodyFetchCompleted();
        if (pipelineDataListener == null) {
            return true;
        }
        try {
            boolean drained = pipelineDataListener.awaitRollbackCallbackDrain(callbackDrainTimeout);
            if (!drained) {
                log.warn("Timed out waiting for rollback callbacks to drain before peer recovery");
            }
            return drained;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean stopResources(Duration ledgerApplyStopTimeout) {
        stopNetworkResources();
        return closeExistingLedgerApplyProcessor(ledgerApplyStopTimeout);
    }

    private void stopNetworkResources() {
        if (headerSyncManager != null) headerSyncManager.stopBackpressure();
        if (bodyFetchManager != null && bodyFetchManager.isRunning()) {
            try {
                bodyFetchManager.stop();
            } catch (Exception e) {
                log.warn("Error stopping BodyFetchManager", e);
            }
        }

        if (peerClient != null) {
            try {
                log.info("Stopping PeerClient...");
                peerClient.stop();
            } catch (Exception e) {
                log.warn("Error stopping PeerClient", e);
            }
        }

        closeHeaderAppliedEventPublisher();
    }

    public boolean isRunning() {
        return peerClient != null && peerClient.isRunning();
    }

    public void submitTxBytes(String txHash, byte[] txCbor, TxBodyType txBodyType) {
        if (peerClient == null || !peerClient.isRunning()) {
            return;
        }

        peerClient.submitTxBytes(txHash, txCbor, txBodyType);
    }

    public HeaderSyncManager getHeaderSyncManager() {
        return headerSyncManager;
    }

    public BodyFetchManager getBodyFetchManager() {
        return bodyFetchManager;
    }

    public PeerClient getPeerClient() {
        return peerClient;
    }

    public PeerHealth getPeerHealth() {
        return peerHealth;
    }

    public LedgerApplyProcessor getLedgerApplyProcessor() {
        return ledgerApplyProcessor;
    }

    public LedgerApplyProcessor.RecoveryPoint closeGenerationAndReadRecoveryPoint(Duration timeout) throws Exception {
        if (ledgerApplyProcessor == null || ledgerGeneration <= 0) {
            return new LedgerApplyProcessor.RecoveryPoint(chainState.getTip(), chainState.getHeaderTip());
        }
        Duration effectiveTimeout = timeout != null ? timeout : Duration.ofMinutes(5);
        return ledgerApplyProcessor.closeGenerationAndReadRecoveryPoint(ledgerGeneration)
                .get(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public PeerSessionStatus getStatus() {
        refreshKeepAliveHealth();
        return peerHealth.snapshot(System.currentTimeMillis());
    }

    private void ensurePeerClient(Point startPoint) {
        if (peerClient == null) {
            peerClient = peerClientFactory.create(endpoint, startPoint);
        }
    }

    static boolean canBatchHeaders(long forecastLead) {
        // Yaci 390a34e ChainsyncAgent sends 100 RequestNext messages. Pausing cannot
        // recall them. Keep the independent body pipeline on short-epoch networks.
        return forecastLead >= 100;
    }

    private long initializePipelineManagers(PipelineConfig pipelineConfig, boolean availabilityOnly) {
        stopExistingBodyFetchManager();
        closeHeaderAppliedEventPublisher();

        SyncTipContext syncTipContext = new SyncTipContext();
        if (availabilityOnly) {
            syncTipContext.observeDijkstra();
        } else if (dijkstra != null) {
            // A restart can retain selected headers beyond the applied Conway tip.
            var head = chainState.getHeaderTip();
            if (head != null) {
                var bytes = chainState.getBlockHeader(head.getBlockHash());
                if (bytes == null || ShelleyHeaderEnvelope.isType(bytes, TxBodyType.DIJKSTRA))
                    syncTipContext.observeDijkstra();
            }
        }

        boolean praos = headerValidator.requiresNonceForecast() && epochParamProvider != null;
        boolean supervised = availabilityOnly || dijkstra != null;
        long gapThreshold = supervised || praos ? 1 : Math.max(pipelineConfig.getBodyBatchSize() / 10, 100);

        // Preserve the current throughput default while allowing the explicit
        // low-memory profile to retain fewer decoded blocks per range.
        ResourceProfile resourceProfile = ResourceProfile.current();
        // Even before the fork, supervised Yaci delivery has a queue of 512 callbacks / 64 MiB.
        int configured = configuredBodyFetchBatchSize(resourceProfile);
        int maxBatchSize = supervised ? Math.min(configured, 256) : configured;

        bodyFetchManager = new BodyFetchManager(
                peerClient,
                chainState,
                eventBus,
                gapThreshold,
                maxBatchSize,
                500,
                1000,
                syncTipContext,
                bodyValidator
        );
        bodyFetchManager.setPeerHealth(peerHealth);
        bodyFetchManager.setDijkstraFollower(dijkstra);
        bodyFetchManager.setGenesisBootstrapDataSupplier(genesisBootstrapDataSupplier);
        log.info("📦 BodyFetchManager created with resourceProfile={}, gapThreshold={}, maxBatchSize={}",
                resourceProfile.externalName(), gapThreshold, maxBatchSize);

        headerAppliedEventPublisher = new HeaderAppliedEventPublisher(eventBus);
        int headerWindow = 50000;
        headerSyncManager = new HeaderSyncManager(peerClient, chainState, headerWindow, syncTipContext,
                bodyFetchManager, headerAppliedEventPublisher, headerValidator);
        // Leave room for ChainSync responses already in flight when pause takes effect.
        long forecastLead = praos ? Math.max(1, BackfillPolicy.forecastWindowSlots(epochParamProvider.getSecurityParam(),
                epochParamProvider.getActiveSlotsCoeff()) / 2) : Long.MAX_VALUE;
        var slots = praos ? epochParamProvider.getEpochSlotCalc() : null;
        headerSyncManager.setEpochBoundaryHold(() -> {
            if (bodyFetchManager.isEpochBoundaryFenceActive()) return true;
            // The ordinary gap calculation needs a body cursor. Bound the first burst as well,
            // before the genesis block has supplied any nonce or stake updates.
            if (!praos && dijkstra == null) return false;
            var body = chainState.getTip();
            var head = chainState.getHeaderTip();
            if (head == null) return false;
            if (body == null && head.getBlockNumber() >= syncTipContext.headerWindow(headerWindow)) return true;
            if (!praos || body != null && head.getBlockNumber() <= body.getBlockNumber()) return false;
            long applied = body == null ? 0 : body.getSlot();
            // Allow the first next-epoch header through so BlockFetch can trigger the tick.
            // Pause additional requests until that epoch's protocol view is available.
            return head.getSlot() - applied >= forecastLead
                    || slots.slotToEpoch(head.getSlot()) > slots.slotToEpoch(applied);
        });
        log.info("📋 HeaderSyncManager created");

        if (epochParamProvider != null) {
            bodyFetchManager.setEpochParamProvider(epochParamProvider);
            ChainTip tip = chainState.getTip();
            if (tip != null && tip.getSlot() > 0) {
                int tipEpoch = epochParamProvider.getEpochSlotCalc().slotToEpoch(tip.getSlot());
                bodyFetchManager.initializePreviousEpoch(tipEpoch);
            }
        }

        log.info("🔗 Pipeline managers initialized and ready");
        log.info("ℹ️  HeaderSyncManager will receive headers through ChainSync protocol");
        log.info("ℹ️  BodyFetchManager will monitor for gaps and fetch ranges automatically");
        return forecastLead;
    }

    private void initializeLedgerApplyProcessor() {
        if (!closeExistingLedgerApplyProcessor(Duration.ofSeconds(5))) {
            throw new IllegalStateException("Previous LedgerApplyProcessor did not reach a safe stop");
        }
        LedgerApplyProcessor.Policy policy = LedgerApplyProcessor.Policy.defaults();
        ledgerApplyProcessor = new LedgerApplyProcessor(chainState, callbacks::requestPeerRecovery, policy);
        ledgerGeneration = ledgerApplyProcessor.openGeneration();
        ledgerApplyProcessor.start();
        log.info("🧾 LedgerApplyProcessor started for generation {} "
                        + "(maxQueuedItems={}, maxQueuedDecodedBytes={}, reservedControlSlots={})",
                ledgerGeneration,
                policy.maxQueuedItems(),
                policy.maxQueuedDecodedBytes(),
                policy.reservedControlSlots());
    }

    private static int positiveIntProperty(String property, String environment, int defaultValue) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(environment);
        }
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        int parsed = Integer.parseInt(value);
        if (parsed < 1) {
            throw new IllegalArgumentException(property + " must be positive");
        }
        return parsed;
    }

    static int configuredBodyFetchBatchSize(ResourceProfile profile) {
        return positiveIntProperty(
                YanoPropertyKeys.BodyFetch.MAX_BATCH_SIZE,
                "YANO_BODY_FETCH_MAX_BATCH_SIZE",
                profile.isLowMemory() ? 1000 : 5000);
    }

    private void stopExistingBodyFetchManager() {
        if (bodyFetchManager != null && bodyFetchManager.isRunning()) {
            bodyFetchManager.stop();
        }
    }

    private void closeHeaderAppliedEventPublisher() {
        if (headerAppliedEventPublisher != null) {
            headerAppliedEventPublisher.close();
            headerAppliedEventPublisher = null;
        }
    }

    private boolean closeExistingLedgerApplyProcessor(Duration timeout) {
        if (ledgerApplyProcessor != null) {
            boolean stopped = ledgerApplyProcessor.closeAndAwait(timeout);
            if (stopped) {
                ledgerApplyProcessor = null;
                ledgerGeneration = 0;
            } else {
                log.error("LedgerApplyProcessor did not stop cleanly for generation {}; "
                        + "keeping session unavailable for replacement until a safe point is reached",
                        ledgerGeneration);
            }
            return stopped;
        }
        return true;
    }

    private boolean forceCloseExistingLedgerApplyProcessor(Duration timeout) {
        if (ledgerApplyProcessor != null) {
            boolean stopped = ledgerApplyProcessor.forceCloseAndAwait(timeout);
            if (stopped) {
                ledgerApplyProcessor = null;
                ledgerGeneration = 0;
            } else {
                log.error("LedgerApplyProcessor did not stop after forced shutdown for generation {}",
                        ledgerGeneration);
            }
            return stopped;
        }
        return true;
    }

    private void refreshKeepAliveHealth() {
        if (peerClient == null) {
            return;
        }

        try {
            long lastKeepAliveResponseTime = peerClient.getLastKeepAliveResponseTime();
            if (lastKeepAliveResponseTime > 0) {
                peerHealth.recordKeepAliveResponse(lastKeepAliveResponseTime);
            }
        } catch (RuntimeException e) {
            log.debug("Unable to refresh keepalive health for peer {}: {}",
                    endpoint.displayName(), e.toString());
        }
    }

    static final class SessionDrainFailure extends IllegalStateException {
        SessionDrainFailure(Throwable cause) {
            super("Failed to drain the interrupted availability session", cause);
        }
    }

    private boolean markStartupFailed() {
        boolean drained = stopResources(Duration.ofSeconds(5));
        peerHealth.markBodyFetchCompleted();
        if (drained) peerHealth.markState(PeerSessionState.STOPPED);
        return drained;
    }
}
