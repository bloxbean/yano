package org.yanoproject.runtime.era;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.transaction.raw.BlockEnvelope;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.yanoproject.runtime.chain.EraMetadataStore;

/** ADR-066. Local readiness is independent of peer validity and the producer's version advertisement. */
public final class EraBoundary {
    private record Stop(long slot, String reason) {}
    private volatile Stop stop;
    private volatile Runnable readinessChanged;

    /** One Cardano server belongs to the canonical gate. App-only servers never attach. */
    public void onReadinessChange(Runnable listener) {
        readinessChanged = listener;
    }

    public String reason() {
        Stop current = stop;
        return current == null ? null : current.reason();
    }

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
        Long index = envelopeIndex(bytes);
        if (index != null) {
            if (index > Era.Conway.value || index < 0) halt(slot, "Unsupported BlockFetch era " + index);
            if (EraUtil.getEra(index.intValue()) != era) {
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
            Long index = envelopeIndex(state.getBlock(tip.getBlockHash()));
            if (index != null && (index > Era.Conway.value || index < 0)) {
                halt(tip.getSlot(), "Unsupported stored era " + index);
            }
        }
        // On restart the body cursor may be immediately before a selected, unsupported header.
        // Keep header sync available so it can rewind. Never turn that header into a body tip.
        var head = state.getHeaderTip();
        if (head != null && (tip == null || head.getBlockNumber() > tip.getBlockNumber())) {
            long next = tip != null ? tip.getBlockNumber() + 1 : head.getBlockNumber();
            byte[] bytes = state.getBlockHeaderByNumber(next);
            if (bytes != null && bytes.length > 1 && (bytes[0] & 0xe0) == 0x80) {
                var wrapper = CborSpan.of(bytes);
                var discriminator = wrapper.get(0);
                if (wrapper.size() == 2 && discriminator.majorType() == 0 && wrapper.get(1).majorType() == 2) {
                    long era = discriminator.asLong();
                    if (era < 0 || era >= TxBodyType.DIJKSTRA.getValue()) {
                        Long slot = state.getSlotByBlockNumber(next);
                        update(new Stop(slot != null ? slot : head.getSlot(),
                                "Unsupported selected ChainSync era " + era + " at block " + next));
                        return;
                    }
                }
            }
        }
        update(null);
    }

    private static Long envelopeIndex(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        int prefix = Byte.toUnsignedInt(bytes[0]);
        // Historical synthetic blocks may be bare four/five-item arrays.
        if (prefix == 0x82 || (prefix >= 0x98 && prefix <= 0x9b) || prefix == 0x9f) {
            return BlockEnvelope.eraIndexOf(bytes);
        }
        // A tag-24 wrapper carries the entire envelope inside a byte string.
        if (prefix >= 0xd8 && prefix <= 0xdb) return BlockEnvelope.of(bytes).eraIndex();
        return null;
    }

    private void halt(long slot, String reason) {
        update(new Stop(slot, reason + " at slot " + slot));
        throw new UnsupportedEra(reason + " at slot " + slot);
    }

    private void update(Stop next) {
        synchronized (this) {
            if (stop != null && next != null && stop.slot() < next.slot()) return;
            boolean changed = (stop == null) != (next == null);
            stop = next;
            if (!changed) return;
        }
        notifyListener();
    }

    private void notifyListener() {
        Runnable listener = readinessChanged;
        if (listener != null) listener.run();
    }

    public void rollback(long slot) {
        synchronized (this) {
            if (stop == null || slot >= stop.slot()) return;
            stop = null;
        }
        notifyListener();
    }

    public boolean ready() {
        return stop == null;
    }

    public void requireReady() {
        Stop current = stop;
        if (current != null) throw new UnsupportedEra(current.reason());
    }
}
