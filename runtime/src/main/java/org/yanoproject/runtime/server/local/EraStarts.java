package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;

import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * The first slot of every era up to the ledger's current one, for the era history.
 * <p>
 * Yano records an era's start as the slot of the first block of that era it stores. A node that started from a
 * snapshot never saw the earlier eras begin and records the first block after the snapshot as its era's start, so on
 * the public networks the starts come from the constants below and the recorded ones only tell the current era. On
 * any other network the recorded starts are used; a missing one is taken only when the recorded starts around it
 * are equal (the eras between are then zero-length, as on a devnet that starts in Conway); otherwise it is an error,
 * never a guess.
 * <p>
 * Dijkstra starts at the epoch boundary before its recorded block: Yano enters it only by applying the fork's boundary
 * itself, and the first block usually comes some slots later.
 */
final class EraStarts {
    private static final long MAINNET = 764824073;
    private static final long PREPROD = 1;
    private static final long PREVIEW = 2;

    /**
     * Start slots of Byron, Shelley, Allegra, Mary, Alonzo, Babbage and Conway, read from cardano-node's
     * GetInterpreter answer on each network on 2026-12-21.
     */
    private static final Map<Long, List<Long>> KNOWN = Map.of(
            MAINNET, List.of(0L, 4492800L, 16588800L, 23068800L, 39916800L, 72316800L, 133660800L),
            PREPROD, List.of(0L, 86400L, 518400L, 950400L, 1382400L, 3542400L, 68774400L),
            PREVIEW, List.of(0L, 0L, 0L, 0L, 0L, 259200L, 55814400L));

    private EraStarts() {
    }

    /**
     * @param protocolMagic the network
     * @param recorded      the era starts the node recorded
     * @param tipSlot       the ledger tip's slot, or -1 for an empty chain; an era recorded after it is left out
     * @param epochLength   slots per epoch from Shelley on
     * @return the start of each era from Byron to the tip's
     * @throws IllegalStateException when the chain has blocks but no era is recorded, or a start cannot be told
     */
    static Map<Era, Long> resolve(long protocolMagic, Map<Era, Long> recorded, long tipSlot, long epochLength) {
        Era current = recorded.keySet().stream()
                .filter(era -> recorded.get(era) <= Math.max(tipSlot, 0))
                .max(Comparator.naturalOrder()).orElse(null);
        if (current == null) {
            if (tipSlot > 0) {
                throw new IllegalStateException("no era start is recorded for a chain at slot " + tipSlot);
            }
            return Map.of(Era.Byron, 0L);
        }
        List<Long> known = KNOWN.get(protocolMagic);
        Era[] eras = Era.values();
        Map<Era, Long> starts = new EnumMap<>(Era.class);
        for (int i = current.ordinal(); i >= 0; i--) {
            Era era = eras[i];
            Long start = era == Era.Byron ? Long.valueOf(0) : recorded.get(era);
            if (known != null && i < known.size()) {
                start = known.get(i);
            } else if (start == null) {
                start = deduced(era, recorded, starts.get(eras[i + 1]));
            }
            starts.put(era, start);
        }
        starts.computeIfPresent(Era.Dijkstra,
                (era, firstBlock) -> firstBlock - (firstBlock - starts.get(Era.Conway)) % epochLength);
        return starts;
    }

    /** An unrecorded start equals the next era's only when the previous recorded start is the same slot. */
    private static long deduced(Era era, Map<Era, Long> recorded, long nextStart) {
        long previous = 0;
        for (int i = era.ordinal() - 1; i > 0; i--) {
            Long start = recorded.get(Era.values()[i]);
            if (start != null) {
                previous = start;
                break;
            }
        }
        if (previous != nextStart) {
            throw new IllegalStateException("the start of " + era + " is not recorded and cannot be told (between slots "
                    + previous + " and " + nextStart + ")");
        }
        return nextStart;
    }
}
