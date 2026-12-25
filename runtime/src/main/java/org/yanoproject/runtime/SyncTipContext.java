package org.yanoproject.runtime;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, thread-safe cache for the latest network tip slot observed via ChainSync.
 * Updated by HeaderSyncManager (on ChainSync callbacks) and read by BodyFetchManager
 * to make near-tip decisions without per-block network calls.
 */
public final class SyncTipContext {
    private final AtomicLong networkTipSlot = new AtomicLong(-1L);

    private volatile boolean dijkstra;

    /** Once a Dijkstra header is seen, keep the smaller window for the rest of this session,
     * including during a rollback that could still have companion data in flight. */
    public void observeDijkstra() {
        dijkstra = true;
    }

    public long headerWindow(long limit) {
        return dijkstra ? Math.min(limit, 128) : limit;
    }

    int bodyBatch(int limit) {
        return dijkstra ? Math.min(limit, 32) : limit;
    }

    public void update(Tip tip) {
        if (tip != null && tip.getPoint() != null) {
            networkTipSlot.set(Math.max(0L, tip.getPoint().getSlot()));
        }
    }

    public long getNetworkTipSlot() {
        return networkTipSlot.get();
    }
}

