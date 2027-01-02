package org.yanoproject.ledger.rules.conway.utxo;

import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import com.bloxbean.cardano.client.transaction.spec.SubTransaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.view.Lookup;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlockRefScriptSizeTest {

    private static final String ADDRESS =
            "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp";
    private static final String HOLDER = "cc".repeat(32);
    private static final String TX_A = "aa".repeat(32);

    private static TransactionOutput withScript() throws Exception {
        PlutusV2Script script = PlutusV2Script.builder().cborHex("49480100002221200101").build();
        return TransactionOutput.builder().address(ADDRESS)
                .value(Value.builder().coin(BigInteger.valueOf(5_000_000)).build()).scriptRef(script).build();
    }

    private static TransactionOutput plain() {
        return TransactionOutput.builder().address(ADDRESS)
                .value(Value.builder().coin(BigInteger.valueOf(5_000_000)).build()).build();
    }

    private static BlockRefScriptSize preBlock(Map<Outpoint, byte[]> scriptRefs, int protocolMajor) {
        return new BlockRefScriptSize(in -> Lookup.ofNullable(scriptRefs.get(in)), protocolMajor);
    }

    @Test
    void unsupportedProtocolCannotUseConwaySizing() {
        for (int major : List.of(8, 13)) {
            assertThatThrownBy(() -> preBlock(Map.of(), major))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(Integer.toString(major));
        }
    }

    private static long measure(BlockRefScriptSize size, TransactionBody body) {
        return ((Lookup.Present<Long>) size.measure(body)).value();
    }

    @Test
    void anInputBothSpentAndReferencedCountsOnce() throws Exception {
        long scriptSize = MinFee.scriptOriginalSize(withScript().getScriptRef());
        BlockRefScriptSize size = preBlock(Map.of(new Outpoint(HOLDER, 0), withScript().getScriptRef()), 10);
        TransactionBody body = TransactionBody.builder()
                .inputs(List.of(new TransactionInput(HOLDER, 0)))
                .referenceInputs(List.of(new TransactionInput(HOLDER, 0)))
                .outputs(List.of(plain())).build();

        assertThat(measure(size, body)).isEqualTo(scriptSize);
    }

    @Test
    void fromPv11APhase2InvalidTransactionContributesItsCollateralReturnOnly() throws Exception {
        long scriptSize = MinFee.scriptOriginalSize(withScript().getScriptRef());
        BlockRefScriptSize size = preBlock(Map.of(), 11);
        TransactionBody invalid = TransactionBody.builder()
                .outputs(List.of(withScript())).collateralReturn(withScript()).build();
        size.add(TX_A, invalid, false, 0);

        TransactionBody reader = TransactionBody.builder()
                .referenceInputs(List.of(new TransactionInput(TX_A, 0), new TransactionInput(TX_A, 1)))
                .outputs(List.of(plain())).build();

        assertThat(measure(size, reader)).as("collOuts sits at index |outputs|; txouts do not exist")
                .isEqualTo(scriptSize);
        size.add("bb".repeat(32), reader, true, scriptSize);
        assertThat(size.total()).isEqualTo(scriptSize);
    }

    @Test
    void dijkstraCountsV4SpendingAndReferenceInputsPerMember() {
        var spend = new TransactionInput(HOLDER, 0);
        var read = new TransactionInput(HOLDER, 1);
        var scripts = Map.of(new Outpoint(HOLDER, 0), HexFormat.of().parseHex("820446450102002499"),
                new Outpoint(HOLDER, 1), HexFormat.of().parseHex("d818458204420102"));
        var parent = TransactionBody.builder().inputs(List.of(spend)).referenceInputs(List.of(read)).build();
        var size = preBlock(scripts, 12);

        assertThat(measure(size, parent)).isEqualTo(8);
        var child = TransactionBody.builder().inputs(List.of(read))
                .referenceInputs(List.of(spend, read)).build();
        parent.setSubTransactions(List.of(SubTransaction.builder().body(child).build()));
        assertThat(measure(size, parent)).as("union within a member, charged again across members").isEqualTo(16);
        assertThat(preBlock(scripts, 11).measure(parent)).isInstanceOf(Lookup.Unavailable.class);
    }

    @Test
    void dijkstraMeasuresEarlierOutputsAndRejectsMalformedV4() {
        var size = preBlock(Map.of(), 12);
        var output = plain();
        output.setScriptRef(HexFormat.of().parseHex("820446450102002499"));
        var malformed = plain();
        malformed.setScriptRef(HexFormat.of().parseHex("820401"));
        size.add(TX_A, TransactionBody.builder().outputs(List.of(output, malformed)).build(), true, 0);

        var read = TransactionBody.builder().referenceInputs(List.of(new TransactionInput(TX_A, 0))).build();
        assertThat(measure(size, read)).isEqualTo(6);
        read.setReferenceInputs(List.of(new TransactionInput(TX_A, 1)));
        assertThat(size.measure(read)).isInstanceOf(Lookup.Unavailable.class);
    }

    @Test
    void anUnresolvableInputMakesTheMeasureUnavailable() {
        BlockRefScriptSize size = new BlockRefScriptSize(in -> Lookup.unavailable("store not ready"), 10);
        TransactionBody body = TransactionBody.builder()
                .inputs(List.of(new TransactionInput(HOLDER, 0))).outputs(List.of(plain())).build();

        assertThat(size.measure(body)).isEqualTo(Lookup.unavailable("store not ready"));
    }
}
