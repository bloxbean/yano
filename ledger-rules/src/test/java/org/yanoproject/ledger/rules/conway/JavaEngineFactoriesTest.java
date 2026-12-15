package org.yanoproject.ledger.rules.conway;

import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.EngineContext;
import org.yanoproject.ledger.rules.EpochProtocolParamsSupplier;
import org.yanoproject.ledger.rules.LedgerValidationEngine;
import org.yanoproject.ledger.rules.LedgerValidationEngines;
import org.yanoproject.ledger.rules.NetworkParameters;
import org.yanoproject.ledger.rules.SlotConfigSupplier;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.conway.EngineTestSupport.StubEvaluator;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseEvaluator;

import java.util.HexFormat;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JavaEngineFactoriesTest {

    @Test
    void dijkstraChecksOriginalGuardsWithoutApprovingOrRunningConway() {
        String credential = "8200581c" + "12".repeat(28);
        String body = "0081825820" + "aa".repeat(32) + "0001800200";
        String required = "1818a1" + credential;
        String child = "178183a30081825820" + "bb".repeat(32) + "000180" + required + "f6a0f6";
        assertPv12("a4" + body + child, "UTXOW.MissingRequiredGuards");
        assertPv12("a5" + body + "0e81" + credential + child, "ENGINE.EraNotSupported");
        assertPv12("a4" + body + required + "f6", "UTXOW.MissingRequiredGuards");
        assertPv12("a5" + body + "0e81" + credential + required + "01", "UTXOW.MalformedGuardDatums");
        assertPv12("a5" + body + "0e81" + credential + required + "f6", "ENGINE.EraNotSupported");
        assertPv12("a4" + body + "0300", "UTXO.OutsideValidityIntervalUTxO");
        assertPv12("a4" + body + "04818200" + credential, "ENGINE.DecodingFailure");
        assertPv12("a380", "ENGINE.DecodingFailure");
    }

    private void assertPv12(String body, String expected) {
        var bytes = HexFormat.of().parseHex("84" + body + "a0f5f6");
        var result = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(bytes,
                MutationWorld.builder(EngineTestSupport.params(12)).build(), EngineTestSupport.env(12),
                TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
        assertThat(EngineTestSupport.names(result)).containsExactly(expected);
    }

    @Test
    void isDiscoveredAndTheFormerJavaIdIsRefused() {
        LedgerValidationEngines engines = LedgerValidationEngines.discover(getClass().getClassLoader());
        assertThat(engines.available()).contains("java-julc", "java-scalus").doesNotContain("java");
        assertThatThrownBy(() -> engines.factory("java")).hasMessageContaining("Unknown validation engine 'java'")
                .hasMessageContaining("java-julc").hasMessageContaining("java-scalus");
    }

    @Test
    void createsTheEngineWithoutAnOptIn() {
        LedgerValidationEngine engine = new JavaJulcEngineFactory().create(context(null, new StubEvaluator()));
        assertThat(engine.name()).isEqualTo("java-julc");
        assertThat(engine).isInstanceOf(JavaLedgerValidationEngine.class);
    }

    @Test
    void refusesProtocolVersionsOutsideConwayNineToEleven() {
        byte[] cbor = EngineTestSupport.build(MutationWorld.simpleSpec()).cbor();
        for (int major : new int[]{9, 10, 11}) {
            var outcome = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(cbor,
                    MutationWorld.builder(EngineTestSupport.params(major)).build(), EngineTestSupport.env(major),
                    TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
            assertThat(EngineTestSupport.names(outcome)).as("PV %d", major).containsExactly("Valid");
        }
        for (int major : new int[]{8, 12}) {
            var outcome = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(cbor,
                    MutationWorld.builder(EngineTestSupport.params(major)).build(), EngineTestSupport.env(major),
                    TxValidationRequest.Rule.LEDGER, TxValidationRequest.Origin.SYNC, null));
            assertThat(EngineTestSupport.names(outcome)).as("PV %d", major).containsExactly("ENGINE.EraNotSupported");
        }
    }

    /**
     * ADR-056 Phase 7c: engine {@code java-julc} runs Plutus on the julc evaluator and stops startup without it; engine
     * {@code java-scalus} runs the same rules on the node's Scalus evaluator.
     */
    @Test
    void javaJulcUsesTheJulcEvaluatorAndJavaScalusTheScalusOne() {
        StubEvaluator scalus = new StubEvaluator();
        StubEvaluator julc = new StubEvaluator();
        LedgerValidationEngines engines = LedgerValidationEngines.discover(getClass().getClassLoader());

        var javaJulc = (JavaLedgerValidationEngine) engines.factory("java-julc").create(context(scalus, julc));
        assertThat(javaJulc.name()).isEqualTo("java-julc");
        assertThat(javaJulc.evaluator()).isSameAs(julc);
        assertThatThrownBy(() -> engines.factory("java-julc").create(context(scalus, null)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("julc phase-2 evaluator");

        var javaScalus = (JavaLedgerValidationEngine) engines.factory("java-scalus").create(context(scalus, julc));
        assertThat(javaScalus.name()).isEqualTo("java-scalus");
        assertThat(javaScalus.evaluator()).isSameAs(scalus);
        assertThat(javaScalus.withConstants(ConwayLedgerConstants.HASKELL).name()).isEqualTo("java-scalus");
    }

    @Test
    void undecodableBytesAreADecodingFailure() {
        var outcome = EngineTestSupport.validate(new StubEvaluator(), new byte[]{(byte) 0x84, 0x01});
        assertThat(EngineTestSupport.names(outcome)).containsExactly("ENGINE.DecodingFailure");
    }

    private static EngineContext context(ScriptPhaseEvaluator scalus, ScriptPhaseEvaluator julc) {
        return new EngineContext() {
            @Override
            public Supplier<NetworkParameters> network() {
                return () -> null;
            }

            @Override
            public EpochProtocolParamsSupplier protocolParams() {
                return slot -> null;
            }

            @Override
            public SlotConfigSupplier slotConfig() {
                return () -> null;
            }

            @Override
            public LongSupplier currentSlot() {
                return () -> -1;
            }

            @Override
            public ScriptPhaseEvaluator scriptPhaseEvaluator() {
                return scalus;
            }

            @Override
            public ScriptPhaseEvaluator julcScriptPhaseEvaluator() {
                return julc;
            }
        };
    }
}
