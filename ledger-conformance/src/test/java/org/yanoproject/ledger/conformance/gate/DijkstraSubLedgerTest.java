package org.yanoproject.ledger.conformance.gate;

import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.fixtures.tx.TestKey;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.rules.view.model.Outpoints;

import java.io.IOException;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/** W49 SubLedgerSpec source ports. These bytes are synthetic, see docs/dijkstra-imp.md. */
class DijkstraSubLedgerTest {
    record Example(String name, String txCborHex, List<String> inputs, List<BigInteger> mismatchedDeclarations,
                   BigInteger donation, BigInteger fee) {}

    record Corpus(String origin, String revision, String source, String sourceSha256,
                  BigInteger treasury, BigInteger inputCoin, List<Example> cases, Example control) {}

    @TestFactory
    Stream<DynamicTest> treasuryDeclarations() throws IOException {
        var corpus = new ObjectMapper().readValue(getClass().getResource("/dijkstra/subledger-source.json"), Corpus.class);
        assertThat(corpus.origin()).isEqualTo("source-port");
        assertThat(corpus.treasury()).isEqualTo(MutationWorld.TREASURY);
        assertThat(corpus.cases()).hasSize(5);
        var both = corpus.cases().get(1).mismatchedDeclarations();
        assertThat(both).containsExactly(corpus.treasury().add(BigInteger.ONE), corpus.treasury().add(BigInteger.TWO));
        assertThat(corpus.control().mismatchedDeclarations()).containsExactly(both.getLast());
        var invalid = corpus.cases().getLast();
        assertThat(RawTx.of(HexFormat.of().parseHex(invalid.txCborHex())).isValid()).isFalse();
        return Stream.concat(corpus.cases().stream(), Stream.of(corpus.control()))
                .map(example -> dynamicTest(example.name(), () -> replay(corpus, example)));
    }

    private static void replay(Corpus corpus, Example example) {
        var params = MutationWorld.protocolParams(12);
        params.setProtocolMinorVer(0);
        var builder = MutationWorld.builder(params);
        var address = TestKey.DEV_42.enterpriseAddress(MutationWorld.NETWORK);
        for (var input : example.inputs()) {
            builder.utxo(input, 0, MutationWorld.output(address, corpus.inputCoin()));
        }
        var view = builder.build();
        var bytes = HexFormat.of().parseHex(example.txCborHex());
        var result = DijkstraChecks.assess(bytes, MutationWorld.env(12), view, params, null);
        if (!example.mismatchedDeclarations().isEmpty()) {
            // The assessment exposes a single failure. The control reaches the second child in isolation.
            var first = example.mismatchedDeclarations().getFirst();
            var expected = new LedgerFailure(LedgerRuleName.SUBLEDGER, "SubTreasuryValueMismatch",
                    LedgerFailure.Phase.PHASE_1, first + " != " + corpus.treasury());
            assertThat(result).isEqualTo(new DijkstraChecks.Rejected(expected));
            return;
        }
        assertThat(result).isInstanceOfSatisfying(DijkstraChecks.Applied.class, applied -> {
            assertThat(applied.fee()).isEqualTo(example.fee());
            assertThat(applied.donation()).isEqualTo(example.donation());
            var effects = applied.effects();
            assertThat(effects.consumed()).containsExactlyElementsOf(
                    example.inputs().stream().map(input -> Outpoints.of(input, 0)).toList());
            assertThat(effects.produced()).isEmpty();
            var after = OverlayLedgerView.over(view).apply(effects);
            assertThat(after.treasury().require("treasury")).isEqualTo(corpus.treasury());
            for (var input : effects.consumed()) {
                assertThat(after.utxo(input).isAbsent()).isTrue();
                assertThat(after.truncateTo(0).utxo(input)).isEqualTo(view.utxo(input));
            }
        });
    }
}
