package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.util.BlsProof;
import org.yanoproject.ledger.rules.view.model.PoolKeys;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import org.yanoproject.runtime.sync.validation.DijkstraBody;

import supranational.blst.P1_Affine;
import supranational.blst.P2_Affine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Cardano Operations Book Dijkstra testnet. This checkpoint is only a BlockFetch anchor. */
class DijkstraNetworkTest {
    private static final String FORK = "060b416fd53c32e94b6e45a2b03dd01dcdc914702cefe8993d4a205f471a476a";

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
            var upgrade = DijkstraGenesis.load(root.resolve(network + "/dijkstra-genesis.json").toString(),
                    "f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3");
            assertThat(upgrade.getProtocolMajorVer()).isNull();
            assertThat(upgrade.getLeiosCommitteeSize()).isEqualTo(600);
            assertThat(upgrade.getMinPoolMargin().safeRatio()).isZero();
        }
        var devnet = DijkstraGenesis.load(root.resolve("devnet-dijkstra/dijkstra-genesis.json").toString());
        assertThat(devnet.getMinPoolMargin().safeRatio()).isZero();
    }

    @Test
    void rejectsObsoleteGenesisAndCompressedPoolRegistration() throws Exception {
        var file = Path.of(getClass().getResource("/dijkstra/testnet-genesis.json").toURI());
        assertThatThrownBy(() -> DijkstraGenesis.load(file.toString())).hasMessageContaining("369");

        var raw = DijkstraBody.verify(block(67479),
                "8b55d6c3f17ec5a949c8feea5763117942b88dfb83f50acb8226856e3eb6dfe1");
        var registration = (PoolRegistration) Certificate.from(raw.tx(0).body(raw.era()).certificates().getFirst());
        var bls = registration.getBlsKey();
        var vk = HexUtil.encodeHexString(bls.getPublicKey());
        var proof = HexUtil.encodeHexString(bls.getProofOfPossession());
        assertThatThrownBy(() -> new PoolKeys("00".repeat(32), vk, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BlsProof.verifyPossession(vk, proof))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("key length");

        // Expanding the historical encoding cannot change the registration's proof domain.
        var key = new P2_Affine(bls.getPublicKey());
        var expanded = HexUtil.encodeHexString(new P1_Affine(bls.getProofOfPossession()).serialize());
        assertThatThrownBy(() -> BlsProof.verifyPossession(HexUtil.encodeHexString(key.serialize()), expanded))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("proof of possession");
    }
}
