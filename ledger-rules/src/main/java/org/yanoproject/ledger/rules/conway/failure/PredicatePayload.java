package org.yanoproject.ledger.rules.conway.failure;

import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.RawOutput;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The fields of a Conway predicate failure, typed, for the constructors a local client decodes from an
 * {@code ApplyTxError}: what the check compared, in the Haskell constructor's terms. {@link #detail()} is the
 * failure's detail rendering.
 */
public sealed interface PredicatePayload {

    /** @return the failure's detail, a rendering of these fields */
    String detail();

    /** {@code BadInputsUTxO (NonEmptySet TxIn)}: the inputs not in the UTxO, in {@code Ord TxIn} order. */
    record BadInputs(SortedSet<TxInRef> inputs) implements PredicatePayload {
        public BadInputs {
            inputs = Collections.unmodifiableSortedSet(new TreeSet<>(inputs));
        }

        @Override
        public String detail() {
            return inputs.toString();
        }
    }

    /**
     * {@code OutsideValidityIntervalUTxO ValidityInterval SlotNo}.
     *
     * @param invalidBefore    the interval's lower bound, or null when it has none
     * @param invalidHereafter the interval's upper bound, or null when it has none
     * @param slot             the current slot
     */
    record OutsideValidityInterval(BigInteger invalidBefore, BigInteger invalidHereafter, long slot)
            implements PredicatePayload {
        @Override
        public String detail() {
            return "ValidityInterval {invalidBefore = " + bound(invalidBefore) + ", invalidHereafter = "
                    + bound(invalidHereafter) + "} (SlotNo " + slot + ")";
        }

        private static String bound(BigInteger slot) {
            return slot == null ? "SNothing" : "SJust (SlotNo " + slot + ")";
        }
    }

    /** {@code MaxTxSizeUTxO (Mismatch RelLTEQ Word32)}: the transaction's size and the maximum. */
    record MaxTxSize(BigInteger supplied, BigInteger expected) implements PredicatePayload {
        public MaxTxSize {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = " + supplied + ", mismatchExpected = " + expected + "}";
        }
    }

    /** {@code FeeTooSmallUTxO (Mismatch RelGTEQ Coin)}: the transaction's fee and the minimum fee. */
    record FeeTooSmall(BigInteger supplied, BigInteger expected) implements PredicatePayload {
        public FeeTooSmall {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = Coin " + supplied + ", mismatchExpected = Coin " + expected + "}";
        }
    }

    /** {@code ValueNotConservedUTxO (Mismatch RelEQ (Value era))}: consumed is supplied, produced is expected. */
    record ValueNotConserved(LedgerValue consumed, LedgerValue produced) implements PredicatePayload {
        public ValueNotConserved {
            Objects.requireNonNull(consumed, "consumed");
            Objects.requireNonNull(produced, "produced");
        }

        @Override
        public String detail() {
            return "Mismatch {mismatchSupplied = " + consumed + ", mismatchExpected = " + produced + "}";
        }
    }

    /** {@code MissingVKeyWitnessesUTXOW (NonEmptySet (KeyHash Witness))}: the missing key hashes, lowercase hex. */
    record MissingVKeyWitnesses(SortedSet<String> keyHashes) implements PredicatePayload {
        public MissingVKeyWitnesses {
            keyHashes = Collections.unmodifiableSortedSet(new TreeSet<>(keyHashes));
        }

        @Override
        public String detail() {
            return "fromList " + keyHashes;
        }
    }

    /** {@code ConwayMempoolFailure Text}: the text, verbatim. */
    record MempoolFailure(String text) implements PredicatePayload {
        public MempoolFailure {
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String detail() {
            return text;
        }
    }

    /** {@code InvalidWitnessesUTXOW (NonEmpty (VKey Witness))}: the keys, lowercase hex, vkey then bootstrap witnesses. */
    record InvalidWitnesses(List<String> vkeys) implements PredicatePayload {
        public InvalidWitnesses {
            vkeys = List.copyOf(vkeys);
        }

        @Override
        public String detail() {
            return vkeys.stream().map(key -> "VKey " + key).toList().toString();
        }
    }

    /** Which {@code UTXOW} constructor a {@link ScriptWitnesses} is. */
    enum ScriptFault {
        /** {@code MissingScriptWitnessesUTXOW}. */
        MISSING,
        /** {@code ScriptWitnessNotValidatingUTXOW}. */
        NOT_VALIDATING,
        /** {@code ExtraneousScriptWitnessesUTXOW}. */
        EXTRANEOUS,
        /** {@code MalformedScriptWitnesses}. */
        MALFORMED_WITNESS,
        /** {@code MalformedReferenceScripts}. */
        MALFORMED_REFERENCE
    }

    /** The constructors over a {@code NonEmptySet ScriptHash}: the hashes, lowercase hex. */
    record ScriptWitnesses(ScriptFault fault, SortedSet<String> scriptHashes) implements PredicatePayload {
        public ScriptWitnesses {
            Objects.requireNonNull(fault, "fault");
            scriptHashes = sorted(scriptHashes);
        }

        @Override
        public String detail() {
            return "fromList " + scriptHashes;
        }
    }

    /** {@code MissingTxBodyMetadataHash TxAuxDataHash}: the auxiliary data's hash, which the body does not state. */
    record MissingTxBodyMetadataHash(String computedHash) implements PredicatePayload {
        public MissingTxBodyMetadataHash {
            Objects.requireNonNull(computedHash, "computedHash");
        }

        @Override
        public String detail() {
            return computedHash;
        }
    }

    /** {@code MissingTxMetadata TxAuxDataHash}: the hash the body states without auxiliary data. */
    record MissingTxMetadata(String bodyHash) implements PredicatePayload {
        public MissingTxMetadata {
            Objects.requireNonNull(bodyHash, "bodyHash");
        }

        @Override
        public String detail() {
            return bodyHash;
        }
    }

    /** {@code ConflictingMetadataHash (Mismatch RelEQ TxAuxDataHash)}: the body's hash and the computed one. */
    record ConflictingMetadataHash(String supplied, String expected) implements PredicatePayload {
        public ConflictingMetadataHash {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return mismatch(supplied, expected);
        }
    }

    /** {@code InvalidMetadata}, which has no fields; the malformed scripts are for the detail only. */
    record InvalidMetadata(List<String> malformedScripts) implements PredicatePayload {
        public InvalidMetadata {
            malformedScripts = List.copyOf(malformedScripts);
        }

        @Override
        public String detail() {
            return "malformed Plutus scripts " + malformedScripts;
        }
    }

    /** A needed Plutus script without a redeemer: {@code (PlutusPurpose AsItem, ScriptHash)}. */
    record MissingRedeemer(PurposeItem purpose, String scriptHash) {
        private static final List<String> NAMES = List.of("ConwaySpending", "ConwayMinting", "ConwayCertifying",
                "ConwayRewarding", "ConwayVoting", "ConwayProposing", "DijkstraGuarding");

        public MissingRedeemer {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(scriptHash, "scriptHash");
        }

        @Override
        public String toString() {
            return "(" + NAMES.get(purpose.tag()) + " (AsItem " + purpose + "), " + scriptHash + ")";
        }
    }

    /** {@code MissingRedeemers (NonEmpty (PlutusPurpose AsItem, ScriptHash))}. */
    record MissingRedeemers(List<MissingRedeemer> missing) implements PredicatePayload {
        public MissingRedeemers {
            missing = List.copyOf(missing);
        }

        @Override
        public String detail() {
            return missing.toString();
        }
    }

    /** A redeemer key: {@code PlutusPurpose AsIx}. */
    record RedeemerIndex(int tag, long index) {
        @Override
        public String toString() {
            return MissingRedeemer.NAMES.get(tag) + " (AsIx " + index + ")";
        }
    }

    /** {@code ExtraRedeemers (NonEmpty (PlutusPurpose AsIx))}, in the redeemer map's order. */
    record ExtraRedeemers(List<RedeemerIndex> extra) implements PredicatePayload {
        public ExtraRedeemers {
            extra = List.copyOf(extra);
        }

        @Override
        public String detail() {
            return extra.toString();
        }
    }

    /** {@code MissingRequiredDatums (NonEmptySet DataHash) (Set DataHash)}: the missing and the witnessed hashes. */
    record MissingRequiredDatums(SortedSet<String> missing, SortedSet<String> provided) implements PredicatePayload {
        public MissingRequiredDatums {
            missing = sorted(missing);
            provided = sorted(provided);
        }

        @Override
        public String detail() {
            return "fromList " + missing + " fromList " + provided;
        }
    }

    /** {@code NotAllowedSupplementalDatums (NonEmptySet DataHash) (Set DataHash)}: not allowed, then allowed. */
    record NotAllowedSupplementalDatums(SortedSet<String> notAllowed, SortedSet<String> allowed)
            implements PredicatePayload {
        public NotAllowedSupplementalDatums {
            notAllowed = sorted(notAllowed);
            allowed = sorted(allowed);
        }

        @Override
        public String detail() {
            return "fromList " + notAllowed + " fromList " + allowed;
        }
    }

    /** {@code UnspendableUTxONoDatumHash (NonEmptySet TxIn)}. */
    record UnspendableUtxoNoDatumHash(SortedSet<TxInRef> inputs) implements PredicatePayload {
        public UnspendableUtxoNoDatumHash {
            inputs = sorted(inputs);
        }

        @Override
        public String detail() {
            return "fromList " + inputs;
        }
    }

    /** {@code PPViewHashesDontMatch (Mismatch RelEQ (StrictMaybe ScriptIntegrityHash))}; an absent hash is null. */
    record PpViewHashesDontMatch(String supplied, String expected) implements PredicatePayload {
        @Override
        public String detail() {
            return mismatch(maybe(supplied), maybe(expected));
        }
    }

    /**
     * {@code ScriptIntegrityHashMismatch (Mismatch RelEQ (StrictMaybe ScriptIntegrityHash)) (StrictMaybe ByteString)};
     * what is absent is null.
     *
     * @param preimage what {@code expected} is the hash of
     */
    record ScriptIntegrityHashMismatch(String supplied, String expected, String preimage) implements PredicatePayload {
        @Override
        public String detail() {
            return mismatch(maybe(supplied), maybe(expected)) + " " + maybe(preimage);
        }
    }

    /** {@code InputSetEmptyUTxO}. */
    record InputSetEmpty() implements PredicatePayload {
        @Override
        public String detail() {
            return "";
        }
    }

    /** {@code BabbageNonDisjointRefInputs (NonEmpty TxIn)}. */
    record NonDisjointRefInputs(SortedSet<TxInRef> common) implements PredicatePayload {
        public NonDisjointRefInputs {
            common = sorted(common);
        }

        @Override
        public String detail() {
            return common.toString();
        }
    }

    /**
     * {@code WrongNetwork Network (NonEmptySet Addr)}.
     *
     * @param expected  the ledger's network id, 0 or 1
     * @param addresses the addresses' bytes, lowercase hex, in {@code Ord Addr} order
     */
    record WrongNetwork(int expected, List<String> addresses) implements PredicatePayload {
        public WrongNetwork {
            addresses = List.copyOf(addresses);
        }

        @Override
        public String detail() {
            return network(expected) + " " + addresses;
        }
    }

    /**
     * {@code WrongNetworkWithdrawal Network (NonEmptySet AccountAddress)}.
     *
     * @param expected the ledger's network id, 0 or 1
     * @param accounts the reward accounts' bytes, lowercase hex, in {@code Ord AccountAddress} order
     */
    record WrongNetworkWithdrawal(int expected, List<String> accounts) implements PredicatePayload {
        public WrongNetworkWithdrawal {
            accounts = List.copyOf(accounts);
        }

        @Override
        public String detail() {
            return network(expected) + " " + accounts;
        }
    }

    /** {@code WrongNetworkInTxBody (Mismatch RelEQ Network)}: the body's network id and the ledger's. */
    record WrongNetworkInTxBody(int supplied, int expected) implements PredicatePayload {
        @Override
        public String detail() {
            return mismatch(network(supplied), network(expected));
        }
    }

    /** An output below its minimum: {@code (TxOut, Coin)}. */
    record TooSmall(RawOutput output, BigInteger minimum) {
        public TooSmall {
            Objects.requireNonNull(output, "output");
            Objects.requireNonNull(minimum, "minimum");
        }
    }

    /** {@code BabbageOutputTooSmallUTxO (NonEmpty (TxOut, Coin))}. */
    record OutputTooSmall(List<TooSmall> outputs) implements PredicatePayload {
        public OutputTooSmall {
            outputs = List.copyOf(outputs);
        }

        @Override
        public String detail() {
            return outputs.stream().map(o -> describe(o.output()) + " needs " + o.minimum())
                    .collect(Collectors.joining("; "));
        }
    }

    /** An output whose value is too big: {@code (Integer, Integer, TxOut)}. */
    record TooBig(int size, BigInteger maximum, RawOutput output) {
        public TooBig {
            Objects.requireNonNull(maximum, "maximum");
            Objects.requireNonNull(output, "output");
        }
    }

    /** {@code OutputTooBigUTxO (NonEmpty (Integer, Integer, TxOut))}. */
    record OutputTooBig(List<TooBig> outputs) implements PredicatePayload {
        public OutputTooBig {
            outputs = List.copyOf(outputs);
        }

        @Override
        public String detail() {
            return outputs.stream().map(o -> "(" + o.size() + ", " + o.maximum() + ", " + describe(o.output()) + ")")
                    .collect(Collectors.joining("; "));
        }
    }

    /** {@code OutputBootAddrAttrsTooBig (NonEmpty TxOut)}. */
    record OutputBootAddrAttrsTooBig(List<RawOutput> outputs) implements PredicatePayload {
        public OutputBootAddrAttrsTooBig {
            outputs = List.copyOf(outputs);
        }

        @Override
        public String detail() {
            return outputs.stream().map(PredicatePayload::describe).collect(Collectors.joining("; "));
        }
    }

    /** {@code ScriptsNotPaidUTxO (NonEmptyMap TxIn TxOut)}: the collateral inputs locked by a script. */
    record ScriptsNotPaid(SortedMap<TxInRef, UtxoEntry> inputs) implements PredicatePayload {
        public ScriptsNotPaid {
            inputs = Collections.unmodifiableSortedMap(new TreeMap<>(inputs));
        }

        @Override
        public String detail() {
            return inputs.keySet().toString();
        }
    }

    /** {@code CollateralContainsNonADA Value}. */
    record CollateralContainsNonAda(LedgerValue value) implements PredicatePayload {
        public CollateralContainsNonAda {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public String detail() {
            return value.toString();
        }
    }

    /** {@code InsufficientCollateral DeltaCoin Coin}: the collateral's balance and the collateral the fee requires. */
    record InsufficientCollateral(BigInteger balance, BigInteger required) implements PredicatePayload {
        public InsufficientCollateral {
            Objects.requireNonNull(balance, "balance");
            Objects.requireNonNull(required, "required");
        }

        @Override
        public String detail() {
            return "DeltaCoin " + balance + ", Coin " + required;
        }
    }

    /** {@code IncorrectTotalCollateralField DeltaCoin Coin}: the collateral's balance and the declared total. */
    record IncorrectTotalCollateralField(BigInteger balance, BigInteger declared) implements PredicatePayload {
        public IncorrectTotalCollateralField {
            Objects.requireNonNull(balance, "balance");
            Objects.requireNonNull(declared, "declared");
        }

        @Override
        public String detail() {
            return "DeltaCoin " + balance + ", Coin " + declared;
        }
    }

    /** {@code NoCollateralInputs}. */
    record NoCollateralInputs() implements PredicatePayload {
        @Override
        public String detail() {
            return "";
        }
    }

    /** {@code TooManyCollateralInputs (Mismatch RelLTEQ Word16)}: the number of collateral inputs and the maximum. */
    record TooManyCollateralInputs(BigInteger supplied, BigInteger expected) implements PredicatePayload {
        public TooManyCollateralInputs {
            Objects.requireNonNull(supplied, "supplied");
            Objects.requireNonNull(expected, "expected");
        }

        @Override
        public String detail() {
            return mismatch(supplied.toString(), expected.toString());
        }
    }

    /** {@code ExUnitsTooBigUTxO (Mismatch RelLTEQ ExUnits)}: the redeemers' total units and the maximum. */
    record ExUnitsTooBig(BigInteger mem, BigInteger steps, BigInteger maxMem, BigInteger maxSteps)
            implements PredicatePayload {
        public ExUnitsTooBig {
            Objects.requireNonNull(mem, "mem");
            Objects.requireNonNull(steps, "steps");
            Objects.requireNonNull(maxMem, "maxMem");
            Objects.requireNonNull(maxSteps, "maxSteps");
        }

        @Override
        public String detail() {
            return mismatch("ExUnits " + mem + " " + steps, "ExUnits " + maxMem + " " + maxSteps);
        }
    }

    /**
     * {@code ValidationTagMismatch IsValid TagMismatchDescription}: {@code FailedUnexpectedly} for a transaction
     * declared valid, {@code PassedUnexpectedly} for one declared invalid.
     *
     * @param declaredValid the transaction's {@code is_valid}
     * @param failures      why the scripts failed, when it is declared valid. The texts are the phase-2 evaluator's own;
     *                      cardano-node's differ.
     */
    record ValidationTagMismatch(boolean declaredValid, List<String> failures) implements PredicatePayload {
        public ValidationTagMismatch {
            failures = List.copyOf(failures);
        }

        @Override
        public String detail() {
            return declaredValid ? "IsValid True, FailedUnexpectedly " + failures
                    : "IsValid False, PassedUnexpectedly";
        }
    }

    private static <T extends Comparable<T>> SortedSet<T> sorted(SortedSet<T> items) {
        return Collections.unmodifiableSortedSet(new TreeSet<>(items));
    }

    private static String mismatch(String supplied, String expected) {
        return "Mismatch {mismatchSupplied = " + supplied + ", mismatchExpected = " + expected + "}";
    }

    private static String maybe(String hex) {
        return hex == null ? "SNothing" : "SJust " + hex;
    }

    private static String network(int id) {
        return id == 1 ? "Mainnet" : "Testnet";
    }

    private static String describe(RawOutput out) {
        return (out.collateralReturn() ? "collateral return" : "output " + out.index()) + " "
                + HexUtil.encodeHexString(out.address()) + " " + out.value();
    }
}
