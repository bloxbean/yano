package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PendingOpCertCountersTest {
    private final InMemoryChainState chain = new InMemoryChainState();
    private final PendingOpCertCounters counters = new PendingOpCertCounters(chain);

    @Test
    void rotationIsVisibleBeforeBlockFetchAndRemovedOnRollback() throws Exception {
        // Preprod 2719478 carries 284 while the applied counter is still 282.
        // The most recent 283 on that branch was issued in block 2719023.
        var first = stored(2719022);
        var rotation = stored(2719023);
        String issuer = LedgerStateHeaderValidationLedgerViewProvider.poolHash(rotation.issuerVkey());
        chain.storeBlock(first.prevHash().orElseThrow(), 2719021L, first.slot() - 1, new byte[0]);
        assertThat(counters.forParent(2719024, rotation.hash(), 169, issuer)).isEqualTo(283L);
        var other = stored(2719024);
        assertThat(counters.forParent(2719025, other.hash(), 169, issuer)).isEqualTo(283L);
        assertThat(counters.forParent(2719025, new byte[32], 169, issuer)).isNull();
        chain.rollbackTo(first.slot());
        assertThat(counters.forParent(2719023, first.hash(), 169, issuer)).isNull();
        chain.storeBlock(first.hash(), first.blockNumber(), first.slot(), new byte[0]);
        assertThat(counters.forParent(2719023, first.hash(), 169, issuer)).isNull();
    }

    private RawHeader stored(int number) throws IOException {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/resources/praos/preprod-" + number + ".cbor"));
        var header = ShelleyHeaderView.read(bytes);
        chain.storeBlockHeader(header.hash(), header.blockNumber(), header.slot(), bytes);
        return header;
    }
}
