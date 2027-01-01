package org.yanoproject.runtime;

import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.events.EpochTransitionEvent;
import org.yanoproject.api.events.PostEpochTransitionEvent;
import org.yanoproject.api.events.PreEpochTransitionEvent;

import java.util.function.IntConsumer;

/** Publishes ledger boundaries before the first real block after a gap, for producers and followers. */
public final class EpochTransitionPublisher {
    private EpochTransitionPublisher() {}

    public static void publish(EventBus bus, EpochParamProvider params, int previous, int target,
                               long slot, long blockNumber, String origin, boolean processSkippedEpochs,
                               IntConsumer completed) {
        // Dijkstra's Leios mark for epoch N+1 needs the completed snapshot of N-1, even if
        // that epoch had no blocks. Retain the actual triggering block's coordinates throughout.
        boolean sequential = processSkippedEpochs || (target - previous > 1 && params.getProtocolMajor(target) >= 12);
        var meta = EventMetadata.builder().origin(origin).slot(slot).blockNo(blockNumber).build();
        var opts = PublishOptions.builder().build();
        while (previous < target) {
            int next = sequential ? previous + 1 : target;
            bus.publish(new PreEpochTransitionEvent(previous, next, slot, blockNumber), meta, opts);
            bus.publish(new EpochTransitionEvent(previous, next, slot, blockNumber), meta, opts);
            bus.publish(new PostEpochTransitionEvent(previous, next, slot, blockNumber), meta, opts);
            // A failure in a later epoch must not replay an already completed boundary on retry.
            completed.accept(next);
            previous = next;
        }
    }
}
