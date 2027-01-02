package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;
import org.yanoproject.ledger.rules.conway.failure.PurposeItem;
import org.yanoproject.ledger.rules.conway.tx.RawVoter;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;

import java.math.BigInteger;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/**
 * Encodes a Conway rejection the way cardano-node 11.0.1 answers a local tx submission: the era's
 * {@code ApplyTxError}, the {@code MEMPOOL} rule's {@code NonEmpty ConwayLedgerPredFailure} with its derived encoding
 * (eras/conway/impl/src/Cardano/Ledger/Conway.hs:50-55, Conway/Rules/Mempool.hs:86), a list
 * (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:492-501). The rules are those of
 * cardano-ledger-conway 1.22.1.0 (paths in IntersectMBO/cardano-ledger at that release tag, with -allegra 1.9.0.0,
 * -mary 1.10.0.0, -core 1.20.0.0 and -binary 1.8.1.0); every constructor is {@code Sum tag !> fields}, the array
 * {@code [tag, fields...]}:
 * <ul>
 *   <li>{@code ConwayLedgerPredFailure} (eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:260, 267):
 *       {@code ConwayUtxowFailure} and {@code ConwayMempoolFailure}.</li>
 *   <li>{@code ConwayUtxowPredFailure} (Conway/Rules/Utxow.hs:250-268), every constructor.</li>
 *   <li>{@code ConwayUtxoPredFailure} (Conway/Rules/Utxo.hs:318-340), every constructor the rules can report. Some
 *       swap their {@code Mismatch}: expected, then supplied (libs/cardano-ledger-core/src/Cardano/Ledger/
 *       BaseTypes.hs:804-806). Otherwise it is supplied, then expected, as a group (:826-828).</li>
 *   <li>{@code ConwayUtxosPredFailure} (Conway/Rules/Utxos.hs:136-139): {@code ValidationTagMismatch}.</li>
 * </ul>
 * An output is {@link TxOutEncoder}'s, a {@code Set} is tag 258 over its elements, a {@code NonEmpty} a list.
 *
 * <p>A failure without a typed payload, and a missing redeemer of a certificate or proposal, has no encoding here. It
 * goes out as {@code ConwayMempoolFailure} with its message ({@link LedgerFailure#toValidationError()}), but only when
 * no failure has one: Ogmios reports a single failure and ranks {@code ConwayMempoolFailure} above almost all others,
 * so the text would hide the reason cardano-node gives.</p>
 */
public final class ApplyTxErrorEncoder {
    /** Tags of {@code ConwayLedgerPredFailure}. */
    private static final int UTXOW_FAILURE = 1;
    private static final int MEMPOOL_FAILURE = 7;

    /** Tags of {@code ConwayUtxowPredFailure}. */
    private static final int UTXO_FAILURE = 0;
    private static final int INVALID_WITNESSES = 1;
    private static final int MISSING_VKEY_WITNESSES = 2;
    private static final int MISSING_SCRIPT_WITNESSES = 3;
    private static final int SCRIPT_WITNESS_NOT_VALIDATING = 4;
    private static final int MISSING_TX_BODY_METADATA_HASH = 5;
    private static final int MISSING_TX_METADATA = 6;
    private static final int CONFLICTING_METADATA_HASH = 7;
    private static final int INVALID_METADATA = 8;
    private static final int EXTRANEOUS_SCRIPT_WITNESSES = 9;
    private static final int MISSING_REDEEMERS = 10;
    private static final int MISSING_REQUIRED_DATUMS = 11;
    private static final int NOT_ALLOWED_SUPPLEMENTAL_DATUMS = 12;
    private static final int PP_VIEW_HASHES_DONT_MATCH = 13;
    private static final int UNSPENDABLE_UTXO_NO_DATUM_HASH = 14;
    private static final int EXTRA_REDEEMERS = 15;
    private static final int MALFORMED_SCRIPT_WITNESSES = 16;
    private static final int MALFORMED_REFERENCE_SCRIPTS = 17;
    private static final int SCRIPT_INTEGRITY_HASH_MISMATCH = 18;

    /** Tags of {@code ConwayUtxoPredFailure}. */
    private static final int UTXOS_FAILURE = 0;
    private static final int BAD_INPUTS = 1;
    private static final int OUTSIDE_VALIDITY_INTERVAL = 2;
    private static final int MAX_TX_SIZE = 3;
    private static final int INPUT_SET_EMPTY = 4;
    private static final int FEE_TOO_SMALL = 5;
    private static final int VALUE_NOT_CONSERVED = 6;
    private static final int WRONG_NETWORK = 7;
    private static final int WRONG_NETWORK_WITHDRAWAL = 8;
    private static final int OUTPUT_BOOT_ADDR_ATTRS_TOO_BIG = 10;
    private static final int OUTPUT_TOO_BIG = 11;
    private static final int INSUFFICIENT_COLLATERAL = 12;
    private static final int SCRIPTS_NOT_PAID = 13;
    private static final int EX_UNITS_TOO_BIG = 14;
    private static final int COLLATERAL_CONTAINS_NON_ADA = 15;
    private static final int WRONG_NETWORK_IN_TX_BODY = 16;
    private static final int TOO_MANY_COLLATERAL_INPUTS = 18;
    private static final int NO_COLLATERAL_INPUTS = 19;
    private static final int INCORRECT_TOTAL_COLLATERAL_FIELD = 20;
    private static final int BABBAGE_OUTPUT_TOO_SMALL = 21;
    private static final int BABBAGE_NON_DISJOINT_REF_INPUTS = 22;

    /** The tag of {@code ConwayUtxosPredFailure}'s {@code ValidationTagMismatch}, and those of its description. */
    private static final int VALIDATION_TAG_MISMATCH = 0;
    private static final int PASSED_UNEXPECTEDLY = 0;
    private static final int FAILED_UNEXPECTEDLY = 1;
    private static final int PLUTUS_FAILURE = 1;

    private ApplyTxErrorEncoder() {
    }

    /**
     * @param failures at least one failure, in the order to report them; one without an encoding is left out when
     *                 another has one
     * @return the Conway {@code ApplyTxError}
     */
    public static byte[] encode(List<LedgerFailure> failures) {
        if (failures.isEmpty()) {
            throw new IllegalArgumentException("an ApplyTxError needs at least one failure");
        }
        List<LedgerFailure> typed = failures.stream().filter(ApplyTxErrorEncoder::hasEncoding).toList();
        LedgerCborWriter out = new LedgerCborWriter();
        if (typed.isEmpty()) {
            return list(out, failures, failure -> mempoolFailure(out, failure.toValidationError().message()))
                    .toByteArray();
        }
        return list(out, typed, failure -> failure(out, failure.payload())).toByteArray();
    }

    private static boolean hasEncoding(LedgerFailure failure) {
        return switch (failure.payload()) {
            case null -> false;
            case PredicatePayload.MissingRedeemers(var missing) ->
                    missing.stream().noneMatch(redeemer -> redeemer.purpose() instanceof PurposeItem.Untyped);
            default -> true;
        };
    }

    /** @return the Conway {@code ApplyTxError} of one {@code ConwayMempoolFailure} with {@code text} */
    public static byte[] mempoolFailure(String text) {
        LedgerCborWriter out = new LedgerCborWriter().list(1);
        mempoolFailure(out, text);
        return out.listEnd(1).toByteArray();
    }

    private static void failure(LedgerCborWriter out, PredicatePayload payload) {
        switch (payload) {
            case PredicatePayload.MempoolFailure(String text) -> mempoolFailure(out, text);

            case PredicatePayload.InvalidWitnesses(var vkeys) ->
                    list(utxow(out, INVALID_WITNESSES, 1), vkeys, key -> hex(out, key));
            case PredicatePayload.MissingVKeyWitnesses(var keyHashes) ->
                    hashes(utxow(out, MISSING_VKEY_WITNESSES, 1), keyHashes);
            case PredicatePayload.ScriptWitnesses(var fault, var scriptHashes) ->
                    hashes(utxow(out, tag(fault), 1), scriptHashes);
            case PredicatePayload.MissingTxBodyMetadataHash(String hash) ->
                    hex(utxow(out, MISSING_TX_BODY_METADATA_HASH, 1), hash);
            case PredicatePayload.MissingTxMetadata(String hash) -> hex(utxow(out, MISSING_TX_METADATA, 1), hash);
            case PredicatePayload.ConflictingMetadataHash(String supplied, String expected) ->
                    hex(hex(utxow(out, CONFLICTING_METADATA_HASH, 2), supplied), expected);
            case PredicatePayload.InvalidMetadata ignored -> utxow(out, INVALID_METADATA, 0);
            case PredicatePayload.MissingRedeemers(var missing) ->
                    list(utxow(out, MISSING_REDEEMERS, 1), missing, redeemer -> {
                        purpose(out.array(2), redeemer.purpose());
                        hex(out, redeemer.scriptHash());
                    });
            case PredicatePayload.ExtraRedeemers(var extra) -> list(utxow(out, EXTRA_REDEEMERS, 1), extra,
                    redeemer -> out.array(2).unsigned(redeemer.tag()).unsigned(redeemer.index()));
            case PredicatePayload.MissingRequiredDatums(var missing, var provided) ->
                    hashes(hashes(utxow(out, MISSING_REQUIRED_DATUMS, 2), missing), provided);
            case PredicatePayload.NotAllowedSupplementalDatums(var notAllowed, var allowed) ->
                    hashes(hashes(utxow(out, NOT_ALLOWED_SUPPLEMENTAL_DATUMS, 2), notAllowed), allowed);
            case PredicatePayload.UnspendableUtxoNoDatumHash(var inputs) ->
                    set(utxow(out, UNSPENDABLE_UTXO_NO_DATUM_HASH, 1), inputs, input -> txIn(out, input));
            case PredicatePayload.PpViewHashesDontMatch(String supplied, String expected) ->
                    maybeHex(maybeHex(utxow(out, PP_VIEW_HASHES_DONT_MATCH, 2), supplied), expected);
            // unlike the other mismatches, its own array (To, not ToGroup)
            case PredicatePayload.ScriptIntegrityHashMismatch(String supplied, String expected, String preimage) ->
                    maybeHex(maybeHex(maybeHex(utxow(out, SCRIPT_INTEGRITY_HASH_MISMATCH, 2).array(2), supplied),
                            expected), preimage);

            case PredicatePayload.BadInputs(var inputs) ->
                    set(utxo(out, BAD_INPUTS, 1), inputs, input -> txIn(out, input));
            case PredicatePayload.OutsideValidityInterval(BigInteger before, BigInteger hereafter, long slot) -> {
                utxo(out, OUTSIDE_VALIDITY_INTERVAL, 2).array(2);
                strictMaybe(out, before);
                strictMaybe(out, hereafter);
                out.unsigned(slot);
            }
            case PredicatePayload.MaxTxSize(BigInteger supplied, BigInteger expected) ->
                    utxo(out, MAX_TX_SIZE, 2).integer(supplied).integer(expected);
            case PredicatePayload.InputSetEmpty() -> utxo(out, INPUT_SET_EMPTY, 0);
            case PredicatePayload.FeeTooSmall(BigInteger supplied, BigInteger expected) ->
                    utxo(out, FEE_TOO_SMALL, 2).integer(expected).integer(supplied);
            case PredicatePayload.ValueNotConserved(var consumed, var produced) ->
                    utxo(out, VALUE_NOT_CONSERVED, 2).value(consumed).value(produced);
            case PredicatePayload.WrongNetwork(int expected, var addresses) ->
                    set(utxo(out, WRONG_NETWORK, 2).unsigned(expected), addresses, address -> hex(out, address));
            case PredicatePayload.WrongNetworkWithdrawal(int expected, var accounts) ->
                    set(utxo(out, WRONG_NETWORK_WITHDRAWAL, 2).unsigned(expected), accounts,
                            account -> hex(out, account));
            case PredicatePayload.WrongNetworkInTxBody(int supplied, int expected) ->
                    utxo(out, WRONG_NETWORK_IN_TX_BODY, 2).unsigned(expected).unsigned(supplied);
            case PredicatePayload.OutputTooSmall(var outputs) ->
                    list(utxo(out, BABBAGE_OUTPUT_TOO_SMALL, 1), outputs, small ->
                            out.array(2).raw(TxOutEncoder.encode(small.output())).integer(small.minimum()));
            case PredicatePayload.OutputTooBig(var outputs) -> list(utxo(out, OUTPUT_TOO_BIG, 1), outputs, big ->
                    out.array(3).unsigned(big.size()).integer(big.maximum()).raw(TxOutEncoder.encode(big.output())));
            case PredicatePayload.OutputBootAddrAttrsTooBig(var outputs) ->
                    list(utxo(out, OUTPUT_BOOT_ADDR_ATTRS_TOO_BIG, 1), outputs,
                            output -> out.raw(TxOutEncoder.encode(output)));
            case PredicatePayload.InsufficientCollateral(BigInteger balance, BigInteger required) ->
                    utxo(out, INSUFFICIENT_COLLATERAL, 2).integer(balance).integer(required);
            case PredicatePayload.ScriptsNotPaid(var inputs) -> {
                utxo(out, SCRIPTS_NOT_PAID, 1).variableMap(inputs.size());
                inputs.forEach((input, entry) -> txIn(out, input).raw(TxOutEncoder.encode(entry)));
                out.mapEnd(inputs.size());
            }
            case PredicatePayload.ExUnitsTooBig(var mem, var steps, var maxMem, var maxSteps) ->
                    utxo(out, EX_UNITS_TOO_BIG, 2).array(2).integer(maxMem).integer(maxSteps)
                            .array(2).integer(mem).integer(steps);
            case PredicatePayload.CollateralContainsNonAda(var value) ->
                    utxo(out, COLLATERAL_CONTAINS_NON_ADA, 1).value(value);
            case PredicatePayload.TooManyCollateralInputs(BigInteger supplied, BigInteger expected) ->
                    utxo(out, TOO_MANY_COLLATERAL_INPUTS, 2).integer(expected).integer(supplied);
            case PredicatePayload.NoCollateralInputs() -> utxo(out, NO_COLLATERAL_INPUTS, 0);
            case PredicatePayload.IncorrectTotalCollateralField(BigInteger balance, BigInteger declared) ->
                    utxo(out, INCORRECT_TOTAL_COLLATERAL_FIELD, 2).integer(balance).integer(declared);
            case PredicatePayload.NonDisjointRefInputs(var common) ->
                    list(utxo(out, BABBAGE_NON_DISJOINT_REF_INPUTS, 1), common, input -> txIn(out, input));

            case PredicatePayload.ValidationTagMismatch(boolean declaredValid, var failures) -> {
                utxo(out, UTXOS_FAILURE, 1).array(3).unsigned(VALIDATION_TAG_MISMATCH).bool(declaredValid);
                if (declaredValid) {
                    // PlutusFailure's second field, the evaluation context to replay, is empty here
                    list(out.array(2).unsigned(FAILED_UNEXPECTEDLY), failures,
                            text -> out.array(3).unsigned(PLUTUS_FAILURE).text(text).bytes(new byte[0]));
                } else {
                    out.array(1).unsigned(PASSED_UNEXPECTEDLY);
                }
            }
        }
    }

    private static int tag(PredicatePayload.ScriptFault fault) {
        return switch (fault) {
            case MISSING -> MISSING_SCRIPT_WITNESSES;
            case NOT_VALIDATING -> SCRIPT_WITNESS_NOT_VALIDATING;
            case EXTRANEOUS -> EXTRANEOUS_SCRIPT_WITNESSES;
            case MALFORMED_WITNESS -> MALFORMED_SCRIPT_WITNESSES;
            case MALFORMED_REFERENCE -> MALFORMED_REFERENCE_SCRIPTS;
        };
    }

    /** Opens {@code ConwayUtxowFailure [tag, fields...]}, ready for its {@code fields} values. */
    private static LedgerCborWriter utxow(LedgerCborWriter out, int tag, int fields) {
        return out.array(2).unsigned(UTXOW_FAILURE).array(1 + fields).unsigned(tag);
    }

    /** Opens {@code ConwayUtxowFailure (UtxoFailure [tag, fields...])}, ready for its {@code fields} values. */
    private static LedgerCborWriter utxo(LedgerCborWriter out, int tag, int fields) {
        return utxow(out, UTXO_FAILURE, 1).array(1 + fields).unsigned(tag);
    }

    private static void mempoolFailure(LedgerCborWriter out, String text) {
        out.array(2).unsigned(MEMPOOL_FAILURE).text(text);
    }

    /** {@code ConwayPlutusPurpose AsItem}: {@code [tag, item]} (Conway/Scripts.hs:269-278). */
    private static void purpose(LedgerCborWriter out, PurposeItem purpose) {
        out.array(2).unsigned(purpose.tag());
        switch (purpose) {
            case PurposeItem.Spending(TxInRef input) -> txIn(out, input);
            case PurposeItem.Minting(String policyId) -> hex(out, policyId);
            case PurposeItem.Rewarding(String account) -> hex(out, account);
            case PurposeItem.Voting(RawVoter voter) -> out.array(2).unsigned(voter.tag()).bytes(voter.hash());
            case PurposeItem.Untyped untyped ->
                    throw new IllegalArgumentException("no encoding for the purpose " + untyped);
        }
    }

    private static <T> LedgerCborWriter list(LedgerCborWriter out, Collection<T> items, Consumer<T> item) {
        out.list(items.size());
        items.forEach(item);
        return out.listEnd(items.size());
    }

    private static <T> LedgerCborWriter set(LedgerCborWriter out, Collection<T> items, Consumer<T> item) {
        out.set(items.size());
        items.forEach(item);
        return out.listEnd(items.size());
    }

    private static LedgerCborWriter hashes(LedgerCborWriter out, Collection<String> hashes) {
        return set(out, hashes, hash -> hex(out, hash));
    }

    private static LedgerCborWriter txIn(LedgerCborWriter out, TxInRef input) {
        return hex(out.array(2), input.txIdHex()).unsigned(input.index());
    }

    private static LedgerCborWriter hex(LedgerCborWriter out, String hex) {
        return out.bytes(HexUtil.decodeHexString(hex));
    }

    /** {@code StrictMaybe} of bytes, null when absent. */
    private static LedgerCborWriter maybeHex(LedgerCborWriter out, String hex) {
        return hex == null ? out.array(0) : hex(out.array(1), hex);
    }

    /**
     * {@code StrictMaybe SlotNo}: {@code []} or {@code [slot]}
     * (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:324-327).
     */
    private static void strictMaybe(LedgerCborWriter out, BigInteger slot) {
        if (slot == null) {
            out.array(0);
        } else {
            out.array(1).integer(slot);
        }
    }
}
