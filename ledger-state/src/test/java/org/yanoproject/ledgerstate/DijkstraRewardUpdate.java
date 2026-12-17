package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.Epoch;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.domain.ProtocolParameters;
import org.cardanofoundation.rewards.calculation.domain.RetiredPool;
import org.yanoproject.ledgerstate.StreamingEpochRewardOrchestrator.PoolRewardInput;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.math.BigInteger.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

/** Recompute W49's completed reward update from GO before applying any boundary effects. */
record DijkstraRewardUpdate(BigInteger treasury, BigInteger reserves, BigInteger fees, int totalBlocks,
                            BigInteger active, List<Pool> pools, int major, int nOpt, Ratio influence,
                            Ratio rho, Ratio tau, BigInteger minCost, Ratio cap, Ratio floor,
                            Map<String, BigInteger> earned, BigInteger deltaTreasury,
                            BigInteger spentReserves, BigInteger spentFees) {

    static final NetworkConfig IMP = network(1, 4320, 0.2);

    static NetworkConfig network(int magic, int length, double activeSlots) {
        return NetworkConfig.builder()
                .networkMagic(magic).totalLovelace(BigInteger.valueOf(45_000_000_000_000_000L))
                .expectedSlotsPerEpoch(length).genesisConfigSecurityParameter(108)
                .shelleyStartEpoch(0).allegraHardforkEpoch(0).vasilHardforkEpoch(0)
                .bootstrapAddressAmount(ZERO).activeSlotCoefficient(activeSlots)
                .shelleyInitialReserves(ZERO).shelleyInitialTreasury(ZERO).shelleyInitialUtxo(ZERO).build();
    }

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    record Ratio(BigInteger numerator, BigInteger denominator) {
        UnitInterval unit() { return new UnitInterval(numerator, denominator); }
        NonNegativeInterval nonNegative() { return new NonNegativeInterval(numerator, denominator); }
        BigDecimal decimal() { return new BigDecimal(numerator).divide(new BigDecimal(denominator)); }
    }

    record Pool(String id, int blocks, Set<String> owners, BigInteger pledge, BigInteger cost, Ratio margin,
                String reward, Map<String, BigInteger> members) {
        PoolState state(int epoch, BigInteger minCost) {
            var delegators = new HashSet<Delegator>();
            members.forEach((key, amount) -> delegators.add(Delegator.builder()
                    .stakeAddress(key).activeStake(amount).build()));
            var self = owners.stream().map(key -> members.getOrDefault(key, ZERO)).reduce(ZERO, BigInteger::add);
            return PoolState.builder().epoch(epoch).poolId(id).blockCount(blocks).rewardAddress(reward)
                    .owners(new HashSet<>(owners)).pledge(pledge).fixedCost(cost.max(minCost))
                    .ownerActiveStake(self).activeStake(members.values().stream().reduce(ZERO, BigInteger::add))
                    .margin(margin.unit().safeRatio()).delegators(delegators).poolFees(ZERO).build();
        }
    }

    record Calculated(Map<String, BigInteger> credits, BigInteger treasury, BigInteger reserves) {}

    Calculated calculate(int previousEpoch, Set<RetiredPool> retiring, HashSet<String> registered,
                         NetworkConfig network) {
        int stakeEpoch = previousEpoch - 1;
        var parameters = ProtocolParameters.builder().decentralisation(BigDecimal.ZERO)
                .monetaryExpandRate(rho.decimal()).treasuryGrowRate(tau.decimal())
                .optimalPoolCount(nOpt).poolOwnerInfluence(influence.decimal()).build();
        var info = Epoch.builder().number(stakeEpoch).fees(fees).blockCount(totalBlocks)
                .nonOBFTBlockCount(totalBlocks).activeStake(active).build();
        var inputs = new ArrayList<PoolRewardInput>();
        var margins = new HashMap<String, UnitInterval>();
        for (var pool : pools) {
            inputs.add(PoolRewardInput.fromLegacy(pool.state(stakeEpoch, minCost)));
            margins.put(pool.id(), pool.margin().unit());
            registered.add(pool.reward());
        }
        var policy = major < 12 ? null : new DijkstraPoolRewards(nOpt, influence.nonNegative(),
                cap == null ? null : cap.nonNegative(), floor.unit(), pool -> margins.get(pool.getPoolId()));
        var empty = new HashSet<String>();
        var credits = new HashMap<String, BigInteger>();
        var payouts = new HashMap<String, BigInteger>();
        // The node includes unclaimed pool deposits in the treasury before governance.
        var result = StreamingEpochRewardOrchestrator.calculate(previousEpoch + 1, reserves, treasury,
                parameters, info, retiring, empty, List.of(), inputs.iterator(), empty, registered, registered,
                empty, empty, network, policy, null, ZERO, ZERO, (input, reward, running, replayed) -> {
                    var pool = input.pool();
                    add(payouts, credits, 1, pool.getPoolId(), pool.getRewardAddress(), reward.getOperatorReward());
                    for (var member : reward.getMemberRewards()) {
                        add(payouts, credits, 0, pool.getPoolId(), member.getStakeAddress(), member.getAmount());
                    }
                });
        var unclaimed = result.getTreasuryCalculationResult().getUnclaimedRefunds();
        assertThat(result.getTreasury().subtract(treasury).subtract(unclaimed))
                .as("treasury increase from rewards").isEqualTo(deltaTreasury);
        assertThat(reserves.subtract(result.getReserves())).as("reserve decrease").isEqualTo(spentReserves);
        assertThat(fees).as("fees consumed").isEqualTo(spentFees);
        assertThat(payouts).as("reward by role, pool and credential").isEqualTo(earned);
        return new Calculated(credits, result.getTreasury(), result.getReserves());
    }

    private static void add(Map<String, BigInteger> payouts, Map<String, BigInteger> credits,
                            int role, String pool, String credential, BigInteger amount) {
        if (amount.signum() == 0) return;
        payouts.merge(role + "/" + pool + "/" + credential, amount, BigInteger::add);
        credits.merge(credential, amount, BigInteger::add);
    }
}
