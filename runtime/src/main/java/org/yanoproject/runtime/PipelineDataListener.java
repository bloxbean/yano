package org.yanoproject.runtime;

import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbBlock;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronMainBlock;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.leios.EndorserBlockUnavailableEvent;
import lombok.extern.slf4j.Slf4j;
import org.yanoproject.api.config.YanoPropertyKeys;
import org.yanoproject.p2p.peer.PeerHealth;
import org.yanoproject.p2p.peer.PeerRecoveryReason;
import org.yanoproject.p2p.peer.PeerSessionState;
import org.yanoproject.p2p.peer.PeerSessionStatus;
import org.yanoproject.runtime.apply.LedgerApplyProcessor;
import org.yanoproject.runtime.chain.EndorserStore;
import org.yanoproject.runtime.peer.PeerSessionCallbacks;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PipelineDataListener is an adapter that implements BlockChainDataListener
 * and delegates events to the appropriate pipeline managers:
 * - HeaderSyncManager for ChainSync events (headers)
 * - BodyFetchManager for BlockFetch events (bodies)
 * - PeerSessionCallbacks for rollback coordination
 *
 * This allows the pipeline architecture to work with the existing
 * PeerClient.connect() method without modifications.
 */
@Slf4j
public class PipelineDataListener implements BlockChainDataListener {
    private static final long SLOW_BODY_CALLBACK_WARN_MS =
            positiveLongProperty(YanoPropertyKeys.Pipeline.SLOW_BODY_CALLBACK_WARN_MS, 1_000L);
    private static final long NON_RECOVERING_ROLLBACK_WAIT_MS =
            positiveLongProperty(YanoPropertyKeys.Pipeline.NON_RECOVERING_ROLLBACK_WAIT_MS, 30_000L);
    private static final long EPOCH_BOUNDARY_FALLBACK_WAIT_MS =
            positiveLongProperty(YanoPropertyKeys.Pipeline.EPOCH_BOUNDARY_FALLBACK_WAIT_MS, 30_000L);

    private final HeaderSyncManager headerSyncManager;
    private final BodyFetchManager bodyFetchManager;
    private final PeerSessionCallbacks callbacks;
    private final PeerHealth peerHealth;
    private final LedgerApplyProcessor ledgerApplyProcessor;
    private final long ledgerGeneration;
    private final EndorserStore availability;
    private volatile boolean completionRegistered;
    private final AtomicReference<Point> initialProducerTip = new AtomicReference<>();
    private final AtomicInteger activeRollbackCallbacks = new AtomicInteger();
    private final AtomicInteger lastAdmittedTransitionEpoch = new AtomicInteger(-1);
    private final Object rollbackCallbackDrainMonitor = new Object();

    private record EpochBoundaryQueueHold(int epoch,
                                          int initialQueueDepth,
                                          long initialQueuedBytes,
                                          boolean fencedBatch,
                                          long startedNanos) {
    }

    /**
     * Create a new PipelineDataListener
     *
     * @param headerSyncManager Manager for header synchronization
     * @param bodyFetchManager Manager for body fetching
     * @param callbacks Runtime callbacks for rollback and sync progress coordination
     */
    public PipelineDataListener(HeaderSyncManager headerSyncManager,
                               BodyFetchManager bodyFetchManager,
                               PeerSessionCallbacks callbacks) {
        this(headerSyncManager, bodyFetchManager, callbacks, null);
    }

    public PipelineDataListener(HeaderSyncManager headerSyncManager,
                               BodyFetchManager bodyFetchManager,
                               PeerSessionCallbacks callbacks,
                               PeerHealth peerHealth) {
        this(headerSyncManager, bodyFetchManager, callbacks, peerHealth, null, 0);
    }

    public PipelineDataListener(HeaderSyncManager headerSyncManager,
                               BodyFetchManager bodyFetchManager,
                               PeerSessionCallbacks callbacks,
                               PeerHealth peerHealth,
                               LedgerApplyProcessor ledgerApplyProcessor,
                               long ledgerGeneration) {
        this(headerSyncManager, bodyFetchManager, callbacks, peerHealth, ledgerApplyProcessor, ledgerGeneration, null);
    }

    public PipelineDataListener(HeaderSyncManager headerSyncManager,
                                BodyFetchManager bodyFetchManager,
                                PeerSessionCallbacks callbacks,
                                PeerHealth peerHealth,
                                LedgerApplyProcessor ledgerApplyProcessor,
                                long ledgerGeneration,
                                EndorserStore availability) {
        this.availability = availability;
        this.headerSyncManager = headerSyncManager;
        this.bodyFetchManager = bodyFetchManager;
        this.callbacks = callbacks;
        this.peerHealth = peerHealth;
        this.ledgerApplyProcessor = ledgerApplyProcessor;
        this.ledgerGeneration = ledgerGeneration;
        // An upstream header that competes with a local block rolls back through the RollBackward path.
        if (headerSyncManager != null) {
            headerSyncManager.setForkRollback(this::onRollback,
                    bodyFetchManager != null && bodyFetchManager.dijkstraFollower() != null);
        }

        log.info("PipelineDataListener initialized for parallel header/body processing");
    }

    // ================================================================
    // ChainSync Events - Delegate to HeaderSyncManager
    // ================================================================

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        initialProducerTip.set(null);
        if (headerSyncManager != null && headerSyncManager.isPaused()
                && blockHeader != null && blockHeader.getHeaderBody() != null) {
            try {
                boolean nextEpoch = bodyFetchManager.pendingEpochTransitionForSlot(blockHeader.getHeaderBody().getSlot()) >= 0;
                if (headerSyncManager.deferForForecast(blockHeader, nextEpoch,
                        () -> applyHeader(tip, blockHeader, originalHeaderBytes))) return;
            } catch (RuntimeException failure) {
                handleHeaderApplyFailure("Shelley header admission", failure);
                return;
            }
        }
        applyHeader(tip, blockHeader, originalHeaderBytes);
    }

    private void applyHeader(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        if (!acceptsCurrentGeneration("Shelley header rollforward")) {
            return;
        }
        // Delegate header processing to HeaderSyncManager
        try {
            headerSyncManager.rollforward(tip, blockHeader, originalHeaderBytes);
            bodyFetchManager.intersectionApplied();
        } catch (RuntimeException e) {
            handleHeaderApplyFailure("Shelley header rollforward", e);
            return;
        }
        if (peerHealth != null && blockHeader != null && blockHeader.getHeaderBody() != null) {
            peerHealth.recordHeaderProgress(
                    blockHeader.getHeaderBody().getSlot(),
                    blockHeader.getHeaderBody().getBlockNumber(),
                    System.currentTimeMillis());
        }
        callbacks.maybeFastTransitionToSteadyState(tip);

        // Resume BodyFetchManager if paused and headers are flowing after intersection
        if (availability != null && bodyFetchManager.isPaused()) bodyFetchManager.resume();
        callbacks.resumeBodyFetchOnHeaderFlow();
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
        initialProducerTip.set(null);
        if (availability != null) throw new IllegalArgumentException("Unexpected Byron data");
        if (!acceptsCurrentGeneration("Byron header rollforward")) {
            return;
        }
        // Delegate Byron header processing to HeaderSyncManager
        try {
            headerSyncManager.rollforwardByronEra(tip, byronBlockHead, originalHeaderBytes);
        } catch (RuntimeException e) {
            handleHeaderApplyFailure("Byron header rollforward", e);
            return;
        }
        if (peerHealth != null && byronBlockHead != null && byronBlockHead.getConsensusData() != null) {
            peerHealth.recordHeaderProgress(
                    byronBlockHead.getConsensusData().getAbsoluteSlot(),
                    byronBlockHead.getConsensusData().getDifficulty().longValue(),
                    System.currentTimeMillis());
        }
        callbacks.maybeFastTransitionToSteadyState(tip);

        // Resume BodyFetchManager if paused and headers are flowing after intersection
        callbacks.resumeBodyFetchOnHeaderFlow();
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
        initialProducerTip.set(null);
        if (availability != null) throw new IllegalArgumentException("Unexpected Byron data");
        if (!acceptsCurrentGeneration("Byron EB header rollforward")) {
            return;
        }
        // Delegate Byron EB header processing to HeaderSyncManager
        try {
            headerSyncManager.rollforwardByronEra(tip, byronEbHead, originalHeaderBytes);
        } catch (RuntimeException e) {
            handleHeaderApplyFailure("Byron EB header rollforward", e);
            return;
        }
        if (peerHealth != null && byronEbHead != null && byronEbHead.getConsensusData() != null) {
            peerHealth.recordHeaderProgress(
                    byronEbHead.getConsensusData().getAbsoluteSlot(),
                    byronEbHead.getConsensusData().getDifficulty().longValue(),
                    System.currentTimeMillis());
        }
        callbacks.maybeFastTransitionToSteadyState(tip);

        // Resume BodyFetchManager if paused and headers are flowing after intersection
        callbacks.resumeBodyFetchOnHeaderFlow();
    }

    // ================================================================
    // BlockFetch Events - Delegate to BodyFetchManager
    // ================================================================

    public boolean completionRegistered() {
        return completionRegistered;
    }

    // Additive Yaci listener contract. Older snapshots never register the lookup.
    public Function<String, BlockHeader> leiosParentLookup() {
        var store = availability != null ? availability
                : bodyFetchManager.dijkstraFollower() != null ? bodyFetchManager.dijkstraFollower().chain() : null;
        if (store == null) return null;
        completionRegistered = true;
        return hash -> {
            byte[] bytes = store.getBlock(HexUtil.decodeHexString(hash));
            return bytes == null ? null : BlockSerializer.INSTANCE.deserialize(bytes).getHeader();
        };
    }

    @Override
    public void onEndorserBlockUnavailable(EndorserBlockUnavailableEvent event) {
        log.warn("Endorser data unavailable for block {} at slot {}, attempt {} ({}): {}",
                event.getCertifyingBlockNumber(), event.getCertifyingSlot(), event.getAttempt(),
                event.getOutcome(), event.getReason());
    }

    public void onCertifiedBlock(Block block, List<Transaction> transactions, byte[] rankingBlock,
                                 byte[] references, List<byte[]> endorsed) {
        if (!completionRegistered || !HexUtil.encodeHexString(rankingBlock).equalsIgnoreCase(block.getCbor()))
            throw new IllegalStateException("Unexpected certifying block");
        enqueueBlock(block.getEra(), block, transactions, Objects.requireNonNull(references), List.copyOf(endorsed));
    }

    @Override
    public void onBlock(Era era, Block block, List<Transaction> transactions) {
        enqueueBlock(era, block, transactions, null, List.of());
    }

    private void enqueueBlock(Era era, Block block, List<Transaction> transactions,
                              byte[] references, List<byte[]> endorsed) {
        long startedNanos = System.nanoTime();
        Long slot = block != null && block.getHeader() != null && block.getHeader().getHeaderBody() != null
                ? block.getHeader().getHeaderBody().getSlot()
                : null;
        Long blockNumber = block != null && block.getHeader() != null && block.getHeader().getHeaderBody() != null
                ? block.getHeader().getHeaderBody().getBlockNumber()
                : null;
        if (!acceptsCurrentGeneration("Shelley body block")) {
            return;
        }
        try {
            recordShelleyBodyReceived(block);
            EpochBoundaryQueueHold boundaryHold = epochBoundaryQueueHold(slot);

            LedgerApplyProcessor.ApplyWork apply = () -> {
                logDrainedEpochBoundaryQueue(boundaryHold, slot, blockNumber);
                if (availability != null) {
                    if (!completionRegistered || era != Era.Dijkstra)
                        throw new IllegalStateException("Expected supervised Dijkstra delivery");
                    availability.appendRankingBlock(HexUtil.decodeHexString(block.getCbor()),
                            block.getHeader().getHeaderBody().getBlockHash(), blockNumber, slot, references, endorsed);
                    bodyFetchManager.recordAvailabilityStored(slot, blockNumber);
                    callbacks.updateSyncProgress(slot, blockNumber);
                    return LedgerApplyProcessor.Outcome.APPLIED;
                }
                // Delegate block body processing to BodyFetchManager
                BodyFetchManager.BlockApplyResult result = references == null
                        ? bodyFetchManager.applyBlock(era, block, transactions)
                        : bodyFetchManager.applyBlock(era, block, transactions, references, endorsed);
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_STALE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_STALE;
                }
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_DUPLICATE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_DUPLICATE;
                }

                // Update sync progress tracking in Yano
                callbacks.updateSyncProgress(slot, blockNumber);

                callbacks.notifyServerNewBlockStored();
                return LedgerApplyProcessor.Outcome.APPLIED;
            };
            if (hasLedgerApplyProcessor()) {
                String description = "Shelley block " + blockNumber;
                long size = estimatedCborBytes(block != null ? block.getCbor() : null);
                if (references != null) {
                    size = Math.addExact(size, references.length);
                    for (var tx : endorsed) size = Math.addExact(size, tx.length);
                }
                CompletableFuture<LedgerApplyProcessor.Outcome> future = enqueueApply(description, size, apply);
                awaitEpochBoundaryQueueHold(boundaryHold, description, future);
            } else {
                runImmediateApply(apply);
            }
        } finally {
            logSlowBodyCallback("Shelley", slot, blockNumber, startedNanos);
        }
    }

    @Override
    public void onByronBlock(ByronMainBlock byronBlock) {
        if (availability != null) throw new IllegalArgumentException("Unexpected Byron data");
        long startedNanos = System.nanoTime();
        Long slot = byronBlock != null && byronBlock.getHeader() != null
                && byronBlock.getHeader().getConsensusData() != null
                ? byronBlock.getHeader().getConsensusData().getAbsoluteSlot()
                : null;
        Long blockNumber = byronBlock != null && byronBlock.getHeader() != null
                && byronBlock.getHeader().getConsensusData() != null
                ? byronBlock.getHeader().getConsensusData().getDifficulty().longValue()
                : null;
        if (!acceptsCurrentGeneration("Byron body block")) {
            return;
        }
        try {
            recordByronBodyReceived(byronBlock);
            EpochBoundaryQueueHold boundaryHold = epochBoundaryQueueHold(slot);

            LedgerApplyProcessor.ApplyWork apply = () -> {
                logDrainedEpochBoundaryQueue(boundaryHold, slot, blockNumber);
                // Delegate Byron block processing to BodyFetchManager
                BodyFetchManager.BlockApplyResult result = bodyFetchManager.applyByronBlock(byronBlock);
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_STALE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_STALE;
                }
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_DUPLICATE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_DUPLICATE;
                }

                // Update sync progress tracking in Yano
                callbacks.updateSyncProgress(slot, blockNumber);

                callbacks.notifyServerNewBlockStored();
                return LedgerApplyProcessor.Outcome.APPLIED;
            };
            if (hasLedgerApplyProcessor()) {
                String description = "Byron block " + blockNumber;
                CompletableFuture<LedgerApplyProcessor.Outcome> future = enqueueApply(
                        description,
                        estimatedCborBytes(byronBlock != null ? byronBlock.getCbor() : null),
                        apply);
                awaitEpochBoundaryQueueHold(boundaryHold, description, future);
            } else {
                runImmediateApply(apply);
            }
        } finally {
            logSlowBodyCallback("Byron", slot, blockNumber, startedNanos);
        }
    }

    @Override
    public void onByronEbBlock(ByronEbBlock byronEbBlock) {
        if (availability != null) throw new IllegalArgumentException("Unexpected Byron data");
        long startedNanos = System.nanoTime();
        Long slot = byronEbBlock != null && byronEbBlock.getHeader() != null
                && byronEbBlock.getHeader().getConsensusData() != null
                ? byronEbBlock.getHeader().getConsensusData().getAbsoluteSlot()
                : null;
        Long blockNumber = byronEbBlock != null && byronEbBlock.getHeader() != null
                && byronEbBlock.getHeader().getConsensusData() != null
                ? byronEbBlock.getHeader().getConsensusData().getDifficulty().longValue()
                : null;
        if (!acceptsCurrentGeneration("Byron EB body block")) {
            return;
        }
        try {
            recordByronEbBodyReceived(byronEbBlock);
            EpochBoundaryQueueHold boundaryHold = epochBoundaryQueueHold(slot);

            LedgerApplyProcessor.ApplyWork apply = () -> {
                logDrainedEpochBoundaryQueue(boundaryHold, slot, blockNumber);
                // Delegate Byron EB block processing to BodyFetchManager
                BodyFetchManager.BlockApplyResult result = bodyFetchManager.applyByronEbBlock(byronEbBlock);
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_STALE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_STALE;
                }
                if (result == BodyFetchManager.BlockApplyResult.SKIPPED_DUPLICATE) {
                    return LedgerApplyProcessor.Outcome.SKIPPED_DUPLICATE;
                }

                // Update sync progress tracking in Yano
                callbacks.updateSyncProgress(slot, blockNumber);

                callbacks.notifyServerNewBlockStored();
                return LedgerApplyProcessor.Outcome.APPLIED;
            };
            if (hasLedgerApplyProcessor()) {
                String description = "Byron EB block " + blockNumber;
                CompletableFuture<LedgerApplyProcessor.Outcome> future = enqueueApply(
                        description,
                        estimatedCborBytes(byronEbBlock != null ? byronEbBlock.getCbor() : null),
                        apply);
                awaitEpochBoundaryQueueHold(boundaryHold, description, future);
            } else {
                runImmediateApply(apply);
            }
        } finally {
            logSlowBodyCallback("ByronEB", slot, blockNumber, startedNanos);
        }
    }

    @Override
    public void batchStarted() {
        Runnable work = () -> {
            if (peerHealth != null) {
                peerHealth.markBodyFetchStarted(System.currentTimeMillis());
            }
            // Delegate batch start to BodyFetchManager
            bodyFetchManager.batchStarted();
        };
        if (hasLedgerApplyProcessor()) {
            observeControlFuture("batchStarted", ledgerApplyProcessor.enqueueBatchStarted(ledgerGeneration, work));
        } else {
            work.run();
        }
    }

    @Override
    public void batchDone() {
        Runnable work = () -> {
            if (peerHealth != null) {
                peerHealth.markBodyFetchCompleted();
            }
            // Delegate batch completion to BodyFetchManager
            bodyFetchManager.batchDone();
        };
        if (hasLedgerApplyProcessor()) {
            observeControlFuture("batchDone", ledgerApplyProcessor.enqueueBatchDone(ledgerGeneration, work));
        } else {
            work.run();
        }
    }

    @Override
    public void noBlockFound(Point from, Point to) {
        Runnable work = () -> {
            if (peerHealth != null) {
                peerHealth.markBodyFetchCompleted();
            }
            // Delegate no block found event to BodyFetchManager
            bodyFetchManager.noBlockFound(from, to);
        };
        if (hasLedgerApplyProcessor()) {
            observeControlFuture("noBlockFound", ledgerApplyProcessor.enqueueNoBlockFound(ledgerGeneration, work));
        } else {
            work.run();
        }
    }

    // ================================================================
    // Control Events - Coordinate Between Components
    // ================================================================

    @Override
    public void intersactFound(Tip tip, Point point) {
        if (!acceptsCurrentGeneration("intersection found")) {
            return;
        }
        // Notify HeaderSyncManager about intersection
        headerSyncManager.intersactFound(tip, point);

        // Record the agreement before the fast path allows a producer to extend it.
        initialProducerTip.set(tip != null && point != null && point.equals(tip.getPoint())
                && callbacks.isProducerAtTip(tip) ? point : null);

        // Update sync phase in Yano for rollback classification
        callbacks.onIntersectionFound();

        // If we're already near the remote tip, transition to STEADY_STATE immediately
        callbacks.maybeFastTransitionToSteadyState(tip);

        log.info("Intersection found at point: {} - notified both header manager and Yano", point);
    }

    @Override
    public void intersactNotFound(Tip tip) {
        initialProducerTip.set(null);
        if (!acceptsCurrentGeneration("intersection not found")) {
            return;
        }
        // Notify HeaderSyncManager about intersection not found
        headerSyncManager.intersactNotFound(tip);

        // Yano offers an older local point next, unless the upstream is behind the local chain
        callbacks.onIntersectionNotFound(tip);

        log.warn("Intersection not found for tip: {} - notified header manager and Yano", tip);
    }

    @Override
    public void onRollback(Point point) {
        // The first RollBackward can simply confirm FindIntersect. Applying it to the
        // current tip would discard a block forged since that handshake.
        Point agreed = initialProducerTip.getAndSet(null);
        if (agreed != null && agreed.equals(point)) {
            bodyFetchManager.intersectionApplied();
            return;
        }
        // The peer abandoned its losing sibling. Our selected chain never contained that block.
        if (headerSyncManager != null && (headerSyncManager.rollbackPendingHeaders(point)
                || headerSyncManager.discardSibling(point))) return;
        enterRollbackCallback();
        try {
            lastAdmittedTransitionEpoch.set(-1);
            Runnable work = () -> {
                if (peerHealth != null && !completionRegistered) {
                    peerHealth.markBodyFetchCompleted();
                }
                bodyFetchManager.onRollback(point, completionRegistered);
                if (availability != null) {
                    if (point.getHash() == null) throw new IllegalStateException("Lost Dijkstra bootstrap point");
                    availability.rollbackTo(point);
                }
                // Delegate rollback handling for classification and coordination.
                // The callback owner pauses/resumes BodyFetchManager and notifies downstream servers.
                callbacks.handleChainSyncRollback(point);
                bodyFetchManager.intersectionApplied();

                log.info("Rollback to point: {} - delegated to runtime callbacks for coordination", point);
            };
            if (hasLedgerApplyProcessor()) {
                CompletableFuture<LedgerApplyProcessor.Outcome> rollback =
                        ledgerApplyProcessor.enqueueRollback(ledgerGeneration, "rollback " + point, work);
                waitForNonRecoveringRollback(point, rollback);
            } else {
                work.run();
            }
        } finally {
            leaveRollbackCallback();
        }
    }

    @Override
    public void onDisconnect() {
        initialProducerTip.set(null);
        if (isStartupResetDisconnect()) {
            log.info("Ignoring startup reset disconnect before first sync progress: generation={}", ledgerGeneration);
            return;
        }

        boolean currentGeneration = !hasLedgerApplyProcessor()
                || ledgerApplyProcessor.isGenerationOpen(ledgerGeneration);
        // Notify both managers about disconnection
        headerSyncManager.onDisconnect();
        if (currentGeneration) {
            if (peerHealth != null) {
                peerHealth.recordDisconnect(System.currentTimeMillis());
            }
            Runnable work = () -> {
                bodyFetchManager.onDisconnect();
                if (peerHealth != null) {
                    peerHealth.markBodyFetchCompleted();
                }
            };
            if (hasLedgerApplyProcessor()) {
                observeControlFuture("disconnect", ledgerApplyProcessor.enqueueDisconnectAndClose(ledgerGeneration, work));
            } else {
                work.run();
            }
        } else {
            log.debug("Ignoring stale disconnect after ledger generation close: generation={}", ledgerGeneration);
        }
        try {
            if (currentGeneration) {
                callbacks.onPeerDisconnected();
            }
        } catch (Exception e) {
            log.warn("Peer disconnect callback failed", e);
        }

        log.info("Disconnection event - notified both header and body managers");
    }

    @Override
    public void onParsingError(BlockParseRuntimeException e) {
        LedgerApplyProcessor.ApplyWork work = () -> {
            // Delegate parsing errors to BodyFetchManager
            bodyFetchManager.onParsingError(e);
            return LedgerApplyProcessor.Outcome.APPLIED;
        };
        if (hasLedgerApplyProcessor()) {
            enqueueApply("block parsing error", 0, work);
        } else {
            runImmediateApply(work);
        }
    }

    private void recordShelleyBodyReceived(Block block) {
        if (peerHealth == null || block == null || block.getHeader() == null || block.getHeader().getHeaderBody() == null) {
            return;
        }

        peerHealth.recordBodyReceived(
                block.getHeader().getHeaderBody().getSlot(),
                block.getHeader().getHeaderBody().getBlockNumber(),
                System.currentTimeMillis());
    }

    private boolean hasLedgerApplyProcessor() {
        return ledgerApplyProcessor != null && ledgerGeneration > 0;
    }

    private boolean acceptsCurrentGeneration(String description) {
        if (!hasLedgerApplyProcessor() || ledgerApplyProcessor.isGenerationOpen(ledgerGeneration)) {
            return true;
        }
        log.debug("Ignoring stale callback after ledger generation close: generation={}, description={}",
                ledgerGeneration, description);
        return false;
    }

    private void handleHeaderApplyFailure(String description, RuntimeException failure) {
        if (headerSyncManager != null) headerSyncManager.stopBackpressure();
        log.warn("Header apply failed; closing ledger generation and requesting peer recovery: "
                        + "generation={}, description={}, error={}",
                ledgerGeneration, description, failure.toString(), failure);
        if (hasLedgerApplyProcessor()) {
            ledgerApplyProcessor.failGenerationAndRequestRecovery(ledgerGeneration, failure);
        } else {
            callbacks.requestPeerRecovery(PeerRecoveryReason.APPLY_FAILED);
        }
    }

    private boolean isStartupResetDisconnect() {
        // Ordered Yaci delivery consumes the synthetic reset before exposing callbacks.
        if (completionRegistered) return false;
        if (!hasLedgerApplyProcessor() || peerHealth == null
                || !ledgerApplyProcessor.isGenerationOpen(ledgerGeneration)) {
            return false;
        }

        PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
        return status.state() == PeerSessionState.STARTING
                && status.lastHeaderReceivedAtMillis() == 0
                && status.lastBodyReceivedAtMillis() == 0
                && status.lastBodyAppliedAtMillis() == 0;
    }

    private CompletableFuture<LedgerApplyProcessor.Outcome> enqueueApply(String description,
                                                                          long estimatedBytes,
                                                                          LedgerApplyProcessor.ApplyWork work) {
        CompletableFuture<LedgerApplyProcessor.Outcome> future =
                ledgerApplyProcessor.enqueueApplyBlockBackpressured(
                        ledgerGeneration,
                        description,
                        estimatedBytes,
                        work);
        observeControlFuture(description, future);
        return future;
    }

    private EpochBoundaryQueueHold epochBoundaryQueueHold(Long slot) {
        if (!hasLedgerApplyProcessor() || slot == null) {
            return null;
        }
        int pendingEpoch = bodyFetchManager.pendingEpochTransitionForSlot(slot);
        if (pendingEpoch < 0) {
            return null;
        }
        if (lastAdmittedTransitionEpoch.getAndSet(pendingEpoch) == pendingEpoch) {
            return null;
        }
        LedgerApplyProcessor.Status status = ledgerApplyProcessor.status();
        if (status.dataQueueDepth() == 0) {
            return null;
        }
        return new EpochBoundaryQueueHold(
                pendingEpoch,
                status.dataQueueDepth(),
                status.queuedDecodedBytes(),
                bodyFetchManager.isCurrentBatchFencedAtEpoch(pendingEpoch, slot),
                System.nanoTime());
    }

    private void logDrainedEpochBoundaryQueue(EpochBoundaryQueueHold hold, Long slot, Long blockNumber) {
        if (hold == null) {
            return;
        }
        LedgerApplyProcessor.Status status = ledgerApplyProcessor.status();
        log.info("Ledger apply queue drained ({} items, {} bytes) before epoch {} boundary: "
                        + "slot={}, block={}, remainingQueueDepthIncludingMarkers={}, "
                        + "remainingQueuedDecodedBytes={}",
                hold.initialQueueDepth(),
                hold.initialQueuedBytes(),
                hold.epoch(),
                slot,
                blockNumber,
                status.dataQueueDepth(),
                status.queuedDecodedBytes());
    }

    private void awaitEpochBoundaryQueueHold(EpochBoundaryQueueHold hold,
                                             String description,
                                             CompletableFuture<LedgerApplyProcessor.Outcome> future) {
        if (hold == null) {
            return;
        }
        if (hold.fencedBatch()) {
            long producerHoldMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hold.startedNanos());
            log.info("Ledger apply producer released after fenced epoch boundary admission: "
                            + "epoch={}, description={}, waitedMs={}",
                    hold.epoch(), description, producerHoldMillis);
            future.whenComplete((outcome, error) -> {
                long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hold.startedNanos());
                if (error == null) {
                    log.info("Ledger apply epoch boundary completed asynchronously: epoch={}, description={}, "
                                    + "wallMs={}, outcome={}",
                            hold.epoch(), description, waitedMillis, outcome);
                } else if (error instanceof CancellationException) {
                    lastAdmittedTransitionEpoch.compareAndSet(hold.epoch(), -1);
                }
            });
            return;
        }
        try {
            LedgerApplyProcessor.Outcome outcome = future.get(
                    EPOCH_BOUNDARY_FALLBACK_WAIT_MS,
                    TimeUnit.MILLISECONDS);
            long waitedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - hold.startedNanos());
            log.info("Ledger apply producer resumed after epoch boundary: epoch={}, description={}, "
                            + "waitedMs={}, outcome={}",
                    hold.epoch(), description, waitedMillis, outcome);
        } catch (CancellationException e) {
            lastAdmittedTransitionEpoch.compareAndSet(hold.epoch(), -1);
            log.debug("Epoch boundary queue hold cancelled after generation close: epoch={}, description={}",
                    hold.epoch(), description);
        } catch (TimeoutException e) {
            log.warn("Unfenced epoch boundary producer wait exceeded {}ms; releasing network callback "
                            + "while ledger work remains ordered: epoch={}, description={}",
                    EPOCH_BOUNDARY_FALLBACK_WAIT_MS, hold.epoch(), description);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for unfenced epoch boundary: epoch={}, description={}",
                    hold.epoch(), description);
        } catch (ExecutionException e) {
            log.warn("Epoch boundary queue hold failed: epoch={}, description={}, error={}",
                    hold.epoch(), description, e.getCause() != null ? e.getCause().toString() : e.toString());
        }
    }

    private void observeControlFuture(String description, CompletableFuture<LedgerApplyProcessor.Outcome> future) {
        future.whenComplete((outcome, error) -> {
            if (error != null) {
                if (error instanceof CancellationException) {
                    log.debug("Ledger apply item cancelled: description={}", description);
                    return;
                }
                log.warn("Ledger apply item failed before execution: description={}, error={}",
                        description, error.toString(), error);
            }
        });
    }

    private void runImmediateApply(LedgerApplyProcessor.ApplyWork work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void waitForNonRecoveringRollback(Point point,
                                              CompletableFuture<LedgerApplyProcessor.Outcome> rollback) {
        try {
            LedgerApplyProcessor.Outcome outcome = rollback.get(NON_RECOVERING_ROLLBACK_WAIT_MS, TimeUnit.MILLISECONDS);
            if (outcome == LedgerApplyProcessor.Outcome.FAILED) {
                requestRollbackRecovery(point, new IllegalStateException("rollback apply failed"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            requestRollbackRecovery(point, e);
        } catch (CancellationException e) {
            log.debug("Rollback apply was cancelled after generation close: generation={}, point={}",
                    ledgerGeneration, point);
        } catch (Exception e) {
            requestRollbackRecovery(point, e);
        }
    }

    private void requestRollbackRecovery(Point point, Exception failure) {
        log.warn("Rollback did not complete cleanly; requesting peer recovery: "
                        + "generation={}, point={}, error={}",
                ledgerGeneration, point, failure.toString(), failure);
        if (hasLedgerApplyProcessor()) {
            ledgerApplyProcessor.failGenerationAndRequestRecovery(ledgerGeneration, failure);
        } else {
            callbacks.requestPeerRecovery(PeerRecoveryReason.ROLLBACK);
        }
    }

    private long estimatedCborBytes(String cborHex) {
        if (cborHex == null || cborHex.isEmpty()) {
            return 0;
        }
        return Math.max(1L, cborHex.length() / 2L);
    }

    private void logSlowBodyCallback(String blockType, Long slot, Long blockNumber, long startedNanos) {
        long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
        if (elapsedMs >= SLOW_BODY_CALLBACK_WARN_MS) {
            log.warn("Slow Yano body listener callback: type={}, slot={}, block={}, elapsedMs={}, thread={}",
                    blockType, slot, blockNumber, elapsedMs, Thread.currentThread().getName());
        }
    }

    private static long positiveLongProperty(String propertyName, long defaultValue) {
        long value = Long.getLong(propertyName, defaultValue);
        return value > 0 ? value : defaultValue;
    }

    public boolean awaitRollbackCallbackDrain(Duration timeout) throws InterruptedException {
        long timeoutNanos = (timeout != null ? timeout : Duration.ofSeconds(5)).toNanos();
        long deadline = System.nanoTime() + timeoutNanos;
        synchronized (rollbackCallbackDrainMonitor) {
            while (activeRollbackCallbacks.get() > 0) {
                long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(rollbackCallbackDrainMonitor, remainingNanos);
            }
            return true;
        }
    }

    private void enterRollbackCallback() {
        activeRollbackCallbacks.incrementAndGet();
    }

    private void leaveRollbackCallback() {
        if (activeRollbackCallbacks.decrementAndGet() == 0) {
            synchronized (rollbackCallbackDrainMonitor) {
                rollbackCallbackDrainMonitor.notifyAll();
            }
        }
    }

    private void recordByronBodyReceived(ByronMainBlock byronBlock) {
        if (peerHealth == null || byronBlock == null || byronBlock.getHeader() == null
                || byronBlock.getHeader().getConsensusData() == null) {
            return;
        }

        peerHealth.recordBodyReceived(
                byronBlock.getHeader().getConsensusData().getAbsoluteSlot(),
                byronBlock.getHeader().getConsensusData().getDifficulty().longValue(),
                System.currentTimeMillis());
    }

    private void recordByronEbBodyReceived(ByronEbBlock byronEbBlock) {
        if (peerHealth == null || byronEbBlock == null || byronEbBlock.getHeader() == null
                || byronEbBlock.getHeader().getConsensusData() == null) {
            return;
        }

        peerHealth.recordBodyReceived(
                byronEbBlock.getHeader().getConsensusData().getAbsoluteSlot(),
                byronEbBlock.getHeader().getConsensusData().getDifficulty().longValue(),
                System.currentTimeMillis());
    }

}
