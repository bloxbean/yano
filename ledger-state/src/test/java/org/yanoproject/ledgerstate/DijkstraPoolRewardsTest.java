package org.yanoproject.ledgerstate;

import org.cardanofoundation.rewards.calculation.DijkstraPoolRewards;
import org.cardanofoundation.rewards.calculation.domain.Delegator;
import org.cardanofoundation.rewards.calculation.domain.PoolRewardCalculationResult;
import org.cardanofoundation.rewards.calculation.domain.PoolState;
import org.cardanofoundation.rewards.calculation.util.Ratio;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DijkstraPoolRewardsTest {
    private static final Ratio INFLUENCE = Ratio.of(valueOf(3), BigInteger.TEN);
    private static final Ratio CAP = Ratio.of(valueOf(3), BigInteger.TWO);
    private static final Ratio THIRD = Ratio.of(ONE, valueOf(3));
    private static final Ratio NONE = Ratio.of(ZERO, ONE);

    @Test
    void matchesW49HaskellAndFormalMaxPoolWithAndWithoutLeverage() throws Exception {
        byte[] bytes;
        try (var in = getClass().getResourceAsStream("/dijkstra/w49-max-pool.txt")) {
            assertThat(in).isNotNull();
            bytes = in.readAllBytes();
        }
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .isEqualTo("2c920c6cac92f768ac55cd3182db94503d53c7d0a16e03a5d5b31abf8f8d9171");
        var cases = new String(bytes, StandardCharsets.US_ASCII).lines().toList();
        assertThat(cases).hasSize(200);
        int capped = 0;
        for (var row : cases) {
            var values = Arrays.stream(row.split(" ")).map(BigInteger::new).toArray(BigInteger[]::new);
            assertThat(values).hasSize(10);
            var influence = Ratio.of(values[1], values[2]);
            var leverage = values[4].signum() == 0 ? null : Ratio.of(values[3], values[4]);
            if (leverage != null) capped++;
            var rewards = new DijkstraPoolRewards(12, values[0].intValueExact(), influence, leverage, ZERO, NONE, pool -> NONE);
            // Both rational inputs share the same exact supply. All calculations remain integral.
            assertThat(maximum(rewards, values[5], values[6], values[7], values[8])).as(row).isEqualTo(values[9]);
        }
        assertThat(capped).isEqualTo(100);
    }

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
        var large = Ratio.of(valueOf(100), ONE);
        for (var cap : new Ratio[]{null, large}) {
            var rewards = new DijkstraPoolRewards(12, 2, INFLUENCE, cap, ZERO, NONE, pool -> THIRD);
            assertThat(maximum(rewards, valueOf(130000), valueOf(1000), valueOf(400), valueOf(50)))
                    .isEqualTo(41170);
            var quantity = BigInteger.TEN.pow(21);
            assertThat(maximum(rewards, quantity, quantity, quantity, quantity))
                    .isEqualTo(quantity.divide(BigInteger.TWO));
        }
        assertThatThrownBy(() -> new DijkstraPoolRewards(12, 2, INFLUENCE, INFLUENCE, ZERO, NONE, pool -> THIRD))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Ratio.of(ONE, ZERO)).isInstanceOf(IllegalArgumentException.class);
    }

    // Exercise the public CF entry point with a producing pool that meets its pledge.
    private static BigInteger maximum(DijkstraPoolRewards rewards, BigInteger pot, BigInteger circulation,
                                      BigInteger stake, BigInteger pledge) {
        var pool = PoolState.builder().blockCount(1).activeStake(stake).ownerActiveStake(pledge)
                .pledge(pledge).fixedCost(ZERO).rewardAddress("owner")
                .delegators(new HashSet<>()).owners(new HashSet<>()).build();
        return rewards.calculatePoolRewardInEpoch(pool, 1, circulation, stake, pot,
                Set.of("owner"), Set.of(), Set.of()).getOptimalPoolReward();
    }

    private static PoolRewardCalculationResult reward(int pledge, Ratio floor,
                                                      Ratio margin, Set<String> deregistered) {
        var pool = PoolState.builder().poolId("pool").epoch(8).blockCount(2)
                .activeStake(valueOf(400)).ownerActiveStake(valueOf(100)).pledge(valueOf(pledge))
                .fixedCost(valueOf(198)).owners(new HashSet<>(Set.of("owner"))).rewardAddress("owner")
                .delegators(new HashSet<>(Set.of(
                        Delegator.builder().stakeAddress("owner").activeStake(valueOf(100)).build(),
                        Delegator.builder().stakeAddress("member").activeStake(valueOf(300)).build()))).build();
        return new DijkstraPoolRewards(12, 2, INFLUENCE, CAP, ZERO, floor, ignored -> margin)
                .calculatePoolRewardInEpoch(pool, 5, valueOf(1000), valueOf(500), valueOf(130000),
                        Set.of("owner"), deregistered, Set.of());
    }
}
