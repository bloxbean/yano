package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.util.List;

final class JulcBatchPhase {
    private JulcBatchPhase() {}

    static ScriptPhaseResult evaluate(JulcMachine machine, byte[] bytes, List<DijkstraScript> scripts,
                                      List<UtxoEntry> inputs, ProtocolParams params, SlotConfig slots) {
        return new ScriptPhaseResult.Rejected(List.of(LedgerFailure.eraNotSupported("JuLC lacks PV12 arguments")));
    }
}
