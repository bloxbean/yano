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

    @Test
    void pv12ProposalChecksApplyNewParameterTableAndConstitutionWithoutApprovingTransactions() {
        String script = "23".repeat(28);
        String policy = "581c" + script;
        for (String update : new String[]{"a0", "a10700", "a10800", "a11100", "a11826d81e820102"}) {
            assertPv12(proposal("8400f6" + update + "f6"), "GOV.MalformedProposal");
        }
        for (String update : new String[]{"a11826d81e820100", "a1182400", "a11825d81e820001",
                "a11826d81e82010100", "a118351b0000000100000000", "a21826f61826f6"}) {
            assertPv12(proposal("8400f6" + update + "f6"), "ENGINE.DecodingFailure");
        }
        for (String update : new String[]{"a11826f6", "a11826d81e820101", "a21826d81e8203021835f6"}) {
            assertPv12(proposal("8400f6" + update + "f6"), "ENGINE.EraNotSupported");
            assertPv12(proposal("8400f6" + update + policy), "GOV.InvalidGuardrailsScriptHash");
            assertPv12(proposal("8400f6" + update + policy), "ENGINE.EraNotSupported", script);
        }
        String withdrawal = "8302a1581de0" + "42".repeat(28) + "01";
        assertPv12(proposal(withdrawal + "f6"), "GOV.InvalidGuardrailsScriptHash", script);
        assertPv12(proposal(withdrawal + policy), "ENGINE.EraNotSupported", script);
    }

    private static String proposal(String action) {
        return "a40081825820" + "aa".repeat(32) + "000180020014d90102818401581de0" + "00".repeat(28)
                + action + "82605820" + "00".repeat(32);
    }

    private void assertPv12(String body, String expected) {
        assertPv12(body, expected, null);
    }

    private void assertPv12(String body, String expected, String guardrail) {
        var bytes = HexFormat.of().parseHex("84" + body + "a0f5f6");
        var result = new JavaLedgerValidationEngine(new StubEvaluator()).validate(new TxValidationRequest(bytes,
                MutationWorld.builder(EngineTestSupport.params(12)).guardrailScriptHash(guardrail).build(), EngineTestSupport.env(12),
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
