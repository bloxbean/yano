package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.domain.Reward;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;

/** PV12 maxPool' and reward splits. The epoch pots still come from cf-rewards. */
record DijkstraPoolRewards(int optimalPools, NonNegativeInterval influence,
                           NonNegativeInterval leverage, UnitInterval minimumMargin,
                           Function<PoolState, UnitInterval> registeredMargin) {

    DijkstraPoolRewards {
        if (optimalPools <= 0) throw new IllegalArgumentException("Invalid optimal pool count");
        checkRatio(influence, false);
        checkRatio(minimumMargin, true);
        if (leverage != null) {
            checkRatio(leverage, false);
            if (leverage.getNumerator().compareTo(leverage.getDenominator()) < 0) {
                throw new IllegalArgumentException("Pledge leverage below one");
            }
        }
    }

    private static void checkRatio(UnitInterval ratio, boolean unit) {
        if (ratio == null || ratio.getDenominator().signum() <= 0 || ratio.getNumerator().signum() < 0
                || (unit && ratio.getNumerator().compareTo(ratio.getDenominator()) > 0)) {
            throw new IllegalArgumentException("Invalid reward ratio " + ratio);
        }
    }

    BigInteger maximum(BigInteger pot, BigInteger circulation, BigInteger stake, BigInteger pledge) {
        // Express sigma' and p' over one denominator D. Only sigma' is capped by leverage.
        BigInteger n = valueOf(optimalPools);
        BigInteger scale = leverage == null ? BigInteger.ONE : leverage.getDenominator();
        BigInteger d = circulation.multiply(n).multiply(scale);
        BigInteger sigma = stake.multiply(n).min(circulation).multiply(scale);
        if (leverage != null) sigma = sigma.min(pledge.multiply(n).multiply(leverage.getNumerator()));
        BigInteger p = pledge.multiply(n).min(circulation).multiply(scale);
        // z0 = 1/n. factor3 = n * (sigma' - p' * (1 - n * sigma')), over D^2.
        BigInteger factor3 = n.multiply(sigma.multiply(d).subtract(p.multiply(d.subtract(n.multiply(sigma)))));
        BigInteger a = influence.getNumerator();
        BigInteger b = influence.getDenominator();
        BigInteger numerator = sigma.multiply(b).multiply(d.pow(2)).add(p.multiply(a).multiply(factor3));
        return pot.multiply(numerator).divide(d.pow(3).multiply(a.add(b)));
    }

    PoolRewardCalculationResult calculate(PoolState pool, int blocks, BigInteger circulation,
                                          BigInteger active, BigInteger pot, Set<String> deregistered,
                                          Set<String> registered) {
        BigInteger stake = pool.getActiveStake();
        BigInteger optimal = pool.getPledge().compareTo(pool.getOwnerActiveStake()) > 0
                ? ZERO : maximum(pot, circulation, stake, pool.getPledge());
        BigInteger produced = active.multiply(valueOf(pool.getBlockCount()));
        BigInteger expected = stake.multiply(valueOf(Math.max(1, blocks)));
        BigInteger reward = expected.signum() == 0 ? ZERO : optimal.multiply(produced).divide(expected);
        BigDecimal performance = expected.signum() == 0 ? BigDecimal.ZERO
                : new BigDecimal(produced).divide(new BigDecimal(expected), MathContext.DECIMAL128);

        UnitInterval margin = registeredMargin.apply(pool);
        checkRatio(margin, true);
        if (margin.getNumerator().multiply(minimumMargin.getDenominator())
                .compareTo(minimumMargin.getNumerator().multiply(margin.getDenominator())) < 0) {
            margin = minimumMargin;
        }
        BigInteger cost = pool.getFixedCost().min(reward);
        BigInteger remainder = reward.subtract(cost);
        BigInteger nonMargin = margin.getDenominator().subtract(margin.getNumerator());
        BigInteger denominator = stake.multiply(margin.getDenominator());
        BigInteger ownerShare = stake.multiply(margin.getNumerator())
                .add(pool.getOwnerActiveStake().multiply(nonMargin));
        BigInteger operator = remainder.signum() == 0 ? cost
                : cost.add(remainder.multiply(ownerShare).divide(denominator));
        BigInteger unspendable = ZERO;
        if (!registered.contains(pool.getRewardAddress()) || deregistered.contains(pool.getRewardAddress())) {
            unspendable = operator;
            operator = ZERO;
        }
        BigInteger distributed = operator;
        HashSet<Reward> members = new HashSet<>();
        for (var delegator : pool.getDelegators()) {
            String address = delegator.getStakeAddress();
            if (pool.getOwners().contains(address)) continue;
            BigInteger amount = remainder.signum() == 0 ? ZERO
                    : remainder.multiply(nonMargin).multiply(delegator.getActiveStake()).divide(denominator);
            if (deregistered.contains(address)) {
                unspendable = unspendable.add(amount);
                amount = ZERO;
            }
            members.add(Reward.builder().stakeAddress(address).amount(amount).build());
            distributed = distributed.add(amount);
        }
        return PoolRewardCalculationResult.builder()
                .epoch(pool.getEpoch()).poolId(pool.getPoolId()).rewardAddress(pool.getRewardAddress())
                .poolOwnerStakeAddresses(pool.getOwners()).poolCost(pool.getFixedCost()).poolMargin(margin.safeRatio())
                .optimalPoolReward(optimal).apparentPoolPerformance(performance).poolReward(reward)
                .operatorReward(operator).memberRewards(members).distributedPoolReward(distributed)
                .unspendableEarnedRewards(unspendable).build();
    }
}
