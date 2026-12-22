package org.yanoproject.api.events;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.events.api.Event;

import java.util.Set;

public final class BlockAppliedEvent implements Event {
    private final boolean ledgerCommitted;
    private final Set<Integer> legacyParents;
    private final Era era;
    private final long slot;
    private final long blockNumber;
    private final String blockHash;
    private final Block block; // reference to parsed block

    public BlockAppliedEvent(Era era, long slot, long blockNumber, String blockHash, Block block) {
        this(era, slot, blockNumber, blockHash, block, false, Set.of());
    }

    private BlockAppliedEvent(Era era, long slot, long blockNumber, String blockHash, Block block,
                              boolean committed, Set<Integer> legacyParents) {
        this.legacyParents = Set.copyOf(legacyParents);
        this.ledgerCommitted = committed;
        this.era = era;
        this.slot = slot;
        this.blockNumber = blockNumber;
        this.blockHash = blockHash;
        this.block = block;
    }

    /** The UTxO and account projections were written atomically with this body. */
    public static BlockAppliedEvent committed(long slot, long number, String hash, Block block,
                                              Set<Integer> legacyParents) {
        return new BlockAppliedEvent(block.getEra(), slot, number, hash, block, true, legacyParents);
    }

    /** PV12 legacy mode resolved by LEDGER, indexed by top-level transaction, including for child effects. */
    public boolean legacyParent(int parentIndex) { return legacyParents.contains(parentIndex); }

    public boolean ledgerCommitted() { return ledgerCommitted; }
    public Era era() { return era; }
    public long slot() { return slot; }
    public long blockNumber() { return blockNumber; }
    public String blockHash() { return blockHash; }
    public Block block() { return block; }
}
