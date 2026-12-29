package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.cardanofoundation.rewards.calculation.DijkstraPoolRewards;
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

/** Recompute W49's completed reward update from GO before applying any boundary effects. */
public record RewardReplay(BigInteger treasury, BigInteger reserves, BigInteger fees, int totalBlocks,
                            BigInteger active, List<Pool> pools, int major, int nOpt, Ratio influence,
                            Ratio rho, Ratio tau, BigInteger minCost, Ratio cap, Ratio floor) {
    public static NetworkConfig network(int magic, int length, double activeSlots) {
        return NetworkConfig.builder()
                .networkMagic(magic).totalLovelace(BigInteger.valueOf(45_000_000_000_000_000L))
                .expectedSlotsPerEpoch(length).genesisConfigSecurityParameter(108)
                .shelleyStartEpoch(0).allegraHardforkEpoch(0).vasilHardforkEpoch(0)
                .bootstrapAddressAmount(ZERO).activeSlotCoefficient(activeSlots)
                .shelleyInitialReserves(ZERO).shelleyInitialTreasury(ZERO).shelleyInitialUtxo(ZERO).build();
    }

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    public record Ratio(BigInteger numerator, BigInteger denominator) {
        UnitInterval unit() { return new UnitInterval(numerator, denominator); }
        org.cardanofoundation.rewards.calculation.util.Ratio exact() {
            return org.cardanofoundation.rewards.calculation.util.Ratio.of(numerator, denominator);
        }
        BigDecimal decimal() { return new BigDecimal(numerator).divide(new BigDecimal(denominator)); }
    }

    public record Pool(String id, int blocks, Set<String> owners, BigInteger pledge, BigInteger cost, Ratio margin,
                String reward, Map<String, BigInteger> members) {
        PoolState state(int epoch) {
            var delegators = new HashSet<Delegator>();
            members.forEach((key, amount) -> delegators.add(Delegator.builder()
                    .stakeAddress(key).activeStake(amount).build()));
            var self = owners.stream().map(key -> members.getOrDefault(key, ZERO)).reduce(ZERO, BigInteger::add);
            return PoolState.builder().epoch(epoch).poolId(id).blockCount(blocks).rewardAddress(reward)
                    .owners(new HashSet<>(owners)).pledge(pledge).fixedCost(cost)
                    .ownerActiveStake(self).activeStake(members.values().stream().reduce(ZERO, BigInteger::add))
                    .margin(margin.unit().safeRatio()).delegators(delegators).poolFees(ZERO).build();
        }
    }

    public record Calculated(Map<String, BigInteger> credits, BigInteger treasury, BigInteger reserves,
                             BigInteger unclaimed, Map<String, BigInteger> payouts) {}

    public Calculated calculate(int previousEpoch, Set<RetiredPool> retiring, Set<String> accounts,
                                NetworkConfig network) {
        var registered = new HashSet<>(accounts);
        var payouts = new HashMap<String, BigInteger>();
        int stakeEpoch = previousEpoch - 1;
        var parameters = ProtocolParameters.builder().decentralisation(BigDecimal.ZERO)
                .monetaryExpandRate(rho.decimal()).treasuryGrowRate(tau.decimal())
                .optimalPoolCount(nOpt).poolOwnerInfluence(influence.decimal()).build();
        var info = Epoch.builder().number(stakeEpoch).fees(fees).blockCount(totalBlocks)
                .nonOBFTBlockCount(totalBlocks).activeStake(active).build();
        var inputs = new ArrayList<PoolRewardInput>();
        var margins = new HashMap<String, Ratio>();
        for (var pool : pools) {
            inputs.add(PoolRewardInput.fromLegacy(pool.state(stakeEpoch)));
            margins.put(pool.id(), pool.margin());
            registered.add(pool.reward());
        }
        var policy = major < 12 ? null : new DijkstraPoolRewards(major, nOpt, influence.exact(),
                cap == null ? null : cap.exact(), minCost, floor.exact(), pool -> margins.get(pool.getPoolId()).exact());
        var empty = new HashSet<String>();
        var credits = new HashMap<String, BigInteger>();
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
        return new Calculated(credits, result.getTreasury(), result.getReserves(),
                result.getTreasuryCalculationResult().getUnclaimedRefunds(), payouts);
    }

    private static void add(Map<String, BigInteger> payouts, Map<String, BigInteger> credits,
                            int role, String pool, String credential, BigInteger amount) {
        if (amount.signum() == 0) return;
        payouts.merge(role + "/" + pool + "/" + credential, amount, BigInteger::add);
        credits.merge(credential, amount, BigInteger::add);
    }
}
