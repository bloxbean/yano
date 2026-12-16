package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.types.NonNegativeInterval;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.Set;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DijkstraPoolRewardsTest {
    private static final NonNegativeInterval INFLUENCE = new NonNegativeInterval(valueOf(3), BigInteger.TEN);
    private static final NonNegativeInterval CAP = new NonNegativeInterval(valueOf(3), BigInteger.TWO);
    private static final UnitInterval THIRD = new UnitInterval(ONE, valueOf(3));
    private static final UnitInterval NONE = new UnitInterval(ZERO, ONE);

    @Test
    void fractionalLeverageChangesOnlyMaximumAndFloorsEachCoinAmount() {
        var result = reward(50, THIRD, NONE, Set.of());
        // z0=1/2, sigma'=3/40, p'=1/20. maxPool'=floor(7597.5), performance=1/2.
        assertThat(result.getOptimalPoolReward()).isEqualTo(7597);
        assertThat(result.getApparentPoolPerformance()).isEqualByComparingTo("0.5");
        assertThat(result.getPoolReward()).isEqualTo(3798);
        assertThat(result.getOperatorReward()).isEqualTo(1998);
        assertThat(result.getMemberRewards()).singleElement().satisfies(member -> {
            assertThat(member.getStakeAddress()).isEqualTo("member");
            assertThat(member.getAmount()).isEqualTo(1800);
        });
        assertThat(result.getDistributedPoolReward()).isEqualTo(3798);
        assertThat(reward(50, NONE, THIRD, Set.of()).getOperatorReward()).isEqualTo(1998);
    }

    @Test
    void deregistrationsAndUnmetPledgeDoNotRedistributeToOtherMembers() {
        var result = reward(50, THIRD, NONE, Set.of("member", "owner"));
        assertThat(result.getUnspendableEarnedRewards()).isEqualTo(3798);
        assertThat(result.getDistributedPoolReward()).isZero();
        assertThat(reward(101, THIRD, NONE, Set.of()).getPoolReward()).isZero();
        assertThat(reward(0, THIRD, NONE, Set.of()).getPoolReward()).isZero();
    }

    @Test
    void absentAndNonBindingCapsPreserveSaturationAndFullPrecision() {
        var large = new NonNegativeInterval(valueOf(100), ONE);
        for (var cap : new NonNegativeInterval[]{null, large}) {
            var rewards = new DijkstraPoolRewards(2, INFLUENCE, cap, NONE, pool -> THIRD);
            assertThat(rewards.maximum(valueOf(130000), valueOf(1000), valueOf(400), valueOf(50)))
                    .isEqualTo(41170);
            var quantity = BigInteger.TEN.pow(21);
            assertThat(rewards.maximum(quantity, quantity, quantity, quantity))
                    .isEqualTo(quantity.divide(BigInteger.TWO));
        }
        assertThatThrownBy(() -> new DijkstraPoolRewards(2, INFLUENCE, INFLUENCE, NONE, pool -> THIRD))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("below one");
        assertThatThrownBy(() -> new DijkstraPoolRewards(2, INFLUENCE,
                new NonNegativeInterval(ONE, ZERO), NONE, pool -> THIRD))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static PoolRewardCalculationResult reward(int pledge, UnitInterval floor,
                                                      UnitInterval margin, Set<String> deregistered) {
        var pool = PoolState.builder().poolId("pool").epoch(8).blockCount(2)
                .activeStake(valueOf(400)).ownerActiveStake(valueOf(100)).pledge(valueOf(pledge))
                .fixedCost(valueOf(198)).owners(new HashSet<>(Set.of("owner"))).rewardAddress("owner")
                .delegators(new HashSet<>(Set.of(
                        Delegator.builder().stakeAddress("owner").activeStake(valueOf(100)).build(),
                        Delegator.builder().stakeAddress("member").activeStake(valueOf(300)).build()))).build();
        return new DijkstraPoolRewards(2, INFLUENCE, CAP, floor, ignored -> margin)
                .calculate(pool, 5, valueOf(1000), valueOf(500), valueOf(130000),
                        deregistered, Set.of("owner"));
    }
}
