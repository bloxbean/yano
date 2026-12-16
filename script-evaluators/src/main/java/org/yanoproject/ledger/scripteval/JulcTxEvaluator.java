package org.yanoproject.ledger.scripteval;

import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Utxo;

import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.clientlib.eval.SlotConfig;
import org.yanoproject.ledger.rules.SlotConfigSupplier;
import org.yanoproject.ledger.rules.TransactionEvaluator;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

public class JulcTxEvaluator implements TransactionEvaluator {
    static {
        JulcPlutusDataInit.ensureInitialized();
    }

    private final ProtocolParamsSupplier protocolParamsSupplier;
    private final ScriptSupplier scriptSupplier;
    private final SlotConfigSupplier slotConfigSupplier;

    public JulcTxEvaluator(ProtocolParamsSupplier protocolParamsSupplier,
                           ScriptSupplier scriptSupplier, com.bloxbean.cardano.client.common.model.SlotConfig slotConfig) {
        this(protocolParamsSupplier, scriptSupplier, () -> slotConfig);
    }

    public JulcTxEvaluator(ProtocolParamsSupplier protocolParamsSupplier,
                           ScriptSupplier scriptSupplier, SlotConfigSupplier slotConfigSupplier) {
        this.protocolParamsSupplier = protocolParamsSupplier;
        this.scriptSupplier = scriptSupplier;
        this.slotConfigSupplier = slotConfigSupplier;
    }

    @Override
    public List<EvaluationResult> evaluate(byte[] txCbor, Set<Utxo> inputUtxos) throws Exception {
        var evaluationResult = evaluator(inputUtxos).evaluateTx(txCbor, inputUtxos);
        if (!evaluationResult.isSuccessful()) {
            throw new Exception("Script evaluation failed: " + evaluationResult.getResponse());
        }
        return evaluationResult.getValue().stream().map(er -> estimate(er, null, null)).toList();
    }

    @Override
    public List<EvaluationResult> evaluateBatch(byte[] txCbor, Set<Utxo> inputUtxos) throws Exception {
        return JulcBatchEstimator.evaluate(evaluator(inputUtxos), txCbor, inputUtxos);
    }

    static EvaluationResult estimate(com.bloxbean.cardano.client.api.model.EvaluationResult er,
                                     String bodyId, Integer childIndex) {
        return new EvaluationResult(er.getRedeemerTag().name().toLowerCase(Locale.ROOT), er.getIndex(),
                er.getExUnits().getMem().longValueExact(), er.getExUnits().getSteps().longValueExact(),
                bodyId, childIndex);
    }

    private JulcTransactionEvaluator evaluator(Set<Utxo> inputUtxos) {
        UtxoSupplier utxoSupplier = new UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer nrOfItems, Integer page, OrderEnum order) {
                return List.of();
            }

            @Override
            public Optional<Utxo> getTxOutput(String txHash, int index) {
                return inputUtxos.stream()
                        .filter(u -> u.getTxHash().equals(txHash) && u.getOutputIndex() == index)
                        .findFirst();
            }
        };

        return new JulcTransactionEvaluator(
                utxoSupplier, protocolParamsSupplier, scriptSupplier,
                toJulcSlotConfig(slotConfigSupplier.getSlotConfig()));
    }

    public static SlotConfig toJulcSlotConfig(com.bloxbean.cardano.client.common.model.SlotConfig slotConfig) {
        return new SlotConfig(slotConfig.getZeroSlot(), slotConfig.getZeroTime(), slotConfig.getSlotLength());
    }
}
