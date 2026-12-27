package org.yanoproject.runtime.chronology;

import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.runtime.blockproducer.GenesisConfig;
import org.yanoproject.runtime.kernel.Subsystem;
import org.yanoproject.runtime.ledger.LedgerStateSubsystem;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Owns slot-to-wall-clock chronology and era-transition subscription wiring.
 */
public final class ChronologySubsystem implements Subsystem {
    private final ChronologyService chronologyService;
    private final EventBus eventBus;
    private final LedgerStateSubsystem ledgerStateSubsystem;

    private boolean slotTimeEventSubscriptionRegistered;

    public ChronologySubsystem(ChronologyService chronologyService,
                               EventBus eventBus,
                               LedgerStateSubsystem ledgerStateSubsystem) {
        this.chronologyService = Objects.requireNonNull(chronologyService, "chronologyService");
        this.eventBus = Objects.requireNonNull(eventBus, "eventBus");
        this.ledgerStateSubsystem = Objects.requireNonNull(ledgerStateSubsystem, "ledgerStateSubsystem");
    }

    @Override
    public String name() {
        return "chronology";
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    public boolean initialize(GenesisConfig genesisConfig, long resolvedGenesisTimestamp) {
        var epochs = ledgerStateSubsystem.epochParamProvider();
        boolean shelleyOnly = epochs != null && epochs.getShelleyStartSlot() == 0;
        if (!chronologyService.initialize(genesisConfig, resolvedGenesisTimestamp, shelleyOnly)) {
            return false;
        }
        if (!slotTimeEventSubscriptionRegistered) {
            slotTimeEventSubscriptionRegistered = true;
            eventBus.subscribe(BlockAppliedEvent.class, ctx ->
                            ledgerStateSubsystem.handleEraTransition(ctx.event()),
                    SubscriptionOptions.builder().build());
        }
        return true;
    }

    public OptionalLong slotToUnixTime(long slot) {
        return chronologyService.slotToUnixTime(slot);
    }

    public void invalidateSlotTimeCache() {
        chronologyService.invalidateSlotTimeCache();
    }
}
