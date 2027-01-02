package org.yanoproject.runtime.server.local;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.NegativeInteger;
import co.nstant.in.cbor.model.Special;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yanoproject.api.util.CostModelUtil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Turns the protocol parameters the ledger tracks for an epoch into the parameters GetCurrentPParams answers with:
 * Conway's 31 fields and, from the Dijkstra fork on, the 23 {@code DijkstraPParams} appends, each copied as tracked,
 * except
 * that rationals are reduced: a genesis-seeded 0.20 is tracked as 2/10, and the node always sends lowest terms.
 * <p>
 * The source is the tracker's {@link ProtocolParamUpdate} rather than the domain {@code ProtocolParamsSnapshot},
 * because the snapshot holds rationals as decimals, which loses the numerator and denominator the node sends (2/3
 * has no exact decimal).
 * <p>
 * Cost models are normalised to the CBOR of a definite list of their costs. The tracker keeps an on-chain model as
 * the update's CBOR hex but a genesis-seeded one as a JSON array, so both forms of one list end up as the same bytes.
 */
final class PParamsMapper {
    private static final ObjectMapper JSON = new ObjectMapper();

    private PParamsMapper() {
    }

    static ProtocolParamUpdate toLedger(ProtocolParamUpdate tracked) {
        Optional<NonNegativeInterval> leverage = tracked.getMaxPledgeLeverage();
        return ProtocolParamUpdate.builder()
                .minFeeA(tracked.getMinFeeA())
                .minFeeB(tracked.getMinFeeB())
                .maxBlockSize(tracked.getMaxBlockSize())
                .maxTxSize(tracked.getMaxTxSize())
                .maxBlockHeaderSize(tracked.getMaxBlockHeaderSize())
                .keyDeposit(tracked.getKeyDeposit())
                .poolDeposit(tracked.getPoolDeposit())
                .maxEpoch(tracked.getMaxEpoch())
                .nOpt(tracked.getNOpt())
                .poolPledgeInfluence(reduced(tracked.getPoolPledgeInfluence()))
                .expansionRate(reduced(tracked.getExpansionRate()))
                .treasuryGrowthRate(reduced(tracked.getTreasuryGrowthRate()))
                .protocolMajorVer(tracked.getProtocolMajorVer())
                .protocolMinorVer(tracked.getProtocolMinorVer())
                .minPoolCost(tracked.getMinPoolCost())
                .adaPerUtxoByte(tracked.getAdaPerUtxoByte())
                .costModels(costModels(tracked.getCostModels()))
                .priceMem(reduced(tracked.getPriceMem()))
                .priceStep(reduced(tracked.getPriceStep()))
                .maxTxExMem(tracked.getMaxTxExMem())
                .maxTxExSteps(tracked.getMaxTxExSteps())
                .maxBlockExMem(tracked.getMaxBlockExMem())
                .maxBlockExSteps(tracked.getMaxBlockExSteps())
                .maxValSize(tracked.getMaxValSize())
                .collateralPercent(tracked.getCollateralPercent())
                .maxCollateralInputs(tracked.getMaxCollateralInputs())
                .poolVotingThresholds(reduced(tracked.getPoolVotingThresholds()))
                .drepVotingThresholds(reduced(tracked.getDrepVotingThresholds()))
                .committeeMinSize(tracked.getCommitteeMinSize())
                .committeeMaxTermLength(tracked.getCommitteeMaxTermLength())
                .govActionLifetime(tracked.getGovActionLifetime())
                .govActionDeposit(tracked.getGovActionDeposit())
                .drepDeposit(tracked.getDrepDeposit())
                .drepActivity(tracked.getDrepActivity())
                .minFeeRefScriptCostPerByte(reduced(tracked.getMinFeeRefScriptCostPerByte()))
                // Dijkstra (keys 34-56); null before the fork
                .maxRefScriptSizePerBlock(tracked.getMaxRefScriptSizePerBlock())
                .maxRefScriptSizePerTx(tracked.getMaxRefScriptSizePerTx())
                .refScriptCostStride(tracked.getRefScriptCostStride())
                .refScriptCostMultiplier(reduced(tracked.getRefScriptCostMultiplier()))
                .maxPledgeLeverage(leverage == null ? null : leverage.map(PParamsMapper::reduced))
                .minPoolMargin(reduced(tracked.getMinPoolMargin()))
                .leiosAnnouncementPeriodLength(tracked.getLeiosAnnouncementPeriodLength())
                .leiosVotePeriodLength(tracked.getLeiosVotePeriodLength())
                .leiosDiffusionPeriodLength(tracked.getLeiosDiffusionPeriodLength())
                .leiosCommitteeSize(tracked.getLeiosCommitteeSize())
                .leiosQuorumStakeThreshold(reduced(tracked.getLeiosQuorumStakeThreshold()))
                .maxEndorserBlockReferencesSize(tracked.getMaxEndorserBlockReferencesSize())
                .maxEndorserBlockTxsSize(tracked.getMaxEndorserBlockTxsSize())
                .maxEndorserBlockExMem(tracked.getMaxEndorserBlockExMem())
                .maxEndorserBlockExSteps(tracked.getMaxEndorserBlockExSteps())
                .maxRefScriptSizePerEndorserBlock(tracked.getMaxRefScriptSizePerEndorserBlock())
                .perasMinCandidateBlockAge(tracked.getPerasMinCandidateBlockAge())
                .perasHealingFactor(reduced(tracked.getPerasHealingFactor()))
                .perasCertBoost(tracked.getPerasCertBoost())
                .perasTargetCommitteeSize(tracked.getPerasTargetCommitteeSize())
                .perasBootstrapRound(tracked.getPerasBootstrapRound())
                .perasQuorumThresholdSafetyMargin(reduced(tracked.getPerasQuorumThresholdSafetyMargin()))
                .refInputsCostPerMultiAssetPolicy(tracked.getRefInputsCostPerMultiAssetPolicy())
                .refInputsCostPerDatumByte(tracked.getRefInputsCostPerDatumByte())
                .build();
    }

    private static PoolVotingThresholds reduced(PoolVotingThresholds tracked) {
        return tracked == null ? null : PoolVotingThresholds.builder()
                .pvtMotionNoConfidence(reduced(tracked.getPvtMotionNoConfidence()))
                .pvtCommitteeNormal(reduced(tracked.getPvtCommitteeNormal()))
                .pvtCommitteeNoConfidence(reduced(tracked.getPvtCommitteeNoConfidence()))
                .pvtHardForkInitiation(reduced(tracked.getPvtHardForkInitiation()))
                .pvtPPSecurityGroup(reduced(tracked.getPvtPPSecurityGroup()))
                .build();
    }

    private static DrepVoteThresholds reduced(DrepVoteThresholds tracked) {
        return tracked == null ? null : DrepVoteThresholds.builder()
                .dvtMotionNoConfidence(reduced(tracked.getDvtMotionNoConfidence()))
                .dvtCommitteeNormal(reduced(tracked.getDvtCommitteeNormal()))
                .dvtCommitteeNoConfidence(reduced(tracked.getDvtCommitteeNoConfidence()))
                .dvtUpdateToConstitution(reduced(tracked.getDvtUpdateToConstitution()))
                .dvtHardForkInitiation(reduced(tracked.getDvtHardForkInitiation()))
                .dvtPPNetworkGroup(reduced(tracked.getDvtPPNetworkGroup()))
                .dvtPPEconomicGroup(reduced(tracked.getDvtPPEconomicGroup()))
                .dvtPPTechnicalGroup(reduced(tracked.getDvtPPTechnicalGroup()))
                .dvtPPGovGroup(reduced(tracked.getDvtPPGovGroup()))
                .dvtTreasuryWithdrawal(reduced(tracked.getDvtTreasuryWithdrawal()))
                .build();
    }

    private static UnitInterval reduced(UnitInterval tracked) {
        if (tracked == null) {
            return null;
        }
        BigInteger gcd = gcd(tracked);
        return new UnitInterval(tracked.getNumerator().divide(gcd), tracked.getDenominator().divide(gcd));
    }

    private static NonNegativeInterval reduced(NonNegativeInterval tracked) {
        if (tracked == null) {
            return null;
        }
        BigInteger gcd = gcd(tracked);
        return new NonNegativeInterval(tracked.getNumerator().divide(gcd), tracked.getDenominator().divide(gcd));
    }

    private static BigInteger gcd(UnitInterval value) {
        return value.getNumerator().gcd(value.getDenominator()).max(BigInteger.ONE);
    }

    private static Map<Integer, String> costModels(Map<Integer, String> tracked) {
        if (tracked == null) {
            return null;
        }
        Map<Integer, String> normalised = new TreeMap<>();
        tracked.forEach((language, model) -> normalised.put(language, costModelHex(language, model)));
        return normalised;
    }

    /** @return the CBOR hex of a definite list of the model's costs */
    static String costModelHex(int language, String model) {
        Array costs = new Array();
        for (BigInteger cost : costs(language, model)) {
            costs.add(cost.signum() >= 0 ? new UnsignedInteger(cost) : new NegativeInteger(cost));
        }
        return HexUtil.encodeHexString(CborSerializationUtil.serialize(costs, false));
    }

    private static List<BigInteger> costs(int language, String model) {
        String trimmed = model.trim();
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            Object parsed;
            try {
                parsed = JSON.readValue(trimmed, Object.class);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("cost model " + language + " is not valid JSON", e);
            }
            return CostModelUtil.canonicalCostModelList("PlutusV" + (language + 1), parsed).stream()
                    .map(BigInteger::valueOf)
                    .toList();
        }
        Array stored = (Array) CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(trimmed));
        List<BigInteger> costs = new ArrayList<>();
        for (DataItem cost : stored.getDataItems()) {
            if (!Special.BREAK.equals(cost)) {
                costs.add(((co.nstant.in.cbor.model.Number) cost).getValue());
            }
        }
        return costs;
    }
}
