package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.ledgerstate.EpochParamTracker;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.TransactionEvaluator;
import org.yanoproject.ledger.scripteval.JulcTxEvaluator;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.TransactionValidator;
import org.yanoproject.ledger.rules.ValidationError;
import org.yanoproject.ledger.rules.ValidationResult;
import org.yanoproject.ledger.scripteval.YaciScriptSupplier;
import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransactionValidationServiceTest {

    private SimpleUtxoState utxoState;
    private TransactionValidationService service;

    @BeforeEach
    void setUp() {
        utxoState = new SimpleUtxoState();

        // Use a no-op validator that always succeeds (UTXO resolution is what we test here)
        TransactionValidator alwaysValid = (txCbor, inputUtxos) -> ValidationResult.success();
        service = new TransactionValidationService(alwaysValid, utxoState);
    }

    @Test
    void validate_invalidCbor_returnsError() {
        byte[] badCbor = new byte[]{0x01, 0x02, 0x03};
        ValidationResult result = service.validate(badCbor);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).isNotEmpty();
        assertThat(result.errors().get(0).rule()).isEqualTo("CborDeserialization");
    }

    @Test
    void validate_missingUtxo_returnsUtxoNotFound() throws Exception {
        // Build a tx that references a UTXO not in the store
        String fakeTxHash = "aa".repeat(32);
        var input = com.bloxbean.cardano.client.transaction.spec.TransactionInput.builder()
                .transactionId(fakeTxHash)
                .index(0)
                .build();
        var output = com.bloxbean.cardano.client.transaction.spec.TransactionOutput.builder()
                .address("addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp")
                .value(new com.bloxbean.cardano.client.transaction.spec.Value(BigInteger.valueOf(1_000_000), null))
                .build();
        var body = com.bloxbean.cardano.client.transaction.spec.TransactionBody.builder()
                .inputs(List.of(input))
                .outputs(List.of(output))
                .fee(BigInteger.valueOf(200_000))
                .build();
        var tx = com.bloxbean.cardano.client.transaction.spec.Transaction.builder()
                .body(body)
                .build();
        byte[] txCbor = tx.serialize();

        // utxoState is empty — no UTXOs to find
        ValidationResult result = service.validate(txCbor);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors()).isNotEmpty();
        assertThat(result.errors().get(0).rule()).isEqualTo("UtxoNotFound");
        assertThat(result.errors().get(0).message()).contains(fakeTxHash);
    }

    @Test
    void validate_withCustomResolver_usesResolver() throws Exception {
        // Build a tx
        String fakeTxHash = "bb".repeat(32);
        var input = com.bloxbean.cardano.client.transaction.spec.TransactionInput.builder()
                .transactionId(fakeTxHash)
                .index(0)
                .build();
        var output = com.bloxbean.cardano.client.transaction.spec.TransactionOutput.builder()
                .address("addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp")
                .value(new com.bloxbean.cardano.client.transaction.spec.Value(BigInteger.valueOf(1_000_000), null))
                .build();
        var body = com.bloxbean.cardano.client.transaction.spec.TransactionBody.builder()
                .inputs(List.of(input))
                .outputs(List.of(output))
                .fee(BigInteger.valueOf(200_000))
                .build();
        var tx = com.bloxbean.cardano.client.transaction.spec.Transaction.builder()
                .body(body)
                .build();
        byte[] txCbor = tx.serialize();

        // Custom resolver that returns null -> UtxoNotFound
        ValidationResult result = service.validate(txCbor, op -> null);

        assertThat(result.valid()).isFalse();
        assertThat(result.errors().get(0).rule()).isEqualTo("UtxoNotFound");
    }

    @Test
    void validate_exposesReferenceScriptsFromCustomResolverToScriptSupplier() throws Exception {
        String inputHash = "cc".repeat(32);
        var input = com.bloxbean.cardano.client.transaction.spec.TransactionInput.builder()
                .transactionId(inputHash).index(0).build();
        var output = com.bloxbean.cardano.client.transaction.spec.TransactionOutput.builder()
                .address("addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp")
                .value(new com.bloxbean.cardano.client.transaction.spec.Value(
                        BigInteger.valueOf(1_000_000), null)).build();
        byte[] txCbor = com.bloxbean.cardano.client.transaction.spec.Transaction.builder()
                .body(com.bloxbean.cardano.client.transaction.spec.TransactionBody.builder()
                        .inputs(List.of(input)).outputs(List.of(output))
                        .fee(BigInteger.valueOf(200_000)).build())
                .build().serialize();
        PlutusV2Script script = PlutusV2Script.builder()
                .cborHex("49480100002221200101").build();
        String scriptHash = java.util.HexFormat.of().formatHex(script.getScriptHash());
        var scriptOutput = com.bloxbean.cardano.client.transaction.spec.TransactionOutput.builder()
                .address("00")
                .value(new com.bloxbean.cardano.client.transaction.spec.Value(BigInteger.ONE, null))
                .scriptRef(script).build();
        var resolved = new org.yanoproject.api.utxo.model.Utxo(
                new Outpoint(inputHash, 0), "00", BigInteger.ONE, List.of(),
                null, null, java.util.HexFormat.of().formatHex(scriptOutput.getScriptRef()),
                scriptHash, false, 0, 0, null);
        YaciScriptSupplier supplier = new YaciScriptSupplier(utxoState);
        TransactionValidationService overlayService = new TransactionValidationService(
                (bytes, inputs) -> supplier.getScript(scriptHash).isPresent()
                        ? ValidationResult.success()
                        : ValidationResult.failure(new ValidationError(
                                "ReferenceScript", "not found",
                                ValidationError.Phase.PHASE_2)),
                utxoState);

        assertThat(overlayService.validate(txCbor, ignored -> resolved).valid()).isTrue();
        assertThat(supplier.getScript(scriptHash)).isEmpty();
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.qualifyJulcDijkstra", matches = "true")
    void estimateV4GuardFromTheResolvedReferenceInput() throws Exception {
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var hex = HexFormat.of();
        String hash = hex.formatHex(script.getScriptHash());
        var ref = new Outpoint("cc".repeat(32), 0);
        var input = new Utxo(ref,
                "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp",
                BigInteger.TEN, List.of(), null, null, hex.formatHex(script.scriptRefBytes()),
                hash, false, 1, 1, null);
        var supplier = new YaciScriptSupplier(utxoState);
        var evaluator = new JulcTxEvaluator(TransactionValidationServiceTest::unitPrices, supplier, new SlotConfig(1000, 0, 0));
        var estimation = new TransactionEvaluationService(evaluator, utxoState);
        // No script witnesses. The only script is attached to the reference input.
        byte[] cbor = hex.parseHex("84a50080018002000ed90102818201581c" + hash
                + "12d9010281825820" + ref.txHash() + "00a105a18206008207820000f5f6");
        assertThat(supplier.getScript(hash)).isEmpty();
        var estimates = estimation.evaluate(cbor, points -> {
            assertThat(points).containsExactly(ref);
            return Map.of(ref, input);
        });
        assertThat(estimates).containsExactly(new TransactionEvaluator.EvaluationResult("guarding", 0, 5, 5));
        assertThat(supplier.getScript(hash)).isEmpty();
    }

    private static ProtocolParams unitPrices() {
        var params = new ProtocolParams();
        params.setProtocolMajorVer(12);
        params.setMaxTxExMem("50");
        params.setMaxTxExSteps("50");
        var prices = new LinkedHashMap<String, List<Long>>();
        prices.put("PlutusV4", Collections.nCopies(369, 1L));
        params.setCostModelsRaw(prices);
        return params;
    }

    private static byte[] batch(String firstDatum) throws Exception {
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var hex = HexFormat.of();
        String guard = "8201581c" + hex.formatHex(script.getScriptHash());
        String witnesses = "a205a1820600820782000008d901028146450102002499";
        String child = "83a4008001800ed9010281" + guard + "1818a1" + guard;
        return hex.parseHex("84a50080018002000ed9010281" + guard + "17d9010282"
                + child + firstDatum + witnesses + "f6" + child + "09" + witnesses + "f6"
                + witnesses + "f5f6");
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.qualifyJulcDijkstra", matches = "true")
    void identicalGuardPointersKeepTheirSignedBodyAndChildIndex() throws Exception {
        var evaluator = new JulcTxEvaluator(TransactionValidationServiceTest::unitPrices,
                new YaciScriptSupplier(utxoState), new SlotConfig(1000, 0, 0));
        var service = new TransactionEvaluationService(evaluator, utxoState);
        var estimates = service.evaluate(batch("08"));
        assertThat(estimates).hasSize(3);
        assertThat(estimates).extracting(TransactionEvaluator.EvaluationResult::bodyId)
                .doesNotContainNull().doesNotHaveDuplicates();
        assertThat(estimates).extracting(TransactionEvaluator.EvaluationResult::subTransactionIndex)
                .containsExactly(0, 1, null);
        assertThat(estimates).allSatisfy(estimate -> {
            assertThat(estimate.tag()).isEqualTo("guarding");
            assertThat(estimate.index()).isZero();
            assertThat(estimate.memory()).isEqualTo(5);
            assertThat(estimate.steps()).isEqualTo(5);
        });
        assertThatThrownBy(() -> service.evaluate(batch("f6"))).hasMessageContaining("parent");
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.qualifyJulcDijkstra", matches = "true")
    void releasePricesReachEachGuardOnlyAfterTheEraTransition() throws Exception {
        var base = new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public int getProtocolMajor(long epoch) { return 11; }
            @Override public BigInteger getMaxTxExMem(long epoch) { return BigInteger.valueOf(1_000_000); }
            @Override public BigInteger getMaxTxExSteps(long epoch) { return BigInteger.valueOf(10_000_000); }
        };
        var tracker = new EpochParamTracker(base, true);
        tracker.setEraProvider(new EraProvider() {
            @Override public Integer resolveFirstEpochOrNull(int era) {
                return era == Era.Dijkstra.value ? 5 : 0;
            }
        });
        tracker.setDijkstraUpgrade(W49Release.genesis());
        tracker.finalizeEpoch(4);
        assertThat(tracker.getCostModelsRaw(4)).isNullOrEmpty();
        assertThat(ProtocolParamsMapper.fromEpochParamProvider(tracker, 4).getRefScriptCostStride()).isNull();
        tracker.finalizeEpoch(5);
        tracker.applyEnactedParamChange(5, ProtocolParamUpdate.builder().protocolMajorVer(12).build());
        var params = ProtocolParamsMapper.fromEpochParamProvider(tracker, 5);
        assertThat(params.getProtocolMajorVer()).isEqualTo(12);
        assertThat(params.getCostModelsRaw().get("PlutusV4")).hasSize(369);
        assertThat(params.getRefScriptCostStride()).isEqualTo(25_600);
        assertThat(params.getRefScriptCostMultiplier()).isEqualByComparingTo("1.2");
        var evaluator = new JulcTxEvaluator(() -> params, new YaciScriptSupplier(utxoState), new SlotConfig(1000, 0, 0));
        var service = new TransactionEvaluationService(evaluator, utxoState);
        // Startup plus apply, lambda, data constant and unit constant at W49 CEK prices.
        assertThat(service.evaluate(batch("08"))).hasSize(3).allSatisfy(estimate -> {
            assertThat(estimate.memory()).isEqualTo(500);
            assertThat(estimate.steps()).isEqualTo(64_100);
        });
    }

    @Test
    void legacyValidationCannotAcceptTheParentAlone() throws Exception {
        var result = service.validate(batch("08"));
        assertThat(result.valid()).isFalse();
        assertThat(result.errors().getFirst().rule()).isEqualTo("EraNotSupported");
    }

    @Test
    void childInputsResolveOnceFromTheSameViewAndNeverReachAFlatEvaluator() {
        var ref = new Outpoint("cc".repeat(32), 0);
        var spent = new Outpoint("aa".repeat(32), 0);
        var bytes = HexFormat.of().parseHex("83a50080018002001281825820" + ref.txHash()
                + "00178183a30081825820" + spent.txHash() + "0001801281825820" + ref.txHash() + "00a0f6a0f6");
        var service = new TransactionEvaluationService((tx, inputs) -> {
            throw new AssertionError("flat evaluation");
        }, utxoState);
        assertThatThrownBy(() -> service.evaluate(bytes, points -> {
            assertThat(points).containsExactly(spent, ref);
            return Map.of();
        })).hasMessageContaining(spent.txHash());
        assertThatThrownBy(() -> service.evaluate(batch("08"))).isInstanceOf(UnsupportedOperationException.class);
    }

    /**
     * Simple in-memory UtxoState for testing.
     */
    private static class SimpleUtxoState implements UtxoState {
        private final Map<Outpoint, org.yanoproject.api.utxo.model.Utxo> store = new HashMap<>();

        void put(Outpoint op, org.yanoproject.api.utxo.model.Utxo utxo) {
            store.put(op, utxo);
        }

        @Override
        public List<org.yanoproject.api.utxo.model.Utxo> getUtxosByAddress(String addr, int page, int pageSize) {
            return List.of();
        }

        @Override
        public List<org.yanoproject.api.utxo.model.Utxo> getUtxosByPaymentCredential(String cred, int page, int pageSize) {
            return List.of();
        }

        @Override
        public Optional<org.yanoproject.api.utxo.model.Utxo> getUtxo(Outpoint outpoint) {
            return Optional.ofNullable(store.get(outpoint));
        }

        @Override
        public boolean isEnabled() {
            return true;
        }
    }
}
