package org.yanoproject.api.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * Dijkstra epoch parameters, cardano-ledger 3fba3781, PParams.hs keys 34–56.
 * Keep explicit nulls for the two parameters governance can clear. Execution units
 * follow the same decimal-string convention as transaction and block limits.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DijkstraProtocolParams(
        Long maxRefScriptSizePerBlock,
        Long maxRefScriptSizePerTx,
        Long refScriptCostStride,
        BigDecimal refScriptCostMultiplier,
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal maxPledgeLeverage,
        BigDecimal minPoolMargin,
        Long leiosAnnouncementPeriodLength,
        Long leiosVotePeriodLength,
        Long leiosDiffusionPeriodLength,
        Integer leiosCommitteeSize,
        BigDecimal leiosQuorumStakeThreshold,
        Long maxEndorserBlockReferencesSize,
        Long maxEndorserBlockTxsSize,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigInteger maxEndorserBlockExMem,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigInteger maxEndorserBlockExSteps,
        Long maxRefScriptSizePerEndorserBlock,
        BigInteger perasMinCandidateBlockAge,
        BigDecimal perasHealingFactor,
        Integer perasCertBoost,
        Integer perasTargetCommitteeSize,
        @JsonInclude(JsonInclude.Include.ALWAYS) Long perasBootstrapRound,
        BigDecimal perasQuorumThresholdSafetyMargin,
        BigInteger refInputsCostPerMultiAssetByte,
        BigInteger refInputsCostPerMultiAssetPolicy,
        BigInteger refInputsCostPerDatumByte) {
}
