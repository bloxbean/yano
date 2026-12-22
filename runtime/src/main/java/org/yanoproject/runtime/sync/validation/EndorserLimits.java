package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.dijkstra.ExecutionUnitTotal;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;

/** W49 endorser limits. Only the reference-script check requires ledger assessment. */
public final class EndorserLimits {
    private EndorserLimits() {}

    public static void checkCount(int count) {
        if (count == 0) throw new IllegalArgumentException("Empty endorser references");
        DijkstraBody.checkTransactionCount(count);
    }

    public static void checkReferences(int length, ProtocolParamUpdate params) {
        var limit = params.getMaxEndorserBlockReferencesSize();
        if (limit == null) throw new IllegalStateException("Missing endorser reference limit");
        if (length > limit) throw new IllegalArgumentException("Endorser reference byte limit");
    }

    /** EBLEDGERS checks the running total after each LEDGER step, before committing its effects. */
    public static long addReferenceScripts(long previous, DijkstraChecks.Applied step, ProtocolParamUpdate params) {
        var limit = params.getMaxRefScriptSizePerEndorserBlock();
        if (limit == null) throw new IllegalStateException("Missing endorser reference script limit");
        if (previous < 0 || step.referenceScriptBytes() < 0)
            throw new IllegalArgumentException("Negative reference script size");
        long total = Math.addExact(previous, step.referenceScriptBytes());
        if (total > limit) throw new IllegalArgumentException("EbRefScriptsSizeTooBig");
        return total;
    }

    /** Budget checks also apply to historical ledger signals without a wire-level EB. */
    public static void checkTransactions(List<byte[]> transactions, ProtocolParamUpdate params) {
        var bytes = params.getMaxEndorserBlockTxsSize();
        var memory = params.getMaxEndorserBlockExMem();
        var steps = params.getMaxEndorserBlockExSteps();
        if (bytes == null || memory == null || steps == null) {
            throw new IllegalStateException("Missing endorser transaction or execution limits");
        }
        var ids = new HashSet<String>();
        long size = 0;
        var mem = BigInteger.ZERO;
        var cpu = BigInteger.ZERO;
        for (var encoded : transactions) {
            size = Math.addExact(size, encoded.length);
            if (size > bytes) throw new IllegalArgumentException("Endorser transaction byte limit");
            var tx = RawTx.of(encoded);
            if (!ids.add(HexUtil.encodeHexString(tx.txId()))) {
                throw new IllegalArgumentException("Duplicate endorser transaction ID");
            }
            var units = ExecutionUnitTotal.dijkstra(tx);
            mem = mem.add(units.memory());
            cpu = cpu.add(units.steps());
            if (mem.compareTo(memory) > 0 || cpu.compareTo(steps) > 0) {
                throw new IllegalArgumentException("Endorser execution unit limit");
            }
        }
    }
}
