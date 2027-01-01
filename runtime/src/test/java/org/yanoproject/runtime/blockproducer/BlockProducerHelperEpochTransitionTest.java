package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.yaci.events.api.Event;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.EventListener;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import com.bloxbean.cardano.yaci.events.api.SubscriptionHandle;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.events.EpochTransitionEvent;
import org.yanoproject.api.events.PostEpochTransitionEvent;
import org.yanoproject.api.events.PreEpochTransitionEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Epoch transition emission across multi-epoch jumps (devnet restart/restore at
 * wall-clock slots). Dijkstra requires all boundaries. Earlier eras opt in
 * with process-skipped-epochs.
 */
class BlockProducerHelperEpochTransitionTest {

    /** 100-slot epochs: slot 50 → epoch 0, slot 350 → epoch 3. */
    private static final EpochParamProvider PROVIDER = new EpochParamProvider() {
        @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.ZERO; }
        @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.ZERO; }
        @Override public long getEpochLength() { return 100; }
    };

    private RecordingEventBus eventBus;

    @BeforeEach
    void setUp() {
        eventBus = new RecordingEventBus();
        BlockProducerHelper.setEpochParamProvider(PROVIDER);
        BlockProducerHelper.setProcessSkippedEpochs(false);
    }

    @AfterEach
    void tearDown() {
        BlockProducerHelper.setProcessSkippedEpochs(false);
        BlockProducerHelper.resetEpochTrackingToSlot(-1);
    }

    @Test
    void dijkstraJumpCompletesEachBoundaryAndRetriesFromTheLastSuccess() {
        BlockProducerHelper.setEpochParamProvider(new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public long getEpochLength() { return 1200; }
            @Override public int getProtocolMajor(long epoch) { return 12; }
        });
        BlockProducerHelper.resetEpochTrackingToSlot(2557);
        eventBus.failOnce = new PreEpochTransitionEvent(3, 4, 5127, 2393);
        assertThatThrownBy(() -> BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 5127, 2393, "test"))
                .hasMessage("interrupted");
        assertThat(eventBus.events()).containsExactly(
                new PreEpochTransitionEvent(2, 3, 5127, 2393),
                new EpochTransitionEvent(2, 3, 5127, 2393),
                new PostEpochTransitionEvent(2, 3, 5127, 2393));

        assertThat(BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 5128, 2393, "test")).isTrue();
        assertThat(eventBus.events().subList(3, eventBus.events().size())).containsExactly(
                new PreEpochTransitionEvent(3, 4, 5128, 2393),
                new EpochTransitionEvent(3, 4, 5128, 2393),
                new PostEpochTransitionEvent(3, 4, 5128, 2393));
        assertThat(BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 5129, 2394, "test")).isFalse();
    }

    @Test
    @DisplayName("Pre-Dijkstra jump collapses into a single transition by default")
    void jumpCollapsesIntoSingleTransitionByDefault() {
        BlockProducerHelper.resetEpochTrackingToSlot(50); // epoch 0

        BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 350, 10, "test"); // epoch 3

        assertThat(eventBus.events()).hasSize(3);
        assertThat(eventBus.events().get(0)).isEqualTo(new PreEpochTransitionEvent(0, 3, 350, 10));
        assertThat(eventBus.events().get(1)).isEqualTo(new EpochTransitionEvent(0, 3, 350, 10));
        assertThat(eventBus.events().get(2)).isEqualTo(new PostEpochTransitionEvent(0, 3, 350, 10));
    }

    @Test
    @DisplayName("process-skipped-epochs fires one full transition per skipped epoch")
    void processSkippedEpochsFiresPerEpochTransitions() {
        BlockProducerHelper.setProcessSkippedEpochs(true);
        BlockProducerHelper.resetEpochTrackingToSlot(50); // epoch 0

        BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 350, 10, "test"); // epoch 3

        assertThat(eventBus.events()).hasSize(9);
        for (int epoch = 1; epoch <= 3; epoch++) {
            int base = (epoch - 1) * 3;
            assertThat(eventBus.events().get(base))
                    .isEqualTo(new PreEpochTransitionEvent(epoch - 1, epoch, 350, 10));
            assertThat(eventBus.events().get(base + 1))
                    .isEqualTo(new EpochTransitionEvent(epoch - 1, epoch, 350, 10));
            assertThat(eventBus.events().get(base + 2))
                    .isEqualTo(new PostEpochTransitionEvent(epoch - 1, epoch, 350, 10));
        }
    }

    @Test
    @DisplayName("Single-epoch step behaves identically with process-skipped-epochs enabled")
    void singleEpochStepUnaffectedByFlag() {
        BlockProducerHelper.setProcessSkippedEpochs(true);
        BlockProducerHelper.resetEpochTrackingToSlot(50); // epoch 0

        BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 150, 2, "test"); // epoch 1

        assertThat(eventBus.events()).hasSize(3);
        assertThat(eventBus.events().get(0)).isEqualTo(new PreEpochTransitionEvent(0, 1, 150, 2));
    }

    @Test
    @DisplayName("No transition fires when the epoch has not advanced")
    void noTransitionWithinSameEpoch() {
        BlockProducerHelper.setProcessSkippedEpochs(true);
        BlockProducerHelper.resetEpochTrackingToSlot(50); // epoch 0

        BlockProducerHelper.prepareEpochTransitionBeforeBlock(eventBus, 80, 2, "test"); // still epoch 0

        assertThat(eventBus.events()).isEmpty();
    }

    static final class RecordingEventBus implements EventBus {
        private Event failOnce;
        private final List<Event> events = new ArrayList<>();

        @Override
        public <E extends Event> SubscriptionHandle subscribe(Class<E> eventType,
                                                              EventListener<E> listener,
                                                              SubscriptionOptions options) {
            return new SubscriptionHandle() {
                @Override
                public void close() {
                }

                @Override
                public boolean isActive() {
                    return true;
                }
            };
        }

        @Override
        public <E extends Event> void publish(E event, EventMetadata metadata, PublishOptions options) {
            if (event.equals(failOnce)) {
                failOnce = null;
                throw new IllegalStateException("interrupted");
            }
            events.add(event);
        }

        @Override
        public void close() {
        }

        List<Event> events() {
            return events;
        }
    }
}
