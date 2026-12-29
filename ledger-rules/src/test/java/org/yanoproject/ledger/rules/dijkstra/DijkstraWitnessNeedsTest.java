package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.tx.RawRedeemer;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds.NeededScript;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.PoolState;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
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
    void parentGuardTranslatesEveryChildButOrdinaryPurposesStayLocal() {
        var hex = HexFormat.of();
        var parent = RawTx.of(hex.parseHex("84a4008001800200178183a300800180031901f4a0f6a0f5f6"));
        var child = parent.body(Era.Dijkstra).subTransactions().getFirst();
        var batch = List.of(child, parent);
        var script = RawScript.fromScriptRef(hex.parseHex("820446450102002499"), Era.Dijkstra);
        var datum = CborSpan.of(hex.parseHex("07"));
        var guarding = new RawRedeemer(WitnessNeeds.GUARDING, 0, BigInteger.TEN, BigInteger.TEN, datum);
        var spending = new RawRedeemer(0, 0, BigInteger.TEN, BigInteger.TEN, datum);
        var id = hex.formatHex(parent.txId());
        var subId = hex.formatHex(child.txId());
        var guard = new DijkstraScript(id, OptionalInt.empty(), guarding, script);
        var spend = new DijkstraScript(id, OptionalInt.empty(), spending, script);
        var sub = new DijkstraScript(subId, OptionalInt.of(0), spending, script);
        var current = DijkstraProfile.CURRENT;
        assertThat(DijkstraChecks.checkForecast(batch, List.of(spend), 500, current)).isNull();
        assertThat(DijkstraChecks.checkForecast(batch, List.of(guard, sub), 501, current)).isNull();
        var summary = DijkstraChecks.checkForecast(batch, List.of(guard), 500, current);
        assertThat(summary.failures()).extracting(LedgerFailure::qualifiedName).containsExactly("UTXOS.CollectErrors");
        assertThat(summary.failure().detail()).contains(subId, "TimeTranslationPastHorizon ttl 500");
        var own = DijkstraChecks.checkForecast(batch, List.of(sub), 500, current);
        assertThat(own.failures()).extracting(LedgerFailure::qualifiedName)
                .containsExactly("SUBUTXO.SubOutsideForecast", "UTXOS.CollectErrors");
        assertThat(own.failure().detail()).isEqualTo("500");
        assertThat(own.failures().getLast()).isEqualTo(summary.failure());
        var old = DijkstraChecks.checkForecast(batch, List.of(sub), 500, DijkstraProfile.W49);
        assertThat(old.failures()).containsExactly(summary.failure());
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
        assertThat(needs.purposes()).extracting(NeededScript::tag).containsExactly(0, 3, 2, 1, 4, 5, 6);
        assertThat(needs.purposes()).extracting(NeededScript::index).containsOnly(0L);
        assertThat(needs.scripts()).containsExactlyInAnyOrder(HexFormat.of().formatHex(MutationWorld.ALWAYS_SUCCEEDS.getScriptHash()),
                "41".repeat(28), "42".repeat(28), "43".repeat(28), "44".repeat(28), "45".repeat(28), "46".repeat(28));
    }

    @Test
    void indexesTheFullCollectionBeforeSelectingScripts() {
        var view = MutationWorld.view(12);
        var key = new TxInRef("11".repeat(32), 0);
        var spend = new TxInRef("22".repeat(32), 0);
        var resolved = Map.of(key, view.utxo(key.outpoint()).orElseThrowUnavailable().orElseThrow(),
                spend, view.utxo(spend.outpoint()).orElseThrowUnavailable().orElseThrow());
        String inputs = "0082825820" + spend.txIdHex() + "00825820" + key.txIdHex() + "00";
        String script = "8201581c" + OWNER;
        String credential = "8200581c" + OPERATOR;
        String certs = "04828307" + credential + "018307" + script + "01";
        String rewards = "05a2581de0" + OPERATOR + "01581df0" + OWNER + "01";
        String mint = "09a2581c" + OWNER + "a14001581c" + OPERATOR + "a14001";
        String guards = "0e82" + credential + script;
        String action = "a1825820" + "23".repeat(32) + "008201f6";
        String votes = "13a38203581c" + OWNER + action + "8202581c" + OPERATOR + action
                + "8200581c" + OPERATOR + action;
        String anchor = "82605820" + "00".repeat(32);
        String proposal = "8401581df0" + OWNER;
        String proposals = "1482" + proposal + "8106" + anchor + proposal + "8302a1581de0" + OWNER
                + "01581c" + OWNER + anchor;
        var tx = RawTx.of(HexFormat.of().parseHex("84a9" + inputs + "01800201" + certs + rewards + mint
                + guards + votes + proposals + "a0f5f6"));
        var needs = DijkstraWitnessNeeds.resolve(tx.body(Era.Dijkstra), resolved, view, true);
        assertThat(needs.purposes()).extracting(NeededScript::tag).containsExactly(0, 3, 2, 1, 1, 4, 5, 6);
        assertThat(needs.purposes()).extracting(NeededScript::index).containsExactly(1L, 0L, 1L, 0L, 1L, 1L, 1L, 1L);
        assertThat(needs.purposes().get(3).hash()).isEqualTo(OPERATOR);
        assertThat(needs.purposes().get(4).hash()).isEqualTo(OWNER);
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
