package org.yanoproject.ledger.scripteval.phase2;

import com.bloxbean.cardano.client.util.HexUtil;
import org.julclang.core.Constant;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.julclang.core.Term;
import org.julclang.core.flat.UplcFlatEncoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.yanoproject.ledger.rules.conway.utxow.PlutusScriptDecoder;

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
