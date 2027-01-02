package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.LocalTxMonitorProvider;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot.MempoolTx;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.events.api.Event;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.SubscriptionHandle;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.MemPoolTransactionReceivedEvent;
import org.yanoproject.api.events.TipChangedEvent;
import org.yanoproject.api.model.MemPoolTransaction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Local tx monitor (mini-protocol 9) over the node's mempool. The version counts changes of the pair (slot,
 * transaction ids): cardano-node wakes a parked {@code AwaitAcquire} when either moves (ouroboros-consensus 3.0.1,
 * {@code LocalTxMonitor.Server.isSameSnapshot}). The slot is the tip's successor, the slot cardano-node's mempool
 * validates against ({@code Mempool.Impl.Common.tickLedgerState}: {@code succ} of the ledger tip slot, the minimum
 * slot 0 at origin).
 * <p>
 * The snapshot is recomputed when a transaction is admitted, a block is applied or the tip moves, and on a periodic
 * check, because TTL eviction and the mempool's asynchronous rebuild remove transactions without an event. Event
 * listeners only schedule the recomputation: they run on the publisher's thread, which may hold the canonical gate.
 * <p>
 * The capacity is the node's own mempool limit ({@code yano.tx.mempool.max-bytes}), not cardano-node's
 * two blocks' worth of transaction bytes, and the size is the transactions' CBOR bytes, without cardano-node's
 * per-transaction overhead. The limit is resolved when the mempool starts, so a capacity change also counts as a
 * change.
 */
public final class YanoTxMonitorProvider implements LocalTxMonitorProvider {
    private static final Logger log = LoggerFactory.getLogger(YanoTxMonitorProvider.class);
    private static final long PERIODIC_CHECK_MILLIS = 1_000;
    private static final long WORD32_MAX = 0xFFFF_FFFFL;

    private final Supplier<List<MemPoolTransaction>> transactions;
    private final Supplier<ChainTip> tip;
    private final LongSupplier capacityBytes;
    private final EventBus eventBus;
    private final ScheduledExecutorService scheduler;

    /** The latest snapshot and the future its successor completes; replaced as a whole. */
    private volatile State state = new State(null, CompletableFuture.failedFuture(notRunning()));
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private List<SubscriptionHandle> subscriptions = List.of();
    private ScheduledFuture<?> periodicCheck;
    private boolean running;

    private record State(MempoolSnapshot snapshot, CompletableFuture<MempoolSnapshot> next) {
    }

    /**
     * @param transactions  the mempool's transactions in mempool order
     * @param tip           the chain tip, {@code null} before the first block
     * @param capacityBytes the mempool capacity in bytes
     * @param eventBus      the node's event bus
     * @param scheduler     runs the recomputations
     */
    public YanoTxMonitorProvider(Supplier<List<MemPoolTransaction>> transactions,
                                 Supplier<ChainTip> tip,
                                 LongSupplier capacityBytes,
                                 EventBus eventBus,
                                 ScheduledExecutorService scheduler) {
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.tip = Objects.requireNonNull(tip, "tip");
        this.capacityBytes = Objects.requireNonNull(capacityBytes, "capacityBytes");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Starts following the mempool; waiters are served from here on. */
    public synchronized void start() {
        if (running) {
            return;
        }
        // Scheduled first: a rejected schedule leaves the provider stopped with nothing to undo.
        periodicCheck = scheduler.scheduleWithFixedDelay(this::refreshQuietly,
                PERIODIC_CHECK_MILLIS, PERIODIC_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        running = true;
        state = new State(state.snapshot(), new CompletableFuture<>());
        subscriptions = List.of(
                subscribe(MemPoolTransactionReceivedEvent.class),
                subscribe(BlockAppliedEvent.class),
                subscribe(TipChangedEvent.class));
        refresh();
    }

    /** Stops following the mempool and cancels every pending waiter. */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        subscriptions.forEach(SubscriptionHandle::close);
        subscriptions = List.of();
        periodicCheck.cancel(false);
        periodicCheck = null;
        CompletableFuture<MempoolSnapshot> pending = state.next();
        state = new State(state.snapshot(), CompletableFuture.failedFuture(notRunning()));
        pending.cancel(false);
    }

    @Override
    public MempoolSnapshot current() {
        return refresh();
    }

    @Override
    public CompletableFuture<MempoolSnapshot> changedAfter(long version) {
        State s = state;
        if (s.snapshot() != null && s.snapshot().version() > version) {
            return CompletableFuture.completedFuture(s.snapshot());
        }
        return s.next();
    }

    /** Recomputes the snapshot; a changed one gets the next version and wakes the waiters. */
    private MempoolSnapshot refresh() {
        CompletableFuture<MempoolSnapshot> woken;
        MempoolSnapshot snapshot;
        synchronized (this) {
            List<MemPoolTransaction> txs = transactions.get();
            ChainTip chainTip = tip.get();
            long slot = chainTip == null ? 0 : chainTip.getSlot() + 1;
            // A word32 on the wire; a configured capacity beyond that is reported as the largest word32.
            long capacity = Math.min(capacityBytes.getAsLong(), WORD32_MAX);
            MempoolSnapshot previous = state.snapshot();
            // The ids are compared in place; the served list is built only when something changed.
            if (previous != null && previous.slot() == slot && previous.capacityBytes() == capacity
                    && sameTransactions(previous.txs(), txs)) {
                return previous;
            }
            snapshot = snapshot(previous == null ? 1 : previous.version() + 1, slot, capacity, txs);
            woken = state.next();
            state = new State(snapshot, running ? new CompletableFuture<>() : woken);
        }
        woken.complete(snapshot);
        return snapshot;
    }

    private static MempoolSnapshot snapshot(long version, long slot, long capacity, List<MemPoolTransaction> txs) {
        List<MempoolTx> served = new ArrayList<>(txs.size());
        long size = 0;
        for (MemPoolTransaction tx : txs) {
            served.add(new MempoolTx(tx.txBodyType().getValue(), tx.txHash(), tx.txBytes()));
            size += tx.size();
        }
        return new MempoolSnapshot(slot, version, served, capacity, Math.min(size, WORD32_MAX));
    }

    private static boolean sameTransactions(List<MempoolTx> served, List<MemPoolTransaction> txs) {
        if (served.size() != txs.size()) {
            return false;
        }
        for (int i = 0; i < txs.size(); i++) {
            if (!Arrays.equals(served.get(i).txId(), txs.get(i).txHash())) {
                return false;
            }
        }
        return true;
    }

    private <E extends Event> SubscriptionHandle subscribe(Class<E> type) {
        return eventBus.subscribe(type, ctx -> scheduleRefresh(), SubscriptionOptions.builder().build());
    }

    /**
     * Runs on the publisher's thread: never reads the mempool here and never throws into the publisher. A burst of
     * events collapses into one queued pass, which reads the mempool as it is when the pass runs.
     */
    private void scheduleRefresh() {
        if (!refreshQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            scheduler.execute(() -> {
                refreshQueued.set(false);
                refreshQuietly();
            });
        } catch (RejectedExecutionException e) {
            refreshQueued.set(false);
            log.debug("Tx monitor refresh not scheduled: {}", e.toString());
        }
    }

    private void refreshQuietly() {
        try {
            refresh();
        } catch (RuntimeException e) {
            log.warn("Tx monitor could not read the mempool: {}", e.toString());
        }
    }

    private static IllegalStateException notRunning() {
        return new IllegalStateException("the tx monitor is not running");
    }
}
