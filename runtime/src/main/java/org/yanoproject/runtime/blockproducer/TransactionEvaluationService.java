package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.ScriptReferenceResolverScope;
import org.yanoproject.ledger.rules.TransactionEvaluator;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * Service that resolves UTxOs and delegates to {@link TransactionEvaluator}
 * for Plutus script evaluation (ExUnits computation).
 */
@Slf4j
public class TransactionEvaluationService {

    @FunctionalInterface
    public interface UtxoView {
        Map<Outpoint, org.yanoproject.api.utxo.model.Utxo> resolve(
                Collection<Outpoint> outpoints);
    }

    private final TransactionEvaluator evaluator;
    private final UtxoState utxoState;

    public TransactionEvaluationService(TransactionEvaluator evaluator, UtxoState utxoState) {
        this.evaluator = evaluator;
        this.utxoState = utxoState;
    }

    /**
     * Evaluate Plutus scripts in the given transaction.
     * Resolves all inputs (regular + reference + collateral) from UtxoState.
     *
     * @param txCbor raw CBOR bytes of the transaction
     * @return evaluation results per redeemer
     * @throws Exception on deserialization, UTxO resolution, or evaluation failure
     */
    public List<TransactionEvaluator.EvaluationResult> evaluate(byte[] txCbor) throws Exception {
        return evaluate(txCbor, outpoints -> {
            Map<Outpoint, org.yanoproject.api.utxo.model.Utxo> resolved =
                    new LinkedHashMap<>();
            for (Outpoint outpoint : outpoints) {
                utxoState.getUtxo(outpoint).ifPresent(utxo -> resolved.put(outpoint, utxo));
            }
            return resolved;
        });
    }

    /**
     * Evaluate against a caller-provided stable UTXO view. The view is resolved
     * before phase-2 evaluation so its synchronization does not span evaluator
     * execution.
     */
    public List<TransactionEvaluator.EvaluationResult> evaluate(
            byte[] txCbor, UtxoView utxoView) throws Exception {
        Transaction transaction = Transaction.deserialize(txCbor);

        // Collect all inputs: regular + reference + collateral
        Set<Utxo> inputUtxos = new HashSet<>();
        List<org.yanoproject.api.utxo.model.Utxo> resolvedInputUtxos =
                new ArrayList<>();
        Set<Outpoint> requiredOutpoints = new LinkedHashSet<>();
        var children = transaction.getBody().getSubTransactions();
        boolean batch = children != null && !children.isEmpty();
        if (batch) {
            for (var child : children) collectInputs(child.getBody(), requiredOutpoints);
        }
        collectInputs(transaction.getBody(), requiredOutpoints);

        Map<Outpoint, org.yanoproject.api.utxo.model.Utxo> resolved =
                Objects.requireNonNull(utxoView, "utxoView").resolve(requiredOutpoints);
        if (resolved == null) resolved = Map.of();

        for (Outpoint op : requiredOutpoints) {
            var yaciUtxo = resolved.get(op);
            if (yaciUtxo == null) {
                throw new IllegalArgumentException("UTXO not found: " + op.txHash() + "#" + op.index());
            }

            resolvedInputUtxos.add(yaciUtxo);
            inputUtxos.add(UtxoMapper.toCclUtxo(yaciUtxo));
        }

        try (var ignored = ScriptReferenceResolverScope.open(resolvedInputUtxos)) {
            return batch ? evaluator.evaluateBatch(txCbor, inputUtxos) : evaluator.evaluate(txCbor, inputUtxos);
        }
    }

    private static void collectInputs(TransactionBody body, Set<Outpoint> points) {
        collect(body.getInputs(), points);
        collect(body.getReferenceInputs(), points);
        collect(body.getCollateral(), points);
    }

    private static void collect(Collection<TransactionInput> inputs, Set<Outpoint> points) {
        if (inputs == null) return;
        for (var input : inputs) points.add(new Outpoint(input.getTransactionId(), input.getIndex()));
    }
}
