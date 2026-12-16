package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolState;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DijkstraWitnessNeedsTest {
    private static final String OPERATOR = "31".repeat(28);
    private static final String OWNER = "32".repeat(28);
    private static final String VRF = "33".repeat(32);
    private static final String BLS = "8258c0" + "34".repeat(192) + "5860" + "35".repeat(96);

    private static RawTxBody body(String bls, String cost, String margin, String network) {
        var bytes = HexFormat.of().parseHex("84a40081825820" + "aa".repeat(32) + "000180020104818b03581c"
                + OPERATOR + "5820" + VRF + bls + "00" + cost + "d81e82" + margin + "581de" + network
                + OWNER + "81581c" + OWNER + "80f6a0f5f6");
        return RawTx.of(bytes).body(Era.Dijkstra);
    }

    private static PoolRegistration registration(String cost) throws Exception {
        return (PoolRegistration) Certificate.from(body("f6", cost, "0102", "0").certificates().getFirst());
    }

    private static Set<String> keys(RawTxBody body, PoolRegistration active, PoolRegistration future) {
        var state = new PoolState(new PoolId(OPERATOR), BigInteger.ONE, VRF, null, active, future);
        var view = InMemoryLedgerView.builder().pool(state).build();
        return DijkstraWitnessNeeds.keys(body, Map.of(), view, true);
    }

    @Test
    void latestSignedUpdateTakesPrecedenceAndOnlyBlsMayChange() throws Exception {
        var active = registration("01");
        var future = registration("02");
        var rotation = body(BLS, "02", "0102", "0");
        assertThat(keys(rotation, active, future)).containsExactly(OPERATOR);
        assertThat(keys(rotation, active, null)).containsExactly(OPERATOR, OWNER);
        assertThat(keys(body("f6", "01", "0102", "0"), active, future)).containsExactly(OPERATOR, OWNER);
        assertThat(keys(body("f6", "01", "0102", "0"), active, null)).containsExactly(OPERATOR);
        assertThat(future.getBlsKey()).isNull();
        assertThat(active.getBlsKey()).isNull();
    }

    @Test
    void comparesRationalMarginsAndReconstructsOnlyActiveRewardNetwork() throws Exception {
        var active = registration("01");
        var rotation = body(BLS, "01", "0204", "1");
        assertThat(keys(rotation, active, null)).containsExactly(OPERATOR);
        assertThat(keys(rotation, active, active)).containsExactly(OPERATOR, OWNER);
        assertThat(keys(body(BLS, "01", "0104", "0"), active, null)).containsExactly(OPERATOR, OWNER);
    }

    @Test
    void missingRegistrationHistoryCannotExemptOwners() {
        assertThatThrownBy(() -> keys(body(BLS, "01", "0102", "0"), null, null))
                .isInstanceOf(LedgerStateUnavailableException.class);
    }
}
