package org.yanoproject.runtime.config;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

/**
 * Tests for {@link DefaultEpochParamProvider} factory and firstNonByronSlot resolution.
 */
class DefaultEpochParamProviderTest {

    private static final String GENESIS_DIR = "../app/config/network/";

    private static String genesis(String network, String file) {
        return GENESIS_DIR + network + "/" + file;
    }

    // --- Factory from NetworkGenesisConfig ---

    @Nested
    class FromNetworkGenesisConfig {

        @Test
        void preview_correctEpochLength() {
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    genesis("preview", "byron-genesis.json"),
                    null,
                    genesis("preview", "conway-genesis.json"));

            long firstNonByronSlot = DefaultEpochParamProvider.resolveFirstNonByronSlot(
                    config.getNetworkMagic(), config.hasByronGenesis());

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, firstNonByronSlot);

            assertThat(provider.getEpochLength()).isEqualTo(86400);
            assertThat(provider.getByronSlotsPerEpoch()).isEqualTo(4320);
            assertThat(provider.getShelleyStartSlot()).isEqualTo(0);
            assertThat(provider.getSecurityParam()).isEqualTo(432);
        }

        @Test
        void preview_correctProtocolParams() {
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null, null);

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            assertThat(provider.getRho(0)).isEqualByComparingTo(new BigDecimal("0.003"));
            assertThat(provider.getTau(0)).isEqualByComparingTo(new BigDecimal("0.2"));
            assertThat(provider.getA0(0)).isEqualByComparingTo(new BigDecimal("0.3"));
            assertThat(provider.getNOpt(0)).isEqualTo(150);
            assertThat(provider.getMinPoolCost(0)).isEqualTo(BigInteger.valueOf(340000000));
            assertThat(provider.getKeyDeposit(0)).isEqualTo(BigInteger.valueOf(2000000));
            assertThat(provider.getPoolDeposit(0)).isEqualTo(BigInteger.valueOf(500000000));
        }

        @Test
        void preview_conwayParams() {
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null,
                    genesis("preview", "conway-genesis.json"));

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            assertThat(provider.getGovActionLifetime(0)).isEqualTo(30);
            assertThat(provider.getDRepActivity(0)).isEqualTo(20);
            assertThat(provider.getDRepDeposit(0)).isEqualTo(BigInteger.valueOf(500000000));
            assertThat(provider.getCommitteeMinSize(0)).isEqualTo(0);
        }

        @Test
        void preview_drepVotingThresholds_loadedFromConwayGenesis() {
            // Regression guard for preview epoch-967: ensure that the DefaultEpochParamProvider
            // actually returns the dRepVotingThresholds loaded from preview's conway-genesis.json.
            // If this test fails, Yano will fall back to BigDecimal.ONE fail-safe at ratification
            // time and proposals will never ratify past PV10.
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null,
                    genesis("preview", "conway-genesis.json"));

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            var dt = provider.getDrepVotingThresholds(0);
            assertThat(dt)
                    .as("Conway genesis drep voting thresholds must be populated for preview")
                    .isNotNull();
            // ppGovGroup = 0.75 — this is the specific value that exposed the preview-967 bug
            // when the prior code fell back to 0.67.
            assertThat(dt.getDvtPPGovGroup().safeRatio())
                    .as("dvtPPGovGroup must equal 0.75 (preview Conway spec)")
                    .isEqualByComparingTo("0.75");
            // Spot-check a couple of other fields to catch wholesale mapping bugs.
            assertThat(dt.getDvtMotionNoConfidence().safeRatio()).isEqualByComparingTo("0.67");
            assertThat(dt.getDvtUpdateToConstitution().safeRatio()).isEqualByComparingTo("0.75");
        }

        @Test
        void preview_poolVotingThresholds_loadedFromConwayGenesis() {
            // Mirror of the DRep test: verify SPO thresholds are loaded. Without these,
            // SPO-required actions (HardFork initiation, security-group param changes)
            // would never ratify.
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null,
                    genesis("preview", "conway-genesis.json"));

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            var pt = provider.getPoolVotingThresholds(0);
            assertThat(pt)
                    .as("Conway genesis pool voting thresholds must be populated for preview")
                    .isNotNull();
            assertThat(pt.getPvtPPSecurityGroup().safeRatio()).isEqualByComparingTo("0.51");
            assertThat(pt.getPvtHardForkInitiation().safeRatio()).isEqualByComparingTo("0.51");
            assertThat(pt.getPvtMotionNoConfidence().safeRatio()).isEqualByComparingTo("0.51");
        }

        @Test
        void devnet_pv11ProtocolVersionAndCostModelsLoadedFromGenesis() {
            var config = NetworkGenesisConfig.load(
                    genesis("devnet", "shelley-genesis.json"),
                    null,
                    genesis("devnet", "alonzo-genesis.json"),
                    genesis("devnet", "conway-genesis.json"));

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            assertThat(provider.getProtocolMajor(0)).isEqualTo(11);
            assertThat(provider.getProtocolMinor(0)).isZero();
            assertThat((List<?>) provider.getAlonzoCostModels(0).get("PlutusV1")).hasSize(332);
            assertThat((List<?>) provider.getAlonzoCostModels(0).get("PlutusV2")).hasSize(332);
            assertThat((List<?>) provider.getConwayCostModels(0).get("PlutusV3")).hasSize(350);
            assertThat(provider.getCostModels(0)).containsKeys("PlutusV1", "PlutusV2", "PlutusV3");
        }

        @Test
        void directConwayStartAppliesExtraModelsAfterTheEraDefaults(@TempDir Path dir) throws IOException {
            var alonzo = dir.resolve("alonzo.json");
            Files.writeString(alonzo, """
                    {
                      "costModels": {"PlutusV1": [1], "PlutusV2": [2]},
                      "extraConfig": {"costModels": {"PlutusV1": [10], "PlutusV3": [30]}}
                    }
                    """);
            var config = NetworkGenesisConfig.load(genesis("devnet", "shelley-genesis.json"), null,
                    alonzo.toString(), genesis("devnet", "conway-genesis.json"));
            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            assertThat(provider.getCostModelsRaw(0)).containsEntry("PlutusV1", List.of(10L))
                    .containsEntry("PlutusV2", List.of(2L)).containsEntry("PlutusV3", List.of(30L));
            assertThat(provider.getConwayCostModels(0)).containsEntry("PlutusV3", List.of(30L));
        }

        @Test
        void onlyInjectExtraModelsWhenStartingAtOrAfterAlonzo(@TempDir Path dir) throws IOException {
            var alonzo = dir.resolve("alonzo.json");
            Files.writeString(alonzo, """
                    {
                      "costModels": {"PlutusV1": [1]},
                      "extraConfig": {"costModels": {"PlutusV1": [10]}}
                    }
                    """);

            var shelley = NetworkGenesisConfig.load(genesis("preprod", "shelley-genesis.json"), null,
                    alonzo.toString(), null);
            var direct = NetworkGenesisConfig.load(genesis("preview", "shelley-genesis.json"), null,
                    alonzo.toString(), null);
            assertThat(DefaultEpochParamProvider.fromNetworkGenesisConfig(shelley, 0).getAlonzoCostModels(0))
                    .containsEntry("PlutusV1", List.of(1L));
            assertThat(DefaultEpochParamProvider.fromNetworkGenesisConfig(direct, 0).getAlonzoCostModels(0))
                    .containsEntry("PlutusV1", List.of(10L));
        }

        @Test
        void preprod_correctEpochLength() {
            var config = NetworkGenesisConfig.load(
                    genesis("preprod", "shelley-genesis.json"),
                    genesis("preprod", "byron-genesis.json"),
                    null, null);

            long firstNonByronSlot = DefaultEpochParamProvider.resolveFirstNonByronSlot(
                    config.getNetworkMagic(), config.hasByronGenesis());

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, firstNonByronSlot);

            assertThat(provider.getEpochLength()).isEqualTo(432000);
            assertThat(provider.getByronSlotsPerEpoch()).isEqualTo(21600);
            assertThat(provider.getShelleyStartSlot()).isEqualTo(86400);
            assertThat(provider.getSecurityParam()).isEqualTo(2160);
        }

        @Test
        void mainnet_correctEpochLength() {
            var config = NetworkGenesisConfig.load(
                    genesis("mainnet", "shelley-genesis.json"),
                    genesis("mainnet", "byron-genesis.json"),
                    null, null);

            long firstNonByronSlot = DefaultEpochParamProvider.resolveFirstNonByronSlot(
                    config.getNetworkMagic(), config.hasByronGenesis());

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, firstNonByronSlot);

            assertThat(provider.getEpochLength()).isEqualTo(432000);
            assertThat(provider.getByronSlotsPerEpoch()).isEqualTo(21600);
            assertThat(provider.getShelleyStartSlot()).isEqualTo(4492800);
            assertThat(provider.getSecurityParam()).isEqualTo(2160);
        }

        @Test
        void noConwayGenesis_usesDefaults() {
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null, null);

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            // Interface defaults for Conway
            assertThat(provider.getGovActionLifetime(0)).isEqualTo(6);
            assertThat(provider.getCommitteeMinSize(0)).isEqualTo(7);
            assertThat(provider.getCommitteeMaxTermLength(0)).isEqualTo(146);
        }

        @Test
        void getEpochSlotCalc_consistent() {
            var config = NetworkGenesisConfig.load(
                    genesis("preview", "shelley-genesis.json"),
                    null, null, null);

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);
            var calc = provider.getEpochSlotCalc();

            assertThat(calc.shelleyEpochLength()).isEqualTo(86400);
            assertThat(calc.slotToEpoch(864004)).isEqualTo(10); // THE preview bug guard
        }
    }

    // --- firstNonByronSlot resolution ---

    @Nested
    class ResolveFirstNonByronSlot {

        @Test
        void mainnet_returns4492800() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(764824073, true))
                    .isEqualTo(4492800);
        }

        @Test
        void preprod_returns86400() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(1, true))
                    .isEqualTo(86400);
        }

        @Test
        void preview_returns0() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(2, true))
                    .isEqualTo(0);
        }

        @Test
        void sanchonet_returns0() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(4, true))
                    .isEqualTo(0);
        }

        @Test
        void unknownNetwork_noByronGenesis_returns0() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(99999, false))
                    .isEqualTo(0);
        }

        @Test
        void unknownNetwork_withByronGenesis_returns0ForDevnetPolicy() {
            assertThat(DefaultEpochParamProvider.resolveFirstNonByronSlot(99999, true))
                    .isEqualTo(0);
        }
    }

    // --- Sanchonet Conway params ---

    @Nested
    class SanchonetConwayParams {

        @Test
        void correctConwayValues() {
            var config = NetworkGenesisConfig.load(
                    "src/main/resources/genesis/sanchonet/shelley-genesis.json",
                    null, null,
                    "src/main/resources/genesis/sanchonet/conway-genesis.json");

            var provider = DefaultEpochParamProvider.fromNetworkGenesisConfig(config, 0);

            assertThat(provider.getCommitteeMinSize(0)).isEqualTo(0);
            assertThat(provider.getCommitteeMaxTermLength(0)).isEqualTo(1000);
            assertThat(provider.getGovActionLifetime(0)).isEqualTo(60);
            assertThat(provider.getGovActionDeposit(0)).isEqualTo(new BigInteger("100000000000"));
            assertThat(provider.getDRepDeposit(0)).isEqualTo(BigInteger.valueOf(500000000));
            assertThat(provider.getDRepActivity(0)).isEqualTo(20);
        }
    }
}
