package org.yanoproject.ledger.scripteval;

import com.bloxbean.cardano.client.api.model.Utxo;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.yanoproject.ledger.rules.TransactionEvaluator.EvaluationResult;

import java.util.List;
import java.util.Set;

final class JulcBatchEstimator {
    private JulcBatchEstimator() {}

    static List<EvaluationResult> evaluate(JulcTransactionEvaluator evaluator, byte[] bytes, Set<Utxo> inputs) throws Exception {
        var result = evaluator.evaluateDijkstra(bytes, inputs);
        if (!result.isSuccessful()) {
            throw new Exception("Script evaluation failed: " + result.getResponse());
        }
        return result.getValue().stream().map(estimate -> JulcTxEvaluator.estimate(
                estimate.result(), estimate.txId(), estimate.subTransactionIndex().isPresent()
                        ? estimate.subTransactionIndex().getAsInt() : null)).toList();
    }
}
