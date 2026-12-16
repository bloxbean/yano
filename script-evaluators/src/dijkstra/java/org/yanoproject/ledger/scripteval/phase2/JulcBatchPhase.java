package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.ValueUtil;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.util.HexUtil;
import org.julclang.clientlib.eval.BadTranslationException;
import org.julclang.clientlib.eval.JulcTransactionEvaluator;
import org.julclang.clientlib.eval.JulcTransactionEvaluator.ScriptArguments;
import org.julclang.vm.PlutusLanguage;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptCollection;
import org.yanoproject.ledger.rules.phase2.ScriptOutcome;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.ledger.scripteval.JulcTxEvaluator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalInt;

/** Execute only after every translated argument agrees with phase one's independently resolved pointer and hash. */
final class JulcBatchPhase {
    private JulcBatchPhase() {}

    private record Pointer(String id, OptionalInt child, int tag, long index) {}

    static ScriptPhaseResult evaluate(JulcMachine machine, byte[] bytes, List<DijkstraScript> scripts,
                                      List<UtxoEntry> inputs, ProtocolParams params, SlotConfig slots) {
        if (!Integer.valueOf(12).equals(params.getProtocolMajorVer()) || params.getProtocolMinorVer() == null)
            return unsupported("Missing PV12 protocol version");
        var languages = new HashMap<String, PlutusLanguage>();
        var expected = new HashMap<Pointer, DijkstraScript>();
        for (var task : scripts) {
            var r = task.redeemer();
            var key = new Pointer(task.bodyId(), task.child(), r.tag(), r.index());
            if (expected.put(key, task) != null) return unsupported("Duplicate ledger pointer " + key);
            var script = task.script();
            languages.put(script.hashHex(), JulcMachine.language(script.language()));
            if (params.getCostModelsRaw() == null || params.getCostModelsRaw().getOrDefault(
                    script.languageName(), List.of()).isEmpty())
                return reject(ConwayPredicate.COLLECT_ERRORS.failure("NoCostModel " + script.languageName()));
        }
        var utxos = new HashSet<Utxo>();
        for (var entry : inputs) utxos.add(utxo(entry));
        List<ScriptArguments> arguments;
        try {
            arguments = JulcTransactionEvaluator.dijkstraArguments(bytes, utxos,
                    JulcTxEvaluator.toJulcSlotConfig(slots), languages);
        } catch (IllegalArgumentException e) {
            if (e.getCause() instanceof BadTranslationException bad)
                return reject(ConwayPredicate.COLLECT_ERRORS.failure("BadTranslation " + bad.contextError()));
            return unsupported("JuLC PV12 translation unavailable: " + e.getMessage());
        }
        var prepared = new HashMap<DijkstraScript, ScriptArguments>();
        for (var args : arguments) {
            var key = new Pointer(args.txId(), args.subTransactionIndex(), args.tag().value, args.index());
            var task = expected.remove(key);
            if (task == null || !task.script().hashHex().equals(args.scriptHash()))
                return unsupported("JuLC and the ledger disagree at " + key);
            prepared.put(task, args);
        }
        if (!expected.isEmpty()) return unsupported("Untranslated ledger pointers " + expected.keySet());

        List<ScriptOutcome> outcomes = new ArrayList<>();
        for (var task : scripts) {
            var script = task.script();
            var r = task.redeemer();
            var purpose = task.bodyId() + "/" + ScriptCollection.purposeName(r.tag());
            var version = ScriptCollection.plutusCoreVersionError(script.language(), script.bytes(), 12);
            if (version.isPresent()) {
                outcomes.add(new ScriptOutcome(purpose, (int) r.index(), false, 0, 0, List.of(), version.get()));
                return new ScriptPhaseResult.Failed(outcomes);
            }
            var result = machine.run(script.hashHex(), script.language(), script.bytes(), 12, params.getProtocolMinorVer(),
                    ScriptCollection.costModel(params, script.language()), prepared.get(task).arguments(),
                    ScriptCollection.budget(r.mem()), ScriptCollection.budget(r.steps()));
            outcomes.add(new ScriptOutcome(purpose, (int) r.index(), result.success(), result.mem(), result.steps(),
                    result.logs(), result.error()));
            if (!result.success()) return new ScriptPhaseResult.Failed(outcomes);
        }
        return new ScriptPhaseResult.Passed(outcomes);
    }

    private static Utxo utxo(UtxoEntry entry) {
        var out = entry.output();
        byte[] inline = entry.inlineDatumCbor();
        if (inline == null && out.getInlineDatum() != null) inline = out.getInlineDatum().serializeToBytes();
        return Utxo.builder().txHash(entry.outpoint().txHash()).outputIndex(entry.outpoint().index())
                .address(out.getAddress()).amount(ValueUtil.toAmountList(out.getValue()))
                .dataHash(out.getDatumHash() == null ? null : HexUtil.encodeHexString(out.getDatumHash()))
                .inlineDatum(inline == null ? null : HexUtil.encodeHexString(inline))
                .referenceScriptHash(out.getScriptRef() == null ? null
                        : RawScript.fromScriptRef(out.getScriptRef(), Era.Dijkstra).hashHex()).build();
    }

    private static ScriptPhaseResult unsupported(String reason) {
        return reject(LedgerFailure.eraNotSupported(reason));
    }

    private static ScriptPhaseResult reject(LedgerFailure failure) {
        return new ScriptPhaseResult.Rejected(List.of(failure));
    }
}
