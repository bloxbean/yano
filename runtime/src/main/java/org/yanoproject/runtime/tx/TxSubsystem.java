package org.yanoproject.runtime.tx;

import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import com.bloxbean.cardano.yaci.events.api.SubscriptionHandle;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.yanoproject.api.config.RuntimeOptions;
import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.MemPoolTransactionReceivedEvent;
import org.yanoproject.api.events.TransactionValidateEvent;
import org.yanoproject.api.events.RollbackEvent;
import org.yanoproject.api.events.UtxoStateAppliedEvent;
import org.yanoproject.api.events.UtxoStateRolledBackEvent;
import org.yanoproject.api.model.MemPoolTransaction;
import org.yanoproject.api.model.TxEvaluationResult;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.TransactionEvaluator;
import org.yanoproject.ledger.rules.TransactionValidator;
import org.yanoproject.runtime.blockproducer.TransactionEvaluationService;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;
import org.yanoproject.runtime.blockproducer.TransactionValidationService;
import org.yanoproject.runtime.chain.DefaultMemPool;
import org.yanoproject.runtime.chain.DefaultMempoolEvictionPolicy;
import org.yanoproject.runtime.chain.MemPool;
import org.yanoproject.runtime.chain.MempoolEvictionPolicy;
import org.yanoproject.runtime.chain.MempoolAdmissionException;
import org.yanoproject.runtime.chain.MempoolAdmissionLimits;
import org.yanoproject.runtime.chain.MempoolAdmissionResult;
import org.yanoproject.runtime.chain.MempoolStats;
import org.yanoproject.runtime.kernel.Subsystem;
import org.yanoproject.runtime.mempool.GateMempoolBaseSource;
import org.yanoproject.runtime.mempool.LedgerMempool;
import org.yanoproject.runtime.mempool.LedgerMempoolStatus;
import org.yanoproject.runtime.kernel.SubsystemHealth;
import org.yanoproject.p2p.tx.diffusion.DefaultTxDiffusion;
import org.yanoproject.p2p.tx.diffusion.TxCatalog;
import org.yanoproject.p2p.tx.diffusion.TxDiffusion;
import org.yanoproject.p2p.tx.diffusion.TxDiffusionMode;
import org.yanoproject.p2p.tx.diffusion.TxDiffusionStats;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import com.bloxbean.cardano.yaci.events.api.support.AnnotationListenerRegistrar;
import org.yanoproject.runtime.validation.AdmissionContext;
import org.yanoproject.runtime.validation.DefaultTransactionValidatorListener;
import org.yanoproject.runtime.validation.EngineAdmission;
import org.yanoproject.runtime.validation.ValidationEngines;
import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.yanoproject.runtime.util.LifecycleFailures.rethrowIfProcessFatalReachable;

/**
 * Owns mempool state, transaction validation/evaluation services, and transaction
 * admission event flow.
 */
public final class TxSubsystem implements Subsystem, TransactionAdmission, BlockTransactionSelector {
    private static final int DEFAULT_MEMPOOL_MAX_TXS = 10_000;
    private static final long DEFAULT_MEMPOOL_MAX_BYTES = 128L * 1024L * 1024L;
    private static final long DEFAULT_MEMPOOL_TTL_SECONDS = 10_800L;
    private static final int DEFAULT_MEMPOOL_MAX_UTXO_INDEX_ENTRIES = 100_000;
    private static final boolean DEFAULT_TX_DIFFUSION_ENABLED = true;
    private static final String DEFAULT_TX_DIFFUSION_MODE = "all-hot";
    private static final int DEFAULT_MAX_IN_FLIGHT_TXS_PER_PEER = 100;
    private static final long DEFAULT_MAX_IN_FLIGHT_BYTES_PER_PEER = 1L * 1024L * 1024L;
    private static final long DEFAULT_PEER_COOLDOWN_MS = 60_000L;

    private final EventBus eventBus;
    private final ScheduledExecutorService scheduler;
    private final RuntimeOptions runtimeOptions;
    private final Supplier<UtxoState> utxoStateSupplier;
    private final Logger log;
    private final DefaultMemPool legacyMemPool = new DefaultMemPool();
    // ADR-056 Phase 6a: with an engine-API admission engine the mempool is a LedgerMempool (ledger-state
    // overlays); engine: scalus keeps DefaultMemPool. Chosen by setValidationEngines, before transactions arrive.
    private volatile MemPool memPool = legacyMemPool;
    private volatile LedgerMempool ledgerMempool;
    private ExecutorService ledgerRebuildExecutor;
    private final BlockTransactionSelector blockTransactionSelector;
    private final ReentrantReadWriteLock admissionGate = new ReentrantReadWriteLock(true);

    private volatile TransactionValidationService transactionValidationService;
    private volatile TransactionEvaluationService transactionEvaluationService;
    private volatile ValidationEngines validationEngines;
    private volatile EngineAdmission engineAdmission;
    private volatile Supplier<CanonicalStateGate> canonicalStateGate = () -> null;
    private MempoolEvictionPolicy mempoolEvictionPolicy;
    private SubscriptionHandle mempoolEvictionSubscription;
    private SubscriptionHandle mempoolUtxoAppliedSubscription;
    private SubscriptionHandle mempoolRollbackSubscription;
    private SubscriptionHandle mempoolUtxoRollbackSubscription;
    private SubscriptionHandle txDiffusionSubscription;
    private ScheduledFuture<?> mempoolEvictionTask;
    private List<SubscriptionHandle> validatorListenerSubscriptions = List.of();
    private boolean validatorListenerRegistered;
    private volatile boolean accepting;
    private volatile boolean closed;
    private volatile int mempoolMaxTxs = DEFAULT_MEMPOOL_MAX_TXS;
    private volatile long mempoolMaxBytes = DEFAULT_MEMPOOL_MAX_BYTES;
    private volatile long mempoolTtlSeconds = DEFAULT_MEMPOOL_TTL_SECONDS;
    private volatile int mempoolMaxUtxoIndexEntries = DEFAULT_MEMPOOL_MAX_UTXO_INDEX_ENTRIES;
    private volatile String txDiffusionMode = DEFAULT_TX_DIFFUSION_MODE;
    private volatile int txDiffusionMaxInFlightTxsPerPeer = DEFAULT_MAX_IN_FLIGHT_TXS_PER_PEER;
    private volatile long txDiffusionMaxInFlightBytesPerPeer = DEFAULT_MAX_IN_FLIGHT_BYTES_PER_PEER;
    private volatile long txDiffusionPeerCooldownMs = DEFAULT_PEER_COOLDOWN_MS;
    private volatile TxDiffusion txDiffusion = TxDiffusion.disabled();

    public TxSubsystem(EventBus eventBus,
                       ScheduledExecutorService scheduler,
                       RuntimeOptions runtimeOptions,
                       Supplier<UtxoState> utxoStateSupplier,
                       Logger log) {
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.runtimeOptions = runtimeOptions != null ? runtimeOptions : RuntimeOptions.defaults();
        this.utxoStateSupplier = Objects.requireNonNull(utxoStateSupplier, "utxoStateSupplier");
        this.log = Objects.requireNonNull(log, "log");
        this.blockTransactionSelector = BlockTransactionSelectors.fromMemPool(
                () -> memPool,
                this::transactionValidationService,
                this.utxoStateSupplier,
                this.log);
    }

    @Override
    public String name() {
        return "tx";
    }

    MemPool memPool() {
        return memPool;
    }

    public TransactionValidationService transactionValidationService() {
        return transactionValidationService;
    }

    @Override
    public synchronized void start() {
        if (closed) {
            throw new IllegalStateException("Transaction subsystem is closed");
        }
        if (mempoolEvictionPolicy != null) {
            enableAdmission();
            return;
        }

        resolveTxConfig();
        txDiffusion = new DefaultTxDiffusion(
                TxDiffusionMode.fromConfig(txDiffusionMode),
                txCatalog(),
                TransactionUtil::getTxHash,
                txDiffusionMaxInFlightTxsPerPeer,
                txDiffusionMaxInFlightBytesPerPeer,
                txDiffusionPeerCooldownMs,
                log);
        long maxAgeMillis = TimeUnit.SECONDS.toMillis(mempoolTtlSeconds);
        mempoolEvictionPolicy = new DefaultMempoolEvictionPolicy(
                memPool, maxAgeMillis, mempoolMaxTxs, mempoolMaxBytes);

        // ADR-056 lock order: the mempool never runs while the canonical gate is held. Canonical
        // events are delivered on the writer's thread inside its write section, so the mempool
        // work is deferred until that section releases the gate (or runs at once outside one).
        mempoolEvictionSubscription = eventBus.subscribe(BlockAppliedEvent.class, ctx -> {
                    UtxoState state = utxoStateSupplier.get();
                    if (state == null || !state.isEnabled()) {
                        BlockAppliedEvent applied = ctx.event();
                        CanonicalStateGate.runAfterWriteRelease(() -> onCanonicalBlockApplied(applied));
                    }
                }, SubscriptionOptions.builder().priority(200).build());
        mempoolUtxoAppliedSubscription = eventBus.subscribe(UtxoStateAppliedEvent.class, ctx -> {
                    BlockAppliedEvent applied = ctx.event().blockAppliedEvent();
                    CanonicalStateGate.runAfterWriteRelease(() -> onCanonicalBlockApplied(applied));
                }, SubscriptionOptions.builder().build());
        mempoolRollbackSubscription = eventBus.subscribe(RollbackEvent.class, ctx -> {
                    UtxoState state = utxoStateSupplier.get();
                    if (state == null || !state.isEnabled()) {
                        CanonicalStateGate.runAfterWriteRelease(this::onCanonicalRollbackApplied);
                    }
                }, SubscriptionOptions.builder().priority(200).build());
        mempoolUtxoRollbackSubscription = eventBus.subscribe(UtxoStateRolledBackEvent.class,
                ctx -> CanonicalStateGate.runAfterWriteRelease(this::onCanonicalRollbackApplied),
                SubscriptionOptions.builder().build());
        txDiffusionSubscription = eventBus.subscribe(MemPoolTransactionReceivedEvent.class,
                ctx -> txDiffusion.onTransactionAccepted(ctx.event().transaction()),
                SubscriptionOptions.builder().build());

        mempoolEvictionTask = scheduler.scheduleAtFixedRate(() -> {
            try {
                mempoolEvictionPolicy.onPeriodicCheck();
            } catch (Exception e) {
                log.debug("Error in mempool periodic eviction check: {}", e.getMessage());
            }
        }, 30, 30, TimeUnit.SECONDS);

        enableAdmission();
        log.info("Mempool initialized (ttl={}s, maxTxs={}, maxBytes={}, maxUtxoIndexEntries={}, txDiffusionMode={})",
                mempoolTtlSeconds, mempoolMaxTxs, mempoolMaxBytes,
                mempoolMaxUtxoIndexEntries, txDiffusionMode);
    }

    @Override
    public void stop() {
        pauseAdmissionAndAwait();
    }

    /**
     * Disable new transaction admission and wait for any in-flight admission to
     * finish before returning.
     */
    public void pauseAdmissionAndAwait() {
        // The mempool and eviction task intentionally remain active across a
        // restartable stop/start cycle, matching the legacy runtime behavior.
        var writeLock = admissionGate.writeLock();
        writeLock.lock();
        try {
            accepting = false;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public synchronized void close() {
        closeAdmissionAndAwait();
        if (mempoolEvictionTask != null) {
            mempoolEvictionTask.cancel(false);
            mempoolEvictionTask = null;
        }
        if (mempoolEvictionSubscription != null) {
            mempoolEvictionSubscription.close();
            mempoolEvictionSubscription = null;
        }
        if (mempoolUtxoAppliedSubscription != null) {
            mempoolUtxoAppliedSubscription.close();
            mempoolUtxoAppliedSubscription = null;
        }
        if (mempoolRollbackSubscription != null) {
            mempoolRollbackSubscription.close();
            mempoolRollbackSubscription = null;
        }
        if (mempoolUtxoRollbackSubscription != null) {
            mempoolUtxoRollbackSubscription.close();
            mempoolUtxoRollbackSubscription = null;
        }
        if (txDiffusionSubscription != null) {
            txDiffusionSubscription.close();
            txDiffusionSubscription = null;
        }
        txDiffusion.close();
        txDiffusion = TxDiffusion.disabled();
        for (SubscriptionHandle subscription : validatorListenerSubscriptions) {
            subscription.close();
        }
        validatorListenerSubscriptions = List.of();
        validatorListenerRegistered = false;
        mempoolEvictionPolicy = null;
        closeLedgerMempool();
        ValidationEngines engines = validationEngines;
        if (engines != null) {
            engines.close();
        }
    }

    public synchronized void setTransactionEvaluator(TransactionValidator evaluator) {
        UtxoState utxoState = utxoStateSupplier.get();
        if (evaluator == null || utxoState == null) {
            log.info("Transaction evaluation not available: evaluator={}, utxoState={}",
                    evaluator != null ? "provided" : "null",
                    utxoState != null ? "available" : "null");
            return;
        }

        TransactionValidationService service = new TransactionValidationService(evaluator, utxoState);
        service.setEngineAdmission(engineAdmission);
        this.transactionValidationService = service;

        boolean defaultValidatorEnabled = resolveBoolean(
                runtimeOptions.globals(), YanoPropertyKeys.Validation.DEFAULT_VALIDATOR_ENABLED, true);

        if (defaultValidatorEnabled && !validatorListenerRegistered) {
            var validatorListener = new DefaultTransactionValidatorListener(this::transactionValidationService);
            validatorListenerSubscriptions = AnnotationListenerRegistrar.register(eventBus, validatorListener,
                    SubscriptionOptions.builder().build());
            validatorListenerRegistered = true;
            log.info("Default transaction validator listener registered (order=100)");
        } else if (!defaultValidatorEnabled) {
            log.info("Default transaction validator listener DISABLED by config");
        }

        log.info("Transaction evaluator set");
    }

    /**
     * Installs the validation engines (ADR-056 §7). Mempool admission then goes through the configured
     * admission engine against one canonical snapshot per admission; block selection keeps the legacy
     * validator. {@code null} restores the legacy admission path.
     *
     * @param gate supplies the canonical state gate snapshots are acquired from
     */
    public synchronized void setValidationEngines(ValidationEngines engines, Supplier<CanonicalStateGate> gate) {
        ValidationEngines previous = this.validationEngines;
        this.canonicalStateGate = gate != null ? gate : () -> null;
        this.validationEngines = engines;
        this.engineAdmission = engines != null ? new EngineAdmission(engines, this.canonicalStateGate) : null;
        TransactionValidationService service = transactionValidationService;
        if (service != null) {
            service.setEngineAdmission(engineAdmission);
        }
        installMempool(engines != null && !engines.legacyAdmission() ? engines : null);
        if (previous != null && previous != engines) {
            previous.close();
        }
        if (engines != null) {
            log.info("Mempool admission uses validation engine '{}' (shadow engines: {}){}",
                    engines.admissionEngineName(),
                    engines.shadowEngines().stream().map(e -> e.name()).toList(),
                    ledgerMempool != null ? " over ledger-state overlays (ADR-056 Phase 6a)" : "");
        }
    }

    /**
     * Selects the mempool implementation: a {@link LedgerMempool} for an engine-API admission engine, otherwise the
     * legacy {@link DefaultMemPool}. Switching drops what the previous mempool held (it happens at assembly, before
     * transactions arrive).
     */
    private void installMempool(ValidationEngines engines) {
        closeLedgerMempool();
        if (engines == null) {
            memPool = legacyMemPool;
        } else {
            ledgerRebuildExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "yano-mempool-rebuild");
                thread.setDaemon(true);
                return thread;
            });
            LedgerMempool.Settings defaults = LedgerMempool.Settings.defaults();
            Map<String, Object> globals = runtimeOptions.globals();
            LedgerMempool.Settings settings = new LedgerMempool.Settings(
                    Math.max(0, resolveInt(globals, YanoPropertyKeys.Validation.REBUILD_MAX_RESTARTS,
                            defaults.maxRestarts())),
                    Math.max(1, resolveInt(globals, YanoPropertyKeys.Validation.REBUILD_SYNC_ATTEMPTS,
                            defaults.syncAttempts())),
                    defaults.catchingUpRetryMs());
            LedgerMempool ledger = new LedgerMempool(engines.admissionEngine(), engines.envFactory(),
                    new GateMempoolBaseSource(canonicalStateGate), ledgerRebuildExecutor, scheduler, settings);
            ledgerMempool = ledger;
            memPool = ledger;
            ledger.start();
        }
        if (legacyMemPool != memPool && !legacyMemPool.isEmpty()) {
            log.warn("Dropping {} legacy mempool transactions: the mempool switched to ledger-state overlays",
                    legacyMemPool.size());
            legacyMemPool.clear();
        }
        if (mempoolEvictionPolicy != null) {
            mempoolEvictionPolicy = new DefaultMempoolEvictionPolicy(memPool,
                    TimeUnit.SECONDS.toMillis(mempoolTtlSeconds), mempoolMaxTxs, mempoolMaxBytes);
        }
    }

    private void closeLedgerMempool() {
        LedgerMempool ledger = ledgerMempool;
        ledgerMempool = null;
        if (ledger != null) {
            ledger.close();
        }
        ExecutorService executor = ledgerRebuildExecutor;
        ledgerRebuildExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** @return the ledger-state mempool, or {@code null} on the legacy path */
    public LedgerMempool ledgerMempool() {
        return ledgerMempool;
    }

    /** @return the ledger-state mempool's health, or {@code null} on the legacy path */
    public LedgerMempoolStatus ledgerMempoolStatus() {
        LedgerMempool ledger = ledgerMempool;
        return ledger != null ? ledger.ledgerStatus() : null;
    }

    /** @return false while the ledger-state mempool is catching up (peer transactions are not requested) */
    @Override
    public boolean admitting() {
        LedgerMempool ledger = ledgerMempool;
        var gate = canonicalStateGate.get();
        return accepting && (gate == null || gate.eraBoundary().ready()) && (ledger == null || ledger.status() == LedgerMempool.Status.READY);
    }

    private boolean catchingUp() {
        LedgerMempool ledger = ledgerMempool;
        return ledger != null && ledger.status() == LedgerMempool.Status.CATCHING_UP;
    }

    /** @return the installed validation engines, or {@code null} on the legacy path */
    public ValidationEngines validationEngines() {
        return validationEngines;
    }

    public synchronized void setScriptEvaluator(TransactionEvaluator scriptEvaluator) {
        UtxoState utxoState = utxoStateSupplier.get();
        if (scriptEvaluator == null || utxoState == null) {
            log.info("Script evaluation not available");
            return;
        }
        this.transactionEvaluationService = new TransactionEvaluationService(scriptEvaluator, utxoState);
        log.info("Script evaluator set for /utils/txs/evaluate endpoint");
    }

    public synchronized boolean isTransactionEvaluationAvailable() {
        return transactionEvaluationService != null;
    }

    public synchronized List<TxEvaluationResult> evaluateTransaction(byte[] txCbor) throws Exception {
        if (transactionEvaluationService == null) {
            throw new UnsupportedOperationException("Transaction evaluation is not available");
        }
        UtxoState canonicalState = utxoStateSupplier.get();
        return transactionEvaluationService.evaluate(txCbor,
                        outpoints -> memPool.resolveUtxos(outpoints,
                                outpoint -> canonicalState != null
                                        ? canonicalState.getUtxo(outpoint).orElse(null) : null))
                .stream()
                .map(result -> new TxEvaluationResult(
                        result.tag(), result.index(), result.memory(), result.steps(),
                        result.bodyId(), result.subTransactionIndex()))
                .toList();
    }

    public Optional<Utxo> resolveUtxo(Outpoint outpoint) {
        Objects.requireNonNull(outpoint, "outpoint");
        UtxoState canonicalState = utxoStateSupplier.get();
        return Optional.ofNullable(memPool.resolveUtxos(List.of(outpoint),
                candidate -> canonicalState != null
                        ? canonicalState.getUtxo(candidate).orElse(null) : null).get(outpoint));
    }

    public List<Utxo> listUtxos(String query, boolean credential, String asset,
                               int page, int count, boolean descending) {
        return MempoolUtxoListing.list(utxoStateSupplier.get(), memPool, query, credential,
                asset, page, count, descending);
    }

    public Optional<byte[]> getScriptRefBytesByHash(String scriptHash) {
        Objects.requireNonNull(scriptHash, "scriptHash");
        Optional<byte[]> mempoolScript = memPool.getScriptRefBytesByHash(scriptHash);
        if (mempoolScript.isPresent()) return mempoolScript;
        UtxoState canonicalState = utxoStateSupplier.get();
        return canonicalState != null
                ? canonicalState.getScriptRefBytesByHash(scriptHash) : Optional.empty();
    }

    public List<String> evictTransaction(String txHash) {
        var writeLock = admissionGate.writeLock();
        if (!writeLock.tryLock()) throw new IllegalStateException("Transaction admission busy; retry eviction");
        try {
            ensureAccepting();
            return memPool.evictTransaction(txHash);
        } finally {
            writeLock.unlock();
        }
    }

    public String submitTransaction(byte[] txCbor, BiConsumer<String, byte[]> acceptedSubmitter) {
        String txHash = admitTransaction(txCbor, "rest-api");

        if (acceptedSubmitter != null) {
            requireEraReady();
            acceptedSubmitter.accept(txHash, txCbor);
        }

        return txHash;
    }

    @Override
    public String admitTransaction(byte[] txCbor, String origin) {
        return admissionResult(admission(txCbor, origin, false));
    }

    @Override
    public String admitLocalTransaction(byte[] txCbor, String origin) {
        MempoolAdmissionResult admission = admission(txCbor, origin, true);
        if (admission.status() == MempoolAdmissionResult.Status.DUPLICATE) {
            throw new MempoolAdmissionException(admission);
        }
        return admissionResult(admission);
    }

    /** @param refusalVerdict a DUPLICATE or CONFLICT also carries the engine's verdict (ledger-state mempool only) */
    private MempoolAdmissionResult admission(byte[] txCbor, String origin, boolean refusalVerdict) {
        var readLock = admissionGate.readLock();
        readLock.lock();
        try {
            ensureAccepting();
            String eventOrigin = normalizeOrigin(origin);
            LedgerMempool ledger = ledgerMempool;
            if (ledger != null) {
                // ADR-056 §6: admission reads only the published mempool state's own snapshot (no per-admission
                // snapshot, never the gate); the validation event's default listener validates in its scope.
                return admitLedger(ledger, txCbor, eventOrigin, refusalVerdict);
            }
            EngineAdmission engines = engineAdmission;
            if (engines == null) {
                UtxoState canonicalState = utxoStateSupplier.get();
                return admit(txCbor, eventOrigin, outpoint -> canonicalState != null
                        ? canonicalState.getUtxo(outpoint).orElse(null) : null);
            }
            if (engines.engines().legacyAdmission()) {
                // engine: scalus with shadow engines: admission is exactly the legacy path; the shadows get their
                // own SHADOW snapshot, acquired here before the mempool lane (refused at the snapshot cap).
                UtxoState canonicalState = utxoStateSupplier.get();
                try (AdmissionContext ignored = AdmissionContext.open(canonicalStateGate.get(),
                        SnapshotPurpose.SHADOW)) {
                    return admit(txCbor, eventOrigin, outpoint -> canonicalState != null
                            ? canonicalState.getUtxo(outpoint).orElse(null) : null);
                }
            }
            // ADR-056 lock order: the admission snapshot is acquired here, before the mempool lane is taken,
            // and the mempool resolves canonical UTxOs from it rather than from the live store.
            try (AdmissionContext context = AdmissionContext.open(canonicalStateGate.get())) {
                Function<Outpoint, Utxo> canonicalResolver = context.mempoolCanonicalResolver();
                if (canonicalResolver == null) {
                    // No snapshot: the engine rejects with LedgerStateUnavailable; other listeners keep the
                    // live store.
                    UtxoState canonicalState = utxoStateSupplier.get();
                    canonicalResolver = outpoint -> canonicalState != null
                            ? canonicalState.getUtxo(outpoint).orElse(null) : null;
                }
                return admit(txCbor, eventOrigin, canonicalResolver);
            }
        } finally {
            readLock.unlock();
        }
    }

    private MempoolAdmissionResult admit(byte[] txCbor, String eventOrigin,
                                         Function<Outpoint, Utxo> canonicalResolver) {
        return memPool.tryAdmit(
                txCbor,
                canonicalResolver,
                validationCallback(eventOrigin),
                admissionLimits(),
                acceptedListener(eventOrigin));
    }

    private MempoolAdmissionResult admitLedger(LedgerMempool ledger, byte[] txCbor, String eventOrigin,
                                               boolean refusalVerdict) {
        return ledger.tryAdmit(txCbor, EngineAdmission.origin(eventOrigin), refusalVerdict,
                validationCallback(eventOrigin), admissionLimits(), acceptedListener(eventOrigin));
    }

    private MemPool.AdmissionValidator validationCallback(String eventOrigin) {
        return (admissionBytes, txHash, resolver) -> {
            var validateEvent = new TransactionValidateEvent(
                    admissionBytes, txHash, eventOrigin, resolver);
            eventBus.publish(validateEvent,
                    EventMetadata.builder().origin(eventOrigin).build(),
                    PublishOptions.builder().build());
            requireEraReady();
            return validateEvent.rejections();
        };
    }

    private MempoolAdmissionLimits admissionLimits() {
        return new MempoolAdmissionLimits(mempoolMaxTxs, mempoolMaxBytes, mempoolMaxUtxoIndexEntries);
    }

    private Consumer<MemPoolTransaction> acceptedListener(String eventOrigin) {
        return memPoolTransaction -> eventBus.publish(
                new MemPoolTransactionReceivedEvent(memPoolTransaction),
                EventMetadata.builder().origin(eventOrigin).build(),
                PublishOptions.builder().build());
    }

    private String admissionResult(MempoolAdmissionResult admission) {
        if (admission.status() == MempoolAdmissionResult.Status.LEDGER_REJECTED) {
            throw new TransactionValidationException(admission.rejections(), admission.ledgerFailures());
        }
        if (!admission.present()) {
            throw new MempoolAdmissionException(admission);
        }
        return admission.txHash();
    }

    @Override
    public int mempoolSize() {
        return memPool.size();
    }

    /** The pool owns the accepted bytes and the era selected by validation, including on duplicates. */
    public MemPoolTransaction pendingTransaction(String txHash) {
        requireEraReady();
        return memPool.getTransaction(txHash);
    }

    public boolean containsTransaction(String txHash) {
        return txHash != null && memPool.contains(txHash);
    }

    public long mempoolBytes() {
        return memPool.byteSize();
    }

    /** The mempool's transactions in mempool order. */
    public List<MemPoolTransaction> mempoolTransactions() {
        return memPool.snapshotTransactions(Integer.MAX_VALUE, Long.MAX_VALUE);
    }

    public int mempoolMaxTxs() {
        return mempoolMaxTxs;
    }

    public long mempoolMaxBytes() {
        return mempoolMaxBytes;
    }

    public long mempoolTtlSeconds() {
        return mempoolTtlSeconds;
    }

    public int mempoolMaxUtxoIndexEntries() {
        return mempoolMaxUtxoIndexEntries;
    }

    public MempoolStats mempoolStats() {
        return memPool.stats();
    }

    public String txDiffusionMode() {
        return txDiffusionMode;
    }

    public boolean txDiffusionEnabled() {
        return !"disabled".equals(txDiffusionMode);
    }

    public TxDiffusion txDiffusion() {
        return txDiffusion;
    }

    public TxDiffusionStats txDiffusionStats() {
        return txDiffusion.stats();
    }

    private TxCatalog txCatalog() {
        return new TxCatalog() {
            @Override
            public boolean contains(String txHash) {
                return memPool.contains(txHash);
            }

            @Override
            public MemPoolTransaction getTransaction(String txHash) {
                return memPool.getTransaction(txHash);
            }

            @Override
            public boolean admitting() {
                return TxSubsystem.this.admitting();
            }
        };
    }

    public int txDiffusionMaxInFlightTxsPerPeer() {
        return txDiffusionMaxInFlightTxsPerPeer;
    }

    public long txDiffusionMaxInFlightBytesPerPeer() {
        return txDiffusionMaxInFlightBytesPerPeer;
    }

    public long txDiffusionPeerCooldownMs() {
        return txDiffusionPeerCooldownMs;
    }

    @Override
    public boolean hasPendingTransactions() {
        // ADR-056 §6 step 7: block selection skips the mempool while it is catching up.
        return !catchingUp() && blockTransactionSelector.hasPendingTransactions();
    }

    @Override
    public List<byte[]> drainForBlock() {
        return drainForBlock(-1);
    }

    @Override
    public List<byte[]> drainForBlock(long forgeSlot) {
        if (catchingUp()) {
            return List.of();
        }
        return blockTransactionSelector.drainForBlock(forgeSlot);
    }

    @Override
    public boolean selectionCurrent() {
        return blockTransactionSelector.selectionCurrent();
    }

    @Override
    public void blockSelectionCompleted() {
        blockTransactionSelector.blockSelectionCompleted();
    }

    @Override
    public void blockSelectionFailed() {
        blockTransactionSelector.blockSelectionFailed();
    }

    @Override
    public int invalidateSelectedTransaction(String txHash) {
        return blockTransactionSelector.invalidateSelectedTransaction(txHash);
    }

    /** Canonical acknowledgement, not publication, completes TxSubsystem selection. */
    @Override
    public void blockCandidatePublished() {
        // Intentionally no-op. Selected entries remain visible until
        // UtxoStateAppliedEvent drives onCanonicalBlockApplied().
    }

    public void clearPendingTransactions() {
        var writeLock = admissionGate.writeLock();
        writeLock.lock();
        try {
            memPool.clear();
        } finally {
            writeLock.unlock();
        }
    }

    public boolean isAccepting() {
        return accepting;
    }

    @Override
    public synchronized SubsystemHealth health() {
        var mempoolStats = memPool.stats();
        LedgerMempoolStatus ledger = ledgerMempoolStatus();
        Map<String, Object> details = new LinkedHashMap<>(baseHealthDetails(mempoolStats));
        if (ledger != null) {
            details.put("mempoolLedgerState", ledger.state());
            details.put("mempoolGeneration", ledger.mempoolGeneration());
            details.put("mempoolBaseGeneration", ledger.baseGeneration());
            details.put("mempoolCanonicalGeneration", ledger.canonicalGeneration());
            details.put("mempoolLagging", ledger.lagging());
            details.put("mempoolRebuildsPublished", ledger.rebuildsPublished());
            details.put("mempoolRebuildsDiscarded", ledger.rebuildsDiscarded());
            details.put("mempoolRebuildSyncFallbacks", ledger.synchronousFallbacks());
            details.put("mempoolCatchingUpEntered", ledger.catchingUpEntered());
            details.put("mempoolCatchingUpRejections", ledger.catchingUpRejections());
            details.put("mempoolLastRebuildMillis", ledger.lastRebuildMillis());
            details.put("mempoolLockOrderViolations", ledger.lockOrderViolations());
        }
        boolean degraded = ledger != null && ledger.catchingUp();
        return new SubsystemHealth(name(), degraded ? SubsystemHealth.Status.DEGRADED : SubsystemHealth.Status.UP,
                degraded ? "mempool is catching up with the canonical chain; admission is paused (retryable)" : null,
                Map.copyOf(details));
    }

    private Map<String, Object> baseHealthDetails(MempoolStats mempoolStats) {
        return Map.ofEntries(
                Map.entry("mempoolSize", memPool.size()),
                Map.entry("mempoolBytes", memPool.byteSize()),
                Map.entry("mempoolMaxTxs", mempoolMaxTxs),
                Map.entry("mempoolMaxBytes", mempoolMaxBytes),
                Map.entry("mempoolUtxoIndexEntries", mempoolStats.utxoIndexEntries()),
                Map.entry("mempoolProducedOutputs", mempoolStats.producedOutputs()),
                Map.entry("mempoolSpentOutpoints", mempoolStats.spentOutpoints()),
                Map.entry("mempoolReferenceScripts", mempoolStats.referenceScripts()),
                Map.entry("mempoolDependencyEdges", mempoolStats.dependencyEdges()),
                Map.entry("mempoolEstimatedIndexBytes", mempoolStats.estimatedIndexBytes()),
                Map.entry("mempoolMaxUtxoIndexEntries", mempoolMaxUtxoIndexEntries),
                Map.entry("mempoolDuplicateRejections", mempoolStats.duplicateRejections()),
                Map.entry("mempoolConflictRejections", mempoolStats.conflictRejections()),
                Map.entry("mempoolCapacityRejections", mempoolStats.capacityRejections()),
                Map.entry("mempoolMalformedRejections", mempoolStats.malformedRejections()),
                Map.entry("mempoolLedgerRejections", mempoolStats.ledgerRejections()),
                Map.entry("mempoolCascadedRemovals", mempoolStats.cascadedRemovals()),
                Map.entry("mempoolAdmissionQueueLength", mempoolStats.admissionQueueLength()),
                Map.entry("mempoolAdmissionWaitNanos", mempoolStats.totalAdmissionWaitNanos()),
                Map.entry("mempoolAdmissionHoldNanos", mempoolStats.totalAdmissionHoldNanos()),
                Map.entry("mempoolValidationNanos", mempoolStats.totalValidationNanos()),
                Map.entry("mempoolSlowValidations", mempoolStats.slowValidations()),
                Map.entry("mempoolTtlSeconds", mempoolTtlSeconds),
                Map.entry("accepting", accepting),
                Map.entry("validationAvailable", transactionValidationService != null),
                Map.entry("evaluationAvailable", transactionEvaluationService != null),
                Map.entry("txDiffusionMode", txDiffusionMode),
                Map.entry("txDiffusionEnabled", txDiffusionEnabled()),
                Map.entry("txDiffusionMaxInFlightTxsPerPeer", txDiffusionMaxInFlightTxsPerPeer),
                Map.entry("txDiffusionMaxInFlightBytesPerPeer", txDiffusionMaxInFlightBytesPerPeer),
                Map.entry("txDiffusionPeerCooldownMs", txDiffusionPeerCooldownMs),
                Map.entry("validationEngine", validationEngines != null
                        ? validationEngines.admissionEngineName() : ValidationEngines.LEGACY));
    }

    private void resolveTxConfig() {
        Map<String, Object> globals = runtimeOptions.globals();
        mempoolMaxTxs = Math.max(1, resolveInt(
                globals, YanoPropertyKeys.Tx.MEMPOOL_MAX_TXS, DEFAULT_MEMPOOL_MAX_TXS));
        mempoolMaxBytes = Math.max(0L, resolveLong(
                globals, YanoPropertyKeys.Tx.MEMPOOL_MAX_BYTES, DEFAULT_MEMPOOL_MAX_BYTES));
        mempoolTtlSeconds = Math.max(0L, resolveLong(
                globals, YanoPropertyKeys.Tx.MEMPOOL_TTL_SECONDS, DEFAULT_MEMPOOL_TTL_SECONDS));
        mempoolMaxUtxoIndexEntries = Math.max(1, resolveInt(
                globals, YanoPropertyKeys.Tx.MEMPOOL_MAX_UTXO_INDEX_ENTRIES,
                DEFAULT_MEMPOOL_MAX_UTXO_INDEX_ENTRIES));
        txDiffusionMode = resolveTxDiffusionMode(globals);
        txDiffusionMaxInFlightTxsPerPeer = Math.max(1, resolveInt(
                globals,
                YanoPropertyKeys.Tx.DIFFUSION_MAX_IN_FLIGHT_TXS_PER_PEER,
                DEFAULT_MAX_IN_FLIGHT_TXS_PER_PEER));
        txDiffusionMaxInFlightBytesPerPeer = Math.max(0L, resolveLong(
                globals,
                YanoPropertyKeys.Tx.DIFFUSION_MAX_IN_FLIGHT_BYTES_PER_PEER,
                DEFAULT_MAX_IN_FLIGHT_BYTES_PER_PEER));
        txDiffusionPeerCooldownMs = Math.max(0L, resolveLong(
                globals,
                YanoPropertyKeys.Tx.DIFFUSION_PEER_COOLDOWN_MS,
                DEFAULT_PEER_COOLDOWN_MS));
    }

    private static boolean resolveBoolean(Map<String, Object> globals, String key, boolean def) {
        Object value = globals != null ? globals.get(key) : null;
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) return Boolean.parseBoolean(s);
        return def;
    }

    private static int resolveInt(Map<String, Object> globals, String key, int def) {
        Object value = globals != null ? globals.get(key) : null;
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static long resolveLong(Map<String, Object> globals, String key, long def) {
        Object value = globals != null ? globals.get(key) : null;
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static String resolveString(Map<String, Object> globals, String key, String def) {
        Object value = globals != null ? globals.get(key) : null;
        if (value instanceof String s && !s.isBlank()) {
            return s.trim();
        }
        return def;
    }

    private static String resolveTxDiffusionMode(Map<String, Object> globals) {
        String configuredMode = resolveString(globals, YanoPropertyKeys.Tx.DIFFUSION_MODE, null);
        if (configuredMode != null && !configuredMode.isBlank()) {
            return normalizeTxDiffusionMode(configuredMode);
        }
        boolean enabled = resolveBoolean(globals,
                YanoPropertyKeys.Tx.DIFFUSION_ENABLED,
                DEFAULT_TX_DIFFUSION_ENABLED);
        return enabled ? TxDiffusionMode.ALL_HOT.configValue() : TxDiffusionMode.DISABLED.configValue();
    }

    private static String normalizeTxDiffusionMode(String mode) {
        String normalized = mode != null ? mode.trim().toLowerCase(java.util.Locale.ROOT) : "";
        return switch (normalized) {
            case "local-submit-only", "trusted-hot", "all-hot" -> normalized;
            default -> TxDiffusionMode.DISABLED.configValue();
        };
    }

    private static String normalizeOrigin(String origin) {
        return origin != null && !origin.isBlank() ? origin : "unknown";
    }

    private void onCanonicalBlockApplied(BlockAppliedEvent event) {
        try {
            LedgerMempool ledger = ledgerMempool;
            if (ledger != null) {
                // ADR-056 §6: confirmation is reconciled by the rebuild against the new canonical tip (triggered
                // by the gate's publication; requested here too, coalesced), never by removals against the old base.
                ledger.requestRebuild("block applied");
                return;
            }
            MempoolEvictionPolicy policy = mempoolEvictionPolicy;
            if (policy != null) policy.onBlockApplied(event);
        } catch (Throwable e) {
            rethrowIfProcessFatalReachable(e);
            // Canonical UTXO state is already durable. Mempool reconciliation is
            // derived bookkeeping and cannot be allowed to fail ledger apply.
            log.error("Mempool cleanup failed after canonical block #{} apply: {}",
                    event.blockNumber(), e.toString(), e);
        } finally {
            blockTransactionSelector.blockSelectionCompleted();
        }
    }

    private void onCanonicalRollbackApplied() {
        try {
            LedgerMempool ledger = ledgerMempool;
            if (ledger != null) {
                // ADR-056 §6: replaces the UTxO-only revalidation; the rollback's canonical publication also
                // notifies the mempool after the gate is released.
                ledger.requestRebuild("rollback applied");
                return;
            }
            UtxoState state = utxoStateSupplier.get();
            memPool.revalidate(outpoint -> state != null
                    ? state.getUtxo(outpoint).orElse(null) : null);
        } catch (Throwable e) {
            rethrowIfProcessFatalReachable(e);
            log.error("Mempool reconciliation failed after canonical rollback: {}",
                    e.toString(), e);
        } finally {
            blockTransactionSelector.blockSelectionCompleted();
        }
    }

    private void requireEraReady() {
        var gate = canonicalStateGate.get();
        if (gate != null) gate.eraBoundary().requireReady();
    }

    private void ensureAccepting() {
        requireEraReady();
        if (closed) {
            throw new IllegalStateException("Transaction subsystem is closed");
        }
        if (!accepting) {
            throw new IllegalStateException("Transaction admission is not active");
        }
    }

    private void enableAdmission() {
        var writeLock = admissionGate.writeLock();
        writeLock.lock();
        try {
            accepting = true;
        } finally {
            writeLock.unlock();
        }
    }

    private void closeAdmissionAndAwait() {
        var writeLock = admissionGate.writeLock();
        writeLock.lock();
        try {
            accepting = false;
            closed = true;
        } finally {
            writeLock.unlock();
        }
    }

}
