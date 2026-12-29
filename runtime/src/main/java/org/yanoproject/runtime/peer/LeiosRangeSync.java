package org.yanoproject.runtime.peer;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import org.yanoproject.p2p.peer.PeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.p2p.peer.PeerRecoveryReason;
import org.yanoproject.runtime.chain.EndorserStore;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded Dijkstra availability sync over negotiated V15 or V16. A new peer can only take over a fully stopped session's durable body cursor. */
public final class LeiosRangeSync {
    private LeiosRangeSync() {}

    /** Try each distinct configured endpoint once. Exhaustion leaves the last complete point resumable. */
    public static void fetch(EndorserStore store, long target, List<PeerEndpoint> peers,
                             PeerClientFactory factory, Duration perPeer) throws InterruptedException {
        var endpoints = peers.stream().distinct().toList();
        if (target < 0 || perPeer.isNegative() || perPeer.isZero() || endpoints.isEmpty())
            throw new IllegalArgumentException("Missing Leios peer, target or time budget");
        if (endpoints.stream().anyMatch(peer -> peer.protocolMagic() != endpoints.getFirst().protocolMagic()))
            throw new IllegalArgumentException("Leios peers must share a network");
        if (store.getTip() == null) throw new IllegalStateException("Missing Dijkstra bootstrap point");
        var exhausted = new IllegalStateException("Leios peers exhausted before block " + target);
        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            for (var endpoint : endpoints) {
                if (store.getTip().getBlockNumber() >= target) return;
                var attempt = new Attempt(target);
                PeerSession session;
                try {
                    session = PeerSession.followLeiosData(endpoint, store, attempt, factory);
                } catch (PeerSession.SessionDrainFailure unsafe) {
                    throw unsafe;
                } catch (RuntimeException startup) {
                    exhausted.addSuppressed(startup);
                    continue;
                }
                try (var supervisor = new PeerSessionSupervisor(scheduler, () -> session,
                        attempt::requestPeerRecovery, PeerSessionSupervisor.Policy.defaults())) {
                    supervisor.start();
                    String reason = attempt.done.get(perPeer.toNanos(), TimeUnit.NANOSECONDS);
                    if (reason != null) exhausted.addSuppressed(new IllegalStateException(endpoint.displayName() + " " + reason));
                } catch (TimeoutException timeout) {
                    exhausted.addSuppressed(new TimeoutException(endpoint.displayName() + " timed out"));
                } catch (ExecutionException failure) {
                    throw new IllegalStateException("Leios range failed", failure.getCause());
                } finally {
                    // The callback thread must never wait for its own apply generation to drain.
                    if (!session.stop()) throw new IllegalStateException("Leios session failed to drain");
                }
                if (store.getTip().getBlockNumber() >= target) return;
            }
        }
        throw exhausted;
    }

    private static final class Attempt implements PeerSessionCallbacks {
        private final long target;
        private final CompletableFuture<String> done = new CompletableFuture<>();

        Attempt(long target) {
            this.target = target;
        }

        @Override public void updateSyncProgress(long slot, long number) {
            if (number >= target) done.complete(null);
        }

        @Override public void onPeerDisconnected() { done.complete("disconnected"); }
        @Override public void onIntersectionNotFound(Tip tip) { done.complete("no intersection"); }
        @Override public void requestPeerRecovery(PeerRecoveryReason reason) { done.complete(reason.name()); }
        @Override public void notifyServerNewBlockStored() {
            done.completeExceptionally(new IllegalStateException("Availability session cannot serve blocks"));
        }
        // PipelineDataListener owns resume and rollback for an availability session.
        @Override public void handleChainSyncRollback(Point point) {}
        @Override public void resumeBodyFetchOnHeaderFlow() {}
        @Override public void onIntersectionFound() {}
        @Override public void maybeFastTransitionToSteadyState(Tip remoteTip) {}
    }
}
