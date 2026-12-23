package org.yanoproject.runtime.producer;

import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import org.yanoproject.runtime.blockproducer.EpochNonceState;
import org.yanoproject.runtime.blockproducer.ForgingReadiness;
import org.yanoproject.runtime.blockproducer.LeiosDevnetVoter;
import org.yanoproject.runtime.blockproducer.SignedBlockBuilder;
import org.yanoproject.runtime.blockproducer.SlotClock;
import org.yanoproject.runtime.blockproducer.SlotLeaderBlockProducer;
import org.yanoproject.runtime.blockproducer.SlotLeaderCheck;
import org.yanoproject.runtime.blockproducer.SlotLeaderTimeTravelBlockProducer;
import org.yanoproject.runtime.blockproducer.StakeDataProvider;
import org.yanoproject.runtime.tx.BlockTransactionSelector;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;

/**
 * Assembles slot-leader producer strategies and installs them in the producer subsystem.
 */
@Slf4j
public final class SlotLeaderProducerFactory {
    private final Dependencies dependencies;

    private final LeiosDevnetVoter voter;

    public SlotLeaderProducerFactory(Dependencies dependencies, LeiosDevnetVoter voter) {
        this.voter = voter;
        this.dependencies = Objects.requireNonNull(dependencies, "dependencies");
    }

    public SlotLeaderBlockProducer startLive(SignedBlockBuilder signedBlockBuilder,
                                             EpochNonceState epochNonceState,
                                             SlotLeaderCheck slotLeaderCheck,
                                             StakeDataProvider stakeDataProvider,
                                             String poolHash,
                                             SlotClock slotClock) {
        var producer = new SlotLeaderBlockProducer(
                dependencies.chainState(),
                dependencies.transactions(),
                dependencies.nodeServerSupplier(),
                dependencies.eventBus(),
                dependencies.scheduler(),
                signedBlockBuilder,
                epochNonceState,
                slotLeaderCheck,
                stakeDataProvider,
                poolHash,
                slotClock,
                dependencies.readiness());
        if (voter != null) producer.enableLeios(voter);
        dependencies.producerSubsystem().installSlotLeader(producer);
        dependencies.producerSubsystem().start();
        log.info("Block producer started (slot-leader mode, pool={}, slotLength={}ms)", poolHash,
                slotClock.slotMillis());
        return producer;
    }

    public SlotLeaderTimeTravelBlockProducer createTimeTravel(SignedBlockBuilder signedBlockBuilder,
                                                              EpochNonceState epochNonceState,
                                                              SlotLeaderCheck slotLeaderCheck,
                                                              StakeDataProvider stakeDataProvider,
                                                              String poolHash,
                                                              long resolvedGenesisTimestamp,
                                                              int slotLengthMillis,
                                                              int blockTimeMillis,
                                                              long sequentialScanLimitSlots) {
        return createTimeTravel(signedBlockBuilder, epochNonceState, slotLeaderCheck, stakeDataProvider, poolHash,
                resolvedGenesisTimestamp, slotLengthMillis, blockTimeMillis, sequentialScanLimitSlots, 1);
    }

    public SlotLeaderTimeTravelBlockProducer createTimeTravel(SignedBlockBuilder signedBlockBuilder,
                                                              EpochNonceState epochNonceState,
                                                              SlotLeaderCheck slotLeaderCheck,
                                                              StakeDataProvider stakeDataProvider,
                                                              String poolHash,
                                                              long resolvedGenesisTimestamp,
                                                              int slotLengthMillis,
                                                              int blockTimeMillis,
                                                              long sequentialScanLimitSlots,
                                                              int backfillBlockIntervalSlots) {
        var producer = SlotLeaderTimeTravelBlockProducer.withTransactionSelector(
                dependencies.chainState(),
                dependencies.transactions(),
                dependencies.nodeServerSupplier(),
                dependencies.eventBus(),
                dependencies.scheduler(),
                signedBlockBuilder,
                epochNonceState,
                slotLeaderCheck,
                stakeDataProvider,
                poolHash,
                resolvedGenesisTimestamp,
                slotLengthMillis,
                blockTimeMillis,
                sequentialScanLimitSlots);
        producer.setBackfillBlockIntervalSlots(backfillBlockIntervalSlots);
        dependencies.producerSubsystem().installSlotLeaderTimeTravel(producer);
        return producer;
    }

    /**
     * Runtime collaborators required to install slot-leader producer
     * strategies. {@code readiness} gates live forging on the sync state.
     */
    public record Dependencies(
            ChainState chainState,
            BlockTransactionSelector transactions,
            Supplier<NodeServer> nodeServerSupplier,
            EventBus eventBus,
            ScheduledExecutorService scheduler,
            ProducerSubsystem producerSubsystem,
            ForgingReadiness readiness) {
        public Dependencies {
            Objects.requireNonNull(chainState, "chainState");
            Objects.requireNonNull(transactions, "transactions");
            Objects.requireNonNull(nodeServerSupplier, "nodeServerSupplier");
            Objects.requireNonNull(eventBus, "eventBus");
            Objects.requireNonNull(scheduler, "scheduler");
            Objects.requireNonNull(producerSubsystem, "producerSubsystem");
            Objects.requireNonNull(readiness, "readiness");
        }
    }
}
