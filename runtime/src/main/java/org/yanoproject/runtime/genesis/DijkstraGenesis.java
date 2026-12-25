package org.yanoproject.runtime.genesis;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yanoproject.api.util.DijkstraProfile;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Preflight the supplied reference file. Only the enacted hard fork can activate its parameters. */
public final class DijkstraGenesis {
    private static final String TESTNET_11_2 = "ad58e282eff1f48c241faf6319f88ed54843821627a6be69470f05d7904e4601";

    private static final String MUSASHI_W49 = "cd9ee5313a1692e2839762048c2eada8e751ce577ef1d1fd964751a836a21ed4";
    private static final String MUSASHI_W49A = "62db904f6b629c4958faf8b322e25a273b2da0a176f351924437af7e9f141f23";

    // Node 11.3 seats even undelegated pools on this existing chain. A respin has a new genesis.
    private static final String MUSASHI_W51 = "9b64ab35e5d86db3b367cb30e95fa8833f9392dd3eecd3039da07d8d3e247b7e";

    private DijkstraGenesis() {}

    /** Select historical ledger rules only for the original network and genesis bytes. */
    public record Upgrade(ProtocolParamUpdate parameters, String hash) {
        public DijkstraProfile dijkstraProfile(long magic) {
            if (TESTNET_11_2.equals(hash)) {
                if (magic != 6) throw new IllegalArgumentException("The 11.2 Dijkstra genesis requires network magic 6");
                return DijkstraProfile.DIJKSTRA_11_2;
            }
            if (magic == 164 && (MUSASHI_W49.equals(hash) || MUSASHI_W49A.equals(hash))) return DijkstraProfile.W49;
            if (magic == 164 && MUSASHI_W51.equals(hash)) return DijkstraProfile.W51;
            return DijkstraProfile.CURRENT;
        }
    }

    public static ProtocolParamUpdate load(String path) {
        return load(path, null);
    }

    public static ProtocolParamUpdate load(String path, String expectedHash) {
        return read(path, expectedHash).parameters();
    }

    public static Upgrade read(String path, String expectedHash) {
        boolean pinned = expectedHash != null && !expectedHash.isBlank();
        if (path == null || path.isBlank()) {
            if (pinned) throw new IllegalArgumentException("Dijkstra genesis hash requires a genesis file");
            return new Upgrade(null, null);
        }
        try {
            byte[] bytes = Files.readAllBytes(Path.of(path));
            var actual = HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(bytes));
            if (pinned && !actual.equalsIgnoreCase(expectedHash)) {
                throw new IllegalArgumentException("Dijkstra genesis hash mismatch for " + path + ", got " + actual);
            }
            var root = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(bytes);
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
            // cardano-node 12.0.0, ledger-core 1.25.1.0, Dijkstra/PParams.hs and Plutus/CostModels.hs.
            // Preserve the 11.2 schema solely for the original testnet file, never by field inference.
            boolean historical = TESTNET_11_2.equals(actual);
            var model = root.path("plutusV4CostModel");
            int expected = historical ? 251 : 369;
            if (!model.isArray() || model.size() != expected)
                throw new IllegalArgumentException("Expected " + expected + " Plutus V4 costs");
            for (var cost : model) {
                if (!cost.isIntegralNumber() || !cost.canConvertToLong())
                    throw new IllegalArgumentException("Invalid Plutus V4 cost");
            }
            String multiAsset = historical ? "refInputsCostPerMultiAssetPolicy" : "refInputsCostPerMultiAssetByte";
            if (root.has("refInputsCostPerMultiAssetByte") && root.has("refInputsCostPerMultiAssetPolicy"))
                throw new IllegalArgumentException("Ambiguous Dijkstra genesis key 55");
            var units = root.path("maxEndorserBlockExecutionUnits");
            var leverage = root.get("maxPledgeLeverage");
            // The key is required, while a null bootstrap round disables Peras.
            var round = root.required("perasBootstrapRound");
            var parameters = ProtocolParamUpdate.builder()
                    .maxRefScriptSizePerBlock(word(root, "maxRefScriptSizePerBlock", 32))
                    .maxRefScriptSizePerTx(word(root, "maxRefScriptSizePerTx", 32))
                    .refScriptCostStride(word(root, "refScriptCostStride", 32))
                    .refScriptCostMultiplier(ratio(root, "refScriptCostMultiplier"))
                    .maxPledgeLeverage(leverage == null || leverage.isNull() ? Optional.empty()
                            : Optional.of(ratio(root, "maxPledgeLeverage")))
                    .minPoolMargin(unit(root, "minPoolMargin"))
                    .leiosAnnouncementPeriodLength(word(root, "leiosAnnouncementPeriodLength", 32))
                    .leiosVotePeriodLength(word(root, "leiosVotePeriodLength", 32))
                    .leiosDiffusionPeriodLength(word(root, "leiosDiffusionPeriodLength", 32))
                    .leiosCommitteeSize(small(root, "leiosCommitteeSize"))
                    .leiosQuorumStakeThreshold(unit(root, "leiosQuorumStakeThreshold"))
                    .maxEndorserBlockReferencesSize(word(root, "maxEndorserBlockReferencesSize", 32))
                    .maxEndorserBlockTxsSize(word(root, "maxEndorserBlockTxsSize", 32))
                    .maxEndorserBlockExMem(unsigned(units, "memory", 64))
                    .maxEndorserBlockExSteps(unsigned(units, "steps", 64))
                    .maxRefScriptSizePerEndorserBlock(word(root, "maxRefScriptSizePerEndorserBlock", 32))
                    .perasMinCandidateBlockAge(word(root, "perasMinCandidateBlockAge", 64))
                    .perasHealingFactor(ratio(root, "perasHealingFactor"))
                    .perasCertBoost(small(root, "perasCertBoost"))
                    .perasTargetCommitteeSize(small(root, "perasTargetCommitteeSize"))
                    .perasBootstrapRound(Optional.ofNullable(round.isNull()
                            ? null : word(root, "perasBootstrapRound", 32)))
                    .perasQuorumThresholdSafetyMargin(unit(root, "perasQuorumThresholdSafetyMargin"))
                    .refInputsCostPerMultiAssetPolicy(unsigned(root, multiAsset, 64))
                    .refInputsCostPerDatumByte(unsigned(root, "refInputsCostPerDatumByte", 64))
                    .costModels(Map.of(3, model.toString()))
                    .build();
            return new Upgrade(parameters, actual);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot load Dijkstra genesis " + path, e);
        }
    }

    private static BigInteger unsigned(JsonNode root, String key, int bits) {
        JsonNode value = root.get(key);
        if (value == null || value.isNull()) throw new IllegalArgumentException("Missing Dijkstra genesis " + key);
        BigInteger n = value.bigIntegerValue();
        if (!value.isIntegralNumber() || n.signum() < 0 || n.bitLength() > bits) {
            throw new IllegalArgumentException("Invalid Dijkstra genesis " + key);
        }
        return n;
    }

    private static Long word(JsonNode root, String key, int bits) {
        BigInteger n = unsigned(root, key, bits);
        return n.longValue();
    }

    private static Integer small(JsonNode root, String key) {
        BigInteger n = unsigned(root, key, 16);
        return n.intValueExact();
    }

    private static NonNegativeInterval ratio(JsonNode root, String key) {
        JsonNode value = root.get(key);
        if (value == null || value.isNull()) throw new IllegalArgumentException("Missing Dijkstra genesis " + key);
        if (!value.isNumber() || value.decimalValue().signum() < 0) {
            throw new IllegalArgumentException("Invalid Dijkstra genesis " + key);
        }
        var decimal = value.decimalValue();
        if (decimal.scale() < -20 || decimal.scale() > 64) {
            throw new IllegalArgumentException("Dijkstra genesis rational out of range " + key);
        }
        BigInteger numerator = decimal.unscaledValue().multiply(BigInteger.TEN.pow(Math.max(0, -decimal.scale())));
        BigInteger denominator = BigInteger.TEN.pow(Math.max(0, decimal.scale()));
        BigInteger gcd = numerator.gcd(denominator);
        numerator = numerator.divide(gcd);
        denominator = denominator.divide(gcd);
        if (numerator.bitLength() > 64 || denominator.bitLength() > 64) {
            throw new IllegalArgumentException("Dijkstra genesis rational out of range " + key);
        }
        return new NonNegativeInterval(numerator, denominator);
    }

    private static UnitInterval unit(JsonNode root, String key) {
        var ratio = ratio(root, key);
        if (ratio.getNumerator().compareTo(ratio.getDenominator()) > 0) {
            throw new IllegalArgumentException("Invalid Dijkstra genesis " + key);
        }
        return new UnitInterval(ratio.getNumerator(), ratio.getDenominator());
    }
}
