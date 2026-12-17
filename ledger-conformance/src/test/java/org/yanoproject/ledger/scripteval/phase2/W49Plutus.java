package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.julclang.core.PlutusData;
import org.julclang.core.cbor.PlutusDataCborEncoder;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseEvaluator;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.ledger.scripteval.JulcPlutusDataInit;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Observe the arguments passed to the production CEK machine in the single-threaded Imp replay. */
public final class W49Plutus extends JulcMachine implements ScriptPhaseEvaluator {
    private static final HexFormat HEX = HexFormat.of();
    private record Run(String args, String result) {}
    private record Trace(String signal, List<Run> runs) {}
    private record Export(String revision, int seed, String patch, Map<String, Trace> traces) {}
    private final MessageDigest digest;
    private final Map<String, Trace> traces;
    private String id;
    private List<Run> expected;
    private int index;

    public W49Plutus(InputStream data, InputStream patch, String revision, int seed)
            throws IOException, NoSuchAlgorithmException {
        JulcPlutusDataInit.ensureInitialized();
        digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes;
        try (var gzip = new GZIPInputStream(data)) {
            bytes = gzip.readAllBytes();
        }
        assertThat(HEX.formatHex(digest.digest(bytes)))
                .isEqualTo("6111e17dc89477f9806f931ca68e3e625f97310e380efe82759da5f7254a3d45");
        var export = new ObjectMapper().readValue(bytes, Export.class);
        assertThat(export.revision()).isEqualTo(revision);
        assertThat(export.seed()).isEqualTo(seed);
        assertThat(export.patch()).isEqualTo(HEX.formatHex(digest.digest(patch.readAllBytes())));
        traces = export.traces();
        assertThat(traces).hasSize(334);
    }

    public void begin(String step, byte[] signal) {
        id = step;
        index = 0;
        var trace = traces.remove(step);
        if (trace != null) assertThat(HEX.formatHex(digest.digest(signal))).as(step).isEqualTo(trace.signal());
        expected = trace == null ? List.of() : trace.runs();
    }

    public void end() {
        assertThat(index).as("%s script count", id).isEqualTo(expected.size());
    }

    public void finish() {
        assertThat(traces).isEmpty();
    }

    @Override
    public boolean isWellFormed(int language, byte[] script, int major) {
        return super.isWellFormed(language, script, major);
    }

    @Override
    public ScriptPhaseResult evaluateDijkstra(byte[] bytes, List<DijkstraScript> scripts, List<UtxoEntry> inputs,
                                              ProtocolParams params, SlotConfig slots) {
        return JulcBatchPhase.evaluate(this, bytes, scripts, inputs, params, slots);
    }

    @Override
    public ScriptPhaseResult evaluate(byte[] bytes, Transaction tx, Map<Outpoint, UtxoEntry> inputs,
                                      ProtocolParams params, SlotConfig slots) {
        throw new AssertionError("Expected PV12 batch evaluation");
    }

    @Override
    Outcome run(String hash, int language, byte[] script, int major, int minor, List<Long> costs,
                List<PlutusData> args, long mem, long steps) {
        var outcome = super.run(hash, language, script, major, minor, costs, args, mem, steps);
        assertThat(index).as("%s unexpected script", id).isLessThan(expected.size());
        var ref = expected.get(index++);
        var label = id + "/" + index;
        var a = new CborReader(HEX.parseHex(ref.args()));
        a.readArray(3, "script context");
        assertThat(a.readBytesHex()).as("%s script hash", label).isEqualTo(hash);
        assertThat(a.readInt() + 1).as("%s language", label).isEqualTo(language);
        if (language <= 2) a.readArray(args.size(), "legacy arguments");
        else assertThat(args).as(label).hasSize(1);
        for (int i = 0; i < args.size(); i++)
            assertThat(PlutusDataCborEncoder.encode(args.get(i))).as("%s argument %s", label, i)
                    .isEqualTo(a.readRaw());
        assertThat(a.atEnd()).as("%s trailing argument", label).isTrue();

        var r = new CborReader(HEX.parseHex(ref.result()));
        r.readArray(3, "evaluation");
        r.readArray(2, "declared units");
        assertThat(mem).as("%s declared memory", label).isEqualTo(r.readUint());
        assertThat(steps).as("%s declared CPU", label).isEqualTo(r.readUint());
        long count = r.readArray();
        var logs = new ArrayList<String>();
        for (long i = 0; r.hasNext(count, i); i++) logs.add(r.readText());
        assertThat(outcome.logs()).as("%s logs", label).isEqualTo(logs);
        assertThat(outcome.success()).as("%s verdict", label).isEqualTo(r.readStrictMaybeHeader());
        if (outcome.success()) {
            r.readArray(2, "consumed units");
            assertThat(outcome.mem()).as("%s consumed memory", label).isEqualTo(r.readUint());
            assertThat(outcome.steps()).as("%s consumed CPU", label).isEqualTo(r.readUint());
        }
        assertThat(r.atEnd()).as("%s trailing evaluation", label).isTrue();
        return outcome;
    }
}
