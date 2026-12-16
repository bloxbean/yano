package org.yanoproject.ledger.rules;

import com.bloxbean.cardano.client.api.model.Utxo;

import java.util.List;
import java.util.Set;

/**
 * Evaluates Plutus scripts in a transaction and computes execution units (ExUnits).
 * Implementations use libraries like Scalus for actual script evaluation.
 */
public interface TransactionEvaluator {

    /**
     * Evaluate Plutus scripts and compute ExUnits per redeemer.
     *
     * @param txCbor     raw CBOR bytes of the transaction
     * @param inputUtxos pre-resolved input UTxOs (regular + reference + collateral)
     * @return list of evaluation results with tag, index, memory, and steps per redeemer
     * @throws Exception on evaluation failure
     */
    List<EvaluationResult> evaluate(byte[] txCbor, Set<Utxo> inputUtxos) throws Exception;

    /** Flat evaluators cannot distinguish identical redeemer pointers in different bodies. */
    default List<EvaluationResult> evaluateBatch(byte[] txCbor, Set<Utxo> inputUtxos) throws Exception {
        throw new UnsupportedOperationException("This evaluator does not support Dijkstra batches");
    }

    /**
     * Result of evaluating a single redeemer. Batch results carry the signed body ID and a zero-based
     * child index, or a null index for the parent.
     */
    record EvaluationResult(String tag, int index, long memory, long steps,
                              String bodyId, Integer subTransactionIndex) {
        public EvaluationResult(String tag, int index, long memory, long steps) {
            this(tag, index, memory, steps, null, null);
        }

        public EvaluationResult {
            if (subTransactionIndex != null && (subTransactionIndex < 0 || bodyId == null)) {
                throw new IllegalArgumentException("Child estimates require a body ID and a nonnegative index");
            }
        }
    }
}
