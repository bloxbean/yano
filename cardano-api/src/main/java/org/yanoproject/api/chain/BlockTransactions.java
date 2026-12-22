package org.yanoproject.api.chain;

import com.bloxbean.cardano.yaci.core.model.AuxData;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Ledger effects in application order. Invalid indexes always refer to enclosing transactions. */
public final class BlockTransactions {
    private BlockTransactions() {}

    /** effectIndex orders state changes within the block. parentIndex addresses the wire arrays. */
    public record Entry(int effectIndex, int parentIndex, TransactionBody parent, int subIndex, TransactionBody body,
                        Witnesses witnesses, AuxData auxiliary, boolean invalid, boolean endorser) {
        public boolean topLevel() { return subIndex < 0; }
        public Set<TransactionInput> spentInputs() {
            var inputs = invalid ? body.getCollateralInputs() : body.getInputs();
            return inputs == null ? Set.of() : inputs;
        }
        public List<TransactionOutput> createdOutputs() {
            if (invalid) return body.getCollateralReturn() == null ? List.of() : List.of(body.getCollateralReturn());
            return body.getOutputs() == null ? List.of() : body.getOutputs();
        }
        public BigInteger fee() {
            if (!topLevel()) return null;
            return invalid ? body.getTotalCollateral() : body.getFee();
        }
        public boolean first() {
            return subIndex == 0 || (topLevel() && (invalid || parent.getSubTransactions() == null
                    || parent.getSubTransactions().isEmpty()));
        }
    }

    public static Optional<Entry> find(Block block, String hash) {
        return effects(block, block.getEra()).stream()
                .filter(entry -> hash.equalsIgnoreCase(entry.body().getTxHash())).findFirst();
    }

    public static List<Entry> effects(Block block, Era era) {
        var parents = block.getTransactionBodies();
        if (parents == null || parents.isEmpty()) return List.of();
        var invalid = block.getInvalidTransactions() == null ? Set.of() : Set.copyOf(block.getInvalidTransactions());
        boolean eb = block.getLeiosEndorserBlock() != null;
        var result = new ArrayList<Entry>(parents.size());
        for (int i = 0; i < parents.size(); i++) {
            var parent = parents.get(i);
            var children = parent.getSubTransactions();
            if (era == Era.Dijkstra && !invalid.contains(i) && children != null && !children.isEmpty()) {
                Set<String> produced = new HashSet<>();
                Set<TransactionInput> spent = new HashSet<>();
                if (parent.getTxHash() == null) throw new IllegalArgumentException("Missing batch ID");
                produced.add(parent.getTxHash());
                for (var child : children) {
                    var body = child.getBody();
                    if (body == null || body.getTxHash() == null || !produced.add(body.getTxHash())
                            || (body.getSubTransactions() != null && !body.getSubTransactions().isEmpty())) {
                        throw new IllegalArgumentException("Malformed sub-transaction or duplicate batch ID");
                    }
                }
                for (int j = 0; j < children.size(); j++) {
                    var child = children.get(j);
                    checkInputs(child.getBody(), produced, spent);
                    result.add(new Entry(result.size(), i, parent, j, child.getBody(), child.getWitnesses(), child.getAuxData(), false, eb));
                }
                checkInputs(parent, produced, spent);
            }
            var witnesses = block.getTransactionWitness();
            result.add(new Entry(result.size(), i, parent, -1, parent,
                    witnesses != null && i < witnesses.size() ? witnesses.get(i) : null,
                    block.getAuxiliaryDataMap() == null ? null : block.getAuxiliaryDataMap().get(i),
                    invalid.contains(i), eb));
        }
        return result;
    }

    private static void checkInputs(TransactionBody body, Set<String> produced, Set<TransactionInput> spent) {
        if (body.getInputs() != null) for (var input : body.getInputs()) {
            if (produced.contains(input.getTransactionId()) || !spent.add(input)) {
                throw new IllegalArgumentException("Unavailable batch input " + input);
            }
        }
        if (body.getReferenceInputs() != null) for (var input : body.getReferenceInputs()) {
            if (produced.contains(input.getTransactionId())) {
                throw new IllegalArgumentException("Unavailable batch reference " + input);
            }
        }
    }
}
