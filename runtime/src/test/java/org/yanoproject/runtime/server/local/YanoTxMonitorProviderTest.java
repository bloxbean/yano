package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localtxmonitor.server.MempoolSnapshot.MempoolTx;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.events.api.Event;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.MemPoolTransactionReceivedEvent;
import org.yanoproject.api.events.TipChangedEvent;
import org.yanoproject.api.model.MemPoolTransaction;
import org.yanoproject.runtime.events.PropagatingEventBus;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class YanoTxMonitorProviderTest {
    private static final long CAPACITY = 128L * 1024 * 1024;

    private final List<MemPoolTransaction> mempool = new CopyOnWriteArrayList<>();
    private final AtomicReference<ChainTip> tip = new AtomicReference<>(new ChainTip(100, new byte[32], 7));
    private final PropagatingEventBus bus = new PropagatingEventBus();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final YanoTxMonitorProvider provider =
            new YanoTxMonitorProvider(() -> List.copyOf(mempool), tip::get, () -> CAPACITY, bus, scheduler);

    @AfterEach
    void cleanUp() {
        provider.stop();
        scheduler.shutdownNow();
        bus.close();
    }

    @Test
    void reportsTheNextSlotAfterTheTipAndTheConfiguredCapacity() {
        MemPoolTransaction tx = tx(1, 40);
        mempool.add(tx);
        provider.start();

        MempoolSnapshot snapshot = provider.current();

        // cardano-node acquires at the slot its mempool validates against: the tip's successor.
        assertThat(snapshot.slot()).isEqualTo(101);
        assertThat(snapshot.capacityBytes()).isEqualTo(CAPACITY);
        assertThat(snapshot.sizeBytes()).isEqualTo(40);
        assertThat(snapshot.txs()).singleElement().satisfies(t -> {
            assertThat(t.eraIndex()).isEqualTo(6);
            assertThat(t.txId()).isEqualTo(tx.txHash());
            assertThat(t.txCbor()).isEqualTo(tx.txBytes());
        });
    }

    @Test
    void servesEachTransactionInTheEraItWasValidatedIn() {
        MemPoolTransaction conway = tx(1, 40);
        MemPoolTransaction dijkstra = tx(2, 40);
        mempool.add(conway);
        mempool.add(new MemPoolTransaction(dijkstra.seqId(), dijkstra.txHash(), dijkstra.txBytes(),
                TxBodyType.DIJKSTRA, dijkstra.insertedAt()));
        provider.start();

        assertThat(provider.current().txs()).extracting(MempoolTx::eraIndex).containsExactly(6, 7);
    }

    @Test
    void acquiresAtSlotZeroBeforeTheFirstBlock() {
        tip.set(null);
        provider.start();

        assertThat(provider.current().slot()).isZero();
    }

    @Test
    void anAddedTransactionWakesAWaiterWithANewVersion() throws Exception {
        provider.start();
        MempoolSnapshot before = provider.current();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(before.version());
        assertThat(waiter).isNotDone();

        MemPoolTransaction tx = tx(1, 50);
        mempool.add(tx);
        publish(new MemPoolTransactionReceivedEvent(tx));

        MempoolSnapshot after = waiter.get(5, TimeUnit.SECONDS);
        assertThat(after.version()).isGreaterThan(before.version());
        assertThat(after.txs()).singleElement().satisfies(t -> assertThat(t.txId()).isEqualTo(tx.txHash()));
    }

    @Test
    void aBlockThatRemovesATransactionWakesAWaiter() throws Exception {
        mempool.add(tx(1, 50));
        provider.start();
        MempoolSnapshot before = provider.current();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(before.version());

        mempool.clear();
        publish(new BlockAppliedEvent(Era.Conway, 100, 7, "00", null));

        MempoolSnapshot after = waiter.get(5, TimeUnit.SECONDS);
        assertThat(after.version()).isGreaterThan(before.version());
        assertThat(after.txs()).isEmpty();
        assertThat(after.sizeBytes()).isZero();
    }

    @Test
    void aTipMoveAloneWakesAWaiter() throws Exception {
        provider.start();
        MempoolSnapshot before = provider.current();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(before.version());

        tip.set(new ChainTip(120, new byte[32], 8));
        publish(new TipChangedEvent(100L, 7L, "00", 120, 8, "11"));

        MempoolSnapshot after = waiter.get(5, TimeUnit.SECONDS);
        assertThat(after.version()).isGreaterThan(before.version());
        assertThat(after.slot()).isEqualTo(121);
    }

    @Test
    void anEventThatChangesNothingKeepsTheVersion() throws Exception {
        mempool.add(tx(1, 50));
        provider.start();
        MempoolSnapshot before = provider.current();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(before.version());

        publish(new TipChangedEvent(100L, 7L, "00", 100, 7, "00"));
        publish(new MemPoolTransactionReceivedEvent(mempool.getFirst()));

        assertThat(provider.current().version()).isEqualTo(before.version());
        assertThat(waiter).isNotDone();
    }

    @Test
    void aWaiterForAnOlderVersionCompletesAtOnce() {
        provider.start();
        MempoolSnapshot first = provider.current();
        mempool.add(tx(1, 50));
        MempoolSnapshot second = provider.current();

        assertThat(second.version()).isGreaterThan(first.version());
        assertThat(provider.changedAfter(first.version())).isCompletedWithValue(second);
    }

    @Test
    void aRemovalWithoutAnEventIsPickedUpByThePeriodicCheck() throws Exception {
        mempool.add(tx(1, 50));
        provider.start();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(provider.current().version());

        // TTL eviction and the mempool's asynchronous rebuild remove transactions without publishing an event.
        mempool.clear();

        assertThat(waiter.get(5, TimeUnit.SECONDS).txs()).isEmpty();
    }

    @Test
    void stopCancelsPendingWaiters() {
        provider.start();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(provider.current().version());

        provider.stop();

        assertThat(waiter).isCancelled();
        assertThat(bus.subscribers(MemPoolTransactionReceivedEvent.class)).isEmpty();
        assertThat(bus.subscribers(BlockAppliedEvent.class)).isEmpty();
        assertThat(bus.subscribers(TipChangedEvent.class)).isEmpty();
    }

    @Test
    void aRestartedProviderWakesNewWaiters() throws Exception {
        provider.start();
        provider.stop();
        provider.start();
        CompletableFuture<MempoolSnapshot> waiter = provider.changedAfter(provider.current().version());

        MemPoolTransaction tx = tx(1, 50);
        mempool.add(tx);
        publish(new MemPoolTransactionReceivedEvent(tx));

        assertThat(waiter.get(5, TimeUnit.SECONDS).txs()).hasSize(1);
    }

    @Test
    void aBurstOfEventsCollapsesIntoOneRead() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        YanoTxMonitorProvider counted = new YanoTxMonitorProvider(() -> {
            reads.incrementAndGet();
            return List.copyOf(mempool);
        }, tip::get, () -> CAPACITY, bus, scheduler);
        counted.start();
        try {
            MempoolSnapshot before = counted.current();
            CompletableFuture<MempoolSnapshot> waiter = counted.changedAfter(before.version());
            CountDownLatch release = new CountDownLatch(1);
            scheduler.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            reads.set(0);

            MemPoolTransaction tx = tx(1, 50);
            mempool.add(tx);
            for (int i = 0; i < 1000; i++) {
                publish(new MemPoolTransactionReceivedEvent(tx));
            }
            release.countDown();

            assertThat(waiter.get(5, TimeUnit.SECONDS).version()).isEqualTo(before.version() + 1);
            CompletableFuture<Void> drained = new CompletableFuture<>();
            scheduler.execute(() -> drained.complete(null));
            drained.get(5, TimeUnit.SECONDS);
            // One coalesced pass, and at most one periodic check besides it.
            assertThat(reads.get()).isBetween(1, 2);
            assertThat(counted.current().version()).isEqualTo(before.version() + 1);
        } finally {
            counted.stop();
        }
    }

    private void publish(Event event) {
        bus.publish(event, EventMetadata.builder().build(), PublishOptions.builder().build());
    }

    private static MemPoolTransaction tx(int id, int size) {
        byte[] hash = new byte[32];
        hash[0] = (byte) id;
        byte[] cbor = new byte[size];
        Arrays.fill(cbor, (byte) id);
        return new MemPoolTransaction(id, hash, cbor, TxBodyType.CONWAY);
    }
}
