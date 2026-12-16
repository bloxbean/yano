package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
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
        var bytes = HexFormat.of().parseHex("84a400800180020104818b03581c"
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
        return DijkstraWitnessNeeds.resolve(body, Map.of(), view, true).keys();
    }

    @Test
    void selectsAllSevenScriptPurposesAndExcludesReadOnlyInputsAndRecipients() throws Exception {
        var view = MutationWorld.view(12);
        var spend = new TxInRef("22".repeat(32), 0);
        var entry = view.utxo(spend.outpoint()).orElseThrowUnavailable().orElseThrow();
        String cert = "048183078201581c" + "41".repeat(28) + "01";
        String withdrawal = "05a1581df0" + "42".repeat(28) + "01";
        String mint = "09a1581c" + "43".repeat(28) + "a14001";
        String guard = "0e818201581c" + "44".repeat(28);
        String reference = "1281825820" + "aa".repeat(32) + "00";
        String vote = "13a18203581c" + "45".repeat(28) + "a1825820" + "11".repeat(32) + "008201f6";
        String proposal = "14818401581df0" + OWNER + "8302a1581de0" + OWNER + "01581c" + "46".repeat(28)
                + "82605820" + "00".repeat(32);
        String deposit = "1819a1581df0" + OWNER + "01";
        var tx = RawTx.of(HexFormat.of().parseHex("84ab0081825820" + spend.txIdHex() + "0001800201" + cert
                + withdrawal + mint + guard + reference + vote + proposal + deposit + "a0f5f6"));
        var needs = DijkstraWitnessNeeds.resolve(tx.body(Era.Dijkstra), Map.of(spend, entry), view, true);
        assertThat(needs.keys()).isEmpty();
        assertThat(needs.scripts()).containsExactlyInAnyOrder(HexFormat.of().formatHex(MutationWorld.ALWAYS_SUCCEEDS.getScriptHash()),
                "41".repeat(28), "42".repeat(28), "43".repeat(28), "44".repeat(28), "45".repeat(28), "46".repeat(28));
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
