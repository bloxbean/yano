package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.client.address.util.AddressUtil;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.yaci.core.protocol.localtx.serializers.LocalTxSubmissionSerializers.MsgRejectTxSerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload.ScriptFault;
import org.yanoproject.ledger.rules.conway.failure.PurposeItem;
import org.yanoproject.ledger.rules.conway.mempool.MempoolRule;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.RawOutput;
import org.yanoproject.ledger.rules.conway.tx.RawVoter;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every expected array is taken from the {@code EncCBOR} instances of the ledger cardano-node 11.0.1 builds with
 * (cardano-ledger-conway 1.22.1.0, -allegra 1.9.0.0, -mary 1.10.0.0, -core 1.20.0.0, -binary 1.8.1.0; paths are in
 * IntersectMBO/cardano-ledger at those release tags). A rejection's era body is the {@code ApplyTxError}: a list of
 * {@code ConwayLedgerPredFailure}. The UTXO predicates are wrapped twice, {@code ConwayUtxowFailure} (Conway
 * Rules/Ledger.hs:260, tag 1) around {@code UtxoFailure} (Conway Rules/Utxow.hs:250, tag 0).
 */
class ApplyTxErrorEncoderTest {
    private static final String UTXO = "8201" + "8200";
    private static final String UTXOW = "8201";
    private static final String SET_TAG = "d90102";
    private static final String H28A = "aa".repeat(28);
    private static final String H28B = "bb".repeat(28);
    private static final String H32A = "aa".repeat(32);
    private static final String H32B = "bb".repeat(32);
    /** An enterprise key address of each network: header 0x60 (test) or 0x61 (main) and a key hash. */
    private static final String TEST_ADDRESS = "60" + H28A;
    private static final String MAIN_ADDRESS = "61" + H28A;

    /*
     * Golden transcript node-11.0.1-preview, conn 14, mini-protocol 6: cardano-node 11.0.1's MsgRejectTx for a
     * transaction whose inputs were already spent, [2, [[6, [[7, text]]]]]. ConwayMempoolFailure is tag 7 with its
     * text (Conway Rules/Ledger.hs:267).
     */
    @Test
    void mempoolFallbackMatchesGolden() {
        String golden = "82028182068182077844416c6c20696e7075747320617265207370656e742e205472616e73616374696f6e"
                + "206861732070726f6261626c7920616c7265616479206265656e20696e636c75646564";

        byte[] fallback = ApplyTxErrorEncoder.mempoolFailure(MempoolRule.ALL_INPUTS_SPENT);
        byte[] typed = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.CONWAY_MEMPOOL_FAILURE,
                new PredicatePayload.MempoolFailure(MempoolRule.ALL_INPUTS_SPENT))));

        assertThat(HexUtil.encodeHexString(MsgRejectTxSerializer.INSTANCE.rejection(6, fallback).serialize()))
                .isEqualTo(golden);
        assertThat(typed).isEqualTo(fallback);
    }

    /*
     * BadInputsUTxO (NonEmptySet TxIn) is tag 1 (Conway Rules/Utxo.hs:319). A set is tag 258 over its elements in
     * Ord order, definite up to 23 (libs/cardano-ledger-binary/.../Encoding/Encoder.hs:472-484, version 9); TxIn is
     * [txId, index] (libs/cardano-ledger-core/.../TxIn.hs:97-101) and Ord TxIn is by id, then index.
     */
    @Test
    void badInputs() {
        TreeSet<TxInRef> inputs = new TreeSet<>(List.of(new TxInRef("bb".repeat(32), 0),
                new TxInRef("aa".repeat(32), 2)));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.BAD_INPUTS,
                new PredicatePayload.BadInputs(inputs))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8201" + SET_TAG + "82"
                + "82" + "5820" + "aa".repeat(32) + "02"
                + "82" + "5820" + "bb".repeat(32) + "00");
    }

    /** Above 23 elements a set is an indefinite array (Encoder.hs:445-461, lengthThreshold 23). */
    @Test
    void aLargeSetIsIndefinite() {
        TreeSet<TxInRef> inputs = new TreeSet<>();
        StringBuilder elements = new StringBuilder();
        for (int i = 0; i < 24; i++) {
            inputs.add(new TxInRef("cc".repeat(32), i));
            elements.append("82").append("5820").append("cc".repeat(32)).append(String.format("%02x", i));
        }

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.BAD_INPUTS,
                new PredicatePayload.BadInputs(inputs))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8201" + SET_TAG + "9f" + elements + "ff");
    }

    /*
     * OutsideValidityIntervalUTxO ValidityInterval SlotNo is tag 2 (Conway Rules/Utxo.hs:320); ValidityInterval is
     * the record [invalidBefore, invalidHereafter] (eras/allegra/impl/.../Allegra/Scripts.hs:131-135) of StrictMaybe
     * SlotNo, [] or [x] (libs/cardano-ledger-binary/.../Encoding/Encoder.hs:324-327).
     */
    @Test
    void outsideValidityInterval() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.OUTSIDE_VALIDITY_INTERVAL,
                new PredicatePayload.OutsideValidityInterval(null, BigInteger.valueOf(100), 200))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8302" + "82" + "80" + "811864" + "18c8");
    }

    /*
     * MaxTxSizeUTxO (Mismatch RelLTEQ Word32) is tag 3 with the mismatch as a group (Conway Rules/Utxo.hs:321):
     * supplied, then expected (libs/cardano-ledger-core/.../BaseTypes.hs:826-828).
     */
    @Test
    void maxTxSize() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.MAX_TX_SIZE,
                new PredicatePayload.MaxTxSize(BigInteger.valueOf(16_385), BigInteger.valueOf(16_384)))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8303" + "194001" + "194000");
    }

    /*
     * FeeTooSmallUTxO (Mismatch RelGTEQ Coin) is tag 5 with swapMismatch (Conway Rules/Utxo.hs:323): expected (the
     * minimum fee) first, then supplied (BaseTypes.hs:804-806; the (a, a) group, Binary/Group.hs:56-59).
     */
    @Test
    void feeTooSmall() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.FEE_TOO_SMALL,
                new PredicatePayload.FeeTooSmall(BigInteger.valueOf(170_000), BigInteger.valueOf(170_001)))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8305" + "1a00029811" + "1a00029810");
    }

    /*
     * ValueNotConservedUTxO (Mismatch RelEQ (Value era)) is tag 6 (Conway Rules/Utxo.hs:324), consumed (supplied)
     * then produced (expected; Shelley Rules/Utxo.hs:519-520). A MaryValue is its coin without assets, else
     * [coin, multiAsset] (eras/mary/impl/.../Mary/Value.hs:334-341); the maps are in Ord order, an asset name by
     * ShortByteString's lexicographic order (:107-114, 154-155), so "aa" comes before "b" though it is longer.
     * Quantities are Integers, so a burnt (negative) one is a negative integer.
     */
    @Test
    void valueNotConserved() {
        LedgerValue consumed = new LedgerValue(BigInteger.valueOf(5_000_000), Map.of("11".repeat(28),
                Map.of("62", BigInteger.valueOf(-2), "6161", BigInteger.valueOf(3))));
        LedgerValue produced = LedgerValue.ofCoin(BigInteger.valueOf(5_000_001));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.VALUE_NOT_CONSERVED,
                new PredicatePayload.ValueNotConserved(consumed, produced))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + UTXO + "8306"
                + "82" + "1a004c4b40" + "a1" + "581c" + "11".repeat(28) + "a2" + "426161" + "03" + "4162" + "21"
                + "1a004c4b41");
    }

    /*
     * MissingVKeyWitnessesUTXOW (NonEmptySet (KeyHash Witness)) is UTXOW tag 2 (Conway Rules/Utxow.hs:252), directly
     * under ConwayUtxowFailure; a key hash is its 28 bytes.
     */
    @Test
    void missingVKeyWitnesses() {
        TreeSet<String> missing = new TreeSet<>(List.of("cc".repeat(28), "bb".repeat(28)));

        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.MISSING_VKEY_WITNESSES,
                new PredicatePayload.MissingVKeyWitnesses(missing))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("81" + "8201" + "8202" + SET_TAG + "82"
                + "581c" + "bb".repeat(28) + "581c" + "cc".repeat(28));
    }

    /*
     * InvalidWitnessesUTXOW (NonEmpty (VKey Witness)) is UTXOW tag 1 (Conway Rules/Utxow.hs:251): a list, not a set,
     * of keys, each the 32 bytes of encodeVerKeyDSIGN (libs/cardano-ledger-core/.../Keys/Internal.hs:126-127).
     */
    @Test
    void invalidWitnesses() {
        assertThat(encoded(ConwayPredicate.INVALID_WITNESSES, new PredicatePayload.InvalidWitnesses(List.of(H32B, H32A))))
                .isEqualTo("81" + UTXOW + "8201" + "82" + "5820" + H32B + "5820" + H32A);
    }

    /*
     * The NonEmptySet ScriptHash constructors (Conway Rules/Utxow.hs:253-254, 259, 266-267): missing 3, not validating
     * 4, extraneous 9, malformed witnesses 16, malformed reference scripts 17.
     */
    @Test
    void scriptHashSets() {
        Map<ScriptFault, String> tags = Map.of(ScriptFault.MISSING, "03", ScriptFault.NOT_VALIDATING, "04",
                ScriptFault.EXTRANEOUS, "09", ScriptFault.MALFORMED_WITNESS, "10",
                ScriptFault.MALFORMED_REFERENCE, "11");
        assertThat(tags).hasSize(ScriptFault.values().length);
        tags.forEach((fault, tag) -> assertThat(encoded(ConwayPredicate.MISSING_SCRIPT_WITNESSES,
                new PredicatePayload.ScriptWitnesses(fault, new TreeSet<>(List.of(H28B, H28A))))).as(fault.name())
                .isEqualTo("81" + UTXOW + "82" + tag + SET_TAG + "82" + "581c" + H28A + "581c" + H28B));
    }

    /*
     * MissingTxBodyMetadataHash 5, MissingTxMetadata 6, ConflictingMetadataHash 7 (a group: supplied, then expected)
     * and InvalidMetadata 8 (Conway Rules/Utxow.hs:255-258); a hash is its 32 bytes.
     */
    @Test
    void metadata() {
        assertThat(encoded(ConwayPredicate.MISSING_TX_BODY_METADATA_HASH,
                new PredicatePayload.MissingTxBodyMetadataHash(H32A)))
                .isEqualTo("81" + UTXOW + "8205" + "5820" + H32A);
        assertThat(encoded(ConwayPredicate.MISSING_TX_METADATA, new PredicatePayload.MissingTxMetadata(H32A)))
                .isEqualTo("81" + UTXOW + "8206" + "5820" + H32A);
        assertThat(encoded(ConwayPredicate.CONFLICTING_METADATA_HASH,
                new PredicatePayload.ConflictingMetadataHash(H32A, H32B)))
                .isEqualTo("81" + UTXOW + "8307" + "5820" + H32A + "5820" + H32B);
        assertThat(encoded(ConwayPredicate.INVALID_METADATA, new PredicatePayload.InvalidMetadata(List.of(H28A))))
                .isEqualTo("81" + UTXOW + "8108");
    }

    /*
     * MissingRedeemers (NonEmpty (PlutusPurpose AsItem, ScriptHash)) is UTXOW tag 10 (Conway Rules/Utxow.hs:260). A
     * purpose is the group [tag, item] (Conway/Scripts.hs:234-240, 269-278) and AsItem is its item: a TxIn, a policy
     * id, an account address's bytes (Address.hs:383-384) or a voter [tag, hash] (Governance/Procedures.hs:359-370).
     */
    @Test
    void missingRedeemers() {
        String account = "f0" + H28B;
        assertThat(encoded(ConwayPredicate.MISSING_REDEEMERS, new PredicatePayload.MissingRedeemers(List.of(
                new PredicatePayload.MissingRedeemer(new PurposeItem.Spending(new TxInRef(H32A, 1)), H28A),
                new PredicatePayload.MissingRedeemer(new PurposeItem.Minting(H28B), H28B),
                new PredicatePayload.MissingRedeemer(new PurposeItem.Rewarding(account), H28B),
                new PredicatePayload.MissingRedeemer(new PurposeItem.Voting(new RawVoter(3,
                        HexUtil.decodeHexString(H28A))), H28A)))))
                .isEqualTo("81" + UTXOW + "820a" + "84"
                        + "82" + "8200" + "82" + "5820" + H32A + "01" + "581c" + H28A
                        + "82" + "8201" + "581c" + H28B + "581c" + H28B
                        + "82" + "8203" + "581d" + account + "581c" + H28B
                        + "82" + "8204" + "8203" + "581c" + H28A + "581c" + H28A);
    }

    /** A certificate's or a proposal's item has no encoding here, so the failure goes out as its message. */
    @Test
    void aMissingRedeemerOfACertificateIsMempoolFailureText() {
        PredicatePayload payload = new PredicatePayload.MissingRedeemers(List.of(new PredicatePayload.MissingRedeemer(
                new PurposeItem.Untyped(2, "cert"), H28A)));

        assertThat(ApplyTxErrorEncoder.encode(List.of(failure(ConwayPredicate.MISSING_REDEEMERS, payload))))
                .isEqualTo(ApplyTxErrorEncoder.mempoolFailure("UTXOW.MissingRedeemers: " + payload.detail()));
    }

    /* ExtraRedeemers (NonEmpty (PlutusPurpose AsIx)) is UTXOW tag 15 (Conway Rules/Utxow.hs:265): [tag, index]. */
    @Test
    void extraRedeemers() {
        assertThat(encoded(ConwayPredicate.EXTRA_REDEEMERS, new PredicatePayload.ExtraRedeemers(List.of(
                new PredicatePayload.RedeemerIndex(1, 0), new PredicatePayload.RedeemerIndex(0, 30)))))
                .isEqualTo("81" + UTXOW + "820f" + "82" + "820100" + "8200181e");
    }

    /*
     * MissingRequiredDatums (missing, provided) 11, NotAllowedSupplementalDatums (not allowed, allowed) 12 and
     * UnspendableUTxONoDatumHash 14 (Conway Rules/Utxow.hs:261-262, 264). The second set may be empty.
     */
    @Test
    void datums() {
        assertThat(encoded(ConwayPredicate.MISSING_REQUIRED_DATUMS, new PredicatePayload.MissingRequiredDatums(
                new TreeSet<>(List.of(H32A)), new TreeSet<>())))
                .isEqualTo("81" + UTXOW + "830b" + SET_TAG + "81" + "5820" + H32A + SET_TAG + "80");
        assertThat(encoded(ConwayPredicate.NOT_ALLOWED_SUPPLEMENTAL_DATUMS,
                new PredicatePayload.NotAllowedSupplementalDatums(new TreeSet<>(List.of(H32A)),
                        new TreeSet<>(List.of(H32B)))))
                .isEqualTo("81" + UTXOW + "830c" + SET_TAG + "81" + "5820" + H32A + SET_TAG + "81" + "5820" + H32B);
        assertThat(encoded(ConwayPredicate.UNSPENDABLE_UTXO_NO_DATUM_HASH,
                new PredicatePayload.UnspendableUtxoNoDatumHash(new TreeSet<>(List.of(new TxInRef(H32A, 0))))))
                .isEqualTo("81" + UTXOW + "820e" + SET_TAG + "81" + "82" + "5820" + H32A + "00");
    }

    /*
     * PPViewHashesDontMatch is UTXOW tag 13 with the mismatch as a group, ScriptIntegrityHashMismatch tag 18 with it as
     * its own array (To, not ToGroup) and the expected preimage (Conway Rules/Utxow.hs:263, 268). Each is a
     * StrictMaybe.
     */
    @Test
    void scriptIntegrity() {
        assertThat(encoded(ConwayPredicate.PP_VIEW_HASHES_DONT_MATCH,
                new PredicatePayload.PpViewHashesDontMatch(H32A, null)))
                .isEqualTo("81" + UTXOW + "830d" + "815820" + H32A + "80");
        assertThat(encoded(ConwayPredicate.SCRIPT_INTEGRITY_HASH_MISMATCH,
                new PredicatePayload.ScriptIntegrityHashMismatch(null, H32B, "a0a0")))
                .isEqualTo("81" + UTXOW + "8312" + "82" + "80" + "815820" + H32B + "8142a0a0");
    }

    /* InputSetEmptyUTxO 4 and NoCollateralInputs 19 have no fields (Conway Rules/Utxo.hs:322, 337). */
    @Test
    void withoutFields() {
        assertThat(encoded(ConwayPredicate.INPUT_SET_EMPTY, new PredicatePayload.InputSetEmpty()))
                .isEqualTo("81" + UTXO + "8104");
        assertThat(encoded(ConwayPredicate.NO_COLLATERAL_INPUTS, new PredicatePayload.NoCollateralInputs()))
                .isEqualTo("81" + UTXO + "8113");
    }

    /*
     * WrongNetwork 7 and WrongNetworkWithdrawal 8 (Conway Rules/Utxo.hs:325-326): the expected network, a Word8
     * (libs/cardano-ledger-core/.../BaseTypes.hs:841-842, 858-859), and the set of addresses, each its bytes
     * (Address.hs:375-376, 383-384). WrongNetworkInTxBody 16 has its mismatch swapped: expected first (:334).
     */
    @Test
    void wrongNetwork() {
        assertThat(encoded(ConwayPredicate.WRONG_NETWORK, new PredicatePayload.WrongNetwork(0, List.of(MAIN_ADDRESS))))
                .isEqualTo("81" + UTXO + "8307" + "00" + SET_TAG + "81" + "581d" + MAIN_ADDRESS);
        assertThat(encoded(ConwayPredicate.WRONG_NETWORK_WITHDRAWAL,
                new PredicatePayload.WrongNetworkWithdrawal(1, List.of("e0" + H28A))))
                .isEqualTo("81" + UTXO + "8308" + "01" + SET_TAG + "81" + "581d" + "e0" + H28A);
        assertThat(encoded(ConwayPredicate.WRONG_NETWORK_IN_TX_BODY, new PredicatePayload.WrongNetworkInTxBody(1, 0)))
                .isEqualTo("81" + UTXO + "8310" + "00" + "01");
    }

    /*
     * BabbageOutputTooSmallUTxO (NonEmpty (TxOut, Coin)) 21, OutputTooBigUTxO (NonEmpty (size, maximum, TxOut)) 11 and
     * OutputBootAddrAttrsTooBig (NonEmpty TxOut) 10 (Conway Rules/Utxo.hs:328-329, 339). The output is re-encoded from
     * the ledger's types: here the map form of the transaction becomes [address, coin] (TxOutEncoder).
     */
    @Test
    void outputs() {
        RawOutput output = new RawOutput(0, CborSpan.of(HexUtil.decodeHexString("a0")),
                HexUtil.decodeHexString(TEST_ADDRESS), LedgerValue.ofCoin(BigInteger.valueOf(1000)), false, null, null,
                null);
        String txOut = "82" + "581d" + TEST_ADDRESS + "1903e8";

        assertThat(encoded(ConwayPredicate.BABBAGE_OUTPUT_TOO_SMALL, new PredicatePayload.OutputTooSmall(List.of(
                new PredicatePayload.TooSmall(output, BigInteger.valueOf(849_070))))))
                .isEqualTo("81" + UTXO + "8215" + "81" + "82" + txOut + "1a000cf4ae");
        assertThat(encoded(ConwayPredicate.OUTPUT_TOO_BIG, new PredicatePayload.OutputTooBig(List.of(
                new PredicatePayload.TooBig(5001, BigInteger.valueOf(5000), output)))))
                .isEqualTo("81" + UTXO + "820b" + "81" + "83" + "191389" + "191388" + txOut);
        assertThat(encoded(ConwayPredicate.OUTPUT_BOOT_ADDR_ATTRS_TOO_BIG,
                new PredicatePayload.OutputBootAddrAttrsTooBig(List.of(output))))
                .isEqualTo("81" + UTXO + "820a" + "81" + txOut);
    }

    /*
     * The collateral constructors (Conway Rules/Utxo.hs:330-331, 333, 336, 338): InsufficientCollateral 12 and
     * IncorrectTotalCollateralField 20 are (DeltaCoin balance, Coin), and a DeltaCoin may be negative; ScriptsNotPaid
     * 13 is a map of TxIn to TxOut; CollateralContainsNonADA 15 is a value; TooManyCollateralInputs 18 is swapped.
     */
    @Test
    void collateral() throws Exception {
        assertThat(encoded(ConwayPredicate.INSUFFICIENT_COLLATERAL,
                new PredicatePayload.InsufficientCollateral(BigInteger.valueOf(-5), BigInteger.TEN)))
                .isEqualTo("81" + UTXO + "830c" + "24" + "0a");
        assertThat(encoded(ConwayPredicate.INCORRECT_TOTAL_COLLATERAL_FIELD,
                new PredicatePayload.IncorrectTotalCollateralField(BigInteger.TWO, BigInteger.TEN)))
                .isEqualTo("81" + UTXO + "8314" + "02" + "0a");
        assertThat(encoded(ConwayPredicate.COLLATERAL_CONTAINS_NON_ADA, new PredicatePayload.CollateralContainsNonAda(
                new LedgerValue(BigInteger.ONE, Map.of(H28A, Map.of("61", BigInteger.TWO))))))
                .isEqualTo("81" + UTXO + "820f" + "82" + "01" + "a1" + "581c" + H28A + "a1" + "4161" + "02");
        assertThat(encoded(ConwayPredicate.TOO_MANY_COLLATERAL_INPUTS,
                new PredicatePayload.TooManyCollateralInputs(BigInteger.valueOf(4), BigInteger.valueOf(3))))
                .isEqualTo("81" + UTXO + "8312" + "03" + "04");

        TransactionOutput output = TransactionOutput.builder()
                .address(AddressUtil.bytesToAddress(HexUtil.decodeHexString("70" + H28B)))
                .value(Value.builder().coin(BigInteger.valueOf(1000)).build()).build();
        TxInRef input = new TxInRef(H32A, 2);
        assertThat(encoded(ConwayPredicate.SCRIPTS_NOT_PAID, new PredicatePayload.ScriptsNotPaid(
                new TreeMap<>(Map.of(input, new UtxoEntry(input.outpoint(), output))))))
                .isEqualTo("81" + UTXO + "820d" + "a1" + "82" + "5820" + H32A + "02"
                        + "82" + "581d" + "70" + H28B + "1903e8");
    }

    /*
     * ExUnitsTooBigUTxO is tag 14, swapped: the maximum first (Conway Rules/Utxo.hs:332); ExUnits is [mem, steps]
     * (libs/cardano-ledger-core/.../Plutus/ExUnits.hs:189-190). BabbageNonDisjointRefInputs is tag 22, a list (:340).
     */
    @Test
    void exUnitsAndNonDisjointInputs() {
        assertThat(encoded(ConwayPredicate.EX_UNITS_TOO_BIG, new PredicatePayload.ExUnitsTooBig(BigInteger.valueOf(4),
                BigInteger.valueOf(3), BigInteger.TWO, BigInteger.ONE)))
                .isEqualTo("81" + UTXO + "830e" + "820201" + "820403");
        assertThat(encoded(ConwayPredicate.BABBAGE_NON_DISJOINT_REF_INPUTS,
                new PredicatePayload.NonDisjointRefInputs(new TreeSet<>(List.of(new TxInRef(H32A, 0))))))
                .isEqualTo("81" + UTXO + "8216" + "81" + "82" + "5820" + H32A + "00");
    }

    /*
     * UtxosFailure is UTXO tag 0 (Conway Rules/Utxo.hs:318), ValidationTagMismatch tag 0 of it with IsValid, a Bool
     * (Conway Rules/Utxos.hs:138); FailedUnexpectedly is [1, reasons], a reason [1, text, bytes], and
     * PassedUnexpectedly [0] (Alonzo Rules/Utxos.hs:305, 335-336).
     */
    @Test
    void validationTagMismatch() {
        assertThat(encoded(ConwayPredicate.VALIDATION_TAG_MISMATCH,
                new PredicatePayload.ValidationTagMismatch(true, List.of("no"))))
                .isEqualTo("81" + UTXO + "8200" + "8300" + "f5" + "8201" + "81" + "8301" + "626e6f" + "40");
        assertThat(encoded(ConwayPredicate.VALIDATION_TAG_MISMATCH,
                new PredicatePayload.ValidationTagMismatch(false, List.of())))
                .isEqualTo("81" + UTXO + "8200" + "8300" + "f4" + "8100");
    }

    /** Failures without an encoding, and nothing else, are ConwayMempoolFailure with their messages, in order. */
    @Test
    void unmappedFailuresAreMempoolFailureText() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(ConwayPredicate.COLLECT_ERRORS.failure("a"),
                ConwayPredicate.OUTSIDE_FORECAST.failure("b")));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("82"
                + "8207" + text("UTXOS.CollectErrors: a") + "8207" + text("UTXO.OutsideForecast: b"));
    }

    /**
     * A client that reports one failure takes ConwayMempoolFailure first (Ogmios v7.0.0 Data/Ledger/PredicateFailure.hs
     * :575-592), so the text of a failure without an encoding would hide the ones cardano-node reports with a type.
     */
    @Test
    void unmappedFailuresAreLeftOutBesideTypedOnes() {
        LedgerFailure typed = failure(ConwayPredicate.MAX_TX_SIZE,
                new PredicatePayload.MaxTxSize(BigInteger.TWO, BigInteger.ONE));

        assertThat(ApplyTxErrorEncoder.encode(List.of(ConwayPredicate.COLLECT_ERRORS.failure("a"), typed)))
                .isEqualTo(ApplyTxErrorEncoder.encode(List.of(typed)));
    }

    /** The ledger's own ConwayMempoolFailure is a typed failure and stays beside others. */
    @Test
    void aMempoolFailureOfTheLedgerIsKept() {
        byte[] cbor = ApplyTxErrorEncoder.encode(List.of(
                failure(ConwayPredicate.CONWAY_MEMPOOL_FAILURE, new PredicatePayload.MempoolFailure("m")),
                failure(ConwayPredicate.MAX_TX_SIZE, new PredicatePayload.MaxTxSize(BigInteger.TWO, BigInteger.ONE))));

        assertThat(HexUtil.encodeHexString(cbor)).isEqualTo("82" + "8207" + "616d" + UTXO + "8303" + "02" + "01");
    }

    /** A text of up to 255 bytes. */
    private static String text(String text) {
        String head = text.length() < 24 ? String.format("%02x", 0x60 + text.length())
                : "78" + String.format("%02x", text.length());
        return head + HexUtil.encodeHexString(text.getBytes());
    }

    private static String encoded(ConwayPredicate predicate, PredicatePayload payload) {
        return HexUtil.encodeHexString(ApplyTxErrorEncoder.encode(List.of(failure(predicate, payload))));
    }

    private static LedgerFailure failure(ConwayPredicate predicate, PredicatePayload payload) {
        LedgerFailure failure = predicate.failure(payload);
        assertThat(failure.detail()).isEqualTo(payload.detail());
        return failure;
    }
}
