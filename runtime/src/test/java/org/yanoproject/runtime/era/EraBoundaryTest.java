package org.yanoproject.runtime.era;

import com.bloxbean.cardano.yaci.core.common.EraUtil;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.LeiosCertificate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
        var mapper = new ObjectMapper();
        var root = (ObjectNode) mapper.readTree(getClass().getResource("/dijkstra/w49-release-genesis.json"));
        root.put("refInputsCostPerMultiAssetByte", 17);
        root.remove("maxPledgeLeverage");
        mapper.writeValue(file.toFile(), root);
        var genesis = DijkstraGenesis.load(file.toString());
        assertThat(genesis.getRefScriptCostMultiplier().getNumerator()).isEqualTo(6);
        assertThat(genesis.getRefScriptCostMultiplier().getDenominator()).isEqualTo(5);
        assertThat(genesis.getRefInputsCostPerMultiAssetPolicy()).isEqualTo(17);
        assertThat(genesis.getPerasBootstrapRound()).isEmpty();
        assertThat(genesis.getMaxPledgeLeverage()).isEmpty();
        assertThat(genesis.getCostModels()).containsEntry(3, root.get("plutusV4CostModel").toString());
        for (String key : new String[]{"plutusV4CostModel", "refInputsCostPerMultiAssetByte",
                "maxEndorserBlockExecutionUnits", "minPoolMargin", "perasBootstrapRound"}) {
            var missing = root.deepCopy();
            missing.remove(key);
            mapper.writeValue(file.toFile(), missing);
            assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).as(key)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var old = root.deepCopy();
        old.set("refInputsCostPerMultiAssetPolicy", old.remove("refInputsCostPerMultiAssetByte"));
        mapper.writeValue(file.toFile(), old);
        assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).hasMessageContaining("MultiAssetByte");
        for (int size : new int[]{368, 370}) {
            var wrong = root.deepCopy();
            var costs = wrong.putArray("plutusV4CostModel");
            for (int i = 0; i < size; i++) costs.add(1);
            mapper.writeValue(file.toFile(), wrong);
            assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).hasMessageContaining("369");
        }
        var costs = root.withArray("plutusV4CostModel");
        costs.remove(0);
        costs.add(false);
        mapper.writeValue(file.toFile(), root);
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
