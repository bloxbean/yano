package org.yanoproject.ledger.conformance.blueprint;

import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;

import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImpFailureTest {
    @Test
    void compareSuppliedAndExpectedInOrder() {
        var expected = ImpFailure.expected("DijkstraUtxowFailure (UtxoFailure (TooManyCollateralInputs "
                + "Mismatch (RelLTEQ) {supplied: 4, expected: 3}))");
        assertThat(expected).isEqualTo(observed(LedgerRuleName.UTXO, "TooManyCollateralInputs", "4 > 3"))
                .isNotEqualTo(observed(LedgerRuleName.UTXO, "TooManyCollateralInputs", "3 > 4"));
        assertThatThrownBy(() -> ImpFailure.expected("FutureFailure")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void poolFailureUsesTheSerializedKeyAndProofAndChecksTheWrapper() {
        var pool = "aa".repeat(28);
        var key = "bb".repeat(192);
        var proof = "cc".repeat(96);
        var failure = List.of("DijkstraEntitiesFailure (CertsFailure (CertFailure (PoolFailure "
                + "(BlsKeyInvalidProofOfPossession pool internalPoint))))");
        var cbor = "8182028200820182028307581c" + pool + "8258c0" + key + "5860" + proof;
        var expected = ImpFailure.expected(failure, HexFormat.of().parseHex(cbor));
        var detail = "pool:" + pool + " BLS " + key + " proof " + proof;
        var name = "BlsKeyInvalidProofOfPossession";
        assertThat(expected).isEqualTo(observed(LedgerRuleName.POOL, name, detail));
        for (var value : List.of(pool, key, proof)) {
            assertThat(expected).isNotEqualTo(observed(LedgerRuleName.POOL, name,
                    detail.replace(value, "ff" + value.substring(2))));
        }
        assertThatThrownBy(() -> ImpFailure.expected(failure, HexFormat.of().parseHex(cbor.replace("8307", "8308"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ImpFailure.expected(failure, HexFormat.of().parseHex(cbor.replace("818202", "818206"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void guardFailureChecksTheCompleteTypedSetRegardlessOfEncodingOrder() {
        var hash = "42".repeat(28);
        var key = "8200581c" + hash;
        var script = "8201581c" + hash;
        var failure = List.of("DijkstraUtxowFailure (MalformedGuardDatums credentials)");
        var prefix = "8182018214d9010282";
        var expected = ImpFailure.expected(failure, HexFormat.of().parseHex(prefix + script + key));
        var name = "MalformedGuardDatums";
        assertThat(expected)
                .isEqualTo(observed(LedgerRuleName.UTXOW, name, "[key:" + hash + ", script:" + hash + "]"))
                .isNotEqualTo(observed(LedgerRuleName.UTXOW, name, "[key:" + hash + "]"))
                .isNotEqualTo(observed(LedgerRuleName.UTXOW, name, "[script:" + hash + "]"));
        assertThatThrownBy(() -> ImpFailure.expected(failure, HexFormat.of().parseHex(prefix + key + key)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void integrityMismatchComparesOriginalBytesAndDistinguishesAbsentPayloads() {
        var name = "ScriptIntegrityHashMismatch";
        var hash = "cd".repeat(32);
        var failure = List.of("DijkstraUtxowFailure (" + name + " mismatch)");
        var bytes = "81820183128280815820" + hash + "8142a0a0";
        var expected = ImpFailure.expected(failure, HexFormat.of().parseHex(bytes));
        var detail = "Declared absent, computed " + hash + ", preimage ";
        assertThat(expected).isEqualTo(observed(LedgerRuleName.UTXOW, name, detail + "a0a0"))
                .isNotEqualTo(observed(LedgerRuleName.UTXOW, name, detail + "a0bfff"))
                .isNotEqualTo(observed(LedgerRuleName.UTXOW, name, detail + "absent"));
        assertThatThrownBy(() -> ImpFailure.expected(failure, HexFormat.of().parseHex(bytes.replace("8312", "8310"))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keepDatumSetsSeparate() {
        String a = "ab".repeat(32);
        String b = "cd".repeat(32);
        var expected = ImpFailure.expected("DijkstraUtxowFailure (MissingRequiredDatums [" + a + "] [" + b + "])");
        assertThat(expected).isEqualTo(observed(LedgerRuleName.UTXOW, "MissingRequiredDatums", "[" + a + "] [" + b + "]"))
                .isNotEqualTo(observed(LedgerRuleName.UTXOW, "MissingRequiredDatums", "[" + b + "] [" + a + "]"));
    }

    @Test
    void keepCoinsAttachedToTheirAccounts() {
        String a = "e0" + "11".repeat(28);
        String b = "e0" + "22".repeat(28);
        var expected = ImpFailure.expected("DijkstraEntitiesFailure (WithdrawalAccountsMissing "
                + a + " Coin 8, " + b + " Coin 9)");
        assertThat(expected).isEqualTo(observed(LedgerRuleName.ENTITIES, "WithdrawalAccountsMissing",
                b + "=Coin 9, " + a + "=Coin 8"))
                .isNotEqualTo(observed(LedgerRuleName.ENTITIES, "WithdrawalAccountsMissing",
                        b + "=Coin 8, " + a + "=Coin 9"));
    }

    @Test
    void collateralAssetsKeepNamesAndQuantities() {
        String policy = "ab".repeat(28);
        var expected = ImpFailure.expected("DijkstraUtxowFailure (UtxoFailure (CollateralContainsNonADA "
                + "(MaryValue (Coin 5) (MultiAsset (fromList [(PolicyID {policyID = ScriptHash \"" + policy
                + "\"},fromList [(\"\",1),(\"aa\",2)])])))))");
        String value = "MaryValue (Coin 5) {" + policy + "={=1, aa=2}}";
        String name = "CollateralContainsNonADA";
        assertThat(expected).isEqualTo(observed(LedgerRuleName.UTXO, name, value))
                .isNotEqualTo(observed(LedgerRuleName.UTXO, name, value.replace("aa", "bb")))
                .isNotEqualTo(observed(LedgerRuleName.UTXO, name, value.replace("=1, aa=2", "=2, aa=1")));
    }

    private static String observed(LedgerRuleName rule, String name, String detail) {
        return ImpFailure.observed(new LedgerFailure(rule, name, LedgerFailure.Phase.PHASE_1, detail));
    }
}
