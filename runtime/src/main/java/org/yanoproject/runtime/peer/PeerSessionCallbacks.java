package org.yanoproject.runtime.peer;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import org.yanoproject.p2p.peer.PeerRecoveryReason;

/**
 * Internal runtime callbacks needed by the active peer session listener.
 *
 * <p>This interface is implemented by the sync subsystem and is not part of
 * the public plugin/API surface.</p>
 */
public interface PeerSessionCallbacks {
    void resumeBodyFetchOnHeaderFlow();

    void updateSyncProgress(long slot, long blockNumber);

    void notifyServerNewBlockStored();

    void onIntersectionFound();

    /** Whether the producer can extend this exact point immediately after FindIntersect. */
    default boolean isProducerAtTip(Tip tip) {
        return false;
    }

    /**
     * The upstream has none of the points offered in FindIntersect.
     *
     * @param upstreamTip the upstream's tip, sent with IntersectNotFound
     */
    default void onIntersectionNotFound(Tip upstreamTip) {
    }

    void maybeFastTransitionToSteadyState(Tip remoteTip);

    void handleChainSyncRollback(Point point);

    default void onPeerDisconnected() {
    }

    default void requestPeerRecovery(PeerRecoveryReason reason) {
    }
}
