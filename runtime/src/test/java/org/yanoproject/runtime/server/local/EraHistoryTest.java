package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.N2CVersionData;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2CVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.InterpreterQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.Bound;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary.EraParams;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.runtime.server.local.EraHistory.EraBoundsInput;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EraHistoryTest {
    /*
     * Golden transcript node-11.0.1-preview, conn 5: cardano-node 11.0.1's MsgResult to GetInterpreter, acquired at
     * the volatile tip. Conn 3 read that tip with GetChainPoint 0.27 s earlier as slot 131186031, and the next block
     * (slot 131186033) arrived on conn 1 only after conn 5 was answered.
     */
    private static final String GOLDEN_INTERPRETER = "82049f838300000083000000841910e0194e2083001903608100190360838300"
            + "000083000000841a000151801903e883001965408100196540838300000083000000841a000151801903e88300196540810019"
            + "6540838300000083000000841a000151801903e8830019654081001965408383000000831b0398dd06d5c800001a0003f48003"
            + "841a000151801903e88300196540810019654083831b0398dd06d5c800001a0003f4800383c249030694951527900000"
            + "1a0353a900190286841a000151801903e8830019654081001965408383c2490306949515279000001a0353a90019028683c2"
            + "49071d57d3da29e800001a07d296801905ef841a000151801903e883001965408100196540ff";
    private static final long GOLDEN_TIP_SLOT = 131_186_031L;

    /** Preview's genesis: Byron k 432, 4320-slot epochs of 20 s; Shelley k 432, f 0.05, 86400-slot epochs of 1 s. */
    private static EraBoundsInput preview(Map<Era, Long> eraStartSlots) {
        return new EraBoundsInput(4320, 20_000, 432, 86_400, 1_000, 432, 0.05, eraStartSlots);
    }

    private static final EraParams PREVIEW_BYRON = new EraParams(4320, 20_000, OptionalLong.of(864), 864);
    private static final EraParams PREVIEW_SHELLEY = new EraParams(86_400, 1_000, OptionalLong.of(25_920), 25_920);

    private static Bound bound(String picos, long slot, long epoch) {
        return new Bound(new BigInteger(picos), slot, epoch);
    }

    @Test
    void matchesPreviewGolden() {
        Bound genesis = bound("0", 0, 0);
        Bound babbage = bound("259200000000000000", 259_200, 3);
        Bound conway = bound("55814400000000000000", 55_814_400, 646);
        List<EraSummary> expected = List.of(
                new EraSummary(genesis, genesis, PREVIEW_BYRON),
                new EraSummary(genesis, genesis, PREVIEW_SHELLEY),
                new EraSummary(genesis, genesis, PREVIEW_SHELLEY),
                new EraSummary(genesis, genesis, PREVIEW_SHELLEY),
                new EraSummary(genesis, babbage, PREVIEW_SHELLEY),
                new EraSummary(babbage, conway, PREVIEW_SHELLEY),
                new EraSummary(conway, bound("131241600000000000000", 131_241_600, 1519), PREVIEW_SHELLEY));
        assertThat(decodeGolden()).isEqualTo(expected);

        // Yano records an era's start slot when it sees the era's first block: preview's first block is Alonzo's.
        Map<Era, Long> seen = Map.of(Era.Alonzo, 0L, Era.Babbage, 259_200L, Era.Conway, 55_814_400L);

        assertThat(EraHistory.build(preview(seen), GOLDEN_TIP_SLOT)).isEqualTo(expected);
    }

    /*
     * Before the first Shelley block the summary is Byron alone, open at the first epoch boundary at or after
     * tip + 1 + 2k. Tip 3456: 3457 + 864 = 4321 is one slot into epoch 1, so the era can end no earlier than epoch 2.
     */
    @Test
    void byronOnlyChain() {
        Bound genesis = bound("0", 0, 0);
        EraSummary byron = new EraSummary(genesis, bound("172800000000000000", 8640, 2), PREVIEW_BYRON);

        assertThat(EraHistory.build(preview(Map.of()), 3456)).containsExactly(byron);
        assertThat(EraHistory.build(preview(Map.of(Era.Byron, 0L)), 3456)).containsExactly(byron);
    }

    /* An empty chain's tip is slot -1: the safe zone counts from slot 0, so Byron can end no earlier than epoch 1. */
    @Test
    void emptyChainIsByronBoundedBySafeZoneFromSlotZero() {
        EraSummary byron = new EraSummary(bound("0", 0, 0), bound("86400000000000000", 4320, 1), PREVIEW_BYRON);

        assertThat(EraHistory.build(preview(Map.of(Era.Byron, 0L)), -1)).containsExactly(byron);
    }

    @Test
    void rejectsAnEmptyChainInAnEraThatStartsLater() {
        assertThatThrownBy(() -> EraHistory.build(preview(Map.of(Era.Shelley, 4320L)), -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("before its era's start 4320");
    }

    /* Mainnet's Byron era: 208 epochs of 21600 slots of 20 s, then Shelley at slot 4492800. */
    @Test
    void byronHistoryEndsAtTheFirstShelleySlot() {
        EraBoundsInput mainnet = new EraBoundsInput(21_600, 20_000, 2160, 432_000, 1_000, 2160, 0.05,
                Map.of(Era.Shelley, 4_492_800L));
        Bound shelley = bound("89856000000000000000", 4_492_800, 208);

        List<EraSummary> eras = EraHistory.build(mainnet, 4_492_800);

        assertThat(eras).hasSize(2);
        assertThat(eras.get(0)).isEqualTo(new EraSummary(bound("0", 0, 0), shelley,
                new EraParams(21_600, 20_000, OptionalLong.of(4320), 4320)));
        assertThat(eras.get(1)).isEqualTo(new EraSummary(shelley, bound("90288000000000000000", 4_924_800, 209),
                new EraParams(432_000, 1_000, OptionalLong.of(129_600), 129_600)));
    }

    @Test
    void rejectsAnEraStartOffAnEpochBoundary() {
        assertThatThrownBy(() -> EraHistory.build(preview(Map.of(Era.Babbage, 259_201L)), 300_000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("259201");
    }

    private static List<EraSummary> decodeGolden() {
        AcceptVersion v23 = new AcceptVersion(N2CVersionTableConstant.PROTOCOL_V23, new N2CVersionData(2L, false));
        return new InterpreterQuery()
                .deserializeResult(v23, CborSerializationUtil.deserialize(HexUtil.decodeHexString(GOLDEN_INTERPRETER)))
                .eras();
    }
}
