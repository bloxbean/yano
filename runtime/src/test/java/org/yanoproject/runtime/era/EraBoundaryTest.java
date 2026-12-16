package org.yanoproject.runtime.era;

import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.LeiosCertificate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.genesis.DijkstraGenesis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.*;

class EraBoundaryTest {
    @Test
    void wireAndLocalStateCoordinatesStayDistinct() {
        assertThat(EraUtil.getEra(7)).isEqualTo(Era.Conway);
        assertThat(EraUtil.getEra(8)).isEqualTo(Era.Dijkstra);
        assertThat(TxBodyType.DIJKSTRA.getValue()).isEqualTo(7);
        assertThat(TxBodyType.DIJKSTRA.getEra().name()).isEqualTo("Dijkstra");
        assertThat(EraUtil.getEra(9)).isNull();
    }

    @Test
    void wrongCallbackCannotHideAnUnsupportedEnvelopeOrRestoredBody() {
        var boundary = new EraBoundary();
        for (String hex : new String[]{"820880", "820980", "d81843820880"}) {
            byte[] bytes = HexFormat.of().parseHex(hex);
            assertThatThrownBy(() -> boundary.checkBody(Era.Conway, Block.builder().build(), bytes, 1))
                    .isInstanceOf(EraBoundary.UnsupportedEra.class);
            var chain = new InMemoryChainState();
            chain.storeBlock(new byte[32], 1L, 1L, bytes);
            assertThatThrownBy(() -> boundary.checkStoredTip(chain)).isInstanceOf(EraBoundary.UnsupportedEra.class);
        }
    }

    @Test
    void effectiveProtocolBlocksFallbackEvenIfPeerSaysConway() {
        var boundary = new EraBoundary();
        boundary.checkEffectiveProtocol(11, 50);
        assertThatThrownBy(() -> boundary.checkEffectiveProtocol(12, 60))
                .isInstanceOf(EraBoundary.UnsupportedEra.class);
        assertThatThrownBy(boundary::requireReady).hasMessageContaining("protocol 12");
        boundary.rollback(60);
        assertThat(boundary.ready()).isFalse();
        boundary.rollback(59);
        assertThat(boundary.ready()).isTrue();
    }

    @Test
    void incompleteCertificateIsReportedAsLocalMissingData() {
        var block = Block.builder().era(Era.Dijkstra).leiosCertificate(new LeiosCertificate("00", "01")).build();
        assertThatThrownBy(() -> new EraBoundary().checkBody(Era.Dijkstra, block, new byte[0], 99))
                .isInstanceOf(EraBoundary.UnsupportedEra.class).hasMessageContaining("Missing certified").hasMessageContaining("99");
    }

    @Test
    void genesisIsOptionalAndExplicitMalformedInputFails(@TempDir Path dir) throws Exception {
        DijkstraGenesis.load(null);
        Path file = dir.resolve("dijkstra.json");
        assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).isInstanceOf(IllegalArgumentException.class);
        Files.writeString(file, """
                {"maxRefScriptSizePerBlock":1048576,"maxRefScriptSizePerTx":204800,
                 "refScriptCostStride":25600,"refScriptCostMultiplier":1.2,"plutusV4CostModel":[1,-2],
                 "refInputsCostPerMultiAssetByte":17,"perasBootstrapRound":null}
                """);
        var genesis = DijkstraGenesis.load(file.toString());
        assertThat(genesis.getRefScriptCostMultiplier().getNumerator()).isEqualTo(6);
        assertThat(genesis.getRefScriptCostMultiplier().getDenominator()).isEqualTo(5);
        assertThat(genesis.getRefInputsCostPerMultiAssetPolicy()).isEqualTo(17);
        assertThat(genesis.getPerasBootstrapRound()).isEmpty();
        assertThat(genesis.getMaxPledgeLeverage()).isNull();
        assertThat(genesis.getCostModels()).containsEntry(3, "[1,-2]");
        Files.writeString(file, Files.readString(file).replace("1,-2", "1,false"));
        assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).hasMessageContaining("V4");
    }

    @Test
    void pinnedGenesisUsesExactNetworkBytes(@TempDir Path dir) throws Exception {
        String hash = "62db904f6b629c4958faf8b322e25a273b2da0a176f351924437af7e9f141f23";
        String live = Path.of(getClass().getResource("/dijkstra/musashi-w49a-genesis.json").toURI()).toString();
        String release = Path.of(getClass().getResource("/dijkstra/w49-release-genesis.json").toURI()).toString();
        var network = DijkstraGenesis.load(live, hash.toUpperCase());
        var reference = DijkstraGenesis.load(release);
        assertThat(network.getMaxRefScriptSizePerEndorserBlock()).isEqualTo(4_000_000L);
        assertThat(reference.getMaxRefScriptSizePerEndorserBlock()).isEqualTo(1_048_576L);
        assertThat(network.getCostModels()).isEqualTo(reference.getCostModels());
        assertThatThrownBy(() -> DijkstraGenesis.load(release, hash)).hasMessageContaining("hash mismatch");
        assertThatThrownBy(() -> DijkstraGenesis.load(null, hash)).hasMessageContaining("requires a genesis file");
        Path changed = Files.writeString(dir.resolve("changed.json"), Files.readString(Path.of(live)) + " ");
        assertThatThrownBy(() -> DijkstraGenesis.load(changed.toString(), hash)).hasMessageContaining("hash mismatch");
        assertThat(DijkstraGenesis.load(null, null)).isNull();
    }
}
