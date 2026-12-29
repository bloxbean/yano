package org.yanoproject.runtime;

import com.bloxbean.cardano.yaci.core.common.GenesisConfig;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.byron.ByronBlockHead;
import com.bloxbean.cardano.yaci.core.model.byron.ByronEbHead;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.n2n.ChainSyncAgentListener;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.PeerClient;
import org.yanoproject.runtime.blockproducer.ForgedSlotStore;
import org.yanoproject.runtime.chain.ByronEbHeaderStore;
import org.yanoproject.runtime.sync.validation.ShelleyHeaderView;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.sync.validation.HeaderValidationException;
import org.yanoproject.runtime.sync.validation.HeaderValidationResult;
import org.yanoproject.runtime.sync.validation.HeaderValidator;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * HeaderSyncManager handles header-only synchronization using ChainSyncAgent with intelligent backpressure.
 *
 * This component:
 * - Implements ChainSyncAgentListener to receive header events
 * - Stores headers immediately via chainState.storeBlockHeader()
 * - Updates header_tip in ChainState after each header storage
 * - Handles Byron and Shelley+ era headers with proper CBOR storage
 * - Applies backpressure when headers race too far ahead of bodies (prevents massive rollbacks)
 * - Relies on ChainSyncAgent's automatic reconnection (no manual reconnection logic)
 *
 * BACKPRESSURE MECHANISM:
 * - Monitors gap between header_tip and body_tip block numbers
 * - When gap exceeds maxGapThreshold (default 50,000), pauses header processing
 * - Resumes header processing when bodies catch up and gap becomes acceptable
 * - This prevents the scenario that caused massive rollbacks during mainnet sync
 *
 * The HeaderSyncManager works in parallel with BodyFetchManager to achieve
 * true pipeline synchronization performance while preventing runaway headers.
 */
@Slf4j
public class HeaderSyncManager implements ChainSyncAgentListener {

    private final ChainState chainState;
    private final PeerClient peerClient;
    private final SyncTipContext syncTipContext;
    private final HeaderAppliedSignal headerAppliedSignal;
    private final HeaderAppliedEventPublisher headerAppliedEventPublisher;
    private final HeaderValidator headerValidator;
    private final AtomicLong headerSignalFailures = new AtomicLong(0);

    // Metrics tracking
    private volatile long headersReceived = 0;
    private volatile long shelleyHeadersReceived = 0;
    private volatile long byronHeadersReceived = 0;
    private volatile long byronEbHeadersReceived = 0;

    // Backpressure configuration
    private final long maxGapThreshold;  // Maximum gap allowed between header tip and body tip
    private boolean stopped;
    private volatile boolean isPaused = false;  // Whether header sync is paused due to backpressure
    /**
     * Optional external hold on canonical ingestion (ADR-039 disk backpressure).
     * Defaults to "never pause", so a node without projection history is unaffected.
     */
    private volatile BooleanSupplier ingestHold = () -> false;
    private volatile String ingestHoldReason = null;
    private volatile BooleanSupplier epochBoundaryHold = () -> false;
    /**
     * Rolls the local chain back to a point through the upstream RollBackward path. Without it, a header that
     * competes with a local block fails the session (peer recovery) instead.
     */
    private volatile Consumer<Point> forkRollback;
    private volatile boolean followDijkstra;
    private volatile Sibling sibling;

    // Pausing ChainSync cannot recall Yaci's outstanding batch of up to 100 RequestNext replies.
    private static final int MAX_IN_FLIGHT_HEADERS = 100;
    private record PendingHeader(long slot, String hash, Runnable apply) {}
    private final ArrayDeque<PendingHeader> pendingHeaders = new ArrayDeque<>();

    synchronized boolean deferForForecast(BlockHeader header, boolean nextEpoch, Runnable apply) {
        if (!isPaused || !headerValidator.requiresNonceForecast()
                || (!nextEpoch && pendingHeaders.isEmpty())) return false;
        if (pendingHeaders.size() >= MAX_IN_FLIGHT_HEADERS)
            throw new IllegalStateException("ChainSync exceeded the in-flight header window");
        var body = header.getHeaderBody();
        pendingHeaders.addLast(new PendingHeader(body.getSlot(), body.getBlockHash(), apply));
        return true;
    }

    // A rollback inside the unvalidated suffix must not move the canonical ledger.
    synchronized boolean rollbackPendingHeaders(Point point) {
        while (!pendingHeaders.isEmpty()) {
            var last = pendingHeaders.getLast();
            if (last.slot() == point.getSlot() && last.hash().equalsIgnoreCase(point.getHash())) return true;
            pendingHeaders.removeLast();
        }
        return false;
    }

    /** Keep one competing validated header off the canonical chain until the peer extends or abandons it. */
    private record Sibling(Point parent, long slot, long number, String hash, byte[] bytes) {}

    /** The linear store can only reconsider a competing branch while the local sibling is still the tip. */
    public boolean hasPendingSibling() {
        return sibling != null;
    }

    boolean discardSibling(Point point) {
        var held = sibling;
        sibling = null;
        return held != null && held.parent().getSlot() == point.getSlot()
                && held.parent().getHash().equalsIgnoreCase(point.getHash());
    }

    // Progress logging
    private static final int PROGRESS_LOG_INTERVAL = 1000;

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState) {
        this(peerClient, chainState, 50000, null, null); // Default gap threshold of 50,000 blocks
    }

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState, long maxGapThreshold) {
        this(peerClient, chainState, maxGapThreshold, null, null);
    }

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState, long maxGapThreshold, SyncTipContext syncTipContext) {
        this(peerClient, chainState, maxGapThreshold, syncTipContext, null);
    }

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState, long maxGapThreshold,
                             SyncTipContext syncTipContext, HeaderAppliedSignal headerAppliedSignal) {
        this(peerClient, chainState, maxGapThreshold, syncTipContext, headerAppliedSignal, null);
    }

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState, long maxGapThreshold,
                             SyncTipContext syncTipContext, HeaderAppliedSignal headerAppliedSignal,
                             HeaderAppliedEventPublisher headerAppliedEventPublisher) {
        this(peerClient, chainState, maxGapThreshold, syncTipContext, headerAppliedSignal,
                headerAppliedEventPublisher, HeaderValidator.none());
    }

    public HeaderSyncManager(PeerClient peerClient, ChainState chainState, long maxGapThreshold,
                             SyncTipContext syncTipContext, HeaderAppliedSignal headerAppliedSignal,
                             HeaderAppliedEventPublisher headerAppliedEventPublisher,
                             HeaderValidator headerValidator) {
        this.peerClient = peerClient;
        this.chainState = chainState;
        this.maxGapThreshold = maxGapThreshold;
        this.syncTipContext = syncTipContext;
        this.headerAppliedSignal = headerAppliedSignal;
        this.headerAppliedEventPublisher = headerAppliedEventPublisher;
        this.headerValidator = headerValidator != null ? headerValidator : HeaderValidator.none();

        log.info("HeaderSyncManager initialized - ready for header-only synchronization (gap threshold: {} blocks)", maxGapThreshold);
    }

    // =================================================================
    // ChainSyncAgentListener Implementation - Shelley+ Era Headers
    // =================================================================

    @Override
    public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
        try {
            if (syncTipContext != null) syncTipContext.update(tip);
            // Validate input parameters
            if (blockHeader == null || originalHeaderBytes == null || originalHeaderBytes.length == 0) {
                log.warn("Invalid header data received: blockHeader={}, originalHeaderBytes={}",
                        blockHeader != null ? "present" : "null",
                        originalHeaderBytes != null ? originalHeaderBytes.length : "null");
                return;
            }

            HeaderValidationResult validation = headerValidator.validateShelley(blockHeader, originalHeaderBytes);
            if (!validation.accepted()) {
                log.warn("Rejected Shelley+ header from canonical peer at stage {}: {}",
                        validation.stage(), validation.reason());
                throw new HeaderValidationException(validation);
            }

            long slot = blockHeader.getHeaderBody().getSlot();
            long blockNumber = blockHeader.getHeaderBody().getBlockNumber();
            String blockHash = blockHeader.getHeaderBody().getBlockHash();

            // Narrow the fetch window before this header can be selected for BlockFetch.
            if (syncTipContext != null && blockHeader.getHeaderBody().getLeiosCertInBody() != null)
                syncTipContext.observeDijkstra();

            // Store header immediately when received from ChainSync
            if (storeShelleyHeader(blockHeader.getHeaderBody().getPrevHash(), slot, blockNumber, blockHash,
                    originalHeaderBytes, blockHeader.getHeaderBody().getLeiosCertInBody() != null)) {
                afterHeaderStored(slot, blockNumber, blockHash);
            }

            // Update metrics
            headersReceived++;
            shelleyHeadersReceived++;

            // Apply backpressure if headers are racing too far ahead of bodies
            checkAndApplyBackpressure(blockNumber);

            // Log progress periodically
            if (headersReceived % PROGRESS_LOG_INTERVAL == 0) {
                long gap = getCurrentGap();
                log.info("📄 Headers: {} received (Shelley+ Block #{} at slot {}) - Gap: {} blocks{}",
                        headersReceived, blockNumber, slot, gap, isPaused ? " [PAUSED]" : "");
            }

            if (log.isDebugEnabled()) {
                log.debug("Stored Shelley+ header: slot={}, blockNumber={}, hash={}",
                        slot, blockNumber, blockHash);
            }

        } catch (Exception e) {
            log.error("Failed to store Shelley+ header: slot={}, blockNumber={}",
                    blockHeader.getHeaderBody().getSlot(),
                    blockHeader.getHeaderBody().getBlockNumber(), e);
            throw new RuntimeException("Failed to store Shelley+ header", e);
        }
    }

    // =================================================================
    // ChainSyncAgentListener Implementation - Byron Era Headers
    // =================================================================

    @Override
    public void rollforwardByronEra(Tip tip, ByronBlockHead byronBlockHead, byte[] originalHeaderBytes) {
        try {
            if (syncTipContext != null) syncTipContext.update(tip);
            // Validate input parameters
            if (byronBlockHead == null || originalHeaderBytes == null || originalHeaderBytes.length == 0) {
                log.warn("Invalid Byron header data received: byronBlockHead={}, originalHeaderBytes={}",
                        byronBlockHead != null ? "present" : "null",
                        originalHeaderBytes != null ? originalHeaderBytes.length : "null");
                return;
            }

            long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                    byronBlockHead.getConsensusData().getSlotId().getEpoch(),
                    byronBlockHead.getConsensusData().getSlotId().getSlot());

            long blockNumber = byronBlockHead.getConsensusData().getDifficulty().longValue();
            String blockHash = byronBlockHead.getBlockHash();

            // Store Byron header immediately when received from ChainSync
            chainState.storeBlockHeader(
                HexUtil.decodeHexString(blockHash),
                blockNumber,
                absoluteSlot,
                originalHeaderBytes
            );
            afterHeaderStored(absoluteSlot, blockNumber, blockHash);

            // Update metrics
            headersReceived++;
            byronHeadersReceived++;

            // Apply backpressure if headers are racing too far ahead of bodies
            checkAndApplyBackpressure(blockNumber);

            // Log progress periodically
            if (headersReceived % PROGRESS_LOG_INTERVAL == 0) {
                long gap = getCurrentGap();

                if (log.isDebugEnabled())
                    log.debug("📄 Headers: {} received (Byron Block #{} at slot {}) - Gap: {} blocks{}",
                            headersReceived, blockNumber, absoluteSlot, gap, isPaused ? " [PAUSED]" : "");
            }

            if (log.isDebugEnabled()) {
                log.debug("Stored Byron header: slot={}, blockNumber={}, hash={}",
                        absoluteSlot, blockNumber, blockHash);
            }

        } catch (Exception e) {
            log.error("Failed to store Byron header: slot={}, blockNumber={}",
                    byronBlockHead.getConsensusData().getAbsoluteSlot(),
                    byronBlockHead.getConsensusData().getDifficulty().longValue(), e);
            throw new RuntimeException("Failed to store Byron header", e);
        }
    }

    @Override
    public void rollforwardByronEra(Tip tip, ByronEbHead byronEbHead, byte[] originalHeaderBytes) {
        try {
            if (syncTipContext != null) syncTipContext.update(tip);
            // Validate input parameters
            if (byronEbHead == null || originalHeaderBytes == null || originalHeaderBytes.length == 0) {
                log.warn("Invalid Byron EB header data received: byronEbHead={}, originalHeaderBytes={}",
                        byronEbHead != null ? "present" : "null",
                        originalHeaderBytes != null ? originalHeaderBytes.length : "null");
                return;
            }

            long absoluteSlot = GenesisConfig.getInstance().absoluteSlot(Era.Byron,
                    byronEbHead.getConsensusData().getEpoch(),
                    0);

            long blockNumber = byronEbHead.getConsensusData().getDifficulty().longValue();
            String blockHash = byronEbHead.getBlockHash();

            // Store Byron EB header: avoid updating number->slot mapping (EBB shares difficulty)
            var hashBytes = HexUtil.decodeHexString(blockHash);
            if (chainState instanceof ByronEbHeaderStore byronEbHeaderStore) {
                byronEbHeaderStore.storeByronEbHeader(hashBytes, blockNumber, absoluteSlot, originalHeaderBytes);
            } else {
                chainState.storeBlockHeader(hashBytes, blockNumber, absoluteSlot, originalHeaderBytes);
            }
            afterHeaderStored(absoluteSlot, blockNumber, blockHash);

            // Update metrics
            headersReceived++;
            byronEbHeadersReceived++;

            // Apply backpressure if headers are racing too far ahead of bodies
            checkAndApplyBackpressure(blockNumber);

            // Log progress periodically
            if (headersReceived % PROGRESS_LOG_INTERVAL == 0) {
                long gap = getCurrentGap();
                log.info("📄 Headers: {} received (Byron EB Block #{} at slot {}) - Gap: {} blocks{}",
                        headersReceived, blockNumber, absoluteSlot, gap, isPaused ? " [PAUSED]" : "");
            }

            if (log.isDebugEnabled()) {
                log.debug("Stored Byron EB header: slot={}, blockNumber={}, hash={}",
                        absoluteSlot, blockNumber, blockHash);
            }

        } catch (Exception e) {
            log.error("Failed to store Byron EB header: slot={}, blockNumber={}",
                    byronEbHead.getConsensusData().getAbsoluteSlot(),
                    byronEbHead.getConsensusData().getDifficulty().longValue(), e);
            throw new RuntimeException("Failed to store Byron EB header", e);
        }
    }

    // =================================================================
    // ChainSyncAgentListener Implementation - Control Flow Methods
    // =================================================================

    @Override
    public void intersactFound(Tip tip, Point point) {
        log.info("📄 Header intersection found at: {} (tip: {})", point, tip);
        if (syncTipContext != null) syncTipContext.update(tip);
        // ChainSyncAgent automatically resumes from this point on reconnection
        // No manual state management needed
    }

    @Override
    public void intersactNotFound(Tip tip) {
        log.warn("📄 Header intersection not found. Tip: {}", tip);
        if (syncTipContext != null) syncTipContext.update(tip);
        // SyncSubsystem restarts the session from an older local point; the server's
        // RollBackward to the intersection it then finds is handled by Yano.onRollback()
    }

    @Override
    public void rollbackward(Tip tip, Point toPoint) {
        log.info("📄 Header rollback requested to: {} (tip: {})", toPoint, tip);
        if (syncTipContext != null) syncTipContext.update(tip);
        // The actual rollback will be handled by Yano.onRollback()
        // which coordinates both header and body rollback
        // ChainSyncAgent automatically adjusts its currentPoint
    }

    @Override
    public synchronized void onDisconnect() {
        pendingHeaders.clear();
        sibling = null;
        log.info("📄 Header sync disconnected - will auto-reconnect from last confirmed point");
        // leave last known tip; do not invalidate to keep best-effort proximity
        // No action needed here - ChainSyncAgent handles reconnection automatically
        // using its internal currentPoint tracking for robust resumption
        log.debug("📄 ChainSyncAgent will automatically resume headers from last confirmed point");
    }

    /**
     * Sets the rollback used when an upstream header competes with a local block: the same path as an upstream
     * RollBackward, so that ledger state, nonce, mempool and downstream peers unwind as for any rollback.
     */
    public void setForkRollback(Consumer<Point> forkRollback, boolean followDijkstra) {
        this.followDijkstra = followDijkstra;
        this.forkRollback = forkRollback;
    }

    /**
     * Stores a Shelley+ header, first rolling back a local block it competes with.
     *
     * <p>The chain store is linear by block number, so a header must extend the header tip. During sync it always
     * does: an upstream RollBackward moves the tip before the next header arrives. It does not when this node
     * forged a block the upstream does not have: the upstream's next header then follows an earlier local block.
     * A producer following the Conway to Dijkstra fork resolves an equal-height sibling of its own block by the Praos tiebreaker.
     * Otherwise the single trusted upstream wins and the local chain is rolled back to the
     * header's parent through {@link #forkRollback}, then the header is stored. A parent that is not on the local
     * chain fails the session for peer recovery, and nothing is stored. A header that is already on the local
     * chain (a forged block the upstream adopted) is not stored again.</p>
     *
     * <p>All of it holds the chain-extension lock, which a slot-leader producer only tries, so no block is forged
     * on a tip that an upstream header is replacing ({@link CanonicalStateGate#chainExtensionLock()}).</p>
     *
     * @return whether the header was stored
     */
    private boolean storeShelleyHeader(String prevHash, long slot, long blockNumber, String blockHash,
                                       byte[] headerBytes, boolean dijkstra) {
        Lock extension = CanonicalStateGate.of(chainState).chainExtensionLock();
        extension.lock();
        try {
            ChainTip headerTip = chainState.getHeaderTip();
            var held = sibling;
            sibling = null;
            if (held != null && held.hash().equalsIgnoreCase(prevHash)) {
                if (blockNumber != held.number() + 1 || headerTip == null
                        || blockNumber <= headerTip.getBlockNumber() || slot <= held.slot()
                        || localPoint(held.number() - 1, held.parent().getHash()) == null)
                    throw new IllegalStateException("Re-intersect competing Praos branches");
                forkRollback.accept(held.parent());
                headerTip = chainState.getHeaderTip();
                if (!extendsHeaderTip(headerTip, held.parent().getHash()))
                    throw new IllegalStateException("Missing Praos fork parent after rollback");
                chainState.storeBlockHeader(HexUtil.decodeHexString(held.hash()), held.number(), held.slot(), held.bytes());
                afterHeaderStored(held.slot(), held.number(), held.hash());
                headerTip = chainState.getHeaderTip();
            }
            if (extendsHeaderTip(headerTip, prevHash)) {
                chainState.storeBlockHeader(HexUtil.decodeHexString(blockHash), blockNumber, slot, headerBytes);
                return true;
            }
            if (localPoint(blockNumber, blockHash) != null) {
                return false;
            }
            Point parent = localPoint(blockNumber - 1, prevHash);
            Consumer<Point> rollback = forkRollback;
            if (parent == null || rollback == null) {
                throw new IllegalStateException(String.format(
                        "Upstream header #%d at slot %d (%s) follows %s, which is %s; header tip is #%d at slot %d",
                        blockNumber, slot, blockHash, prevHash,
                        parent == null ? "not on the local chain" : "a local block that cannot be rolled back here",
                        headerTip.getBlockNumber(), headerTip.getSlot()));
            }
            if ((dijkstra || followDijkstra) && headerTip.getBlockNumber() == blockNumber && chainState instanceof ForgedSlotStore forged
                    && forged.getLastForgedSlot() == headerTip.getSlot()
                    && !ShelleyHeaderView.preferPraosSibling(chainState.getBlockHeader(headerTip.getBlockHash()), headerBytes)) {
                sibling = new Sibling(parent, slot, blockNumber, blockHash, headerBytes.clone());
                log.info("Keeping local Praos block #{} after Praos tiebreak", blockNumber);
                return false;
            }
            log.warn("Upstream header #{} at slot {} competes with local block #{} at slot {}: rolling back to its "
                            + "parent at slot {}", blockNumber, slot, headerTip.getBlockNumber(), headerTip.getSlot(),
                    parent.getSlot());
            rollback.accept(parent);
            ChainTip rolledBack = chainState.getHeaderTip();
            if (!extendsHeaderTip(rolledBack, prevHash)) {
                throw new IllegalStateException("Rollback to " + parent + " for upstream header #" + blockNumber
                        + " left the header tip at " + rolledBack);
            }
            chainState.storeBlockHeader(HexUtil.decodeHexString(blockHash), blockNumber, slot, headerBytes);
            return true;
        } finally {
            extension.unlock();
        }
    }

    private static boolean extendsHeaderTip(ChainTip headerTip, String prevHash) {
        return headerTip == null || prevHash == null
                || prevHash.equalsIgnoreCase(HexUtil.encodeHexString(headerTip.getBlockHash()));
    }

    /** @return the point of the header {@code hash} when it is the local chain's header at {@code blockNumber} */
    private Point localPoint(long blockNumber, String hash) {
        if (blockNumber < 0 || hash == null) {
            return null;
        }
        byte[] header = chainState.getBlockHeader(HexUtil.decodeHexString(hash));
        if (header == null || !Arrays.equals(header, chainState.getBlockHeaderByNumber(blockNumber))) {
            return null;
        }
        Long slot = chainState.getSlotByBlockNumber(blockNumber);
        return slot != null ? new Point(slot, hash) : null;
    }

    private void afterHeaderStored(long slot, long blockNumber, String blockHash) {
        HeaderAppliedEventPublisher publisher = headerAppliedEventPublisher;
        if (publisher != null) {
            publisher.publishLater(slot, blockNumber, blockHash);
        }

        HeaderAppliedSignal signal = headerAppliedSignal;
        if (signal != null) {
            try {
                signal.onHeaderApplied(slot, blockNumber, blockHash);
            } catch (Exception e) {
                long failures = headerSignalFailures.incrementAndGet();
                log.warn("Header applied signal failed (total failures={}): slot={}, block={}",
                        failures, slot, blockNumber, e);
            }
        }
    }

    // =================================================================
    // Backpressure Control Methods
    // =================================================================

    /**
     * Check if headers are racing too far ahead of bodies and need backpressure
     */
    private boolean checkBackpressure(long currentHeaderBlockNumber) {
        try {
            // An external hold (archive-retained disk at its configured limit) pauses
            // ingestion regardless of the header/body gap, and the same check governs
            // resume, so cleanup releasing disk automatically lets sync continue.
            if (ingestHold.getAsBoolean() || epochBoundaryHold.getAsBoolean()) return true;

            if (maxGapThreshold == -1)
                return false; // Backpressure disabled

            var bodyTip = chainState.getTip();

            // If no body tip yet, allow headers to proceed (initial sync)
            if (bodyTip == null) {
                return false; // No backpressure during initial sync
            }

            long bodyBlockNumber = bodyTip.getBlockNumber();
            long gap = currentHeaderBlockNumber - bodyBlockNumber;

            if (log.isDebugEnabled())
                log.debug("Current gap between headers and bodies: {} blocks (Header block #{}, Body block #{})",
                    gap, currentHeaderBlockNumber, bodyBlockNumber);

            // Return true if gap exceeds threshold (needs backpressure)
            return gap > (syncTipContext == null ? maxGapThreshold : syncTipContext.headerWindow(maxGapThreshold));

        } catch (Exception e) {
            log.warn("Failed to check backpressure, continuing without throttling", e);
            return false; // On error, don't apply backpressure
        }
    }

    /**
     * Check and apply non-blocking backpressure by pausing ChainSync if needed
     */
    private void checkAndApplyBackpressure(long headerBlockNumber) {
        boolean shouldApplyBackpressure = checkBackpressure(headerBlockNumber);

        if (shouldApplyBackpressure && !isPaused) {
            // Pause header sync to prevent further messages
            pauseHeaderSync();

            // Start a virtual thread to monitor when bodies catch up
            Thread.ofVirtual()
                .name("HeaderSyncManager-BackpressureMonitor")
                .start(() -> {
                    log.info("🔄 Starting backpressure monitor thread for gap monitoring");

                    // A short nonce forecast can fill after a handful of headers. Give body
                    // application a chance to release that hold within the first second.
                    int waitMillis = 0;
                    int firstInterval = 1000;
                    while (isPaused && peerClient != null && peerClient.isRunning()) {
                        try {
                            // Use current header tip for gap checking (it may have advanced)
                            var currentHeaderTip = chainState.getHeaderTip();
                            if (currentHeaderTip == null) {
                                log.warn("Header tip is null during backpressure monitoring - resuming");
                                break;
                            }

                            // Check if gap is still too large
                            if (!checkBackpressure(currentHeaderTip.getBlockNumber())) {
                                if (resumeHeaderSync()) return;
                                continue; // Replaying a deferred header established another hold.
                            }

                            if (waitMillis == 0 && epochBoundaryHold.getAsBoolean()) firstInterval = 100;
                            int interval = waitMillis < 1000 ? firstInterval : 1000;
                            Thread.sleep(interval);
                            waitMillis += interval;
                            if (waitMillis == 1000 || waitMillis % 30_000 == 0) {
                                log.info("⏸️ Headers paused - waiting for bodies to catch up ({}s elapsed)...", waitMillis / 1000);
                            }
                        } catch (InterruptedException e) {
                            log.info("Backpressure monitor thread interrupted");
                            Thread.currentThread().interrupt();
                            break;
                        } catch (Exception e) {
                            log.warn("Error in backpressure monitoring, resuming header sync", e);
                            break; // On error, resume to prevent permanent pause
                        }
                    }

                    resumeHeaderSync();
                    log.info("🔄 Backpressure monitor thread completed");
                });
        }
    }

    /**
     * Get current gap between header and body tips
     */
    public long getCurrentGap() {
        try {
            var headerTip = chainState.getHeaderTip();
            var bodyTip = chainState.getTip();

            if (headerTip == null || bodyTip == null) {
                return 0;
            }

            return headerTip.getBlockNumber() - bodyTip.getBlockNumber();
        } catch (Exception e) {
            log.warn("Failed to calculate gap", e);
            return 0;
        }
    }

    /**
     * Check if header sync is currently paused due to backpressure
     */
    public boolean isPaused() {
        return isPaused;
    }

    /**
     * Install an external hold on canonical ingestion.
     *
     * <p>Used by ADR-039 projection history so a lagging archive sink cannot exhaust the
     * disk. Canonical sync is <em>not</em> paced by sink speed: this returns true only when
     * the configured aggregate archive-retained budget or the filesystem free-space reserve
     * is reached, and the same predicate governs resume once cleanup frees space.
     */
    public void setIngestHold(BooleanSupplier hold, String reason) {
        this.ingestHold = hold == null ? () -> false : hold;
        this.ingestHoldReason = reason;
    }

    /** Pause header ingestion while a body range is fenced at an epoch transition. */
    public void setEpochBoundaryHold(BooleanSupplier hold) {
        this.epochBoundaryHold = hold == null ? () -> false : hold;
    }

    /** Reason for an externally held ingestion pause, when one is installed. */
    public String ingestHoldReason() {
        return ingestHoldReason;
    }

    /**
     * Pause header synchronization (used by backpressure mechanism)
     */
    private synchronized void pauseHeaderSync() {
        if (stopped) return;
        if (peerClient != null) {
            peerClient.pauseChainSync();
            isPaused = true;
            log.warn("🛑 BACKPRESSURE: Header sync paused via PeerClient");
        } else {
            log.warn("Cannot pause header sync - PeerClient is null");
        }
    }

    /** Replay in wire order before requesting more. Return false when the next boundary needs more bodies. */
    private boolean resumeHeaderSync() {
        synchronized (this) {
            if (stopped || peerClient == null || !peerClient.isRunning()) {
                pendingHeaders.clear();
                isPaused = false;
                return true;
            }
            while (!pendingHeaders.isEmpty()) {
                pendingHeaders.removeFirst().apply().run();
                if (stopped) return true;
                var head = chainState.getHeaderTip();
                if (head != null && checkBackpressure(head.getBlockNumber())) return false;
            }
            isPaused = false;
        }

        // Yaci holds the ChainSync agent lock while delivering headers. Resuming takes
        // that lock, so the delivery thread must be free to enter this manager meanwhile.
        peerClient.resumeChainSync();
        synchronized (this) {
            // An in-flight header can establish a new hold before Yaci clears its pause flag.
            if (isPaused || stopped) {
                peerClient.pauseChainSync();
            } else {
                log.info("✅ BACKPRESSURE: Header sync resumed via PeerClient");
            }
        }
        return true;
    }

    /** Fence the old monitor before its PeerClient is stopped or replaced. */
    public synchronized void stopBackpressure() {
        stopped = true;
        pendingHeaders.clear();
        isPaused = false;
    }

    // =================================================================
    // Metrics and Status Methods
    // =================================================================

    /**
     * Get total headers received across all eras
     */
    public long getHeadersReceived() {
        return headersReceived;
    }

    /**
     * Get headers received by era for detailed metrics
     */
    public HeaderMetrics getHeaderMetrics() {
        return HeaderMetrics.builder()
                .totalHeaders(headersReceived)
                .shelleyHeaders(shelleyHeadersReceived)
                .byronHeaders(byronHeadersReceived)
                .byronEbHeaders(byronEbHeadersReceived)
                .build();
    }

    /**
     * Get current header sync status
     */
    public HeaderSyncStatus getStatus() {
        var headerTip = chainState.getHeaderTip();
        return HeaderSyncStatus.builder()
                .active(peerClient != null && peerClient.isRunning())
                .headersReceived(headersReceived)
                .currentHeaderTip(headerTip)
                .lastHeaderSlot(headerTip != null ? headerTip.getSlot() : null)
                .lastHeaderBlockNumber(headerTip != null ? headerTip.getBlockNumber() : null)
                .build();
    }

    /**
     * Reset metrics (useful for testing)
     */
    public void resetMetrics() {
        headersReceived = 0;
        shelleyHeadersReceived = 0;
        byronHeadersReceived = 0;
        byronEbHeadersReceived = 0;
        log.debug("📄 Header sync metrics reset");
    }

    // =================================================================
    // Inner Classes for Metrics and Status
    // =================================================================

    public static class HeaderMetrics {
        public final long totalHeaders;
        public final long shelleyHeaders;
        public final long byronHeaders;
        public final long byronEbHeaders;

        private HeaderMetrics(long totalHeaders, long shelleyHeaders, long byronHeaders, long byronEbHeaders) {
            this.totalHeaders = totalHeaders;
            this.shelleyHeaders = shelleyHeaders;
            this.byronHeaders = byronHeaders;
            this.byronEbHeaders = byronEbHeaders;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static class Builder {
            private long totalHeaders;
            private long shelleyHeaders;
            private long byronHeaders;
            private long byronEbHeaders;

            public Builder totalHeaders(long totalHeaders) { this.totalHeaders = totalHeaders; return this; }
            public Builder shelleyHeaders(long shelleyHeaders) { this.shelleyHeaders = shelleyHeaders; return this; }
            public Builder byronHeaders(long byronHeaders) { this.byronHeaders = byronHeaders; return this; }
            public Builder byronEbHeaders(long byronEbHeaders) { this.byronEbHeaders = byronEbHeaders; return this; }

            public HeaderMetrics build() {
                return new HeaderMetrics(totalHeaders, shelleyHeaders, byronHeaders, byronEbHeaders);
            }
        }

        @Override
        public String toString() {
            return String.format("HeaderMetrics{total=%d, shelley=%d, byron=%d, byronEb=%d}",
                                totalHeaders, shelleyHeaders, byronHeaders, byronEbHeaders);
        }
    }

    public static class HeaderSyncStatus {
        public final boolean active;
        public final long headersReceived;
        public final Object currentHeaderTip; // ChainTip object
        public final Long lastHeaderSlot;
        public final Long lastHeaderBlockNumber;

        private HeaderSyncStatus(boolean active, long headersReceived, Object currentHeaderTip,
                               Long lastHeaderSlot, Long lastHeaderBlockNumber) {
            this.active = active;
            this.headersReceived = headersReceived;
            this.currentHeaderTip = currentHeaderTip;
            this.lastHeaderSlot = lastHeaderSlot;
            this.lastHeaderBlockNumber = lastHeaderBlockNumber;
        }

        public static Builder builder() {
            return new Builder();
        }

        public static class Builder {
            private boolean active;
            private long headersReceived;
            private Object currentHeaderTip;
            private Long lastHeaderSlot;
            private Long lastHeaderBlockNumber;

            public Builder active(boolean active) { this.active = active; return this; }
            public Builder headersReceived(long headersReceived) { this.headersReceived = headersReceived; return this; }
            public Builder currentHeaderTip(Object currentHeaderTip) { this.currentHeaderTip = currentHeaderTip; return this; }
            public Builder lastHeaderSlot(Long lastHeaderSlot) { this.lastHeaderSlot = lastHeaderSlot; return this; }
            public Builder lastHeaderBlockNumber(Long lastHeaderBlockNumber) { this.lastHeaderBlockNumber = lastHeaderBlockNumber; return this; }

            public HeaderSyncStatus build() {
                return new HeaderSyncStatus(active, headersReceived, currentHeaderTip, lastHeaderSlot, lastHeaderBlockNumber);
            }
        }

        @Override
        public String toString() {
            return String.format("HeaderSyncStatus{active=%b, headers=%d, slot=%s, blockNum=%s}",
                                active, headersReceived, lastHeaderSlot, lastHeaderBlockNumber);
        }
    }
}
