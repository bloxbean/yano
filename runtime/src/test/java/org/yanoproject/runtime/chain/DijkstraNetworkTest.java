package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.config.YaciConfig;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.ledger.rules.view.model.PoolKeys;
import org.yanoproject.p2p.connection.DefaultRelayConnectionManager;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.genesis.ShelleyGenesisParser;
import org.yanoproject.runtime.peer.LeiosRangeSync;
import org.yanoproject.runtime.sync.validation.DijkstraBody;

import supranational.blst.P1_Affine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Cardano Operations Book Dijkstra testnet. This checkpoint is only a BlockFetch anchor. */
class DijkstraNetworkTest {
    private static final String FORK = "060b416fd53c32e94b6e45a2b03dd01dcdc914702cefe8993d4a205f471a476a";
    private static final String START = "b1d8cf9942c9add99869718d0d16d42947fcca079dc2b2dbd1e84535d1e45d5f";
    private static final String END = "df76790cc815a3d072aaa25c42859336a07706208060951c8180782f6161c407";

    private byte[] block(long height) throws Exception {
        return Files.readAllBytes(Path.of(getClass().getResource("/dijkstra/testnet-" + height + ".cbor").toURI()));
    }

    @Test
    void advertisedVersionDoesNotSelectTheLedgerEra() throws Exception {
        var parent = block(64738);
        var conway = BlockSerializer.INSTANCE.deserialize(parent);
        var header = RawBlock.of(parent).rawHeader();
        assertThat(conway.getEra()).isEqualTo(Era.Conway);
        assertThat(header.protocolMajor()).isEqualTo(12);
        assertThat(header.slot() / 86_400).isEqualTo(14);
        var boundary = new EraBoundary();
        boundary.checkBody(Era.Conway, conway, parent, header.slot());
        boundary.checkEffectiveProtocol(11, header.slot());
        assertThat(boundary.ready()).isTrue();

        var first = DijkstraBody.verify(block(64739), FORK);
        var child = first.rawHeader();
        assertThat(child.prevHash().orElseThrow()).isEqualTo(header.hash());
        assertThat(child.blockNumber()).isEqualTo(header.blockNumber() + 1);
        assertThat(child.protocolMajor()).isEqualTo(12);
        assertThat(child.slot() / 86_400).isEqualTo(15);
        assertThat(first.leiosCertificate()).isEmpty();
    }

    @Test
    void publishedGenesisSelectsCurrentRulesWithoutForcingAnEra() {
        var root = Path.of("../app/config/network");
        for (String network : List.of("mainnet", "preprod", "preview")) {
            var upgrade = DijkstraGenesis.read(root.resolve(network + "/dijkstra-genesis.json").toString(),
                    "f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3");
            assertThat(upgrade.dijkstraProfile(164)).isEqualTo(DijkstraProfile.CURRENT);
            assertThat(upgrade.parameters().getProtocolMajorVer()).isNull();
            assertThat(upgrade.parameters().getLeiosCommitteeSize()).isEqualTo(600);
            assertThat(upgrade.parameters().getMinPoolMargin().safeRatio()).isZero();
        }
        var devnet = DijkstraGenesis.load(root.resolve("devnet-dijkstra/dijkstra-genesis.json").toString());
        assertThat(devnet.getMinPoolMargin().safeRatio()).isZero();
        var original = DijkstraGenesis.read(root.resolve("musashi/dijkstra-genesis.json").toString(), null);
        assertThat(original.parameters().getMinPoolMargin().safeRatio()).isEqualByComparingTo("0.015");
        assertThat(original.dijkstraProfile(164)).isEqualTo(DijkstraProfile.W51);
        assertThat(original.dijkstraProfile(2)).isEqualTo(DijkstraProfile.CURRENT);
    }

    @Test
    void registrationProofDependsOnTheOriginalGenesisAndNetwork(@TempDir Path dir) throws Exception {
        var file = Path.of(getClass().getResource("/dijkstra/testnet-genesis.json").toURI());
        var source = DijkstraGenesis.read(file.toString(), null);
        var profile = source.dijkstraProfile(6);
        assertThat(profile).isEqualTo(DijkstraProfile.DIJKSTRA_11_2);
        assertThatThrownBy(() -> source.dijkstraProfile(164)).hasMessageContaining("magic 6");
        var other = Files.writeString(dir.resolve("different.json"), Files.readString(file) + " ");
        assertThatThrownBy(() -> DijkstraGenesis.read(other.toString(), null)).hasMessageContaining("369");
        for (String name : List.of("w49-release-genesis.json", "musashi-w49a-genesis.json")) {
            var genesis = Path.of(getClass().getResource("/dijkstra/" + name).toURI());
            var musashi = DijkstraGenesis.read(genesis.toString(), null);
            assertThat(musashi.dijkstraProfile(164)).isEqualTo(DijkstraProfile.W49);
            assertThat(musashi.dijkstraProfile(6)).isEqualTo(DijkstraProfile.CURRENT);
        }

        var raw = DijkstraBody.verify(block(67479),
                "8b55d6c3f17ec5a949c8feea5763117942b88dfb83f50acb8226856e3eb6dfe1");
        var registration = (PoolRegistration) Certificate.from(raw.tx(0).body(raw.era()).certificates().getFirst());
        var bls = registration.getBlsKey();
        var vk = HexUtil.encodeHexString(bls.getPublicKey());
        var proof = HexUtil.encodeHexString(bls.getProofOfPossession());
        var key = profile.verifyPossession(vk, proof);
        assertThat(new PoolKeys("00".repeat(32), vk, null, null).holdsBls(vk)).isTrue();
        assertThatThrownBy(() -> DijkstraProfile.W49.verifyPossession(vk, proof)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.verifyPossession(vk, "00".repeat(48))).isInstanceOf(IllegalArgumentException.class);

        // Re-encoding the valid historical signature must not make it a W49 proof.
        var expanded = HexUtil.encodeHexString(new P1_Affine(bls.getProofOfPossession()).serialize());
        assertThatThrownBy(() -> DijkstraProfile.W49.verifyPossession(HexUtil.encodeHexString(key.serialize()), expanded))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("proof of possession");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "YANO_DIJKSTRA_TESTNET", matches = ".+")
    void followsOrdinaryBlocksWithTheSameOfferAsMusashi(@TempDir Path directory) throws Exception {
        var config = Path.of(System.getenv("YANO_DIJKSTRA_TESTNET"));
        var genesis = ShelleyGenesisParser.parse(config.resolve("shelley-genesis.json").toFile());
        assertThat(genesis.networkMagic()).isEqualTo(6);
        var upgrade = DijkstraGenesis.load(config.resolve("dijkstra-genesis.json").toString(),
                "ad58e282eff1f48c241faf6319f88ed54843821627a6be69470f05d7904e4601");
        assertThat(upgrade.getProtocolMajorVer()).isNull();
        var relay = new PeerEndpoint("dijkstra-node.play.dev.cardano.org", 3001, genesis.networkMagic());
        var manager = new DefaultRelayConnectionManager(10, 5, LoggerFactory.getLogger(getClass()));
        var factory = manager.wrapPeerClientFactory(DefaultPeerClientFactory.supervisedLeios());
        var bytes = block(246059);
        var seed = DijkstraBody.verify(bytes, START);
        var anchor = seed.rawHeader();
        try (var db = new DirectRocksDBChainState(directory.toString())) {
            db.forceStoreBlockHeader(anchor.hash(), anchor.blockNumber(), anchor.slot(), seed.header().bytes());
            db.forceStoreBlock(anchor.hash(), anchor.blockNumber(), anchor.slot(), bytes);
            LeiosRangeSync.fetch(db, 246070, List.of(relay), factory, Duration.ofMinutes(2));
        }
        assertThat(manager.snapshot().outboundConnectionCount()).isZero();
        try (var db = new DirectRocksDBChainState(directory.toString())) {
            var previous = anchor;
            for (long number = 246060; number <= 246070; number++) {
                var block = RawBlock.of(db.getBlockByNumber(number));
                var header = DijkstraBody.read(block).verifiedHeader();
                assertThat(header.blockNumber()).isEqualTo(number);
                assertThat(header.prevHash().orElseThrow()).isEqualTo(previous.hash());
                assertThat(block.leiosCertificate()).isEmpty();
                assertThat(db.companion(header.hash())).isNull();
                previous = header;
            }
            assertThat(HexUtil.encodeHexString(previous.hash())).isEqualTo(END);
        }
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.MINUTES)
    @EnabledIfEnvironmentVariable(named = "YANO_DIJKSTRA_HISTORY", matches = ".+")
    void replayTestnet(@TempDir Path temp) throws Exception {
        var root = Path.of(System.getenv("YANO_DIJKSTRA_HISTORY"));
        var history = root.resolve("db");
        var path = root.resolve("dijkstra-genesis.json");
        var digest = "ad58e282eff1f48c241faf6319f88ed54843821627a6be69470f05d7904e4601";
        var tip = "34b13040cedf6583bd690aa0cb16d4a9e916fd54987227ecf2eb07cd1b3e520f";
        var previous = YaciConfig.INSTANCE.isReturnTxBodyCbor();
        YaciConfig.INSTANCE.setReturnTxBodyCbor(true);
        try (var node = new MusashiForkTest.Node(temp, root, path, digest)) {
            boolean complete = MusashiHistoryTest.readImmutable(history, (bytes, hash, slot) -> {
                var header = RawBlock.of(bytes).rawHeader();
                assertThat(header.hash()).isEqualTo(hash);
                assertThat(header.slot()).isEqualTo(slot);
                replay(node, bytes);
                return header.blockNumber() == 246136;
            });
            if (!complete) {
                var parent = RawBlock.of(node.chain.getBlock(node.chain.getTip().getBlockHash())).rawHeader();
                for (var bytes : MusashiHistoryTest.readTail(history, parent, tip)) replay(node, bytes);
            }
            assertThat(node.epoch).isEqualTo(61);
            assertThat(node.transactions).isEqualTo(1063);
            assertThat(node.chain.getEraStartSlot(Era.Dijkstra.getValue())).hasValue(1_296_023L);
            node.checkEpochEnd(tip, 8_556_000_000L, 0, 493_739_090_452_820L, 14_505_381_031_442_825L);
            node.checkAccounts(528, "99dc70af85ac9154b87ea745c73bd0b847a6f649269999cf12becbbf19bcaaa1");
            MusashiUtxoReplay.compare(node.utxo, 246136, 11129,
                    "c517f5a61132cdff37898874b91f78110003a826f7b24ee1b1a28a86d85c6a25");
        } finally {
            YaciConfig.INSTANCE.setReturnTxBodyCbor(previous);
        }
    }

    private void replay(MusashiForkTest.Node node, byte[] bytes) throws Exception {
        var block = RawBlock.of(bytes);
        var header = block.rawHeader();
        if (block.era() == com.bloxbean.cardano.client.spec.Era.Conway) {
            node.visit(bytes, header.hash(), header.slot());
            assertThat(node.accounts.getParamTracker().getProtocolMajor(node.epoch)).isEqualTo(11);
            return;
        }
        assertThat(block.era()).isEqualTo(com.bloxbean.cardano.client.spec.Era.Dijkstra);
        assertThat(block.leiosCertificate()).isEmpty();
        if (node.chain.getEraStartSlot(Era.Dijkstra.getValue()).isEmpty()) {
            assertThat(HexUtil.encodeHexString(header.hash())).isEqualTo(FORK);
        }
        node.transactions += node.applyDijkstra(bytes, null);
    }
}
