package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.Bound;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.EraParams;
import org.yanoproject.ledger.rules.NetworkParameters;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The hard-fork interpreter cardano-node answers GetInterpreter with: one {@link EraSummary} per era from Byron up to
 * the ledger tip's era.
 * <p>
 * Follows ouroboros-consensus 3.0.1.0 {@code reconstructSummary}
 * ({@code Ouroboros/Consensus/HardFork/Combinator/State/Infra.hs:196-306}) for a ledger with no transition known
 * ({@code TransitionUnknown}, line 260):
 * <ul>
 *   <li>a past era ends where the next one starts, so eras that start on the same slot (preview's forks inside
 *       epoch 0) are zero-length;</li>
 *   <li>the tip's era ends at the first epoch boundary at or after {@code tip + 1 + safeZone}
 *       ({@code applySafeZone}, lines 293-302; {@code next}, lines 304-306), using {@code mkUpperBound} and
 *       {@code slotToEpochBound} from {@code HardFork/History/Summary.hs:117-155}.</li>
 * </ul>
 * Era parameters come from the genesis files as consensus builds them, in ouroboros-consensus-cardano at the same
 * tag: Byron's safe zone and genesis window are {@code 2k} ({@code byronEraParams},
 * {@code src/byron/Ouroboros/Consensus/Byron/Ledger/Ledger.hs:329-339}), every later era's are the stability window
 * {@code 3k/f} ({@code shelleyEraParams}, {@code src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:172-189}).
 * Bound times are picoseconds since the system start, as on the wire.
 */
public final class EraHistory {
    private static final BigInteger PICOS_PER_MS = BigInteger.valueOf(1_000_000_000L);

    private EraHistory() {
    }

    /**
     * What the era history is built from.
     *
     * @param byronEpochLength     Byron slots per epoch (Byron genesis, {@code 10k})
     * @param byronSlotLengthMs    Byron slot length in milliseconds
     * @param byronSecurityParam   Byron genesis {@code k}
     * @param shelleyEpochLength   slots per epoch from Shelley on
     * @param shelleySlotLengthMs  slot length in milliseconds from Shelley on
     * @param shelleySecurityParam Shelley genesis {@code securityParam} (k)
     * @param activeSlotsCoeff     Shelley genesis {@code activeSlotsCoeff} (f)
     * @param eraStartSlots        the first slot of each era the chain has reached, as recorded when its first block
     *                             was seen; an era missing below a recorded one started on the same slot as the next
     *                             recorded era, and Byron starts at slot 0
     */
    public record EraBoundsInput(long byronEpochLength, long byronSlotLengthMs, long byronSecurityParam,
                                 long shelleyEpochLength, long shelleySlotLengthMs, long shelleySecurityParam,
                                 double activeSlotsCoeff, Map<Era, Long> eraStartSlots) {
        public EraBoundsInput {
            eraStartSlots = Map.copyOf(eraStartSlots);
        }
    }

    /**
     * @param in      the genesis values and recorded era starts
     * @param tipSlot slot of the ledger tip, in the latest recorded era, or -1 for an empty chain
     * @return the summaries of Byron up to the tip's era, the last one closed by the safe zone
     * @throws IllegalArgumentException when an era starts before the previous one, off an epoch boundary, or after
     *                                  the tip
     */
    public static List<EraSummary> build(EraBoundsInput in, long tipSlot) {
        Era[] eras = Era.values();
        int current = in.eraStartSlots().keySet().stream().max(Comparator.naturalOrder()).orElse(Era.Byron).ordinal();

        long[] startSlots = new long[current + 1];
        for (int i = current; i > 0; i--) {
            Long recorded = in.eraStartSlots().get(eras[i]);
            startSlots[i] = recorded != null ? recorded : startSlots[i + 1];
        }

        List<EraSummary> summaries = new ArrayList<>(current + 1);
        Bound start = new Bound(BigInteger.ZERO, 0, 0);
        for (int i = 0; i <= current; i++) {
            EraParams params = params(in, eras[i]);
            Bound end = i < current
                    ? upperBound(params, start, epochStartingAt(params, start, startSlots[i + 1]))
                    : upperBound(params, start, firstEpochAtOrAfter(params, start, tipSlot));
            summaries.add(new EraSummary(start, end, params));
            start = end;
        }
        return summaries;
    }

    private static EraParams params(EraBoundsInput in, Era era) {
        if (era == Era.Byron) {
            long safeZone = 2 * in.byronSecurityParam();
            return new EraParams(in.byronEpochLength(), in.byronSlotLengthMs(), OptionalLong.of(safeZone), safeZone);
        }
        long stabilityWindow = NetworkParameters.stabilityWindow(in.shelleySecurityParam(), in.activeSlotsCoeff());
        return new EraParams(in.shelleyEpochLength(), in.shelleySlotLengthMs(), OptionalLong.of(stabilityWindow),
                stabilityWindow);
    }

    /** The epoch the next era starts in: its first slot must be an epoch boundary of this era. */
    private static long epochStartingAt(EraParams params, Bound start, long nextStartSlot) {
        long slots = nextStartSlot - start.slot();
        if (slots < 0 || slots % params.epochSize() != 0) {
            throw new IllegalArgumentException("era starting at slot " + nextStartSlot
                    + " is not on an epoch boundary after slot " + start.slot());
        }
        return start.epoch() + slots / params.epochSize();
    }

    /** {@code slotToEpochBound} after {@code applySafeZone}: the first epoch the next era could start in. */
    private static long firstEpochAtOrAfter(EraParams params, Bound start, long tipSlot) {
        boolean emptyChain = tipSlot == -1 && start.slot() == 0;
        if (tipSlot < start.slot() && !emptyChain) {
            throw new IllegalArgumentException("tip slot " + tipSlot + " is before its era's start " + start.slot());
        }
        long slots = tipSlot + 1 + params.safeZone().orElseThrow() - start.slot();
        return start.epoch() + Math.ceilDiv(slots, params.epochSize());
    }

    /** {@code mkUpperBound}: the bound {@code epoch} epochs of this era after {@code start}. */
    private static Bound upperBound(EraParams params, Bound start, long epoch) {
        long slots = (epoch - start.epoch()) * params.epochSize();
        BigInteger picos = BigInteger.valueOf(slots).multiply(BigInteger.valueOf(params.slotLengthMs()))
                .multiply(PICOS_PER_MS);
        return new Bound(start.time().add(picos), start.slot() + slots, epoch);
    }
}
