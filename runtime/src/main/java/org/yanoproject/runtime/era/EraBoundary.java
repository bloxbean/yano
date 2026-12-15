package org.yanoproject.runtime.era;

import com.bloxbean.cardano.client.transaction.raw.BlockEnvelope;
import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.yanoproject.runtime.chain.EraMetadataStore;

/** ADR-066. Local readiness is independent of peer validity and the producer's version advertisement. */
public final class EraBoundary {
    private record Stop(long slot, String reason) {}
    private volatile Stop stop;

    public static final class UnsupportedEra extends IllegalStateException {
        private UnsupportedEra(String reason) {
            super(reason);
        }
    }

    public static void requireSupportedProtocol(long major) {
        if (major >= 12) {
            throw new UnsupportedEra((major == 12 ? "Dijkstra" : "Unknown") + " protocol " + major
                    + " cannot use Conway ledger rules");
        }
    }

    public void checkEffectiveProtocol(long major, long slot) {
        if (major >= 12) halt(slot, "Cannot apply a Conway body under protocol " + major);
    }

    public void checkBody(Era era, Block block, byte[] bytes, long slot) {
        if (era == null || era == Era.Dijkstra || block.getEra() == Era.Dijkstra) {
            boolean missing = block.getLeiosCertificate() != null && block.getLeiosEndorserBlock() == null;
            halt(slot, missing ? "Missing certified Leios endorser block"
                    : era == null ? "Unknown block era" : "Dijkstra ledger application is unsupported");
        }
        if (block.getEra() != null && block.getEra() != era) {
            throw new IllegalArgumentException("Block model and callback eras disagree");
        }
        if (isEnvelope(bytes)) {
            long index = BlockEnvelope.eraIndexOf(bytes);
            if (index > Era.Conway.value || index < 0) halt(slot, "Unsupported BlockFetch era " + index);
            if (EraUtil.getEra((int) index) != era) {
                throw new IllegalArgumentException("BlockFetch era " + index + " disagrees with " + era);
            }
        }
        requireReady();
    }

    /** Re-evaluate the durable body point when opening a store or replacing it from a snapshot. */
    public void checkStoredTip(ChainState state) {
        var tip = state.getTip();
        if (state instanceof EraMetadataStore metadata) {
            var start = metadata.getEraStartSlot(Era.Dijkstra.value);
            if (start.isPresent()) halt(start.getAsLong(), "Dijkstra ledger state is unsupported");
        }
        if (tip != null) {
            byte[] bytes = state.getBlock(tip.getBlockHash());
            if (isEnvelope(bytes)) {
                long index = BlockEnvelope.eraIndexOf(bytes);
                if (index > Era.Conway.value || index < 0) halt(tip.getSlot(), "Unsupported stored era " + index);
            }
        }
        stop = null;
    }

    private static boolean isEnvelope(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return false;
        int prefix = Byte.toUnsignedInt(bytes[0]);
        // Historical synthetic blocks may be bare four/five-item arrays.
        return prefix == 0x82 || (prefix >= 0x98 && prefix <= 0x9b) || prefix == 0x9f;
    }

    private synchronized void halt(long slot, String reason) {
        Stop failure = new Stop(slot, reason + " at slot " + slot);
        stop = failure;
        throw new UnsupportedEra(failure.reason());
    }

    public synchronized void rollback(long slot) {
        Stop current = stop;
        if (current != null && slot < current.slot()) stop = null;
    }

    public boolean ready() {
        return stop == null;
    }

    public void requireReady() {
        Stop current = stop;
        if (current != null) throw new UnsupportedEra(current.reason());
    }
}
