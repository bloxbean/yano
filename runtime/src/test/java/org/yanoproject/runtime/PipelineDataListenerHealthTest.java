package org.yanoproject.runtime;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.exception.BlockParseRuntimeException;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import com.bloxbean.cardano.yaci.helper.PeerClient;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.events.BlockConsensusEvent;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.RollbackEvent;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.apply.LedgerApplyProcessor;
import org.yanoproject.runtime.events.PropagatingEventBus;
import org.yanoproject.p2p.peer.PeerHealth;
import org.yanoproject.p2p.peer.PeerRecoveryReason;
import org.yanoproject.runtime.peer.PeerSessionCallbacks;
import org.yanoproject.runtime.sync.validation.HeaderValidationResult;
import org.yanoproject.runtime.sync.validation.HeaderValidationSnapshot;
import org.yanoproject.runtime.sync.validation.HeaderValidator;
import org.yanoproject.p2p.peer.PeerSessionState;
import org.yanoproject.p2p.peer.PeerSessionStatus;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class PipelineDataListenerHealthTest {
    private InMemoryChainState chainState;
    private PeerHealth peerHealth;
    private HeaderSyncManager headerSyncManager;
    private BodyFetchManager bodyFetchManager;
    private PipelineDataListener listener;

    @BeforeEach
    void setUp() {
        chainState = new InMemoryChainState();
        MockPeerClient peerClient = new MockPeerClient();
        SyncTipContext syncTipContext = new SyncTipContext();
        headerSyncManager = new HeaderSyncManager(peerClient, chainState, 50000, syncTipContext);
        peerHealth = new PeerHealth("relay-1", System.currentTimeMillis());
        bodyFetchManager = new BodyFetchManager(
                peerClient,
                chainState,
                new SimpleEventBus(),
                3,
                5,
                100,
                1000,
                syncTipContext);
        bodyFetchManager.setPeerHealth(peerHealth);
        listener = new PipelineDataListener(headerSyncManager, bodyFetchManager, new NoopCallbacks(), peerHealth);
    }

    @Test
    void inFlightHeadersWaitForTheNonceForecastAndFollowRollback() throws Exception {
        var hold = new AtomicBoolean(true);
        var resumed = new CountDownLatch(1);
        var peer = new MockPeerClient() {
            @Override
            public void pauseChainSync() {}

            @Override
            public void resumeChainSync() {
                resumed.countDown();
            }
        };
        var validated = new CopyOnWriteArrayList<Long>();
        var validator = new HeaderValidator() {
            @Override
            public HeaderValidationResult validateShelley(BlockHeader header, byte[] bytes) {
                validated.add(header.getHeaderBody().getSlot());
                return HeaderValidationResult.accepted("praos-ledger");
            }

            @Override
            public HeaderValidationSnapshot snapshot() {
                return new HeaderValidationSnapshot("praos-ledger", validated.size(), 0, null, null);
            }
        };
        var headers = new HeaderSyncManager(peer, chainState, 50000, null, null, null, validator);
        headers.setEpochBoundaryHold(hold::get);
        var bodies = epochBoundaryTestManager(null, null, null, null);
        var pipeline = new PipelineDataListener(headers, bodies, new NoopCallbacks(), peerHealth);
        var tip = new Tip(new Point(110, "ff".repeat(32)), 4L);
        pipeline.rollforward(tip, createSimpleShelleyHeader(90, 1, "aa".repeat(32)), new byte[]{1});
        assertTrue(headers.isPaused());
        pipeline.rollforward(tip, createSimpleShelleyHeader(101, 2, "bb".repeat(32)), new byte[]{2});
        pipeline.rollforward(tip, createSimpleShelleyHeader(103, 3, "cc".repeat(32)), new byte[]{3});
        assertEquals(List.of(90L), validated);
        assertEquals(1L, chainState.getHeaderTip().getBlockNumber());
        pipeline.onRollback(new Point(101, "bb".repeat(32)));
        pipeline.rollforward(tip, createSimpleShelleyHeader(104, 3, "dd".repeat(32)), new byte[]{4});
        hold.set(false);
        assertTrue(resumed.await(3, TimeUnit.SECONDS));
        assertEquals(List.of(90L, 101L, 104L), validated);
        assertEquals(3L, chainState.getHeaderTip().getBlockNumber());
        assertEquals(104L, peerHealth.snapshot(System.currentTimeMillis()).lastHeaderSlot());
    }

    @Test
    void onlyTheFirstMatchingRollbackCanConfirmAProducerIntersection() {
        var rollbacks = new CopyOnWriteArrayList<Point>();
        var pipeline = new PipelineDataListener(headerSyncManager, bodyFetchManager, new NoopCallbacks() {
            @Override
            public boolean isProducerAtTip(Tip tip) {
                return true;
            }

            @Override
            public void handleChainSyncRollback(Point point) {
                rollbacks.add(point);
            }
        });
        var parent = new Point(90, "aa".repeat(32));
        var tip = new Tip(parent, 1);
        var older = new Point(80, "cc".repeat(32));
        var sibling = new Point(90, "dd".repeat(32));
        pipeline.intersactFound(tip, parent);
        pipeline.onRollback(older);
        pipeline.intersactFound(tip, parent);
        pipeline.onRollback(sibling);
        assertEquals(List.of(older, sibling), rollbacks);

        pipeline.intersactFound(tip, parent);
        var child = new Point(100, "bb".repeat(32));
        pipeline.rollforward(new Tip(child, 2), createSimpleShelleyHeader(100, 2, child.getHash()), new byte[]{1});
        pipeline.onRollback(parent);
        pipeline.intersactFound(tip, parent);
        pipeline.intersactNotFound(tip);
        pipeline.onRollback(parent);
        pipeline.intersactFound(tip, parent);
        pipeline.onDisconnect();
        pipeline.onRollback(parent);
        assertEquals(List.of(older, sibling, parent, parent, parent), rollbacks);
    }

    @Test
    void rollforwardRecordsHeaderProgress() {
        listener.rollforward(
                new Tip(new Point(1000, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 500L),
                createSimpleShelleyHeader(1000L, 500L, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"),
                "header".getBytes());

        PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
        assertEquals(1000L, status.lastHeaderSlot());
        assertEquals(500L, status.lastHeaderBlockNumber());
        assertTrue(status.lastHeaderReceivedAtMillis() > 0);
    }

    @Test
    void staleHeaderAfterLedgerGenerationCloseIsIgnored() {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            processor.closeGeneration(generation);
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.rollforward(
                    new Tip(new Point(1000, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 500L),
                    createSimpleShelleyHeader(1000L, 500L, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"),
                    "header".getBytes());

            assertNull(chainState.getHeaderTip());
            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(-1L, status.lastHeaderSlot());
            assertEquals(-1L, status.lastHeaderBlockNumber());
        } finally {
            processor.close();
        }
    }

    @Test
    void headerApplyFailureFailsGenerationAndRequestsRecovery() {
        CopyOnWriteArrayList<PeerRecoveryReason> recoveryReasons = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveryReasons::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            HeaderSyncManager failingHeaderSyncManager = new HeaderSyncManager(
                    new MockPeerClient(),
                    chainState,
                    50000,
                    new SyncTipContext()) {
                @Override
                public void rollforward(Tip tip, BlockHeader blockHeader, byte[] originalHeaderBytes) {
                    throw new RuntimeException("header continuity failed");
                }
            };
            PipelineDataListener asyncListener = new PipelineDataListener(
                    failingHeaderSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.rollforward(
                    new Tip(new Point(1000, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 500L),
                    createSimpleShelleyHeader(1000L, 500L, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"),
                    "header".getBytes());

            assertFalse(processor.isGenerationOpen(generation));
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveryReasons);
            assertNull(chainState.getHeaderTip());
        } finally {
            processor.close();
        }
    }

    @Test
    void staleIntersectionAfterLedgerGenerationCloseIsIgnored() {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        AtomicBoolean intersectionFound = new AtomicBoolean(false);
        AtomicBoolean fastTransition = new AtomicBoolean(false);
        try {
            processor.closeGeneration(generation);
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void onIntersectionFound() {
                            intersectionFound.set(true);
                        }

                        @Override
                        public void maybeFastTransitionToSteadyState(Tip remoteTip) {
                            fastTransition.set(true);
                        }
                    },
                    peerHealth,
                    processor,
                    generation);

            asyncListener.intersactFound(
                    new Tip(new Point(1000, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 500L),
                    new Point(900, "bbbb1111bbbb1111bbbb1111bbbb1111bbbb1111bbbb1111bbbb1111bbbb1111"));

            assertFalse(intersectionFound.get());
            assertFalse(fastTransition.get());
        } finally {
            processor.close();
        }
    }

    @Test
    void staleBodyAfterLedgerGenerationCloseDoesNotRefreshHealth() {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            processor.closeGeneration(generation);
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(-1L, status.lastBodyReceivedSlot());
            assertEquals(-1L, status.lastBodyReceivedBlockNumber());
            assertEquals(0L, status.lastBodyReceivedAtMillis());
        } finally {
            processor.close();
        }
    }

    @Test
    void staleDisconnectAfterLedgerGenerationCloseDoesNotInvokePeerDisconnectCallback() {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        AtomicBoolean disconnected = new AtomicBoolean(false);
        try {
            processor.closeGeneration(generation);
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void onPeerDisconnected() {
                            disconnected.set(true);
                        }
                    },
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onDisconnect();

            assertFalse(disconnected.get());
            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(0L, status.lastDisconnectAtMillis());
        } finally {
            processor.close();
        }
    }

    @Test
    void startupResetDisconnectBeforeProgressDoesNotCloseGeneration() throws Exception {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        peerHealth.markState(PeerSessionState.STARTING);
        AtomicBoolean disconnected = new AtomicBoolean(false);
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void onPeerDisconnected() {
                            disconnected.set(true);
                        }
                    },
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onDisconnect();

            assertTrue(processor.isGenerationOpen(generation));
            assertFalse(disconnected.get());
            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(0L, status.lastDisconnectAtMillis());

            asyncListener.batchStarted();
            waitForBodyFetchInProgress(true);
        } finally {
            processor.close();
        }
    }

    @Test
    void nonRecoveringRollbackKeepsGenerationOpen() throws Exception {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        AtomicInteger rollbacks = new AtomicInteger();
        AtomicInteger recoveries = new AtomicInteger();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void handleChainSyncRollback(Point point) {
                            rollbacks.incrementAndGet();
                        }

                        @Override
                        public void requestPeerRecovery(PeerRecoveryReason reason) {
                            recoveries.incrementAndGet();
                        }
                    },
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onRollback(new Point(1000, "rollback"));

            assertEquals(1, rollbacks.get());
            assertTrue(processor.isGenerationOpen(generation));
            assertEquals(0, recoveries.get());

            asyncListener.rollforward(
                    new Tip(new Point(1001, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 501L),
                    createSimpleShelleyHeader(1001L, 501L, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"),
                    "header".getBytes());
            assertNotNull(chainState.getHeaderTip());

            asyncListener.batchStarted();
            waitForBodyFetchInProgress(true);
        } finally {
            processor.close();
        }
    }

    @Test
    void rollbackRunsBeforeLaterHeaderCallbacksAndKeepsSessionOpen() throws Exception {
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        AtomicInteger rollbacks = new AtomicInteger();
        AtomicInteger recoveries = new AtomicInteger();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void handleChainSyncRollback(Point point) {
                            rollbacks.incrementAndGet();
                        }

                        @Override
                        public void requestPeerRecovery(PeerRecoveryReason reason) {
                            if (reason == PeerRecoveryReason.ROLLBACK) {
                                recoveries.incrementAndGet();
                            }
                        }
                    },
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onRollback(new Point(1000, "rollback"));
            asyncListener.rollforward(
                    new Tip(new Point(1001, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"), 501L),
                    createSimpleShelleyHeader(1001L, 501L, "aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111aaaa1111"),
                    "header".getBytes());

            waitForCounter(rollbacks, 1);
            assertTrue(processor.isGenerationOpen(generation));
            assertEquals(0, recoveries.get());
            assertNotNull(chainState.getHeaderTip());
        } finally {
            processor.close();
        }
    }

    @Test
    void staleInFlightBlockAfterRollbackIsSkippedAndGenerationContinues() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000500"),
                500L,
                1000L,
                "00".getBytes()
        );
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onRollback(new Point(1000, "0000000000000000000000000000000000000000000000000000000000000500"));
            Block staleTailBlock = createTestBlock(
                    1002L,
                    502L,
                    "b5021234567890abcdef1234567890abcdef1234567890abcdef1234567890ab");
            asyncListener.onBlock(Era.Shelley, staleTailBlock, Collections.emptyList());
            waitForDataQueueDepth(processor, 0);

            ChainTip unchanged = chainState.getTip();
            assertNotNull(unchanged);
            assertEquals(1000L, unchanged.getSlot());
            assertEquals(500L, unchanged.getBlockNumber());
            assertTrue(processor.isGenerationOpen(generation));
            assertTrue(recoveries.isEmpty());

            Block nextBlock = createTestBlock(
                    1001L,
                    501L,
                    "b5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab");
            chainState.storeBlockHeader(
                    hexToBytes("b5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    501L,
                    1001L,
                    "header".getBytes());
            asyncListener.onBlock(Era.Shelley, nextBlock, Collections.emptyList());
            // Storage advances before the worker records peer progress. Wait for the FIFO barrier too.
            processor.enqueueBatchDone(generation, () -> {}).get(5, TimeUnit.SECONDS);
            waitForTip(1001L, 501L);

            assertTrue(processor.isGenerationOpen(generation));
            assertTrue(recoveries.isEmpty());
            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(1001L, status.lastBodyAppliedSlot());
            assertEquals(501L, status.lastBodyAppliedBlockNumber());
        } finally {
            processor.close();
        }
    }

    @Test
    void immediateStaleTailBlockAfterRollbackRequiresMatchingHeader() throws Exception {
        String rollbackHash = "0000000000000000000000000000000000000000000000000000000000000500";
        String staleOldForkHash = "0000000000000000000000000000000000000000000000000000000000001501";
        String validNewForkHash = "0000000000000000000000000000000000000000000000000000000000002501";
        chainState.storeBlock(hexToBytes(rollbackHash), 500L, 1000L, "00".getBytes());

        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onRollback(new Point(1000L, rollbackHash));
            asyncListener.onBlock(Era.Shelley,
                    createTestBlock(1001L, 501L, staleOldForkHash),
                    Collections.emptyList());
            waitForDataQueueDepth(processor, 0);

            ChainTip unchanged = chainState.getTip();
            assertNotNull(unchanged);
            assertEquals(1000L, unchanged.getSlot());
            assertEquals(500L, unchanged.getBlockNumber());
            assertTrue(processor.isGenerationOpen(generation));
            assertTrue(recoveries.isEmpty());

            chainState.storeBlockHeader(hexToBytes(validNewForkHash), 501L, 1001L, "header".getBytes());
            asyncListener.onBlock(Era.Shelley,
                    createTestBlock(1001L, 501L, validNewForkHash),
                    Collections.emptyList());

            waitForTip(1001L, 501L);
            assertTrue(processor.isGenerationOpen(generation));
            assertTrue(recoveries.isEmpty());
        } finally {
            processor.close();
        }
    }

    @Test
    void nonTerminalRollbackApplyFailureRequestsApplyFailedRecovery() throws Exception {
        List<PeerRecoveryReason> callbackRecoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor recoveryProcessor = new LedgerApplyProcessor(chainState, callbackRecoveries::add);
        long generation = recoveryProcessor.openGeneration();
        recoveryProcessor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks() {
                        @Override
                        public void handleChainSyncRollback(Point point) {
                            throw new IllegalStateException("rollback listener failed");
                        }
                    },
                    peerHealth,
                    recoveryProcessor,
                    generation);

            asyncListener.onRollback(new Point(1000L, "rollback"));

            waitForRecoveries(callbackRecoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), callbackRecoveries);
            assertFalse(recoveryProcessor.isGenerationOpen(generation));
        } finally {
            recoveryProcessor.close();
        }
    }

    @Test
    void blockProcessingRecordsBodyReceivedAndAppliedProgress() {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );

        Block block = createTestBlock(
                1001L,
                501L,
                "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");
        List<Transaction> transactions = Collections.emptyList();
        long[] progress = {-1L, -1L};
        PipelineDataListener progressListener = new PipelineDataListener(
                headerSyncManager,
                bodyFetchManager,
                new NoopCallbacks() {
                    @Override
                    public void updateSyncProgress(long slot, long blockNumber) {
                        progress[0] = slot;
                        progress[1] = blockNumber;
                    }
                },
                peerHealth);

        progressListener.onBlock(Era.Shelley, block, transactions);

        PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
        assertEquals(1001L, status.lastBodyReceivedSlot());
        assertEquals(501L, status.lastBodyReceivedBlockNumber());
        assertEquals(1001L, status.lastBodyAppliedSlot());
        assertEquals(501L, status.lastBodyAppliedBlockNumber());
        assertEquals(1001L, progress[0]);
        assertEquals(501L, progress[1]);
        assertTrue(status.lastBodyReceivedAtMillis() > 0);
        assertTrue(status.lastBodyAppliedAtMillis() > 0);

        ChainTip tip = chainState.getTip();
        assertNotNull(tip);
        assertEquals(1001L, tip.getSlot());
        assertEquals(501L, tip.getBlockNumber());
    }

    @Test
    void blockProcessingWithLedgerApplyProcessorReturnsBeforeApplyAndEventuallyApplies() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            PeerSessionStatus received = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(1001L, received.lastBodyReceivedSlot());
            waitForTip(1001L, 501L);

            PeerSessionStatus applied = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(1001L, applied.lastBodyAppliedSlot());
            assertEquals(501L, applied.lastBodyAppliedBlockNumber());
        } finally {
            processor.close();
        }
    }

    @Test
    void queuedBlocksDrainBeforeEpochBoundaryAndProducerWaitsForBoundaryCompletion() throws Exception {
        CountDownLatch firstApplyStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstApply = new CountDownLatch(1);
        CountDownLatch boundaryStarted = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        BodyFetchManager epochBodyFetchManager = epochBoundaryTestManager(
                firstApplyStarted,
                releaseFirstApply,
                boundaryStarted,
                releaseBoundary);
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    epochBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    90L,
                    500L,
                    "a5001234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            assertTrue(firstApplyStarted.await(5, TimeUnit.SECONDS));

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    91L,
                    501L,
                    "a5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            waitForDataQueueDepthAtLeast(processor, 1);

            Thread producer = Thread.ofPlatform().unstarted(() -> asyncListener.onBlock(
                    Era.Shelley,
                    createTestBlock(
                            100L,
                            502L,
                            "a5021234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList()));
            producer.start();
            waitForThreadWaiting(producer);
            assertEquals(2, processor.status().dataQueueDepth());
            assertTrue(producer.isAlive());

            releaseFirstApply.countDown();
            assertTrue(boundaryStarted.await(5, TimeUnit.SECONDS));
            assertEquals(0, processor.status().dataQueueDepth());
            assertEquals(0, processor.status().queuedDecodedBytes());
            assertTrue(producer.isAlive());

            releaseBoundary.countDown();
            producer.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(producer.isAlive());
            assertTrue(processor.isGenerationOpen(generation));
        } finally {
            releaseFirstApply.countDown();
            releaseBoundary.countDown();
            processor.close();
        }
    }

    @Test
    void fencedBoundaryReturnsProducerBeforeEpochCalculationCompletes() throws Exception {
        CountDownLatch firstApplyStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstApply = new CountDownLatch(1);
        CountDownLatch boundaryStarted = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        BodyFetchManager epochBodyFetchManager = epochBoundaryTestManager(
                firstApplyStarted,
                releaseFirstApply,
                boundaryStarted,
                releaseBoundary,
                true);
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    epochBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    90L,
                    500L,
                    "a5001234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            assertTrue(firstApplyStarted.await(5, TimeUnit.SECONDS));
            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    91L,
                    501L,
                    "a5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());

            Thread producer = Thread.ofPlatform().start(() -> asyncListener.onBlock(
                    Era.Shelley,
                    createTestBlock(
                            100L,
                            502L,
                            "a5021234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList()));
            producer.join(TimeUnit.SECONDS.toMillis(2));

            assertFalse(producer.isAlive());
            assertEquals(2, processor.status().dataQueueDepth());
            assertEquals(1L, boundaryStarted.getCount());

            releaseFirstApply.countDown();
            assertTrue(boundaryStarted.await(5, TimeUnit.SECONDS));
            assertFalse(producer.isAlive());
            assertEquals(0, processor.status().dataQueueDepth());
            assertEquals(0, processor.status().queuedDecodedBytes());
        } finally {
            releaseFirstApply.countDown();
            releaseBoundary.countDown();
            processor.close();
        }
    }

    @Test
    void emptyQueueDoesNotHoldEpochBoundaryProducer() throws Exception {
        CountDownLatch boundaryStarted = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        BodyFetchManager epochBodyFetchManager = epochBoundaryTestManager(
                null,
                null,
                boundaryStarted,
                releaseBoundary);
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    epochBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    100L,
                    500L,
                    "a5001234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());

            assertTrue(boundaryStarted.await(5, TimeUnit.SECONDS));
            assertEquals("Shelley block 500", processor.status().currentItem());
        } finally {
            releaseBoundary.countDown();
            processor.close();
        }
    }

    @Test
    void followingBlockDoesNotRepeatHoldForAlreadyAdmittedTransitionEpoch() throws Exception {
        CountDownLatch firstApplyStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstApply = new CountDownLatch(1);
        CountDownLatch boundaryStarted = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        BodyFetchManager epochBodyFetchManager = epochBoundaryTestManager(
                firstApplyStarted,
                releaseFirstApply,
                boundaryStarted,
                releaseBoundary);
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    epochBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    90L,
                    500L,
                    "a5001234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            assertTrue(firstApplyStarted.await(5, TimeUnit.SECONDS));
            assertEquals(0, processor.status().dataQueueDepth());

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    100L,
                    501L,
                    "a5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            assertEquals(1, processor.status().dataQueueDepth());

            Thread followingProducer = Thread.ofPlatform().unstarted(() -> asyncListener.onBlock(
                    Era.Shelley,
                    createTestBlock(
                            101L,
                            502L,
                            "a5021234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList()));
            followingProducer.start();
            followingProducer.join(TimeUnit.SECONDS.toMillis(5));

            assertFalse(followingProducer.isAlive());
            assertEquals(2, processor.status().dataQueueDepth());
        } finally {
            releaseFirstApply.countDown();
            releaseBoundary.countDown();
            processor.close();
        }
    }

    @Test
    void generationCloseReleasesEpochBoundaryQueueHold() throws Exception {
        CountDownLatch firstApplyStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstApply = new CountDownLatch(1);
        CountDownLatch boundaryStarted = new CountDownLatch(1);
        CountDownLatch releaseBoundary = new CountDownLatch(1);
        BodyFetchManager epochBodyFetchManager = epochBoundaryTestManager(
                firstApplyStarted,
                releaseFirstApply,
                boundaryStarted,
                releaseBoundary);
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, ignored -> {
        });
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    epochBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    90L,
                    500L,
                    "a5001234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            assertTrue(firstApplyStarted.await(5, TimeUnit.SECONDS));
            asyncListener.onBlock(Era.Shelley, createTestBlock(
                    91L,
                    501L,
                    "a5011234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList());
            waitForDataQueueDepthAtLeast(processor, 1);

            Thread producer = Thread.ofPlatform().unstarted(() -> asyncListener.onBlock(
                    Era.Shelley,
                    createTestBlock(
                            100L,
                            502L,
                            "a5021234567890abcdef1234567890abcdef1234567890abcdef1234567890ab"),
                    Collections.emptyList()));
            producer.start();
            waitForThreadWaiting(producer);
            assertEquals(2, processor.status().dataQueueDepth());

            processor.closeGeneration(generation);
            producer.join(TimeUnit.SECONDS.toMillis(5));

            assertFalse(producer.isAlive());
            assertFalse(processor.isGenerationOpen(generation));
            assertEquals(0, processor.status().dataQueueDepth());
            assertEquals(0, processor.status().queuedDecodedBytes());
            assertEquals(1L, boundaryStarted.getCount());
        } finally {
            releaseFirstApply.countDown();
            releaseBoundary.countDown();
            processor.close();
        }
    }

    @Test
    void failedBlockApplicationDoesNotRecordBodyAppliedProgress() {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );

        Block block = createTestBlockWithoutCbor(
                1001L,
                501L,
                "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

        assertThrows(RuntimeException.class,
                () -> listener.onBlock(Era.Shelley, block, Collections.emptyList()));

        PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
        assertEquals(1001L, status.lastBodyReceivedSlot());
        assertEquals(501L, status.lastBodyReceivedBlockNumber());
        assertEquals(-1L, status.lastBodyAppliedSlot());
        assertEquals(-1L, status.lastBodyAppliedBlockNumber());
        assertTrue(status.lastBodyReceivedAtMillis() > 0);
        assertEquals(0L, status.lastBodyAppliedAtMillis());
    }

    @Test
    void failedAsyncBlockRequestsApplyFailedRecovery() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlockWithoutCbor(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
            PeerSessionStatus status = peerHealth.snapshot(System.currentTimeMillis());
            assertEquals(1001L, status.lastBodyReceivedSlot());
            assertEquals(-1L, status.lastBodyAppliedSlot());
        } finally {
            processor.close();
        }
    }

    @Test
    void consensusRejectedAsyncBlockRequestsApplyFailedRecovery() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );
        SimpleEventBus rejectingBus = new SimpleEventBus();
        rejectingBus.subscribe(BlockConsensusEvent.class,
                ctx -> ctx.event().reject("test", "reject block"),
                SubscriptionOptions.builder().build());
        BodyFetchManager rejectingBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                rejectingBus,
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        rejectingBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    rejectingBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
            ChainTip tip = chainState.getTip();
            assertNotNull(tip);
            assertEquals(1000L, tip.getSlot());
            assertEquals(500L, tip.getBlockNumber());
        } finally {
            processor.close();
            rejectingBus.close();
        }
    }

    @Test
    void continuityViolationAsyncBlockRequestsApplyFailedRecovery() throws Exception {
        InMemoryChainState continuityChainState = new InMemoryChainState() {
            @Override
            public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {
                if (blockNumber == 501L) {
                    throw new RuntimeException("CONTINUITY VIOLATION test failure");
                }
                super.storeBlock(blockHash, blockNumber, slot, block);
            }
        };
        continuityChainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes());
        BodyFetchManager continuityBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                continuityChainState,
                new SimpleEventBus(),
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        continuityBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(continuityChainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    continuityBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
            ChainTip tip = continuityChainState.getTip();
            assertNotNull(tip);
            assertEquals(1000L, tip.getSlot());
            assertEquals(500L, tip.getBlockNumber());
        } finally {
            processor.close();
        }
    }

    @Test
    void parsingErrorWithLedgerApplyProcessorRequestsApplyFailedRecovery() throws Exception {
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    bodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);

            asyncListener.onParsingError(new BlockParseRuntimeException(
                    501L,
                    new byte[]{1, 2, 3},
                    "parse failure",
                    new IllegalStateException("bad cbor")));

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
        } finally {
            processor.close();
        }
    }

    @Test
    void blockAppliedListenerFailureRequestsRecoveryAndRecoveryPointStaysAtPreviousBodyTip() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );
        PropagatingEventBus propagatingBus = new PropagatingEventBus();
        AtomicInteger derivedSideEffect = new AtomicInteger();
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> derivedSideEffect.incrementAndGet(),
                SubscriptionOptions.builder().priority(90).build());
        propagatingBus.subscribe(RollbackEvent.class,
                ctx -> derivedSideEffect.decrementAndGet(),
                SubscriptionOptions.builder().priority(90).build());
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> {
                    throw new IllegalStateException("derived store failed");
                },
                SubscriptionOptions.builder().build());
        BodyFetchManager failingBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                propagatingBus,
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        failingBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    failingBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
            ChainTip storedTip = chainState.getTip();
            assertNotNull(storedTip);
            assertEquals(1000L, storedTip.getSlot());
            assertEquals(500L, storedTip.getBlockNumber());
            assertEquals(0, derivedSideEffect.get());

            LedgerApplyProcessor.RecoveryPoint point =
                    processor.closeGenerationAndReadRecoveryPoint(generation).get(5, TimeUnit.SECONDS);
            assertNotNull(point.bodyTip());
            assertEquals(1000L, point.bodyTip().getSlot());
            assertEquals(500L, point.bodyTip().getBlockNumber());
        } finally {
            processor.close();
            propagatingBus.close();
        }
    }

    @Test
    void compensatingRollbackFailureFailsRecoveryBarrierClosed() throws Exception {
        chainState.storeBlock(
                hexToBytes("0000000000000000000000000000000000000000000000000000000000000ac0"),
                500L,
                1000L,
                "00".getBytes()
        );
        PropagatingEventBus propagatingBus = new PropagatingEventBus();
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> {
                    throw new IllegalStateException("derived store failed");
                },
                SubscriptionOptions.builder().build());
        propagatingBus.subscribe(RollbackEvent.class,
                ctx -> {
                    throw new IllegalStateException("rollback listener failed");
                },
                SubscriptionOptions.builder().build());
        BodyFetchManager failingBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                propagatingBus,
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        failingBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    failingBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    501L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertEquals(List.of(PeerRecoveryReason.APPLY_FAILED), recoveries);
            assertEquals(1000L, chainState.getTip().getSlot());

            var recoveryPoint = processor.closeGenerationAndReadRecoveryPoint(generation);
            assertThrows(Exception.class, () -> recoveryPoint.get(5, TimeUnit.SECONDS));
            assertEquals(LedgerApplyProcessor.State.DEGRADED, processor.status().state());
        } finally {
            processor.close();
            propagatingBus.close();
        }
    }

    @Test
    void firstBlockPostStoreFailureRollsBackToOrigin() throws Exception {
        PropagatingEventBus propagatingBus = new PropagatingEventBus();
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> {
                    throw new IllegalStateException("derived store failed");
                },
                SubscriptionOptions.builder().build());
        BodyFetchManager failingBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                propagatingBus,
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        failingBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    failingBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    1001L,
                    1L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertNull(chainState.getTip());
            assertNull(chainState.getHeaderTip());

            LedgerApplyProcessor.RecoveryPoint point =
                    processor.closeGenerationAndReadRecoveryPoint(generation).get(5, TimeUnit.SECONDS);
            assertNull(point.bodyTip());
        } finally {
            processor.close();
            propagatingBus.close();
        }
    }

    @Test
    void slotZeroFirstBlockFailurePublishesOriginRollbackTarget() throws Exception {
        PropagatingEventBus propagatingBus = new PropagatingEventBus();
        List<Long> rollbackTargets = new CopyOnWriteArrayList<>();
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> {
                    // A prior derived listener succeeded before a later listener failed.
                },
                SubscriptionOptions.builder().build());
        propagatingBus.subscribe(BlockAppliedEvent.class,
                ctx -> {
                    throw new IllegalStateException("later derived store failed");
                },
                SubscriptionOptions.builder().build());
        propagatingBus.subscribe(RollbackEvent.class,
                ctx -> rollbackTargets.add(ctx.event().target().getSlot()),
                SubscriptionOptions.builder().build());
        BodyFetchManager failingBodyFetchManager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                propagatingBus,
                3,
                5,
                100,
                1000,
                new SyncTipContext());
        failingBodyFetchManager.setPeerHealth(peerHealth);
        List<PeerRecoveryReason> recoveries = new CopyOnWriteArrayList<>();
        LedgerApplyProcessor processor = new LedgerApplyProcessor(chainState, recoveries::add);
        long generation = processor.openGeneration();
        processor.start();
        try {
            PipelineDataListener asyncListener = new PipelineDataListener(
                    headerSyncManager,
                    failingBodyFetchManager,
                    new NoopCallbacks(),
                    peerHealth,
                    processor,
                    generation);
            Block block = createTestBlock(
                    0L,
                    1L,
                    "b10c1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef");

            asyncListener.onBlock(Era.Shelley, block, Collections.emptyList());

            waitForRecoveries(recoveries, 1);
            assertNull(chainState.getTip());
            assertNull(chainState.getHeaderTip());
            assertEquals(List.of(-1L), rollbackTargets);
        } finally {
            processor.close();
            propagatingBus.close();
        }
    }

    @Test
    void leiosRollbackKeepsRangeReservedUntilCompletionOrDisconnect() throws Exception {
        var fetching = new Semaphore(0);
        var peer = new MockPeerClient() {
            @Override public void fetch(Point from, Point to) {
                fetching.release();
            }
        };
        var bodies = new BodyFetchManager(peer, chainState, new SimpleEventBus(), 1, 5, 100, 1000);
        var pipeline = new PipelineDataListener(new HeaderSyncManager(peer, chainState), bodies,
                new NoopCallbacks(), peerHealth, null, 0, chainState);
        assertNotNull(pipeline.leiosParentLookup());
        var point = new Point(39, "aa".repeat(32));
        chainState.storeBlock(hexToBytes(point.getHash()), 22L, 39L, new byte[]{0});
        pipeline.onRollback(point);
        assertFalse(bodies.getStatus().batchInProgress);

        try {
            bodies.start();
            for (Runnable terminal : List.<Runnable>of(pipeline::batchDone,
                    () -> pipeline.noBlockFound(point, point), pipeline::onDisconnect)) {
                chainState.storeBlockHeader(hexToBytes("bb".repeat(32)), 23L, 41L, new byte[]{1});
                bodies.resume();
                assertTrue(fetching.tryAcquire(3, TimeUnit.SECONDS));
                pipeline.batchStarted();
                pipeline.onRollback(point);
                bodies.resume();
                assertTrue(bodies.getStatus().batchInProgress);
                assertTrue(peerHealth.snapshot(System.currentTimeMillis()).bodyFetchInProgress());
                terminal.run();
                assertFalse(bodies.getStatus().batchInProgress);
                assertFalse(peerHealth.snapshot(System.currentTimeMillis()).bodyFetchInProgress());
            }
        } finally {
            bodies.stop();
        }
    }

    @Test
    void batchAndDisconnectUpdateHealth() {
        listener.batchStarted();

        PeerSessionStatus started = peerHealth.snapshot(System.currentTimeMillis());
        assertTrue(started.bodyFetchInProgress());
        assertTrue(started.bodyFetchStartedAtMillis() > 0);

        listener.noBlockFound(new Point(10, "from"), new Point(11, "to"));
        PeerSessionStatus noBlockFound = peerHealth.snapshot(System.currentTimeMillis());
        assertFalse(noBlockFound.bodyFetchInProgress());

        listener.batchStarted();
        listener.batchDone();
        PeerSessionStatus done = peerHealth.snapshot(System.currentTimeMillis());
        assertFalse(done.bodyFetchInProgress());

        listener.batchStarted();
        listener.onRollback(new Point(12, "rollback"));
        PeerSessionStatus rolledBack = peerHealth.snapshot(System.currentTimeMillis());
        assertFalse(rolledBack.bodyFetchInProgress());

        listener.batchStarted();
        listener.onDisconnect();
        PeerSessionStatus disconnected = peerHealth.snapshot(System.currentTimeMillis());
        assertFalse(disconnected.bodyFetchInProgress());
        assertTrue(disconnected.lastDisconnectAtMillis() > 0);
    }

    @Test
    void disconnectInvokesPeerDisconnectCallback() {
        AtomicBoolean callbackInvoked = new AtomicBoolean(false);
        MockPeerClient peerClient = new MockPeerClient();
        SyncTipContext syncTipContext = new SyncTipContext();
        HeaderSyncManager headerSyncManager = new HeaderSyncManager(peerClient, chainState, 50000, syncTipContext);
        BodyFetchManager bodyFetchManager = new BodyFetchManager(
                peerClient,
                chainState,
                new SimpleEventBus(),
                3,
                5,
                100,
                1000,
                syncTipContext);
        bodyFetchManager.setPeerHealth(peerHealth);
        PipelineDataListener disconnectListener = new PipelineDataListener(
                headerSyncManager,
                bodyFetchManager,
                new NoopCallbacks() {
                    @Override
                    public void onPeerDisconnected() {
                        callbackInvoked.set(true);
                    }
                },
                peerHealth);

        disconnectListener.onDisconnect();

        assertTrue(callbackInvoked.get());
    }

    private BlockHeader createSimpleShelleyHeader(long slot, long blockNumber, String hash) {
        HeaderBody headerBody = HeaderBody.builder()
                .slot(slot)
                .blockNumber(blockNumber)
                .blockHash(hash)
                .build();

        return BlockHeader.builder()
                .headerBody(headerBody)
                .build();
    }

    private Block createTestBlock(long slot, long blockNumber, String hash) {
        HeaderBody headerBody = HeaderBody.builder()
                .slot(slot)
                .blockNumber(blockNumber)
                .blockHash(hash)
                .build();

        BlockHeader header = BlockHeader.builder()
                .headerBody(headerBody)
                .build();

        return Block.builder()
                .header(header)
                .cbor("deadbeefabcd1234")
                .build();
    }

    private Block createTestBlockWithoutCbor(long slot, long blockNumber, String hash) {
        HeaderBody headerBody = HeaderBody.builder()
                .slot(slot)
                .blockNumber(blockNumber)
                .blockHash(hash)
                .build();

        BlockHeader header = BlockHeader.builder()
                .headerBody(headerBody)
                .build();

        return Block.builder()
                .header(header)
                .build();
    }

    private byte[] hexToBytes(String hex) {
        int length = hex.length();
        byte[] data = new byte[length / 2];
        for (int i = 0; i < length; i += 2) {
            data[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }

    private void waitForTip(long slot, long blockNumber) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ChainTip tip = chainState.getTip();
            if (tip != null && tip.getSlot() == slot && tip.getBlockNumber() == blockNumber) {
                return;
            }
            Thread.sleep(10);
        }
        ChainTip tip = chainState.getTip();
        assertNotNull(tip);
        assertEquals(slot, tip.getSlot());
        assertEquals(blockNumber, tip.getBlockNumber());
    }

    private void waitForRecoveries(List<PeerRecoveryReason> recoveries, int expectedCount) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (recoveries.size() < expectedCount && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expectedCount, recoveries.size());
    }

    private void waitForCounter(AtomicInteger counter, int expectedCount) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (counter.get() < expectedCount && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expectedCount, counter.get());
    }

    private void waitForDataQueueDepth(LedgerApplyProcessor processor, int expectedDepth) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (processor.status().dataQueueDepth() == expectedDepth
                    && processor.status().currentItem() == null) {
                return;
            }
            Thread.sleep(10);
        }
        assertEquals(expectedDepth, processor.status().dataQueueDepth());
        assertNull(processor.status().currentItem());
    }

    private void waitForDataQueueDepthAtLeast(LedgerApplyProcessor processor, int minimumDepth) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (processor.status().dataQueueDepth() < minimumDepth && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(processor.status().dataQueueDepth() >= minimumDepth);
    }

    private void waitForThreadWaiting(Thread thread) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING
                && thread.getState() != Thread.State.TIMED_WAITING
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(thread.getState() == Thread.State.WAITING
                || thread.getState() == Thread.State.TIMED_WAITING);
    }

    private BodyFetchManager epochBoundaryTestManager(CountDownLatch firstApplyStarted,
                                                       CountDownLatch releaseFirstApply,
                                                       CountDownLatch boundaryStarted,
                                                       CountDownLatch releaseBoundary) {
        return epochBoundaryTestManager(
                firstApplyStarted,
                releaseFirstApply,
                boundaryStarted,
                releaseBoundary,
                false);
    }

    private BodyFetchManager epochBoundaryTestManager(CountDownLatch firstApplyStarted,
                                                       CountDownLatch releaseFirstApply,
                                                       CountDownLatch boundaryStarted,
                                                       CountDownLatch releaseBoundary,
                                                       boolean fencedBatch) {
        BodyFetchManager manager = new BodyFetchManager(
                new MockPeerClient(),
                chainState,
                new SimpleEventBus(),
                3,
                5,
                100,
                1000,
                new SyncTipContext()) {
            @Override
            boolean isCurrentBatchFencedAtEpoch(int epoch, long slot) {
                return fencedBatch && epoch == 1 && slot == 100L;
            }

            @Override
            public BlockApplyResult applyBlock(Era era, Block block, List<Transaction> transactions) {
                long slot = block.getHeader().getHeaderBody().getSlot();
                if (slot == 90L && firstApplyStarted != null && releaseFirstApply != null) {
                    firstApplyStarted.countDown();
                    awaitLatch(releaseFirstApply);
                }
                if (slot == 100L) {
                    boundaryStarted.countDown();
                    awaitLatch(releaseBoundary);
                    initializePreviousEpoch(1);
                }
                return BlockApplyResult.APPLIED;
            }
        };
        manager.setEpochParamProvider(new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.ZERO;
            }

            @Override
            public long getEpochLength() {
                return 100L;
            }

            @Override
            public long getByronSlotsPerEpoch() {
                return 10L;
            }
        });
        manager.initializePreviousEpoch(0);
        return manager;
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for test latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for test latch", e);
        }
    }

    private void waitForBodyFetchInProgress(boolean expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (peerHealth.snapshot(System.currentTimeMillis()).bodyFetchInProgress() == expected) {
                return;
            }
            Thread.sleep(10);
        }
        assertEquals(expected, peerHealth.snapshot(System.currentTimeMillis()).bodyFetchInProgress());
    }

    private static class NoopCallbacks implements PeerSessionCallbacks {
        @Override
        public void resumeBodyFetchOnHeaderFlow() {
        }

        @Override
        public void updateSyncProgress(long slot, long blockNumber) {
        }

        @Override
        public void notifyServerNewBlockStored() {
        }

        @Override
        public void onIntersectionFound() {
        }

        @Override
        public void maybeFastTransitionToSteadyState(Tip remoteTip) {
        }

        @Override
        public void handleChainSyncRollback(Point point) {
        }
    }

    private static class MockPeerClient extends PeerClient {
        MockPeerClient() {
            super("mock-host", 3001, 1, null);
        }

        @Override
        public boolean isRunning() {
            return true;
        }
    }
}
