package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

final class MusashiDijkstraTest {
    @Test
    void checksHistoricalSpendAndRewardScriptsAgainstImmutableInputs(@TempDir Path dir) throws Exception {
        var path = LeiosVoteFixture.checked("tx-32189ae4.cbor",
                "8f2a5f06be3b30611438b415f21581487f2ba7321021d494d210a49d384382cd");
        byte[] bytes = Files.readAllBytes(path);
        var hex = HexFormat.of();
        assertThat(hex.formatHex(RawTx.of(bytes).txId()))
                .isEqualTo("724522b248dc1f24857e2a02bd3290ce2b34a256d063b81abfc470d19c9fa33e");
        assertThat(hex.formatHex(Blake2bUtil.blake2bHash256(bytes)))
                .isEqualTo("32189ae45a227982e22bcd391e4319d5d1427ed2d632642d1316537ff93a42c4");
        try (var db = new DirectRocksDBChainState(dir.toString()); var store = MusashiUtxoReplay.open(db)) {
            var point = MusashiUtxoReplay.START;
            store.injectBootstrapUtxos(MusashiUtxoReplay.inputs(), MusashiUtxoReplay.FIRST, point.getSlot(), point.getHash());
            var ledger = new MusashiLedgerReplay(store);
            var result = ledger.assess(bytes, point.getSlot(), point.getSlot() + 1);
            if (Boolean.getBoolean("yano.qualifyJulcDijkstra")) {
                assertThat(result).isInstanceOf(DijkstraChecks.Applied.class);
                var applied = (DijkstraChecks.Applied) result;
                assertThat(applied.fee()).isEqualTo(2_208_159);
                assertThat(applied.effects().consumed()).hasSize(11);
                ledger.checkExecutions(1, 17);
            } else {
                assertThat(result).isInstanceOf(DijkstraChecks.Rejected.class);
                assertThat(((DijkstraChecks.Rejected) result).failure().constructor()).isEqualTo(LedgerFailure.ERA_NOT_SUPPORTED);
                ledger.checkExecutions(0, 0);
            }
        }
    }
}
