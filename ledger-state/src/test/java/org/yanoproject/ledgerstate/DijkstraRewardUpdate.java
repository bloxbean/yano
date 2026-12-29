package org.yanoproject.ledgerstate;

import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.cardanofoundation.rewards.calculation.domain.RetiredPool;
import org.yanoproject.ledgerstate.RewardReplay.Pool;
import org.yanoproject.ledgerstate.RewardReplay.Ratio;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Recompute W49's completed reward update from GO before applying any boundary effects. */
record DijkstraRewardUpdate(BigInteger treasury, BigInteger reserves, BigInteger fees, int totalBlocks,
                            BigInteger active, List<Pool> pools, int major, int nOpt, Ratio influence,
                            Ratio rho, Ratio tau, BigInteger minCost, Ratio cap, Ratio floor,
                            Map<String, BigInteger> earned, BigInteger deltaTreasury,
                            BigInteger spentReserves, BigInteger spentFees) {

    static final NetworkConfig IMP = RewardReplay.network(1, 4320, 0.2);

    RewardReplay.Calculated calculate(int previousEpoch, Set<RetiredPool> retiring, HashSet<String> registered,
                                      NetworkConfig network) {
        var replay = new RewardReplay(treasury, reserves, fees, totalBlocks, active, pools, major, nOpt, influence,
                rho, tau, minCost, cap, floor);
        var result = replay.calculate(previousEpoch, retiring, registered, network);
        assertThat(result.treasury().subtract(treasury).subtract(result.unclaimed()))
                .as("treasury increase from rewards").isEqualTo(deltaTreasury);
        assertThat(reserves.subtract(result.reserves())).as("reserve decrease").isEqualTo(spentReserves);
        assertThat(fees).as("fees consumed").isEqualTo(spentFees);
        assertThat(result.payouts()).as("reward by role, pool and credential").isEqualTo(earned);
        return result;
    }
}
