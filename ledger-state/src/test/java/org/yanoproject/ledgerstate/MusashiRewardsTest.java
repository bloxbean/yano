package org.yanoproject.ledgerstate;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.cardanofoundation.rewards.calculation.config.NetworkConfig;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class MusashiRewardsTest {
    private static final NetworkConfig MUSASHI = DijkstraRewardUpdate.network(164, 21_600, 0.05);

    private record Case(int epoch, DijkstraRewardUpdate update, int omittedZeros,
                        Map<String, BigInteger> before, Map<String, BigInteger> after,
                        BigInteger treasury, BigInteger reserves) {}

    @Test
    void recomputeCompletedRewardUpdatesFromGo() throws Exception {
        Case[] cases;
        try (var stream = new GZIPInputStream(getClass().getResourceAsStream("/dijkstra/musashi-rewards.json.gz"))) {
            var bytes = stream.readAllBytes();
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                    .isEqualTo("3cd8e42946e1aad8a2eeb83c70341c1b4b4ec58a45edca5f79943f1fa115c1b8");
            cases = new ObjectMapper().readValue(bytes, Case[].class);
        }
        assertThat(cases).extracting(Case::epoch).containsExactly(46, 47, 48, 49);
        assertThat(cases).extracting(Case::omittedZeros).containsExactly(15, 14, 12, 12);
        for (var row : cases) {
            var actual = row.update().calculate(row.epoch(), Set.of(), new HashSet<>(row.before().keySet()), MUSASHI);
            assertThat(actual.reserves()).isEqualTo(row.reserves());
            assertThat(actual.treasury()).isEqualTo(row.treasury());
            var balances = new HashMap<>(row.before());
            actual.credits().forEach((key, amount) -> {
                assertThat(balances).containsKey(key);
                balances.merge(key, amount, BigInteger::add);
            });
            assertThat(balances).as("balances after epoch %s", row.epoch()).isEqualTo(row.after());
        }
    }
}
