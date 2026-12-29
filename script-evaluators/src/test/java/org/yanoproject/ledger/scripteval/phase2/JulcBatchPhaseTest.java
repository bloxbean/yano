package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.conway.JavaLedgerValidationEngine;
import org.yanoproject.ledger.rules.conway.tx.RawRedeemer;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.utxow.ScriptIntegrity;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.fixtures.tx.TestKey;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class JulcBatchPhaseTest {
    private static final byte[] REFERENCE = HexUtil.decodeHexString("820446450102002499");
    private static final RawScript V4 = RawScript.fromScriptRef(REFERENCE, Era.Dijkstra);
    private final JulcScriptPhaseEvaluator evaluator = new JulcScriptPhaseEvaluator();

    private static ProtocolParams parameters() {
        var params = MutationWorld.protocolParams(12);
        params.setProtocolMinorVer(0);
        params.setRefScriptCostStride(25_600);
        params.setRefScriptCostMultiplier(new BigDecimal("1.2"));
        params.getCostModelsRaw().put("PlutusV4", Collections.nCopies(369, 1L));
        return params;
    }

    @Test
    void startingIntervalsAreACollectionFailureForLegacyScriptsOnly() {
        var v3 = RawScript.fromScriptRef(HexUtil.decodeHexString("820346450102002499"), Era.Dijkstra);
        for (var script : List.of(v3, V4)) {
            var bytes = HexUtil.decodeHexString("84a500800180020009a1581c" + script.hashHex()
                    + "a14001181ba1581de0" + "22".repeat(28) + "820309a105a182010082078218321832f5f6");
            var tx = RawTx.of(bytes);
            var mint = task(tx, OptionalInt.empty(), script);
            var params = parameters();
            params.getCostModelsRaw().put(script.languageName(), Collections.nCopies(369, 1L));
            var result = evaluator.evaluateDijkstra(bytes, List.of(mint), List.of(), params,
                    MutationWorld.env(12).slotConfig());
            if (script == V4) {
                assertThat(result).isInstanceOf(ScriptPhaseResult.Passed.class);
            } else {
                assertThat(result).isInstanceOf(ScriptPhaseResult.Rejected.class);
                var failure = ((ScriptPhaseResult.Rejected) result).failures().getFirst();
                assertThat(failure.qualifiedName()).isEqualTo("UTXOS.CollectErrors");
                assertThat(failure.detail()).isEqualTo("BadTranslation StartingAccountBalanceIntervalsNotSupported");
            }
        }
    }

    @Test
    void runsMintingProgramsAcrossAllFourLanguagesWithTheDeclaredModel() {
        for (int language = 1; language <= 4; language++) {
            String binary = language < 3 ? "46010000224981" : "450102002499";
            String ref = "820%d%02x".formatted(language, 0x40 + binary.length() / 2) + binary;
            var script = RawScript.fromScriptRef(HexUtil.decodeHexString(ref), Era.Dijkstra);
            var bytes = HexUtil.decodeHexString("84a400800180020009a1581c" + script.hashHex()
                    + "a14001a105a182010082078218321832f5f6");
            var tx = RawTx.of(bytes);
            var redeemer = tx.witnessSet(Era.Dijkstra).redeemers().orElseThrow().getFirst();
            var tasks = List.of(new DijkstraScript(HexUtil.encodeHexString(tx.txId()), OptionalInt.empty(),
                    RawRedeemer.from(redeemer), script));
            var params = parameters();
            var slots = MutationWorld.env(12).slotConfig();
            params.getCostModelsRaw().remove(script.languageName());
            var missing = evaluator.evaluateDijkstra(bytes, tasks, List.of(), params, slots);
            assertThat(missing).isInstanceOf(ScriptPhaseResult.Rejected.class);
            assertThat(((ScriptPhaseResult.Rejected) missing).failures().getFirst().qualifiedName())
                    .isEqualTo("UTXOS.CollectErrors");
            params.getCostModelsRaw().put(script.languageName(), Collections.nCopies(language < 3 ? 351 : 369, 1L));
            assertThat(evaluator.evaluateDijkstra(bytes, tasks, List.of(), params, slots))
                    .as(script.languageName()).isInstanceOf(ScriptPhaseResult.Passed.class);
        }
    }

    @Test
    void signedReferenceSpendChecksDeclaredBudgetAndTheBatchFlag() {
        assertThat(spend(5, 5, true)).isEqualTo("applied");
        assertThat(spend(5, 5, false)).isEqualTo("UTXOS.ValidationTagMismatch");
        assertThat(spend(4, 5, true)).isEqualTo("UTXOS.ValidationTagMismatch");
        assertThat(spend(5, 4, true)).isEqualTo("UTXOS.ValidationTagMismatch");
        assertThat(spend(4, 5, false)).isEqualTo("applied");
    }

    @Test
    void forecastUsesTheLedgerBasisAndRejectsBeforeExecutionEvenForInvalidClaims() {
        var bounded = new JulcScriptPhaseEvaluator(basis -> basis + 10);
        // The validation slot is 100000. With basis 99995 the first untranslatable slot is 100005.
        assertThat(spend(5, 5, true, bounded, 100_004)).isEqualTo("applied");
        assertThat(spend(5, 5, true, bounded, 100_005)).isEqualTo("UTXO.OutsideForecast");
        assertThat(spend(4, 5, false, bounded, 100_006)).isEqualTo("UTXO.OutsideForecast");
    }

    private String spend(int memory, int steps, boolean valid) {
        return spend(memory, steps, valid, evaluator, 0);
    }

    private String spend(int memory, int steps, boolean valid, JulcScriptPhaseEvaluator engine, int ttl) {
        var params = parameters();
        String input = "a2".repeat(32);
        var address = new Address(HexUtil.decodeHexString("70" + V4.hashHex()));
        var output = MutationWorld.output(address.toBech32(), BigInteger.valueOf(10_000_000));
        output.setScriptRef(REFERENCE.clone());
        var view = MutationWorld.builder(params).utxo(input, 0, output).build();
        String redeemers = "a1820000820182%02x%02x".formatted(memory, steps);
        String views = HexUtil.encodeHexString(ScriptIntegrity.languageViews(Set.of(4), params));
        String interval = ttl == 0 ? "" : "031a%08x".formatted(ttl);
        String body = (ttl == 0 ? "a5" : "a6") + "0081825820" + input + "000180021a00989680" + interval
                + "0b5820" + hash(redeemers + views)
                + "0d81825820" + "11".repeat(32) + "00";
        var key = TestKey.DEV_42;
        var signature = CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(HexUtil.decodeHexString(hash(body)), key.secretKey().getBytes());
        String witnesses = "a20081825820" + HexUtil.encodeHexString(key.verificationKey()) + "5840"
                + HexUtil.encodeHexString(signature) + "05" + redeemers;
        var bytes = HexUtil.decodeHexString("84" + body + witnesses + (valid ? "f5" : "f4") + "f6");
        var env = MutationWorld.env(12).withForecastBasisSlot(99_995);
        var assessment = DijkstraChecks.assess(bytes, env, view, params, engine);
        if (ttl >= 100_005) {
            assertThat(assessment).isInstanceOf(DijkstraChecks.Rejected.class);
            var failures = ((DijkstraChecks.Rejected) assessment).failures();
            assertThat(failures).extracting(failure -> failure.qualifiedName())
                    .containsExactly("UTXO.OutsideForecast", "UTXOS.CollectErrors");
            assertThat(failures.getFirst().detail()).isEqualTo(Integer.toString(ttl));
            assertThat(failures.getLast().detail()).contains("TimeTranslationPastHorizon", "slot 100005");
        } else if (valid == (memory >= 5 && steps >= 5)) {
            assertThat(assessment).isInstanceOf(DijkstraChecks.Applied.class);
            var applied = (DijkstraChecks.Applied) assessment;
            assertThat(applied.effects().phase2Valid()).isEqualTo(valid);
            assertThat(applied.effects().consumed()).singleElement().satisfies(
                    ref -> assertThat(ref.txHash()).isEqualTo(valid ? input : "11".repeat(32)));
            assertThat(applied.fee()).isEqualTo(valid ? 10_000_000 : 100_000_000);
            assertThat(applied.effects().changes()).isEmpty();
        } else {
            assertThat(assessment).isInstanceOf(DijkstraChecks.Rejected.class);
        }
        var result = new JavaLedgerValidationEngine(engine).validate(TxValidationRequest.dijkstraSync(bytes, view, env));
        if (result instanceof TxValidationOutcome.Valid accepted) {
            assertThat(accepted.dijkstra().effects().phase2Valid()).isEqualTo(valid);
            return "applied";
        }
        return ((TxValidationOutcome.Invalid) result).failures().getFirst().qualifiedName();
    }

    private static String hash(String hex) {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(HexUtil.decodeHexString(hex)));
    }

    @Test
    void identicalPointersAreBoundToTheirOwnMemberBeforeExecution() {
        String credential = "8201581c" + V4.hashHex();
        String guards = "0ed9010281" + credential;
        String witnesses = "a105a18206008207820505";
        String child = "83a400800180" + guards + "1818a1" + credential + "08" + witnesses + "f6";
        var bytes = HexUtil.decodeHexString("84a5008001800200" + guards + "1781" + child + witnesses + "f5f6");
        var parent = RawTx.of(bytes);
        var sub = parent.body(Era.Dijkstra).subTransactions().getFirst();
        var tasks = List.of(task(sub, OptionalInt.of(0)), task(parent, OptionalInt.empty()));
        var result = run(bytes, tasks);
        assertThat(result).isInstanceOf(ScriptPhaseResult.Passed.class);
        var outcomes = ((ScriptPhaseResult.Passed) result).scripts();
        assertThat(outcomes).hasSize(2);
        for (int i = 0; i < 2; i++) {
            assertThat(outcomes.get(i).purpose()).isEqualTo(tasks.get(i).bodyId() + "/guarding");
            assertThat(outcomes.get(i).mem()).isEqualTo(5);
            assertThat(outcomes.get(i).steps()).isEqualTo(5);
        }
        assertThat(run(bytes, List.of(tasks.getFirst()))).isInstanceOf(ScriptPhaseResult.Rejected.class);
        assertThat(run(bytes, List.of(task(sub, OptionalInt.of(1)), tasks.getLast())))
                .isInstanceOf(ScriptPhaseResult.Rejected.class);
        var wrong = new ArrayList<>(tasks);
        wrong.set(1, new DijkstraScript(tasks.getLast().bodyId(), OptionalInt.empty(), tasks.getLast().redeemer(),
                RawScript.fromScriptRef(HexUtil.decodeHexString("820446450101002499"), Era.Dijkstra)));
        assertThat(run(bytes, wrong)).isInstanceOf(ScriptPhaseResult.Rejected.class);
    }

    // Source port of the child-required parent guard in UtxowSpec at b6c4842.
    @Test
    void childSuppliesTheDatumForTheOnlyGuardInTheParent() {
        String credential = "8201581c" + V4.hashHex();
        String child = "83a3008001801818a1" + credential + "08a0f6";
        var bytes = HexUtil.decodeHexString("84a50080018002000ed9010281" + credential
                + "1781" + child + "a105a18206008207820505f5f6");
        var parent = task(RawTx.of(bytes), OptionalInt.empty());
        var result = (ScriptPhaseResult.Passed) run(bytes, List.of(parent));
        assertThat(result.scripts()).singleElement().satisfies(outcome -> {
            assertThat(outcome.purpose()).isEqualTo(parent.bodyId() + "/guarding");
            assertThat(outcome.mem()).isEqualTo(5);
            assertThat(outcome.steps()).isEqualTo(5);
        });
    }

    @Test
    void failingFirstPurposeStillCollectsTheRemainingScriptResults() {
        String credential = "8201581c" + V4.hashHex();
        String guards = "0ed9010281" + credential;
        String child = "83a300800180" + guards + "a105a18206008207820505f6";
        var bytes = HexUtil.decodeHexString("84a5008001800200" + guards + "1781" + child
                + "a105a18206008207820405f5f6");
        var parent = RawTx.of(bytes);
        var sub = parent.body(Era.Dijkstra).subTransactions().getFirst();
        var tasks = List.of(task(parent, OptionalInt.empty()), task(sub, OptionalInt.of(0)));
        var result = (ScriptPhaseResult.Failed) run(bytes, tasks);
        assertThat(result.scripts()).extracting(outcome -> outcome.success()).containsExactly(false, true);
    }

    private ScriptPhaseResult run(byte[] bytes, List<DijkstraScript> tasks) {
        return evaluator.evaluateDijkstra(bytes, tasks, List.of(), parameters(), MutationWorld.env(12).slotConfig());
    }

    private static DijkstraScript task(RawTx tx, OptionalInt index) {
        return task(tx, index, V4);
    }

    private static DijkstraScript task(RawTx tx, OptionalInt index, RawScript script) {
        var redeemer = tx.witnessSet(Era.Dijkstra).redeemers().orElseThrow().getFirst();
        return new DijkstraScript(HexUtil.encodeHexString(tx.txId()), index, RawRedeemer.from(redeemer), script);
    }
}
