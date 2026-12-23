package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.api.events.RollbackEvent;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.runtime.sync.validation.BodyValidationException;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectDijkstraTest {
    @TempDir Path dir;

    private Path root() throws Exception {
        return Path.of(getClass().getResource("/dijkstra/w51").toURI());
    }

    private MusashiForkTest.Node open() throws Exception {
        return new MusashiForkTest.Node(dir, root(), root().resolve("dijkstra-genesis.json"),
                "9b64ab35e5d86db3b367cb30e95fa8833f9392dd3eecd3039da07d8d3e247b7e");
    }

    @Test
    void directGenesisSurvivesRestartAndAcceptsCheckedSuccessor() throws Exception {
        try (var node = open()) {
            assertThat(node.applyDijkstra(Files.readAllBytes(root().resolve("w51-0.cbor")), null)).isZero();
            assertThat(node.chain.getTip().getSlot()).isOne();
            assertThat(node.chain.getEraStartSlot(Era.Dijkstra.getValue())).hasValue(0);
            assertThat(node.accounts.dijkstraProfile()).isEqualTo(DijkstraProfile.CURRENT);
            var params = node.accounts.getParamTracker().getResolvedParams(0);
            assertThat(params.getProtocolMajorVer()).isEqualTo(12);
            assertThat(params.getMaxEndorserBlockTxsSize().longValue()).isEqualTo(2_600_000);
            assertThat(node.accounts.leiosStakeForVotingEpoch(0)).isNotNull();
            assertThat(node.accounts.leiosStakeForVotingEpoch(1)).isNotNull();
        }
        try (var node = open()) {
            assertThat(node.chain.getTip().getBlockNumber()).isZero();
            assertThat(node.chain.getFirstNonByronEraStartSlot()).hasValue(0);
            assertThat(node.applyDijkstra(Files.readAllBytes(root().resolve("w51-1.cbor")), null)).isZero();
            assertThat(node.chain.getTip().getBlockNumber()).isOne();
        }
    }

    @Test
    void producerSelectsOnlyCheckedSuccessors() throws Exception {
        try (var node = open()) {
            byte[] first = Files.readAllBytes(root().resolve("w51-0.cbor"));
            byte[] next = Files.readAllBytes(root().resolve("w51-1.cbor"));
            byte[] hash = RawBlock.of(next).rawHeader().hash();
            node.applyDijkstra(first, null);
            var ledger = node.dijkstraLedger();
            assertThat(ledger.canExtendDijkstra(0)).isTrue();
            var gate = node.chain.canonicalStateGate();
            assertThatThrownBy(() -> ledger.commitDevnetBlock(next, hash))
                    .hasMessageContaining("canonical write");
            gate.runWrite(() -> {
                assertThatThrownBy(() -> ledger.commitDevnetBlock(next, new byte[32]))
                        .isInstanceOf(BodyValidationException.class).hasMessageContaining("header hash mismatch");
                assertThat(node.chain.getBlockHeaderByNumber(1L)).isNull();
                assertThat(node.chain.getTip().getBlockNumber()).isZero();
                assertThat(node.utxo.getLastAppliedBlock()).isZero();
                assertThat(ledger.commitDevnetBlock(next, hash)).isNotNull();
            });
            assertThat(node.chain.getHeaderTip().getBlockHash()).isEqualTo(hash);
            assertThat(node.chain.getTip().getBlockHash()).isEqualTo(hash);
            assertThat(node.utxo.getLastAppliedBlock()).isOne();
        }
        try (var node = open()) {
            assertThat(node.chain.getTip().getBlockNumber()).isOne();
        }
    }

    @Test
    void rollbackToOriginReplaysBlockZero() throws Exception {
        try (var node = open()) {
            var first = Files.readAllBytes(root().resolve("w51-0.cbor"));
            node.applyDijkstra(first, null);
            node.chain.canonicalStateGate().runWrite(() -> {
                node.chain.rollbackToOrigin();
                node.publish(new RollbackEvent(Point.ORIGIN, true), 0, 0, "");
            });
            assertThat(node.chain.getTip()).isNull();
            assertThat(node.chain.getEraStartSlot(Era.Dijkstra.getValue())).isEmpty();
            assertThat(node.dijkstraLedger().canExtendDijkstra(0)).isFalse();
            node.applyDijkstra(first, null);
            assertThat(node.utxo.isPointerIndexReadyAtCurrentCoordinate()).isTrue();
            node.applyDijkstra(Files.readAllBytes(root().resolve("w51-1.cbor")), null);
        }
    }

    @Test
    void dijkstraGenesisFileAloneCannotSelectDirectStart() throws Exception {
        var config = dir.resolve("config");
        Files.createDirectory(config);
        for (String era : new String[]{"shelley", "alonzo", "conway"}) {
            String file = era + "-genesis.json";
            var json = Files.readString(root().resolve(file));
            if (era.equals("shelley")) json = json.replace("\"major\": 12", "\"major\": 11");
            Files.writeString(config.resolve(file), json);
        }
        try (var node = new MusashiForkTest.Node(dir.resolve("db"), config, root().resolve("dijkstra-genesis.json"), null)) {
            var first = Files.readAllBytes(root().resolve("w51-0.cbor"));
            assertThatThrownBy(() -> node.applyDijkstra(first, null)).hasStackTraceContaining("requires PV12 genesis");
            assertThat(node.chain.getTip()).isNull();
        }
    }

    @Test
    void requiresParentlessBlockZero() throws Exception {
        try (var node = open()) {
            var successor = Files.readAllBytes(root().resolve("w51-1.cbor"));
            assertThatThrownBy(() -> node.applyDijkstra(successor, null))
                    .hasStackTraceContaining("Expected selected empty Dijkstra genesis block");
            assertThat(node.chain.getTip()).isNull();
            assertThat(node.chain.getEraStartSlot(Era.Dijkstra.getValue())).isEmpty();
        }
    }
}
