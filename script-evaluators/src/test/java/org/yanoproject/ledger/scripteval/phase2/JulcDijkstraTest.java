package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.util.HexUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.yanoproject.ledger.rules.conway.utxow.PlutusScriptDecoder;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JulcDijkstraTest {
    private final JulcMachine machine = new JulcMachine();

    @Test
    void v4BeforeActivationIsRejected() {
        assertThat(machine.isWellFormed(4, HexUtil.decodeHexString("450101002499"), 11)).isFalse();
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.qualifyJulcDijkstra", matches = "true")
    void releasePricesMatchGuardEstimationAndEnforceBothBudgetDimensions() throws IOException {
        var mapper = new ObjectMapper();
        List<Long> costs;
        try (var stream = getClass().getResourceAsStream("/dijkstra/w49-release-genesis.json")) {
            var vector = mapper.readTree(stream).required("plutusV4CostModel");
            costs = Arrays.asList(mapper.treeToValue(vector, Long[].class));
        }
        assertThat(costs).hasSize(369);
        var unit = HexUtil.decodeHexString("450102002499");
        var args = List.of(PlutusData.constr(0));
        var result = machine.run("guard", 4, unit, 12, 0, costs, args, 500, 64_100);
        assertThat(result.success()).as(result.error()).isTrue();
        assertThat(result.steps()).isEqualTo(64_100);
        assertThat(result.mem()).isEqualTo(500);
        assertThat(machine.run("guard", 4, unit, 12, 0, costs, args, 499, 64_100).success()).isFalse();
        assertThat(machine.run("guard", 4, unit, 12, 0, costs, args, 500, 64_099).success()).isFalse();
        var repriced = machine.run("guard", 4, unit, 12, 0, Collections.nCopies(369, 1L), args, 5, 5);
        assertThat(repriced.success()).as(repriced.error()).isTrue();
        assertThat(machine.run("guard", 4, unit, 12, 0, costs, args, 5, 5).success()).isFalse();
    }

    @Test
    @EnabledIfSystemProperty(named = "yano.qualifyJulcDijkstra", matches = "true")
    void suppliedPv12ModelsAndUnitRuleSurviveSwitchingTargets() {
        var args = List.of(PlutusData.constr(0));
        var unit = HexUtil.decodeHexString("450102002499");
        var integer = JulcMachine.cborBytes(UplcFlatEncoder.encodeProgram(
                new Program(1, 2, 0, Term.lam("ctx", Term.const_(Constant.integer(9))))));
        for (int language : new int[]{1, 2, 3, 4, 3, 2, 1}) {
            var prices = Collections.nCopies(language <= 2 ? 351 : 369, 1L);
            assertThat(PlutusScriptDecoder.isWellFormed(language, unit, 12)).isTrue();
            assertThat(machine.isWellFormed(language, unit, 12)).isTrue();
            var result = machine.run("unit", language, unit, 12, 0, prices, args, 50, 50);
            assertThat(result.success()).as(result.error()).isTrue();
            assertThat(result.mem()).isPositive();
            assertThat(result.steps()).isPositive();
            var exhausted = machine.run("unit", language, unit, 12, 0, prices, args,
                    result.mem(), result.steps() - 1);
            assertThat(exhausted.success()).isFalse();
            var nonUnit = machine.run("integer", language, integer, 12, 0, prices, args, 50, 50);
            assertThat(nonUnit.success()).isEqualTo(language <= 2);
            if (language >= 3) assertThat(nonUnit.error()).contains("InvalidReturnValue");
        }
        assertThat(machine.isWellFormed(4, HexUtil.decodeHexString("45010200249900"), 12)).isFalse();
    }
}
