package org.yanoproject.runtime.genesis;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Preflight the supplied reference file. Only the enacted hard fork can activate its parameters. */
public final class DijkstraGenesis {
    private DijkstraGenesis() {}

    public static void validate(String path) {
        if (path == null || path.isBlank()) return;
        try {
            var root = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(Path.of(path).toFile());
            if (root == null || !root.isObject()) throw new IllegalArgumentException("Expected a Dijkstra genesis object");
            for (String key : List.of("maxRefScriptSizePerBlock", "maxRefScriptSizePerTx", "refScriptCostStride")) {
                var value = root.path(key);
                if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
                    throw new IllegalArgumentException("Invalid Dijkstra genesis " + key);
                }
            }
            var multiplier = root.path("refScriptCostMultiplier");
            if (!multiplier.isNumber() || multiplier.decimalValue().signum() <= 0) {
                throw new IllegalArgumentException("Invalid Dijkstra genesis refScriptCostMultiplier");
            }
            var model = root.get("plutusV4CostModel");
            if (model != null) {
                if (!model.isArray() || model.isEmpty()) throw new IllegalArgumentException("Invalid Plutus V4 model");
                for (var cost : model) {
                    if (!cost.isIntegralNumber() || !cost.canConvertToLong()) {
                        throw new IllegalArgumentException("Invalid Plutus V4 cost");
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot load Dijkstra genesis " + path, e);
        }
    }
}
