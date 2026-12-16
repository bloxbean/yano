package org.yanoproject.ledger.scripteval;

import com.bloxbean.cardano.client.api.model.Utxo;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.yanoproject.ledger.rules.TransactionEvaluator.EvaluationResult;

import java.util.List;
import java.util.Set;

final class JulcBatchEstimator {
    private JulcBatchEstimator() {}

    static List<EvaluationResult> evaluate(JulcTransactionEvaluator evaluator, byte[] bytes, Set<Utxo> inputs) throws Exception {
        throw new UnsupportedOperationException("Dijkstra batches require JuLC with body-aware evaluation");
    }
}
