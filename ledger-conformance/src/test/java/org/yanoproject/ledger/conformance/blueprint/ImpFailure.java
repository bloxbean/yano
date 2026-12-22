package org.yanoproject.ledger.conformance.blueprint;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.fixtures.blueprint.CborReader;
import org.yanoproject.ledger.rules.fixtures.blueprint.NewEpochStateDecoder;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Compare W49 Show output and Java diagnostics using the fields available on both sides.
 * Unknown constructors require review when the corpus changes. */
final class ImpFailure {
    private ImpFailure() {}

    private static final Pattern BLS = Pattern.compile("pool:[0-9a-f]{56} BLS [0-9a-f]{384} proof [0-9a-f]{192}");
    private static final Pattern PURPOSE = Pattern.compile("(?:Dijkstra|Conway)(Spending|Guarding|Minting|Certifying|Rewarding|Voting|Proposing)");
    private static final Pattern INDEX = Pattern.compile("(?:unAsIx = |AsIx )([0-9]+)");
    private static final Pattern SIZE = Pattern.compile("[(]([0-9]+),([0-9]+)[,)]");
    private static final Pattern HASH28 = Pattern.compile("[0-9a-f]{56}");
    private static final Pattern ACTION = Pattern.compile("NoConfidence|NewConstitution|ParameterChange|UpdateCommittee|HardForkInitiation");
    private static final Pattern VOTER = Pattern.compile("CommitteeVoter|DRepVoter|StakePoolVoter");
    private static final Pattern PARAM = Pattern.compile("dpp([A-Za-z0-9]+) = SJust");
    private static final Pattern AMOUNT = Pattern.compile("-?[0-9]+");
    private static final Pattern HASH = Pattern.compile("(?<![0-9a-f])(?:[0-9a-f]{64}|[0-9a-f]{56})(?![0-9a-f])");
    private static final Pattern ADDRESS = Pattern.compile("aaNetworkId = (Mainnet|Testnet).*?(KeyHashObj|ScriptHashObj).*?([a-f0-9]{56})"
            + "|([ef][01][a-f0-9]{56})");
    private static final Pattern INPUT = Pattern.compile("([0-9a-f]{64})(?:#|.*?un(?:TxIx|GovActionIx) = )([0-9]+)");
    private static final Pattern SLOT = Pattern.compile("SNothing|absent|[0-9]+");
    private static final Pattern NETWORK = Pattern.compile("Mainnet|Testnet");
    private static final Pattern COIN = Pattern.compile("Coin (-?[0-9]+)");
    private static final Pattern OUTPUT_ADDRESS = Pattern.compile(
            "Addr (Testnet|Mainnet) [(](KeyHashObj|ScriptHashObj).*?([0-9a-f]{56})"
                    + "|(?<![0-9a-f])([0-7])([01])([0-9a-f]{56})[0-9a-f]* (?=MaryValue|Coin)");
    private static final Pattern POLICY = Pattern.compile(
            "policyID = ScriptHash \"([0-9a-f]{56})\"},fromList \\[([^]]+)]|([0-9a-f]{56})=\\{([^}]+)}");
    private static final Pattern ASSET = Pattern.compile(
            "[(]\"([0-9a-f]{0,64})\",(-?[0-9]+)[)]|([0-9a-f]{0,64})=(-?[0-9]+)");
    private static final Pattern COLLECTION_REASON = Pattern.compile(
            "NoRedeemer|UnsupportedScriptInSubTx PlutusV[123]|RedeemerPointerPointsToNothing"
                    + "|ScriptHashNotFoundForPurpose|ReferenceInputsNotDisjointFromInputs"
                    + "|NoCostModel PlutusV[1234]|ByronTxOutInContext|InlineDatumsNotSupported|CertificateNotSupported"
                    + "|CurrentTreasuryFieldNotSupported|VotingProceduresFieldNotSupported"
                    + "|ProposalProceduresFieldNotSupported|TreasuryDonationFieldNotSupported");
    static String observed(LedgerFailure failure) {
        String name = failure.qualifiedName();
        if (name.equals("ENGINE.EraNotSupported") || name.equals("ENGINE.DecodingFailure"))
            return name + " " + failure.detail();
        return withDetail(name, failure.detail());
    }

    private static List<String> inputs(String detail) {
        return INPUT.matcher(detail).results().map(m -> m.group(1) + "#" + m.group(2)).sorted().toList();
    }

    private static List<String> hashes(String detail) {
        return HASH.matcher(detail).results().map(m -> m.group()).sorted().toList();
    }

    private static String fields(String name, String detail, Pattern pattern, int expected) {
        var fields = pattern.matcher(detail).results().map(m -> m.group().replace("SNothing", "absent")).toList();
        if (fields.size() != expected) throw new IllegalArgumentException("Unexpected " + name + " " + detail);
        return name + " " + fields;
    }

    // Keep policy, name and quantity together, including the empty asset name.
    private static List<String> assets(String detail) {
        var result = new ArrayList<String>();
        var policies = POLICY.matcher(detail);
        while (policies.find()) {
            boolean haskell = policies.group(1) != null;
            String policy = policies.group(haskell ? 1 : 3);
            var tokens = ASSET.matcher(policies.group(haskell ? 2 : 4));
            int count = result.size();
            while (tokens.find()) {
                result.add(policy + "." + tokens.group(haskell ? 1 : 3) + "=" + tokens.group(haskell ? 2 : 4));
            }
            if (result.size() == count) throw new IllegalArgumentException("Unknown asset " + policies.group());
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Missing multi-asset payload " + detail);
        return result;
    }

    private static List<String> payments(String detail, int count) {
        var addresses = OUTPUT_ADDRESS.matcher(detail).results().map(m -> {
            if (m.group(1) != null) return (m.group(1).equals("Mainnet") ? "1" : "0")
                    + (m.group(2).equals("KeyHashObj") ? "key" : "script") + m.group(3);
            return m.group(5) + (Integer.parseInt(m.group(4)) % 2 == 0 ? "key" : "script") + m.group(6);
        }).toList();
        if (addresses.size() != count) throw new IllegalArgumentException("Unexpected output count " + detail);
        return addresses;
    }

    private static String withDetail(String name, String detail) {
        var kind = name.substring(name.indexOf('.') + 1);
        if (kind.startsWith("Sub")) kind = kind.substring(3);
        if (name.startsWith("ENTITIES.") || name.startsWith("SUBENTITIES.")
                || kind.equals("ProposalReturnAccountDoesNotExist") || kind.equals("ProposalProcedureNetworkIdMismatch")
                || kind.equals("ZeroTreasuryWithdrawals") || kind.equals("TreasuryWithdrawalReturnAccountsDoNotExist") || kind.equals("TreasuryWithdrawalsNetworkIdMismatch")) {
            var matches = ADDRESS.matcher(detail).results().toList();
            var accounts = new TreeMap<String, List<String>>();
            for (int i = 0; i < matches.size(); i++) {
                var m = matches.get(i);
                var address = m.group(4) != null ? m.group(4)
                        : (m.group(2).equals("KeyHashObj") ? "e" : "f")
                        + (m.group(1).equals("Mainnet") ? "1" : "0") + m.group(3);
                int end = i + 1 < matches.size() ? matches.get(i + 1).start() : detail.length();
                var coins = COIN.matcher(detail.substring(m.end(), end).replace("-> ", "Coin ")).results().map(c -> c.group(1)).toList();
                if (accounts.put(address, coins) != null) throw new IllegalArgumentException("Duplicate " + address);
            }
            if (accounts.isEmpty() && !kind.equals("ZeroTreasuryWithdrawals")) throw new IllegalArgumentException("Missing account " + detail);
            return name + " " + accounts;
        }
        switch (kind) {
            case "ExtraRedeemers", "MissingRedeemers" -> {
                var purposes = PURPOSE.matcher(detail).results().map(m -> m.group(1)).toList();
                if (purposes.isEmpty()) throw new IllegalArgumentException("Unknown purpose " + detail);
                if (kind.equals("ExtraRedeemers")) {
                    var indices = INDEX.matcher(detail).results().map(m -> m.group(1)).toList();
                    if (indices.size() != purposes.size()) throw new IllegalArgumentException("Missing index " + detail);
                    return name + " " + purposes + " " + indices;
                }
                return name + " " + purposes + " " + inputs(detail) + " " + hashes(detail);
            }
            case "WrongNetworkPOOL" -> { return fields(name, detail, NETWORK, 2) + " " + hashes(detail); }
            case "PoolMedataHashTooBig", "ExpirationEpochTooSmall" -> {
                return fields(name, HASH.matcher(detail).replaceAll(""), AMOUNT, 1) + " " + hashes(detail);
            }
            case "MalformedProposal" -> {
                if (detail.startsWith("Malformed parameter keys")) return fields(name, detail, AMOUNT, 1);
                if (!detail.contains("DijkstraPParams")) throw new IllegalArgumentException("Unexpected proposal " + detail);
                var keys = PARAM.matcher(detail).results().map(m -> switch (m.group(1)) {
                    case "MaxBBSize" -> 2;
                    case "MaxTxSize" -> 3;
                    case "MaxBHSize" -> 4;
                    case "PoolDeposit" -> 6;
                    case "MaxValSize" -> 22;
                    case "CollateralPercentage" -> 23;
                    case "CommitteeMaxTermLength" -> 28;
                    case "GovActionLifetime" -> 29;
                    case "GovActionDeposit" -> 30;
                    case "DRepDeposit" -> 31;
                    case "MaxPledgeLeverage" -> 38;
                    default -> throw new IllegalArgumentException("Review changed parameter " + m.group(1));
                }).toList();
                return name + " " + (keys.isEmpty() ? List.of(-1) : keys);
            }
            case "InvalidPrevGovActionId" -> { return fields(name, detail, ACTION, 1) + " " + inputs(detail); }
            case "ProposalCantFollow" -> {
                return fields(name, detail.substring(detail.indexOf("Mismatch")), AMOUNT, 4) + " " + inputs(detail);
            }
            case "DisallowedVoters", "VotingOnExpiredGovAction" -> {
                return fields(name, detail, VOTER, 1) + " " + inputs(detail) + " " + hashes(detail);
            }
            case "InvalidGuardrailsScriptHash" -> { return fields(name, detail, HASH, 2); }
            case "CollateralContainsNonADA" -> { return fields(name, detail, COIN, 1) + " " + assets(detail); }
            case "BabbageOutputTooSmallUTxO" -> {
                var amounts = COIN.matcher(detail).results().map(m -> m.group(1)).toList();
                if (amounts.isEmpty() || amounts.size() % 2 != 0) throw new IllegalArgumentException("Missing minimum " + detail);
                return name + " " + amounts + " " + payments(detail, amounts.size() / 2);
            }
            case "OutputTooBigUTxO" -> {
                var outputs = SIZE.matcher(detail).results().toList();
                var sizes = outputs.stream().map(m -> m.group(1) + "/" + m.group(2)).toList();
                if (sizes.isEmpty()) throw new IllegalArgumentException("Missing value sizes " + detail);
                var tokens = new ArrayList<List<String>>();
                for (int i = 0; i < outputs.size(); i++) {
                    int end = i + 1 < outputs.size() ? outputs.get(i + 1).start() : detail.length();
                    tokens.add(assets(detail.substring(outputs.get(i).end(), end)));
                }
                return fields(name, detail, COIN, sizes.size()) + " " + sizes + " " + payments(detail, sizes.size())
                        + " " + tokens;
            }
            case "OutputBootAddrAttrsTooBig", "WrongNetwork", "PtrPresentInCollateralReturn" -> {
                var addresses = HASH28.matcher(detail).results().map(m -> m.group()).sorted().toList();
                if (addresses.isEmpty()) throw new IllegalArgumentException("Missing output address " + detail);
                return name + " " + addresses;
            }
            case "DijkstraTreasuryValueMismatch", "TreasuryValueMismatch", "DijkstraTxRefScriptsSizeTooBig",
                 "DepositIncorrectDELEG", "RefundIncorrectDELEG", "ProposalDepositIncorrect", "DijkstraDRepIncorrectDeposit",
                 "DijkstraDRepIncorrectRefund", "FeeTooSmallUTxO", "InsufficientCollateral", "IncorrectTotalCollateralField",
                 "TooManyCollateralInputs", "MaxTxSizeUTxO" -> { return fields(name, detail, AMOUNT, 2); }
            case "StakeKeyHasNonZeroAccountBalanceDELEG" -> { return fields(name, detail, AMOUNT, 1); }
            case "StakePoolRetirementWrongEpochPOOL", "ExUnitsTooBigUTxO" -> { return fields(name, detail, AMOUNT, 4); }
            case "OutsideValidityIntervalUTxO" -> { return fields(name, detail, SLOT, 3); }
            case "WrongNetworkInTxBody" -> { return fields(name, detail, NETWORK, 2); }
            case "BadInputsUTxO", "UnspendableUTxONoDatumHash", "ScriptsNotPaidUTxO", "GovActionsDoNotExist" -> {
                var inputs = inputs(detail);
                if (inputs.isEmpty()) throw new IllegalArgumentException("Missing input or action " + detail);
                return name + " " + inputs;
            }
            case "ScriptIntegrityHashMismatch" -> { return name + " " + detail; }
            case "MissingTxMetadata", "MissingTxBodyMetadataHash", "InvalidWitnessesUTXOW" -> {
                return fields(name, detail, HASH, 1);
            }
            case "ConflictingMetadataHash", "VRFKeyHashAlreadyRegistered" -> { return fields(name, detail, HASH, 2); }
            case "MissingVKeyWitnessesUTXOW", "MissingScriptWitnessesUTXOW", "ExtraneousScriptWitnessesUTXOW",
                 "ScriptWitnessNotValidatingUTXOW", "MalformedScriptWitnesses", "MalformedReferenceScripts",
                 "StakeKeyNotRegisteredDELEG",
                 "DelegateeStakePoolNotRegisteredDELEG", "DelegateeDRepNotRegisteredDELEG", "DelegAccountAlreadyRegistered",
                 "StakePoolNotRegisteredOnKeyPOOL",
                 "DijkstraDRepNotRegistered", "DijkstraDRepAlreadyRegistered", "DijkstraCommitteeIsUnknown",
                 "DijkstraCommitteeHasPreviouslyResigned", "UnelectedCommitteeVoters", "ConflictingCommitteeUpdate",
                 "VotersDoNotExist" -> {
                var hashes = hashes(detail);
                if (hashes.isEmpty()) throw new IllegalArgumentException("Missing hashes " + detail);
                return name + " " + hashes;
            }
            case "MissingRequiredGuards", "MalformedGuardDatums" -> { return name + " " + detail; }
            case "BlsKeyInvalidProofOfPossession", "BlsKeyAlreadyRegistered" -> {
                if (!BLS.matcher(detail).matches()) throw new IllegalArgumentException("Incomplete BLS failure " + name);
                return name + " " + detail;
            }
            case "MissingRequiredDatums", "NotAllowedSupplementalDatums" -> {
                int boundary = detail.indexOf(']');
                if (boundary < 0) throw new IllegalArgumentException("Missing datum set " + detail);
                var bad = HASH.matcher(detail.substring(0, boundary)).results().map(m -> m.group()).sorted().toList();
                var other = HASH.matcher(detail.substring(boundary)).results().map(m -> m.group()).sorted().toList();
                if (bad.isEmpty()) throw new IllegalArgumentException("Empty datum failure " + detail);
                return name + " " + bad + " " + other;
            }
            case "ValidationTagMismatch" -> {
                if (detail.contains("PassedUnexpectedly")) return name + " PassedUnexpectedly";
                if (detail.contains("FailedUnexpectedly")) return name + " FailedUnexpectedly";
                throw new IllegalArgumentException("Missing phase two result " + detail);
            }
        }
        if (name.equals("UTXO.ValueNotConservedUTxO") || name.equals("UTXO.ValueNotConservedInLegacyMode")) {
            // W49 reports consumed and produced values. The Java rule reports their difference.
            var coins = COIN.matcher(detail).results().map(match -> new BigInteger(match.group(1))).toList();
            if (coins.size() != (detail.contains("Mismatch") ? 2 : 1))
                throw new IllegalArgumentException("Unexpected value mismatch " + detail);
            return name + " delta " + (coins.size() == 1 ? coins.getFirst() : coins.getFirst().subtract(coins.getLast()));
        }
        if (kind.equals("InputSetEmptyUTxO") || kind.equals("NoCollateralInputs") || kind.equals("InvalidMetadata"))
            return name;
        if (!name.equals("UTXOS.CollectErrors")) throw new IllegalArgumentException("Unmapped W49 failure " + name);
        String reasons = COLLECTION_REASON.matcher(detail).results().map(match -> match.group())
                .collect(Collectors.joining(", "));
        if (reasons.isEmpty()) throw new IllegalArgumentException("Unrecognized collection error " + detail);
        return name + " (" + reasons + ")";
    }

    static String expected(List<String> failures, byte[] encoded) {
        var payloads = CborSpan.of(encoded).items();
        if (payloads.size() != failures.size()) throw new IllegalArgumentException("W49 failure count mismatch");
        var results = new ArrayList<String>();
        for (int i = 0; i < failures.size(); i++) {
            results.add(expected(failures.get(i), payloads.get(i)));
        }
        return String.join(", ", results);
    }

    private static CborReader payload(String rule, CborSpan encoded, int arity, int constructor) {
        if (encoded == null) throw new IllegalArgumentException("Missing " + rule + " failure CBOR");
        var r = new CborReader(encoded.bytes());
        int[] path = switch (rule) {
            case "POOL" -> new int[]{2, 0, 1, 2};
            case "SUBPOOL" -> new int[]{6, 2, 0, 2};
            case "UTXOW" -> new int[]{1};
            case "SUBUTXOW" -> new int[]{6, 1};
            default -> throw new IllegalArgumentException("Unexpected failure rule " + rule);
        };
        for (int tag : path) {
            r.readArray(2, "W49 failure wrapper");
            if (r.readInt() != tag) throw new IllegalArgumentException("Unexpected W49 " + rule + " failure path");
        }
        r.readArray(arity, rule);
        if (r.readInt() != constructor) throw new IllegalArgumentException("Unexpected W49 " + rule + " tag");
        return r;
    }

    private static String integrity(String rule, CborSpan encoded) {
        var r = payload(rule, encoded, 3, rule.equals("UTXOW") ? 18 : 16);
        r.readArray(2, "integrity hash mismatch");
        String declared = r.readStrictMaybeHeader() ? r.readBytesHex() : "absent";
        String computed = r.readStrictMaybeHeader() ? r.readBytesHex() : "absent";
        String preimage = r.readStrictMaybeHeader() ? r.readBytesHex() : "absent";
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing integrity failure data");
        return "Declared " + declared + ", computed " + computed + ", preimage " + preimage;
    }

    private static String guards(String rule, String kind, CborSpan encoded) {
        int tag = switch (rule + "." + kind) {
            case "UTXOW.MissingRequiredGuards" -> 19;
            case "UTXOW.MalformedGuardDatums" -> 20;
            case "SUBUTXOW.SubMalformedGuardDatums" -> 17;
            default -> throw new IllegalArgumentException("Unexpected guard failure " + rule + "." + kind);
        };
        var r = payload(rule, encoded, 2, tag);
        if (r.readTag() != 258) throw new IllegalArgumentException("Expected a W49 guard set");
        var guards = new TreeSet<String>();
        long size = r.readArray();
        for (long i = 0; r.hasNext(size, i); i++) {
            if (!guards.add(NewEpochStateDecoder.credential(r).toString()))
                throw new IllegalArgumentException("Duplicate W49 guard credential");
        }
        if (guards.isEmpty() || !r.atEnd()) throw new IllegalArgumentException("Invalid W49 guard set");
        return guards.toString();
    }

    // W49 Show prints the internal BLS point representation. Use the ledger's serialized key and proof.
    private static String blsDetail(String rule, String kind, CborSpan encoded) {
        var r = payload(rule, encoded, 3, kind.equals("BlsKeyAlreadyRegistered") ? 8 : 7);
        String pool = r.readBytesHex();
        r.readArray(2, "BlsKey");
        String key = r.readBytesHex();
        String proof = r.readBytesHex();
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing BLS failure data");
        return "pool:" + pool + " BLS " + key + " proof " + proof;
    }

    // Follow the W49 injection path to the reporting rule. Inspect nested script collection reasons separately.
    static String expected(String failure) {
        return expected(failure, null);
    }

    private static String expected(String failure, CborSpan encoded) {
        String rule = "LEDGER";
        for (String token : failure.split("[() ]+")) {
            switch (token) {
                case "DijkstraEntitiesFailure" -> rule = "ENTITIES";
                case "SubEntitiesFailure" -> rule = "SUBENTITIES";
                case "CertsFailure", "CertFailure", "SubCertsFailure", "SubCertFailure",
                     "DijkstraSubDelegPredFailure", "DijkstraSubPoolPredFailure", "DijkstraSubGovCertPredFailure",
                     "DijkstraSubGovPredFailure" -> { }
                case "DelegFailure" -> rule = "DELEG";
                case "SubDelegFailure" -> rule = "SUBDELEG";
                case "PoolFailure" -> rule = "POOL";
                case "SubPoolFailure" -> rule = "SUBPOOL";
                case "GovCertFailure" -> rule = "GOVCERT";
                case "SubGovCertFailure" -> rule = "SUBGOVCERT";
                case "DijkstraGovFailure" -> rule = "GOV";
                case "SubGovFailure" -> rule = "SUBGOV";
                case "DijkstraSubLedgersFailure" -> rule = "SUBLEDGERS";
                case "SubLedgerFailure" -> rule = "SUBLEDGER";
                case "SubUtxowFailure" -> rule = "SUBUTXOW";
                case "SubUtxoFailure" -> rule = "SUBUTXO";
                case "DijkstraUtxowFailure" -> rule = "UTXOW";
                case "UtxoFailure" -> rule = "UTXO";
                case "UtxosFailure" -> rule = "UTXOS";
                case "ScriptIntegrityHashMismatch", "SubScriptIntegrityHashMismatch" -> {
                    return withDetail(rule + "." + token, integrity(rule, encoded));
                }
                case "MissingRequiredGuards", "MalformedGuardDatums", "SubMalformedGuardDatums" -> {
                    return withDetail(rule + "." + token, guards(rule, token, encoded));
                }
                case "BlsKeyAlreadyRegistered", "BlsKeyInvalidProofOfPossession" -> {
                    return withDetail(rule + "." + token, blsDetail(rule, token, encoded));
                }
                default -> { return withDetail(rule + "." + token, failure); }
            }
        }
        throw new IllegalArgumentException("Unrecognized failure " + failure);
    }
}
