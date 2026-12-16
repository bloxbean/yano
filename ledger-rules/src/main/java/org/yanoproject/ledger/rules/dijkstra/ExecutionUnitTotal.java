package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;

import java.math.BigInteger;
import java.util.List;

/** Declared execution units for block selection and transaction validation. */
public record ExecutionUnitTotal(BigInteger memory, BigInteger steps) {
    public static final ExecutionUnitTotal ZERO = new ExecutionUnitTotal(BigInteger.ZERO, BigInteger.ZERO);

    public static ExecutionUnitTotal dijkstra(RawTx parent) {
        var total = ZERO.addBody(parent);
        for (var child : parent.body(Era.Dijkstra).subTransactions()) {
            total = total.addBody(child);
        }
        return total;
    }

    private ExecutionUnitTotal addBody(RawTx member) {
        var mem = memory;
        var cpu = steps;
        for (var redeemer : member.witnessSet(Era.Dijkstra).redeemers().orElse(List.of())) {
            var units = redeemer.units();
            mem = mem.add(units.mem());
            cpu = cpu.add(units.steps());
        }
        return new ExecutionUnitTotal(mem, cpu);
    }
}
