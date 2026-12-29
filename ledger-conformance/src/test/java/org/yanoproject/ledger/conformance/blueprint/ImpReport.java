package org.yanoproject.ledger.conformance.blueprint;

import org.yanoproject.ledger.conformance.ConformanceSettings;
import org.yanoproject.ledger.conformance.blueprint.DijkstraImpTest.Corpus;
import org.yanoproject.ledger.conformance.blueprint.DijkstraImpTest.Step;
import org.yanoproject.ledger.conformance.blueprint.DijkstraImpTest.Suite;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Keep separate counts for differential results, boundary checks and upstream assertions. */
final class ImpReport {
    private final StringBuilder rows = new StringBuilder();
    private final StringBuilder trace = new StringBuilder("ID\tRule\tHaskell\tYano\tComparison\tFormal\tException allowed\tExample\n");
    private final List<String> differences = new ArrayList<>();
    private final List<String> empty = new ArrayList<>();
    private final Counts total = new Counts();
    private Counts current = new Counts();

    void example(String id, String name, int steps) {
        if (steps == 0) empty.add("- " + id + " · " + name);
    }

    void record(String id, String name, Step step, String expected, String actual, String boundary) {
        String result;
        if (!actual.equals(boundary == null ? expected : boundary)) {
            result = "difference";
            differences.add(id + " " + name + " expected " + (boundary == null ? expected : boundary) + " got " + actual);
        } else {
            result = boundary == null ? "match" : "boundary";
        }
        trace.append(id).append('\t').append(step.rule()).append('\t').append(expected).append('\t').append(actual)
                .append('\t').append(result).append('\t').append(step.formal()).append('\t')
                .append(step.expectedException()).append('\t').append(name).append('\n');
        current.add(step, result);
        total.add(step, result);
    }

    void finish(Suite suite) {
        assertThat(current.steps).as(suite.suite()).isEqualTo(suite.steps());
        rows.append(current.row(suite.suite(), suite.examples()));
        current = new Counts();
    }

    void write(Corpus corpus) {
        String summary = """
                # W49 Dijkstra replay

                Pinned ledger `%s`, seed %d. See [scope and regeneration](dijkstra-imp.md).
                Counts include setup. Applied and rejected count LEDGER matches. Epoch counts independent
                projections. Boundaries include engine, wire and ledger-version differences. Formal differences are
                upstream results and can overlap any column. Implementation suites have no formal hook.

                | Suite | Examples | Applied | Rejected | Epoch | Boundaries | Differences | Formal differences |
                | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
                """.formatted(corpus.revision(), corpus.seed()) + rows
                + total.row("Total", corpus.suites().stream().mapToInt(Suite::examples).sum())
                + "\nThe step trace is in `ledger-conformance/build/conformance/dijkstra-imp.tsv`.\n"
                + "\n## Examples with no captured LEDGER or NEWEPOCH transition\n\n"
                + String.join("\n", empty) + "\n";
        ConformanceSettings.write("dijkstra-imp.tsv", "conformance.dijkstra.tsv", trace.toString());
        ConformanceSettings.write("dijkstra-imp.md", "conformance.dijkstra.file", summary);
        assertThat(total.steps).isEqualTo(11381);
        assertThat(total.boundaries).isEqualTo(23);
        assertThat(empty).hasSize(30);
        assertThat(differences.stream().limit(12).toList()).as("%s differences, see dijkstra-imp.tsv", differences.size())
                .isEmpty();
    }

    private static final class Counts {
        int steps, applied, rejected, epochs, boundaries, differences, formal;

        void add(Step step, String result) {
            steps++;
            if ("difference".equals(result)) differences++;
            else if ("boundary".equals(result)) boundaries++;
            else if ("NEWEPOCH".equals(step.rule())) epochs++;
            else if (step.failures().isEmpty()) applied++;
            else rejected++;
            if (step.formal().equals("difference") || step.formal().equals("translation failed")) formal++;
        }

        String row(String name, int examples) {
            return "| %s | %d | %d | %d | %d | %d | %d | %d |%n"
                    .formatted(name, examples, applied, rejected, epochs, boundaries, differences, formal);
        }
    }
}
