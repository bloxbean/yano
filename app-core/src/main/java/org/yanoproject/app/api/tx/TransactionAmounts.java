package org.yanoproject.app.api.tx;

import com.bloxbean.cardano.yaci.core.model.Era;
import org.yanoproject.api.chain.BlockTransactions;

import java.math.BigInteger;

/** REST reports declared amounts through Conway and applied amounts for Dijkstra batches. */
public record TransactionAmounts(BigInteger fee, BigInteger outputLovelace, int outputCount) {
    public static TransactionAmounts of(Era era, BlockTransactions.Entry effect) {
        var fee = era == Era.Dijkstra ? effect.fee() : effect.body().getFee();
        var outputs = era == Era.Dijkstra ? effect.createdOutputs() : effect.body().getOutputs();
        BigInteger lovelace = BigInteger.ZERO;
        if (outputs != null) {
            for (var output : outputs) {
                if (output.getAmounts() == null) continue;
                for (var amount : output.getAmounts()) {
                    if ("lovelace".equals(amount.getUnit()) && amount.getQuantity() != null) {
                        lovelace = lovelace.add(amount.getQuantity());
                    }
                }
            }
        }
        return new TransactionAmounts(fee == null ? BigInteger.ZERO : fee, lovelace,
                outputs == null ? 0 : outputs.size());
    }
}
