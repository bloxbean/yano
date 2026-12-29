package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.yanoproject.runtime.genesis.DijkstraGenesis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

final class W49Release {
    private W49Release() {}

    static ProtocolParamUpdate genesis() throws Exception {
        var file = Path.of(W49Release.class.getResource("/dijkstra/w49-release-genesis.json").toURI());
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
                .isEqualTo("2418ce76a7262d60029cecf5bc7613b854dd1f52dec3968b88cf6c22797f2a89");
        return DijkstraGenesis.load(file.toString());
    }
}
