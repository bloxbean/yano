package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.util.LeiosBls;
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
    void registrationProofDependsOnTheOriginalGenesisAndNetwork(@TempDir Path dir) throws Exception {
        var file = Path.of(getClass().getResource("/dijkstra/testnet-genesis.json").toURI());
        var source = DijkstraGenesis.read(file.toString(), null);
        var profile = source.registrationBls(6);
        assertThat(profile).isEqualTo(LeiosBls.DIJKSTRA_11_2);
        assertThat(source.registrationBls(164)).isEqualTo(LeiosBls.W49);
        var other = Files.writeString(dir.resolve("different.json"), Files.readString(file) + " ");
        assertThat(DijkstraGenesis.read(other.toString(), null).registrationBls(6)).isEqualTo(LeiosBls.W49);

        var raw = DijkstraBody.verify(block(67479),
                "8b55d6c3f17ec5a949c8feea5763117942b88dfb83f50acb8226856e3eb6dfe1");
        var registration = (PoolRegistration) Certificate.from(raw.tx(0).body(raw.era()).certificates().getFirst());
        var bls = registration.getBlsKey();
        var vk = HexUtil.encodeHexString(bls.getPublicKey());
        var proof = HexUtil.encodeHexString(bls.getProofOfPossession());
        var key = profile.verifyPossession(vk, proof);
        assertThat(new PoolKeys("00".repeat(32), vk, null, null).holdsBls(vk)).isTrue();
        assertThatThrownBy(() -> LeiosBls.W49.verifyPossession(vk, proof)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> profile.verifyPossession(vk, "00".repeat(48))).isInstanceOf(IllegalArgumentException.class);

        // Re-encoding the valid historical signature must not make it a W49 proof.
        var expanded = HexUtil.encodeHexString(new P1_Affine(bls.getProofOfPossession()).serialize());
        assertThatThrownBy(() -> LeiosBls.W49.verifyPossession(HexUtil.encodeHexString(key.serialize()), expanded))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("proof of possession");
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.localYaci", matches = "true")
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
}
