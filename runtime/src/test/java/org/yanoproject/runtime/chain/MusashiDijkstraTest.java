package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.runtime.chain.MusashiLedgerReplay.Cost;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class MusashiDijkstraTest {
    private record Mint(int language, String cborHex, Cost expected) {}
    private record Costs(List<Cost> historical, List<Mint> mint) {}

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
                // Seven V3 payload lengths decoded independently from read-31368.cbor.
                assertThat(applied.referenceScriptBytes()).isEqualTo(2228 + 3380 + 3128 + 4673 + 3259 + 6305 + 3255);
                var limits = ProtocolParamUpdate.builder().maxRefScriptSizePerEndorserBlock(30_000L).build();
                assertThat(EndorserLimits.addReferenceScripts(3_772, applied, limits)).isEqualTo(30_000);
                assertThatThrownBy(() -> EndorserLimits.addReferenceScripts(3_773, applied, limits))
                        .hasMessageContaining("EbRefScriptsSizeTooBig");
                assertThatThrownBy(() -> EndorserLimits.addReferenceScripts(0, applied, ProtocolParamUpdate.builder().build()))
                        .isInstanceOf(IllegalStateException.class);
                var reference = LeiosVoteFixture.checked("costs-31368.json",
                        "ae0989410e9dde4d5d0f544e5993872352fdd0b34b094c7c052ead742e90d2a7");
                var costs = new ObjectMapper().readValue(reference.toFile(), Costs.class);
                // The CLI omits redeemer indices and can list the same script more than once.
                assertThat(ledger.lastCosts()).containsExactlyInAnyOrderElementsOf(costs.historical());
                assertThat(costs.mint()).extracting(Mint::language).containsExactly(1, 2, 3, 4);
                for (var mint : costs.mint()) {
                    assertThat(ledger.mintCost(mint.language(), hex.parseHex(mint.cborHex()))).isEqualTo(mint.expected());
                }

                // The validity flag is outside the signed body. A successful script set cannot claim collateral.
                var invalid = bytes.clone();
                assertThat(invalid[invalid.length - 1]).isEqualTo((byte) 0xf5);
                invalid[invalid.length - 1] = (byte) 0xf4;
                var mismatch = ledger.assess(invalid, point.getSlot(), point.getSlot() + 1);
                assertThat(mismatch).isInstanceOf(DijkstraChecks.Rejected.class);
                assertThat(((DijkstraChecks.Rejected) mismatch).failure().qualifiedName())
                        .isEqualTo("UTXOS.ValidationTagMismatch");
            } else {
                assertThat(result).isInstanceOf(DijkstraChecks.Rejected.class);
                assertThat(((DijkstraChecks.Rejected) result).failure().constructor()).isEqualTo(LedgerFailure.ERA_NOT_SUPPORTED);
                ledger.checkExecutions(0, 0);
            }
        }
    }
}
