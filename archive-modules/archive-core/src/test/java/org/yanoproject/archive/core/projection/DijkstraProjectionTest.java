package org.yanoproject.archive.core.projection;

import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Datum;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.archive.ConsumedOutputAddresses;
import org.yanoproject.api.archive.PointerCredentialSource;
import org.yanoproject.api.chain.BlockTransactions;
import org.yanoproject.archive.core.address.AddressKeyCodec;
import org.yanoproject.archive.core.dataset.BlockSourceContext;
import org.yanoproject.archive.core.source.YaciBlockArchiveDecoder;
import org.yanoproject.archive.core.source.YaciUtxoHistoryDecoder;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DijkstraProjectionTest {
    @Test
    void allProjectionsUseChildHashesAndOneOrderWithParentScopedInvalidity() {
        String reward = "e0" + "22".repeat(28);
        String childHash = "ab".repeat(32);
        var output = TransactionOutput.builder().address("60" + "33".repeat(28))
                .amounts(List.of(Amount.builder().unit("lovelace").quantity(BigInteger.TEN).build())).build();
        var child = TransactionBody.builder().txHash(childHash).outputs(List.of(output))
                .withdrawals(Map.of(reward, BigInteger.ONE)).directDeposits(Map.of(reward, BigInteger.TWO)).build();
        var witnesses = Witnesses.builder().datums(List.of(Datum.builder()
                .hash("55".repeat(32)).cbor("d87980").build())).build();
        var sub = SubTransaction.builder().body(child).witnesses(witnesses).build();
        var parent = TransactionBody.builder().txHash("cd".repeat(32)).fee(BigInteger.TEN)
                .subTransactions(List.of(sub)).outputs(List.of(output)).build();
        var invalid = TransactionBody.builder().txHash("ef".repeat(32)).fee(BigInteger.TEN)
                .totalCollateral(BigInteger.ONE).subTransactions(List.of(sub)).collateralReturn(output).build();
        var block = Block.builder().era(Era.Dijkstra).header(BlockHeader.builder()
                        .headerBody(HeaderBody.builder().slot(10).blockNumber(5).build()).build())
                .transactionBodies(List.of(parent, invalid)).invalidTransactions(List.of(1)).build();
        var context = new BlockSourceContext<>(5, 10, 1, Instant.EPOCH, new byte[32], new byte[32], block);
        var childLocation = BlockTransactions.find(block, childHash).orElseThrow();
        assertThat(childLocation.parentIndex()).isZero();
        assertThat(childLocation.subIndex()).isZero();
        assertThat(childLocation.parent()).isSameAs(parent);
        var facts = new YaciBlockArchiveDecoder(slot -> 1, slot -> slot).project(context).block();
        var locations = ProjectionFactCodec.decodeTransactions(ProjectionFactCodec.encodeTransactions(facts.transactions()));
        assertThat(locations).extracting(t -> t.txIndex()).containsExactly(0, 1, 2);
        assertThat(locations).extracting(t -> t.valid()).containsExactly(true, true, false);
        assertThat(locations).extracting(t -> t.fee()).containsExactly(null, 10L, 1L);
        assertThat(facts.accountEvents()).extracting(e -> e.eventType()).containsExactly("withdrawal", "direct_deposit");
        assertThat(facts.accountEvents()).allSatisfy(e -> assertThat(e.txHash()).containsExactly(HexUtil.decodeHexString(childHash)));

        var utxo = new YaciUtxoHistoryDecoder(slot -> 1, slot -> slot).project(context).block();
        assertThat(utxo.outputs()).extracting(o -> o.txIndex()).containsExactly(0, 1, 2);
        assertThat(utxo.outputs().getLast().originType()).isEqualTo("collateral_return");
        assertThat(utxo.transactionDatums()).singleElement().satisfies(datum -> {
            assertThat(datum.txIndex()).isZero();
            assertThat(datum.txHash()).containsExactly(HexUtil.decodeHexString(childHash));
        });
        var addresses = ProjectionAddressParticipation.resolve(block, 10, ConsumedOutputAddresses.NONE,
                new AddressKeyCodec(), PointerCredentialSource.NONE);
        assertThat(addresses.transactions()).extracting(t -> t.txIndex()).containsExactly(0, 1, 2);
        for (int i = 0; i < 3; i++) {
            assertThat(addresses.transactions().get(i).txHash()).containsExactly(locations.get(i).txHash());
            assertThat(utxo.outputs().get(i).txHash()).containsExactly(locations.get(i).txHash());
        }
    }
}
