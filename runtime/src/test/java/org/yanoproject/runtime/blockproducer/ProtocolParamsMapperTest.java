package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.yanoproject.api.EpochParamProvider;
import org.yanoproject.api.model.ProtocolParamsSnapshot;
import org.yanoproject.api.model.ReferenceScriptParams;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProtocolParamsMapperTest {

    @Test
    void feeTiersAreScopedToDijkstraAndPreserveTheSuppliedDecimal() throws IOException {
        String json = """
                {"protocolMajorVer":12,"refScriptCostStride":25600,
                 "refScriptCostMultiplier":1.200000000000000001,"minFeeRefScriptCostPerByte":"15"}
                """;
        var pv12 = ProtocolParamsMapper.fromNodeProtocolParam(json);
        assertEquals(25600, pv12.getRefScriptCostStride());
        assertEquals(new BigDecimal("1.200000000000000001"), pv12.getRefScriptCostMultiplier());
        assertEquals(new BigDecimal("15"), pv12.getMinFeeRefScriptCostPerByte());
        var later = ProtocolParamsMapper.fromNodeProtocolParam(json.replace(":12,", ":13,"));
        assertEquals(pv12.getRefScriptCostStride(), later.getRefScriptCostStride());
        assertEquals(pv12.getRefScriptCostMultiplier(), later.getRefScriptCostMultiplier());
        var conway = ProtocolParamsMapper.fromNodeProtocolParam(json.replace(":12,", ":11,"));
        assertNull(conway.getRefScriptCostStride());
        assertNull(conway.getRefScriptCostMultiplier());
        assertThrows(ArithmeticException.class, () ->
                ProtocolParamsMapper.fromNodeProtocolParam(json.replace("25600", "4294967295")));
    }

    @Test
    void snapshotRetainsTheEnactedLimitAndExactTierAtTheSelectedEpoch() throws IOException {
        String json = """
                {"protocolVersion":{"major":12,"minor":0},"maxRefScriptSizePerTx":4294967295,
                 "refScriptCostStride":25600,"refScriptCostMultiplier":1.200000000000000001}
                """;
        var snapshot = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(json, 5);
        var rules = new ReferenceScriptParams(4_294_967_295L, 25_600, new BigInteger("1200000000000000001"),
                BigInteger.TEN.pow(18));
        assertEquals(rules, snapshot.referenceScripts());
        assertEquals(rules, snapshot.withEpoch(6).referenceScripts());
        var future = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(json.replace(":12,", ":13,"), 6);
        assertEquals(rules, future.referenceScripts());
        assertNull(ProtocolParamsMapper.fromNodeProtocolParamSnapshot(json.replace(":12,", ":11,"), 4).referenceScripts());
        assertThrows(IllegalArgumentException.class, () -> ProtocolParamsMapper.fromNodeProtocolParamSnapshot(
                json.replace("4294967295", "4294967296"), 5));
    }

    @Test
    void dijkstraNodeFractionsRetainTheExactFeeTierAndProjectNonTerminatingRates() throws IOException {
        String json = """
                {"protocolVersion":{"major":12,"minor":0},"maxRefScriptSizePerTx":204800,
                 "refScriptCostStride":25600,"refScriptCostMultiplier":{"numerator":4,"denominator":3},
                 "maxPledgeLeverage":{"numerator":7,"denominator":3},
                 "minPoolMargin":{"numerator":1,"denominator":30},"perasBootstrapRound":0}
                """;
        var snapshot = ProtocolParamsMapper.fromNodeProtocolParamSnapshot(json, 7);
        assertEquals(BigInteger.valueOf(4), snapshot.referenceScripts().numerator());
        assertEquals(BigInteger.valueOf(3), snapshot.referenceScripts().denominator());
        assertEquals(new BigDecimal("1.3333333333333333333333333333333333"), snapshot.dijkstra().refScriptCostMultiplier());
        assertEquals(new BigDecimal("2.3333333333333333333333333333333333"), snapshot.dijkstra().maxPledgeLeverage());
        assertEquals(new BigDecimal("0.033333333333333333333333333333333333"), snapshot.dijkstra().minPoolMargin());
        assertEquals(0L, snapshot.dijkstra().perasBootstrapRound());
        assertThrows(IllegalArgumentException.class, () -> ProtocolParamsMapper.fromNodeProtocolParamSnapshot(
                json.replace("30}", "0}"), 7));
    }

    @Test
    void refusesToRoundAnEnactedRatioThatCclCannotRepresent() {
        var provider = new EpochParamProvider() {
            @Override public BigInteger getKeyDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public BigInteger getPoolDeposit(long epoch) { return BigInteger.ZERO; }
            @Override public int getProtocolMajor(long epoch) { return epoch == 5 ? 12 : 13; }
            @Override public Long getMaxRefScriptSizePerTx(long epoch) { return 204_800L; }
            @Override public Long getRefScriptCostStride(long epoch) { return 25_600L; }
            @Override public NonNegativeInterval getRefScriptCostMultiplier(long epoch) {
                return new NonNegativeInterval(BigInteger.valueOf(4), BigInteger.valueOf(3));
            }
        };
        assertEquals(new ReferenceScriptParams(204_800, 25_600, BigInteger.valueOf(4), BigInteger.valueOf(3)),
                ReferenceScriptParams.from(provider, 5));
        assertEquals(ReferenceScriptParams.from(provider, 5), ReferenceScriptParams.from(provider, 6));
        assertThrows(ArithmeticException.class, () -> ProtocolParamsMapper.fromEpochParamProvider(provider, 5));
        assertThrows(ArithmeticException.class, () -> ProtocolParamsMapper.fromEpochParamProvider(provider, 6));
    }

    @Test
    void nodeProtocolParamJsonUsesCardanoNodeFieldNames() throws Exception {
        String json = """
                {
                  "txFeePerByte": 44,
                  "txFeeFixed": 155381,
                  "maxBlockBodySize": 90112,
                  "maxTxSize": 16384,
                  "maxBlockHeaderSize": 1100,
                  "stakeAddressDeposit": 2000000,
                  "stakePoolDeposit": 500000000,
                  "poolRetireMaxEpoch": 18,
                  "stakePoolTargetNum": 500,
                  "poolPledgeInfluence": 0.3,
                  "monetaryExpansion": 0.003,
                  "treasuryCut": 0.2,
                  "protocolVersion": { "major": 10, "minor": 2 },
                  "costModels": { "PlutusV1": { "b": 2, "a": 1 } },
                  "executionUnitPrices": { "priceMemory": 0.0577, "priceSteps": 0.0000721 },
                  "maxTxExecutionUnits": { "memory": 16500000, "steps": 10000000000 },
                  "maxBlockExecutionUnits": { "memory": 72000000, "steps": 20000000000 },
                  "maxValueSize": 5000,
                  "collateralPercentage": 150,
                  "maxCollateralInputs": 3,
                  "utxoCostPerByte": 4310,
                  "poolVotingThresholds": { "ppSecurityGroup": 0.51 },
                  "dRepVotingThresholds": { "ppGovGroup": 0.75 },
                  "committeeMinSize": 3,
                  "committeeMaxTermLength": 146,
                  "govActionLifetime": 6,
                  "govActionDeposit": 100000000000,
                  "dRepDeposit": 500000000,
                  "dRepActivity": 20,
                  "minFeeRefScriptCostPerByte": 15
                }
                """;

        ProtocolParams pp = ProtocolParamsMapper.fromNodeProtocolParam(json);

        assertEquals(44, pp.getMinFeeA());
        assertEquals(155381, pp.getMinFeeB());
        assertEquals(90112, pp.getMaxBlockSize());
        assertEquals(16384, pp.getMaxTxSize());
        assertEquals("2000000", pp.getKeyDeposit());
        assertEquals("500000000", pp.getPoolDeposit());
        assertEquals(10, pp.getProtocolMajorVer());
        assertEquals(2, pp.getProtocolMinorVer());
        assertEquals(new BigDecimal("0.0577"), pp.getPriceMem());
        assertEquals(new BigDecimal("0.0000721"), pp.getPriceStep());
        assertEquals("16500000", pp.getMaxTxExMem());
        assertEquals("10000000000", pp.getMaxTxExSteps());
        assertEquals("72000000", pp.getMaxBlockExMem());
        assertEquals("20000000000", pp.getMaxBlockExSteps());
        assertEquals("5000", pp.getMaxValSize());
        assertEquals(new BigDecimal("150"), pp.getCollateralPercent());
        assertEquals("4310", pp.getCoinsPerUtxoSize());
        assertEquals(new BigDecimal("0.51"), pp.getPvtPPSecurityGroup());
        assertEquals(new BigDecimal("0.75"), pp.getDvtPPGovGroup());
        assertEquals(BigInteger.valueOf(100_000_000_000L), pp.getGovActionDeposit());
        assertEquals(BigInteger.valueOf(500_000_000L), pp.getDrepDeposit());
        assertEquals(List.of(2L, 1L), new ArrayList<>(pp.getCostModels().get("PlutusV1").values()));
    }

    @Test
    void nodeProtocolParamJsonMapsFlatConwayThresholdNames() throws Exception {
        String json = """
                {
                  "protocolVersion": { "major": 10, "minor": 0 },
                  "pvt_motion_no_confidence": 0.51,
                  "pvt_committee_normal": 0.52,
                  "pvt_committee_no_confidence": 0.53,
                  "pvt_hard_fork_initiation": 0.54,
                  "pvt_p_p_security_group": 0.55,
                  "dvt_motion_no_confidence": 0.61,
                  "dvt_committee_normal": 0.62,
                  "dvt_committee_no_confidence": 0.63,
                  "dvt_update_to_constitution": 0.64,
                  "dvt_hard_fork_initiation": 0.65,
                  "dvt_p_p_network_group": 0.66,
                  "dvt_p_p_economic_group": 0.67,
                  "dvt_p_p_technical_group": 0.68,
                  "dvt_p_p_gov_group": 0.69,
                  "dvt_treasury_withdrawal": 0.70
                }
                """;

        ProtocolParams pp = ProtocolParamsMapper.fromNodeProtocolParam(json);

        assertEquals(new BigDecimal("0.51"), pp.getPvtMotionNoConfidence());
        assertEquals(new BigDecimal("0.52"), pp.getPvtCommitteeNormal());
        assertEquals(new BigDecimal("0.53"), pp.getPvtCommitteeNoConfidence());
        assertEquals(new BigDecimal("0.54"), pp.getPvtHardForkInitiation());
        assertEquals(new BigDecimal("0.55"), pp.getPvtPPSecurityGroup());
        assertEquals(new BigDecimal("0.61"), pp.getDvtMotionNoConfidence());
        assertEquals(new BigDecimal("0.62"), pp.getDvtCommitteeNormal());
        assertEquals(new BigDecimal("0.63"), pp.getDvtCommitteeNoConfidence());
        assertEquals(new BigDecimal("0.64"), pp.getDvtUpdateToConstitution());
        assertEquals(new BigDecimal("0.65"), pp.getDvtHardForkInitiation());
        assertEquals(new BigDecimal("0.66"), pp.getDvtPPNetworkGroup());
        assertEquals(new BigDecimal("0.67"), pp.getDvtPPEconomicGroup());
        assertEquals(new BigDecimal("0.68"), pp.getDvtPPTechnicalGroup());
        assertEquals(new BigDecimal("0.69"), pp.getDvtPPGovGroup());
        assertEquals(new BigDecimal("0.7"), pp.getDvtTreasuryWithdrawal());
    }

    @Test
    void ledgerSnapshotMapsToCclProtocolParams() {
        ProtocolParams pp = ProtocolParamsMapper.fromSnapshot(snapshot(285, BigInteger.valueOf(5000)));

        assertEquals(44, pp.getMinFeeA());
        assertEquals("5000", pp.getMaxValSize());
        assertEquals("4310", pp.getCoinsPerUtxoSize());
        assertEquals("16500000", pp.getMaxTxExMem());
        assertEquals(new BigDecimal("0.0577"), pp.getPriceMem());
        assertEquals(new BigDecimal("150"), pp.getCollateralPercent());
        assertEquals(List.of(10L, 20L), new ArrayList<>(pp.getCostModels().get("PlutusV1").values()));
        // The raw lists reach the view: the Java rules hash them into the script integrity hash (ADR-056 Phase 3b).
        assertEquals(List.of(10L, 20L), pp.getCostModelsRaw().get("PlutusV1"));
    }

    /** The raw list keeps the ledger's parameter order, whatever the named map's keys would sort to. */
    @Test
    void rawCostModelsKeepTheLedgerOrder() {
        ProtocolParamsSnapshot base = snapshot(285, BigInteger.valueOf(5000));
        ProtocolParamsSnapshot snapshot = new ProtocolParamsSnapshot(base.epoch(), base.minFeeA(), base.minFeeB(),
                base.maxBlockSize(), base.maxTxSize(), base.maxBlockHeaderSize(), base.keyDeposit(),
                base.poolDeposit(), base.eMax(), base.nOpt(), base.a0(), base.rho(), base.tau(),
                base.decentralisationParam(), base.extraEntropy(), base.protocolMajorVer(), base.protocolMinorVer(),
                base.minUtxo(), base.minPoolCost(), base.nonce(), base.costModels(),
                Map.of("PlutusV3", List.of(30L, -1L, 20L)), base.priceMem(), base.priceStep(), base.maxTxExMem(),
                base.maxTxExSteps(), base.maxBlockExMem(), base.maxBlockExSteps(), base.maxValSize(),
                base.collateralPercent(), base.maxCollateralInputs(), base.coinsPerUtxoSize(),
                base.coinsPerUtxoWord(), base.pvtMotionNoConfidence(), base.pvtCommitteeNormal(),
                base.pvtCommitteeNoConfidence(), base.pvtHardForkInitiation(), base.pvtPPSecurityGroup(),
                base.dvtMotionNoConfidence(), base.dvtCommitteeNormal(), base.dvtCommitteeNoConfidence(),
                base.dvtUpdateToConstitution(), base.dvtHardForkInitiation(), base.dvtPPNetworkGroup(),
                base.dvtPPEconomicGroup(), base.dvtPPTechnicalGroup(), base.dvtPPGovGroup(),
                base.dvtTreasuryWithdrawal(), base.committeeMinSize(), base.committeeMaxTermLength(),
                base.govActionLifetime(), base.govActionDeposit(), base.drepDeposit(), base.drepActivity(),
                base.minFeeRefScriptCostPerByte());
        assertEquals(List.of(30L, -1L, 20L), ProtocolParamsMapper.fromSnapshot(snapshot).getCostModelsRaw()
                .get("PlutusV3"));
    }

    @Test
    void epochParamProviderMapsToCclProtocolParams() {
        EpochParamProvider provider = new EpochParamProvider() {
            @Override
            public BigInteger getKeyDeposit(long epoch) {
                return BigInteger.valueOf(2_000_000);
            }

            @Override
            public BigInteger getPoolDeposit(long epoch) {
                return BigInteger.valueOf(500_000_000);
            }

            @Override public Integer getMinFeeA(long epoch) { return 44; }
            @Override public Integer getMinFeeB(long epoch) { return 155381; }
            @Override public Integer getMaxBlockSize(long epoch) { return 90112; }
            @Override public int getProtocolMajor(long epoch) { return 11; }
            @Override public int getProtocolMinor(long epoch) { return 0; }
            @Override public Map<String, Object> getCostModelsRaw(long epoch) {
                return Map.of("PlutusV3", List.of(1L, 2L, 3L));
            }
            @Override public PoolVotingThresholds getPoolVotingThresholds(long epoch) {
                return PoolVotingThresholds.builder()
                        .pvtMotionNoConfidence(new UnitInterval(BigInteger.ONE, BigInteger.valueOf(2)))
                        .build();
            }
            @Override public DrepVoteThresholds getDrepVotingThresholds(long epoch) {
                return DrepVoteThresholds.builder()
                        .dvtPPGovGroup(new UnitInterval(BigInteger.valueOf(3), BigInteger.valueOf(4)))
                        .build();
            }
        };

        ProtocolParams pp = ProtocolParamsMapper.fromEpochParamProvider(provider, 0);

        assertEquals(44, pp.getMinFeeA());
        assertEquals("2000000", pp.getKeyDeposit());
        assertEquals(11, pp.getProtocolMajorVer());
        assertEquals(0, pp.getProtocolMinorVer());
        assertEquals(List.of(1L, 2L, 3L), new ArrayList<>(pp.getCostModels().get("PlutusV3").values()));
        assertEquals(List.of(1L, 2L, 3L), pp.getCostModelsRaw().get("PlutusV3"));
        assertEquals(0, new BigDecimal("0.5").compareTo(pp.getPvtMotionNoConfidence()));
        assertEquals(0, new BigDecimal("0.75").compareTo(pp.getDvtPPGovGroup()));
    }

    static ProtocolParamsSnapshot snapshot(int epoch, BigInteger maxValSize) {
        return new ProtocolParamsSnapshot(
                epoch,
                44,
                155381,
                90112,
                16384,
                1100,
                BigInteger.valueOf(2_000_000),
                BigInteger.valueOf(500_000_000),
                18,
                500,
                new BigDecimal("0.3"),
                new BigDecimal("0.003"),
                new BigDecimal("0.2"),
                null,
                null,
                10,
                2,
                null,
                BigInteger.valueOf(170_000_000),
                null,
                Map.of("PlutusV1", linkedMap("000", 10L, "001", 20L)),
                Map.of("PlutusV1", List.of(10L, 20L)),
                new BigDecimal("0.0577"),
                new BigDecimal("0.0000721"),
                BigInteger.valueOf(16_500_000),
                new BigInteger("10000000000"),
                BigInteger.valueOf(72_000_000),
                new BigInteger("20000000000"),
                maxValSize,
                150,
                3,
                BigInteger.valueOf(4310),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                3,
                146,
                6,
                BigInteger.valueOf(100_000_000_000L),
                BigInteger.valueOf(500_000_000L),
                20,
                new BigDecimal("15")
        );
    }

    private static LinkedHashMap<String, Long> linkedMap(String key1, long value1, String key2, long value2) {
        LinkedHashMap<String, Long> map = new LinkedHashMap<>();
        map.put(key1, value1);
        map.put(key2, value2);
        return map;
    }
}
