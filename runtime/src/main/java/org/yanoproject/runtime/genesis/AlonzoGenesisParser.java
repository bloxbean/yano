package org.yanoproject.runtime.genesis;

import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import org.yanoproject.api.util.CostModelUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight parser for standard Cardano alonzo-genesis.json files.
 */
@Slf4j
public class AlonzoGenesisParser {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    public static AlonzoGenesisData parse(File file) throws IOException {
        JsonNode root = MAPPER.readTree(file);
        return parseRoot(root);
    }

    private static AlonzoGenesisData parseRoot(JsonNode root) {
        Map<String, Object> costModels = parseCostModels(root.path("costModels"));
        JsonNode prices = root.path("executionPrices");
        NonNegativeInterval priceMemInterval = executionPrice(prices, "prMem", "priceMemory");
        NonNegativeInterval priceStepInterval = executionPrice(prices, "prSteps", "priceSteps");
        BigDecimal priceMem = priceMemInterval != null ? priceMemInterval.safeRatio() : null;
        BigDecimal priceStep = priceStepInterval != null ? priceStepInterval.safeRatio() : null;

        BigInteger maxTxExMem = bigInteger(root.path("maxTxExUnits").path("exUnitsMem"));
        BigInteger maxTxExSteps = bigInteger(root.path("maxTxExUnits").path("exUnitsSteps"));
        BigInteger maxBlockExMem = bigInteger(root.path("maxBlockExUnits").path("exUnitsMem"));
        BigInteger maxBlockExSteps = bigInteger(root.path("maxBlockExUnits").path("exUnitsSteps"));
        BigInteger maxValSize = bigInteger(root.path("maxValueSize"));
        Integer collateralPercent = integer(root.path("collateralPercentage"));
        Integer maxCollateralInputs = integer(root.path("maxCollateralInputs"));
        BigInteger coinsPerUtxoWord = bigInteger(root.path("lovelacePerUTxOWord"));

        log.info("Parsed alonzo genesis: costModels={}, maxTxExMem={}, maxBlockExMem={}, coinsPerUtxoWord={}",
                costModels.size(), maxTxExMem, maxBlockExMem, coinsPerUtxoWord);

        return new AlonzoGenesisData(
                costModels, parseCostModels(root.path("extraConfig").path("costModels")),
                priceMem, priceStep,
                maxTxExMem, maxTxExSteps, maxBlockExMem, maxBlockExSteps,
                maxValSize, collateralPercent, maxCollateralInputs, coinsPerUtxoWord,
                priceMemInterval, priceStepInterval);
    }

    private static Map<String, Object> parseCostModels(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            return null;
        }
        Map<String, Object> parsed = MAPPER.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {});
        return CostModelUtil.canonicalRawCostModels(parsed);
    }

    private static NonNegativeInterval executionPrice(JsonNode prices, String legacyKey, String key) {
        JsonNode node = prices.hasNonNull(legacyKey) ? prices.get(legacyKey) : prices.path(key);
        if (node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) return ConwayGenesisParser.decimalToNonNegativeInterval(node.decimalValue());
        BigInteger numerator = new BigInteger(node.path("numerator").asText("0"));
        BigInteger denominator = new BigInteger(node.path("denominator").asText("1"));
        return new NonNegativeInterval(numerator, denominator);
    }

    private static BigInteger bigInteger(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String value = node.asText(null);
        return value == null || value.isBlank() ? null : new BigInteger(value);
    }

    private static Integer integer(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        return node.asInt();
    }
}
