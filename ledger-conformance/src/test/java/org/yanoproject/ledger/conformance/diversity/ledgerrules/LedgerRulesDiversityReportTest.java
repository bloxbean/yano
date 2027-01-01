package org.yanoproject.ledger.conformance.diversity.ledgerrules;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.conformance.diversity.NodeDiversity;
import org.yanoproject.ledger.conformance.engines.JavaViewEngine;
import org.yanoproject.ledger.conformance.runner.CaseResult;
import org.yanoproject.ledger.conformance.runner.ConformanceCase;
import org.yanoproject.ledger.conformance.runner.ConformanceRunner;
import org.yanoproject.ledger.conformance.runner.ScenarioCases;
import org.yanoproject.ledger.rules.fixtures.amaru.AmaruScenarioLoader;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-060 §3: the {@code ledger-rules} report, engine {@code java-julc} over the pinned Amaru scenarios.
 */
class LedgerRulesDiversityReportTest {

    static final String SCENARIO = "ledger-rules";

    @Test
    void writesTheReport() {
        List<ConformanceCase> cases = ScenarioCases.cases().orElseThrow();
        assertThat(cases).hasSize(AmaruScenarioLoader.EXPECTED_SCENARIOS)
                .allSatisfy(c -> assertThat(c.id()).matches("\\d{5}-.*"));
        assertThat(cases).extracting(c -> c.id().substring(0, 5)).doesNotHaveDuplicates();
        List<CaseResult> results = ConformanceRunner.run(new JavaViewEngine(), cases);

        ObjectNode report = NodeDiversity.report(SCENARIO);
        report.put("dataset_commit", NodeDiversity.commit("node.diversity.ledgerRulesDatasetCommit"));
        ArrayNode entries = report.putArray("scenarios");
        int matched = 0;
        for (CaseResult result : results) {
            String value = LedgerRulesResult.of(result);
            entries.addObject().put("id", result.testCase().id().substring(0, 5)).put("result", value);
            if (LedgerRulesResult.expectedFound(result)) {
                matched++;
            }
        }
        assertThat(results).hasSameSizeAs(cases);
        NodeDiversity.write(SCENARIO, report);
        System.out.printf("ledger-rules: %d of %d match the fixtures%n", matched, results.size());
    }
}
