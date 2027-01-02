package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EraStartsTest {
    private static final long MAINNET = 764824073;
    private static final long PREPROD = 1;
    private static final long PREVIEW = 2;
    private static final long DEVNET = 42;

    @Test
    void snapshotBootstrappedMainnetTakesTheUnrecordedStartsFromTheNetwork() {
        Map<Era, Long> starts = EraStarts.resolve(MAINNET, Map.of(Era.Conway, 133660800L), 150_000_000L, 432_000);

        assertThat(starts).containsExactlyInAnyOrderEntriesOf(Map.of(
                Era.Byron, 0L, Era.Shelley, 4492800L, Era.Allegra, 16588800L, Era.Mary, 23068800L,
                Era.Alonzo, 39916800L, Era.Babbage, 72316800L, Era.Conway, 133660800L));
    }

    @Test
    void aKnownNetworksConstantsWinOverAWrongRecordedStart() {
        // a node bootstrapped mid-Conway records the first block it stored as Conway's start
        Map<Era, Long> starts = EraStarts.resolve(PREPROD, Map.of(Era.Conway, 70_000_123L), 70_000_200L, 432_000);

        assertThat(starts).containsExactlyInAnyOrderEntriesOf(Map.of(
                Era.Byron, 0L, Era.Shelley, 86400L, Era.Allegra, 518400L, Era.Mary, 950400L,
                Era.Alonzo, 1382400L, Era.Babbage, 3542400L, Era.Conway, 68774400L));
    }

    /* cardano-node 12.0.1 on preview ends Conway at slot 131760000, epoch 1525; a fork's first block comes later. */
    @Test
    void dijkstraStartsAtTheBoundaryBeforeItsFirstBlock() {
        Map<Era, Long> starts = EraStarts.resolve(PREVIEW,
                Map.of(Era.Conway, 55_814_400L, Era.Dijkstra, 131_760_023L), 131_901_643L, 86_400);

        assertThat(starts).containsEntry(Era.Conway, 55_814_400L).containsEntry(Era.Dijkstra, 131_760_000L);
    }

    @Test
    void devnetStartingInConwayHasZeroLengthEarlierEras() {
        Map<Era, Long> starts = EraStarts.resolve(DEVNET, Map.of(Era.Conway, 0L), 500, 432);

        assertThat(starts).hasSize(7).allSatisfy((era, start) -> assertThat(start).isZero());
    }

    @Test
    void anUnknownNetworksUnrecordedStartBetweenDifferentSlotsIsAnError() {
        assertThatThrownBy(() -> EraStarts.resolve(DEVNET, Map.of(Era.Shelley, 0L, Era.Conway, 4320L), 5000, 432))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("start of Babbage is not recorded");
    }

    @Test
    void aChainWithBlocksButNoRecordedEraIsAnError() {
        assertThat(EraStarts.resolve(DEVNET, Map.of(), -1, 432)).isEqualTo(Map.of(Era.Byron, 0L));
        assertThatThrownBy(() -> EraStarts.resolve(DEVNET, Map.of(), 10, 432))
                .isInstanceOf(IllegalStateException.class);
    }
}
