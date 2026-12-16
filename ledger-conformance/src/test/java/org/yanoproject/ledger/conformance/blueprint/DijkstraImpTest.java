package org.yanoproject.ledger.conformance.blueprint;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.conformance.ConformanceSettings;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder;
import org.yanoproject.ledger.rules.fixtures.blueprint.DijkstraLedgerDecoder.State;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.OverlayLedgerView;
import org.yanoproject.ledger.scripteval.phase2.JulcScriptPhaseEvaluator;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Differential replay of the W49 Haskell LEDGER steps. Each step gets its actual pre-state. */
class DijkstraImpTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern COLLECTION_REASON = Pattern.compile(
            "NoRedeemer|UnsupportedScriptInSubTx PlutusV[123]|RedeemerPointerPointsToNothing");
    private static final String NATIVE = "ENGINE.EraNotSupported Dijkstra native evaluator unavailable";
    private static final String JULC = "ENGINE.EraNotSupported JuLC lacks PV12 arguments";
    private final JulcScriptPhaseEvaluator evaluator = new JulcScriptPhaseEvaluator();

    record Corpus(String revision, String patch, int seed, List<Example> examples, Map<String, String> blobs) {}
    record Example(List<String> path, String status, List<Step> steps) {}
    record Step(String rule, String formal, boolean expectedException, String globals, List<String> failures, Map<String, String> cbor) {}

    @Test
    void compareW49LedgerSteps() throws IOException, NoSuchAlgorithmException {
        byte[] data;
        try (var in = new GZIPInputStream(getClass().getResourceAsStream("/dijkstra/w49-imp.json.gz"))) {
            data = in.readAllBytes();
        }
        var hash = MessageDigest.getInstance("SHA-256");
        assertThat(HEX.formatHex(hash.digest(data)))
                .isEqualTo("212e6cd18d9af8b200db8483a49760f4bb75e192c76f5ab143c839c98f7b254b");
        var corpus = new ObjectMapper().readValue(data, Corpus.class);
        assertThat(corpus.revision()).isEqualTo("7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f");
        try (var patch = getClass().getResourceAsStream("/dijkstra/w49-imp.patch")) {
            assertThat(HEX.formatHex(hash.digest(patch.readAllBytes()))).isEqualTo(corpus.patch());
        }
        assertThat(corpus.seed()).isEqualTo(490012);
        assertThat(corpus.examples()).hasSize(101);
        var blobs = new LinkedHashMap<String, byte[]>();
        corpus.blobs().forEach((id, hex) -> {
            var bytes = HEX.parseHex(hex);
            assertThat(HEX.formatHex(hash.digest(bytes))).isEqualTo(id);
            blobs.put(id, bytes);
        });
        var report = new StringBuilder("| Example | Step | Rule | Haskell | Yano | Comparison | Formal check |\n")
                .append("| --- | --- | --- | --- | --- | --- | --- |\n");
        int steps = 0;
        int accepted = 0;
        int rejected = 0;
        int multiple = 0;
        int exceptions = 0;
        int formalDifferences = 0;
        // One-based positions in the pinned corpus, including setup. Require the exact missing engine.
        var unavailable = new LinkedHashMap<Integer, String>();
        if (!Boolean.getBoolean("yano.nativeGuardEvaluator")) {
            for (int index : List.of(124, 126, 128, 129, 131, 132, 136, 138)) unavailable.put(index, NATIVE);
        }
        if (!Boolean.getBoolean("yano.qualifyJulcDijkstra")) {
            unavailable.put(82, JULC); // phase-2 invalid parent
            unavailable.put(173, JULC); // V4 top-level guard
        }
        int unsupported = 0;
        var differences = new ArrayList<String>();
        for (var example : corpus.examples()) {
            String name = String.join(" / ", example.path().subList(3, example.path().size()));
            if (!example.status().equals("Success") || example.steps().isEmpty()) {
                differences.add(name + " has " + example.steps().size() + " captured steps and status " + example.status());
            }
            int ordinal = 0;
            for (var step : example.steps()) {
                String expected = step.failures().isEmpty() ? "apply" : step.failures().stream()
                        .map(DijkstraImpTest::constructor).collect(Collectors.joining(", "));
                String actual;
                try {
                    actual = replay(step, blobs);
                } catch (LedgerStateUnavailableException missing) {
                    actual = "unavailable " + missing.getMessage();
                } catch (RuntimeException bad) {
                    actual = "replay failed " + bad;
                }
                steps++;
                boolean match = expected.equals(actual);
                String comparison;
                String gap = unavailable.get(steps);
                if (actual.equals(gap)) {
                    unsupported++;
                    comparison = "unsupported";
                } else if (gap != null && match) {
                    comparison = "review resolved gap";
                    differences.add(name + " step " + (ordinal + 1) + " now matches, remove the outdated exception");
                } else if (!match) {
                    comparison = "difference";
                    differences.add(name + " step " + (ordinal + 1) + " expected " + expected + " got " + actual);
                } else if (step.failures().isEmpty()) {
                    accepted++;
                    comparison = "state, fees, donations";
                } else if (step.failures().size() == 1) {
                    rejected++;
                    comparison = "constructor";
                } else {
                    multiple++;
                    comparison = "ordered constructors";
                }
                if (step.expectedException()) exceptions++;
                if (step.formal().equals("difference") || step.formal().equals("translation failed")) {
                    formalDifferences++;
                    assertThat(step.expectedException()).as(name).isTrue();
                }
                report.append("| ").append(name).append(" | ").append(++ordinal).append(" | ").append(step.rule())
                        .append(" | ").append(expected).append(" | ").append(actual).append(" | ")
                        .append(comparison).append(" | ").append(step.formal())
                        .append(step.expectedException() ? " (exception enabled)" : "").append(" |\n");
            }
        }
        String summary = """
                # W49 Dijkstra Imp replay

                Ledger revision `%s` with seed %d. The %d examples include %d transitions, counting setup.

                | Applied with projected state | Rejected with matching constructor | Ordered multiple failures | Unsupported | Differences | Formal discrepancies |
                | --- | --- | --- | --- | --- | --- |
                | %d | %d | %d | %d | %d | %d |

                The comparison uses Haskell results. It checks the blueprint state projection, fees and donations on success.
                Failures are compared by rule and constructor in order, including the script collection reason.
                Unsupported transitions do not count as matches. Full payloads remain available for review.
                The formal hook observed %d discrepancies in the %d steps where upstream enabled
                an expected exception. A joint rejection in that hook does not compare failure details.

                """.formatted(corpus.revision(), corpus.seed(), corpus.examples().size(), steps,
                accepted, rejected, multiple, unsupported, differences.size(), formalDifferences, formalDifferences, exceptions);
        ConformanceSettings.write("dijkstra-imp.md", "conformance.dijkstra.file", summary + report);
        assertThat(differences).isEmpty();
        assertThat(steps).isEqualTo(273);
        assertThat(unsupported).isEqualTo(unavailable.size());
    }

    private String replay(Step step, Map<String, byte[]> blobs) {
        if (!step.rule().equals("LEDGER")) return "unsupported " + step.rule();
        var refs = step.cbor();
        var input = DijkstraLedgerDecoder.input(blobs.get(refs.get("env")));
        State before = DijkstraLedgerDecoder.state(input, blobs.get(refs.get("before")), blobs.get(refs.get("utxo-before")));
        var result = DijkstraChecks.assess(blobs.get(refs.get("signal")), input.env(), before.ledger().view(),
                input.params(), evaluator);
        if (result instanceof DijkstraChecks.Rejected rejected)
            return rejected.failures().stream().map(DijkstraImpTest::observed).collect(Collectors.joining(", "));
        if (!step.failures().isEmpty()) return "apply";
        var applied = (DijkstraChecks.Applied) result;
        var after = DijkstraLedgerDecoder.state(input, blobs.get(refs.get("after")), blobs.get(refs.get("utxo-after")));
        if (!after.fees().subtract(before.fees()).equals(applied.fee())) return "fee difference";
        if (!after.donation().subtract(before.donation()).equals(applied.donation())) return "donation difference";
        var touched = new FinalStateCheck.Touched();
        touched.add(before.ledger().keys());
        touched.add(applied.effects());
        var actual = OverlayLedgerView.over(before.ledger().view()).apply(applied.effects());
        var differences = FinalStateCheck.compare(after.ledger(), actual, touched);
        return differences.isEmpty() ? "apply" : String.join(", ", differences);
    }

    private static String observed(LedgerFailure failure) {
        String name = failure.qualifiedName();
        if (name.equals("ENGINE.EraNotSupported")) return name + " " + failure.detail();
        return withCollectionReason(name, failure.detail());
    }

    private static String withCollectionReason(String name, String detail) {
        if (!name.equals("UTXOS.CollectErrors")) return name;
        String reasons = COLLECTION_REASON.matcher(detail).results().map(match -> match.group())
                .collect(Collectors.joining(", "));
        if (reasons.isEmpty()) throw new IllegalArgumentException("Unknown collection error " + detail);
        return name + " (" + reasons + ")";
    }

    // Follow the W49 injection path to the reporting rule. Inspect nested script collection reasons separately.
    private static String constructor(String failure) {
        String rule = "LEDGER";
        for (String token : failure.split("[() ]+")) {
            switch (token) {
                case "DijkstraSubLedgersFailure" -> rule = "SUBLEDGERS";
                case "SubLedgerFailure" -> rule = "SUBLEDGER";
                case "SubUtxowFailure" -> rule = "SUBUTXOW";
                case "SubUtxoFailure" -> rule = "SUBUTXO";
                case "DijkstraUtxowFailure" -> rule = "UTXOW";
                case "UtxoFailure" -> rule = "UTXO";
                case "UtxosFailure" -> rule = "UTXOS";
                default -> { return withCollectionReason(rule + "." + token, failure); }
            }
        }
        throw new IllegalArgumentException("Unrecognized failure " + failure);
    }
}
