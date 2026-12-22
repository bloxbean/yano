package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.address.CredentialType;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawCredential;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.api.util.StrictEd25519;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.TxValidationRequest.Rule;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.ConwayParams;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.gov.Proposals;
import org.yanoproject.ledger.rules.conway.mempool.MempoolRule;
import org.yanoproject.ledger.rules.conway.tx.AddressBytes;
import org.yanoproject.ledger.rules.conway.tx.BootstrapWitness;
import org.yanoproject.ledger.rules.conway.tx.HaskellPolicy;
import org.yanoproject.ledger.rules.conway.tx.Hashes;
import org.yanoproject.ledger.rules.conway.tx.RawOutput;
import org.yanoproject.ledger.rules.conway.tx.RawRedeemer;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.tx.RawTransaction;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.conway.tx.VKeyWitness;
import org.yanoproject.ledger.rules.conway.utxo.UtxoSubject.Collateral;
import org.yanoproject.ledger.rules.conway.utxow.PlutusScriptDecoder;
import org.yanoproject.ledger.rules.conway.utxow.ScriptIntegrity;
import org.yanoproject.ledger.rules.conway.utxow.UtxowSubject;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds.NeededScript;
import org.yanoproject.ledger.rules.effects.TxEffects;
import org.yanoproject.ledger.rules.phase2.DijkstraScript;
import org.yanoproject.ledger.rules.phase2.ScriptCollection;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseEvaluator;
import org.yanoproject.ledger.rules.phase2.ScriptPhaseResult;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.CredentialKey;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/** PV12 batch checks and effects shared by sync and differential replay. */
public final class DijkstraChecks {
    private DijkstraChecks() {}

    private static Credential credential(RawCredential raw) {
        return raw.isScript() ? Credential.fromScript(raw.hash()) : Credential.fromKey(raw.hash());
    }

    /** Independent verification for differential replay. This does not issue a reusable admission token. */
    public sealed interface Assessment permits Applied, Rejected {}
    /** Reference bytes are charged per batch member against the original view, including phase-two failures. */
    public record Applied(TxEffects effects, BigInteger fee, BigInteger donation, long referenceScriptBytes,
                          ExecutionUnitTotal units, boolean legacyMode)
            implements Assessment {}
    public record Rejected(List<LedgerFailure> failures) implements Assessment {
        public Rejected {
            failures = List.copyOf(failures);
            if (failures.isEmpty()) throw new IllegalArgumentException("Missing rejection reason");
        }

        public Rejected(LedgerFailure failure) {
            this(List.of(failure));
        }

        public LedgerFailure failure() {
            return failures.getFirst();
        }
    }

    public static Assessment assess(byte[] bytes, ValidationEnv env, LedgerView view, ProtocolParams params,
                                    ScriptPhaseEvaluator evaluator) {
        return assess(bytes, env, view, params, evaluator, Rule.LEDGER);
    }

    public static Assessment assess(byte[] bytes, ValidationEnv env, LedgerView view, ProtocolParams params,
                                    ScriptPhaseEvaluator evaluator, Rule rule) {
        if (env.ledgerProtocolMajor(params) != 12)
            return new Rejected(LedgerFailure.eraNotSupported("PV12 required"));
        var pp = new ConwayParams(params);
        try {
            var tx = RawTx.of(bytes);
            HaskellPolicy.checkDijkstraTransaction(tx, env.dijkstraProfile());
            var parent = tx.body(Era.Dijkstra);
            // Dijkstra/Rules/Mempool.hs checks only parent spending inputs before invoking LEDGER.
            if (rule == Rule.MEMPOOL && !MempoolRule.anySpendingInputUnspent(
                    parent.inputs().stream().map(TxInRef::from).map(TxInRef::outpoint).iterator(), view)) {
                return new Rejected(new LedgerFailure(LedgerRuleName.MEMPOOL, "AllInputsAreSpent",
                        LedgerFailure.Phase.PHASE_1, ""));
            }
            var batch = new ArrayList<>(parent.subTransactions());
            batch.add(tx);
            var scripts = new BatchScripts();
            var balance = new BatchBalance();
            var collateral = new LinkedHashMap<TxInRef, UtxoEntry>();
            var resolved = new HashMap<TxInRef, UtxoEntry>();
            var missing = resolveBatch(batch, view, scripts, balance, collateral, resolved);
            var failures = new ArrayList<LedgerFailure>();
            checkInputs(batch, missing, view, pp, env, failures);
            if (!missing.isEmpty()) return new Rejected(failures);
            LedgerFailure failure = balance.checkReferenceLimit(view);
            if (failure != null) failures.add(failure);
            var guards = guards(tx);
            var required = new LinkedHashSet<Credential>();
            boolean legacy = false;
            var entities = new DijkstraEntities(tx, env, view, params);
            var proposals = new Proposals(view);
            List<DijkstraScript> programs = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                var member = batch.get(i);
                var child = member == tx ? OptionalInt.empty() : OptionalInt.of(i);
                var localGuards = member == tx ? guards : guards(member);
                var guardFailure = checkGuardDatums(member, required, scripts);
                if (guardFailure != null && member != tx) return new Rejected(childFailure(guardFailure));
                var body = member.body(Era.Dijkstra);
                var needs = DijkstraWitnessNeeds.resolve(body, resolved, entities.certState().current(), tx.isValid());
                var hashes = needs.scripts();
                scripts.require(hashes);
                var verified = new HashSet<String>();
                var languages = scripts.languages(hashes);
                legacy = member == tx && languages.stream().anyMatch(language -> language <= RawScript.PLUTUS_V3);
                if (tx.isValid()) {
                    entities.apply(body, member != tx, legacy, failures);
                    DijkstraGovernance.apply(member, member != tx, entities, proposals, failures);
                    if (!failures.isEmpty()) continue;
                }
                failure = checkWitnesses(member, needs, verified);
                if (failure == null) failure = checkDatums(member, resolved, scripts, legacy);
                if (failure == null && member == tx) {
                    var rejection = checkRedeemers(member, needs, scripts, child, programs, guardFailure);
                    if (rejection != null) return rejection;
                }
                if (failure == null) failure = checkMetadata(member);
                if (failure == null) failure = checkDeclarations(member);
                if (failure == null) failure = checkIntegrity(member, languages, params);
                if (member != tx) {
                    var rejection = checkRedeemers(member, needs, scripts, child, programs, failure);
                    if (rejection != null) return rejection;
                } else if (failure != null) return new Rejected(failure);
                failure = checkNativeScripts(member, hashes, scripts, verified, localGuards);
                if (failure != null) return new Rejected(member == tx ? failure : childFailure(failure));
            }
            if (!failures.isEmpty()) {
                BatchBalance.checkConservation(batch, resolved, view, pp, legacy, failures);
                return new Rejected(failures);
            }
            failure = scripts.checkCoverage();
            if (failure != null) return new Rejected(failure);
            required.removeAll(guards);
            if (!required.isEmpty()) return new Rejected(new LedgerFailure(LedgerRuleName.UTXOW,
                    "MissingRequiredGuards", LedgerFailure.Phase.PHASE_1,
                    required.stream().map(DijkstraChecks::guardDetail).sorted().toList().toString()));
            var units = ExecutionUnitTotal.dijkstra(tx);
            int size = RawTransaction.sizeForFee(tx);
            failure = balance.checkFee(tx, size, units, pp);
            if (failure != null) return new Rejected(failure);
            if (batch.stream().anyMatch(member -> member.witnessSet(Era.Dijkstra).redeemers()
                    .filter(redeemers -> !redeemers.isEmpty()).isPresent())) {
                checkCollateral(tx, collateral, pp, failures);
            }
            BatchBalance.checkConservation(batch, resolved, view, pp, legacy, failures);
            if (!failures.isEmpty()) return new Rejected(failures);
            BatchLimits.outputs(tx, false, pp, env, null, failures);
            if (!failures.isEmpty()) return new Rejected(failures);
            failure = BatchLimits.transaction(tx, pp, units, size);
            if (failure != null) return new Rejected(failure);
            if (!programs.isEmpty() && evaluator == null)
                return new Rejected(LedgerFailure.eraNotSupported("PV12 evaluator unavailable"));
            if (!programs.isEmpty()) {
                var forecast = checkForecast(batch, programs, evaluator.forecastHorizonSlot(env.forecastBasisSlot()),
                        env.dijkstraProfile());
                if (forecast != null) return forecast;
            }
            var result = programs.isEmpty() ? new ScriptPhaseResult.Passed(List.of())
                    : evaluator.evaluateDijkstra(bytes, List.copyOf(programs), List.copyOf(resolved.values()),
                            params, env.slotConfig());
            if (result instanceof ScriptPhaseResult.Rejected rejected) return new Rejected(rejected.failures());
            if (result instanceof ScriptPhaseResult.Failed failed && tx.isValid())
                return new Rejected(ConwayPredicate.VALIDATION_TAG_MISMATCH.failure("IsValid True, FailedUnexpectedly " + failed.scripts()));
            if (result instanceof ScriptPhaseResult.Passed && !tx.isValid())
                return new Rejected(ConwayPredicate.VALIDATION_TAG_MISMATCH.failure("IsValid False, PassedUnexpectedly"));
            return DijkstraEffects.derive(tx, batch, entities.certState(), collateral, balance.referenceBytes(), units, legacy);
        } catch (CborRuntimeException | IllegalArgumentException e) {
            throw new TxDecodingException("Invalid Dijkstra transaction: " + e.getMessage(), e);
        }
    }

    // Ledger 3fba3781, Imp/{UtxoSpec,SubUtxoSpec}. A member with redeemers first
    // fails its own upper-bound rule. Guard translation can also reach script-free children.
    static Rejected checkForecast(List<RawTx> batch, List<DijkstraScript> programs, long horizon,
                                  DijkstraProfile profile) {
        if (horizon < 0) return null;
        int parent = batch.size() - 1;
        var executing = new LinkedHashSet<Integer>();
        boolean parentGuard = false;
        for (var task : programs) {
            executing.add(task.child().orElse(parent));
            if (task.child().isEmpty() && task.redeemer().tag() == WitnessNeeds.GUARDING) parentGuard = true;
        }
        var failures = new ArrayList<LedgerFailure>();
        if (profile == DijkstraProfile.CURRENT) {
            for (int index : executing) {
                var upper = batch.get(index).body(Era.Dijkstra).ttl();
                if (upper.isPresent() && Long.compareUnsigned(upper.getAsLong(), horizon) >= 0) {
                    failures.add(BatchLimits.failure(index < parent, "OutsideForecast",
                            Long.toUnsignedString(upper.getAsLong())));
                }
            }
        }
        if (parentGuard) {
            for (int child = 0; child < parent; child++) executing.add(child);
        }
        for (int index : executing) {
            var body = batch.get(index).body(Era.Dijkstra);
            var error = ScriptCollection.horizonError(body.validityStart().orElse(0), body.ttl().orElse(0), horizon);
            if (error.isPresent()) {
                var scope = index == parent ? "" : "SubTxContextError " + HexUtil.encodeHexString(batch.get(index).txId()) + " ";
                failures.add(ConwayPredicate.COLLECT_ERRORS.failure("BadTranslation " + scope + error.get()));
                break;
            }
        }
        return failures.isEmpty() ? null : new Rejected(failures);
    }

    private static Set<Credential> guards(RawTx tx) {
        var guards = new LinkedHashSet<Credential>();
        var encoded = tx.body(Era.Dijkstra).guards();
        if (encoded.isEmpty()) return guards;
        var values = encoded.get();
        if (values.isEmpty()) throw new TxDecodingException("Empty guards");
        boolean bareKeys = values.getFirst().isKeyHashOnly();
        for (var guard : values) {
            if (guard.isKeyHashOnly() != bareKeys || guard.hash().length != 28 || !guards.add(credential(guard))) {
                throw new TxDecodingException("Malformed or duplicate guard");
            }
        }
        return guards;
    }

    /** Resolve the original view once. A missing reference must not mask an earlier child failure. */
    private static Set<TxInRef> resolveBatch(List<RawTx> batch, LedgerView view, BatchScripts scripts,
                                              BatchBalance balance, Map<TxInRef, UtxoEntry> collateralInputs,
                                              Map<TxInRef, UtxoEntry> resolved) {
        var ids = new HashSet<String>();
        var missing = new TreeSet<TxInRef>();
        var original = new LinkedHashMap<TxInRef, Integer>();
        var collateral = new LinkedHashSet<TxInRef>();
        for (var tx : batch) {
            String id = HexUtil.encodeHexString(tx.txId());
            var witnesses = tx.witnessSet(Era.Dijkstra);
            var body = tx.body(Era.Dijkstra);
            if (!ids.add(id)) throw new TxDecodingException("Duplicate batch id");
            var local = new LinkedHashSet<TxInRef>();
            body.inputs().forEach(input -> local.add(TxInRef.from(input)));
            body.referenceInputs().orElse(List.of()).forEach(input -> local.add(TxInRef.from(input)));
            // Spending and reference inputs form a union per member. Repeated use in another body is charged again.
            local.forEach(ref -> original.merge(ref, 1, Integer::sum));
            body.collateral().orElse(List.of()).forEach(input -> collateral.add(TxInRef.from(input)));
            for (var script : witnesses.scripts()) {
                scripts.witness(RawScript.accepted(script));
            }
            createdScripts(tx).forEach(scripts::reference);
        }
        for (var ref : original.keySet()) {
            var entry = view.utxo(ref.outpoint()).orElseThrowUnavailable();
            if (entry.isEmpty() || ids.contains(ref.txIdHex())) {
                missing.add(ref);
                continue;
            }
            if (collateral.contains(ref)) collateralInputs.put(ref, entry.get());
            resolved.put(ref, entry.get());
            byte[] bytes = entry.get().output().getScriptRef();
            if (bytes != null && bytes.length > 0) {
                var script = RawScript.fromScriptRef(bytes, Era.Dijkstra);
                balance.chargeReference(script.bytes().length, original.get(ref));
                scripts.reference(script);
            }
        }
        collateral.removeAll(original.keySet());
        for (var ref : collateral) {
            var entry = view.utxo(ref.outpoint()).orElseThrowUnavailable();
            if (entry.isEmpty() || ids.contains(ref.txIdHex())) {
                missing.add(ref);
                continue;
            }
            collateralInputs.put(ref, entry.get());
            resolved.put(ref, entry.get());
        }
        return missing;
    }

    // SUBLEDGERS folds in child order. The original UTxO check belongs to the parent UTXO rule.
    private static void checkInputs(List<RawTx> batch, Set<TxInRef> missing, LedgerView view,
                                    ConwayParams pp, ValidationEnv env, List<LedgerFailure> failures) {
        var parent = batch.getLast();
        var spent = new HashSet<TxInRef>();
        var produced = new HashMap<String, Integer>();
        for (var member : batch) {
            boolean child = member != parent;
            var body = member.body(Era.Dijkstra);
            if (body.currentTreasury().isPresent()) {
                var declared = body.currentTreasury().get();
                var actual = view.treasury().require("treasury");
                if (!declared.equals(actual))
                    failures.add(new LedgerFailure(child ? LedgerRuleName.SUBLEDGER : LedgerRuleName.LEDGER,
                            child ? "SubTreasuryValueMismatch" : "DijkstraTreasuryValueMismatch",
                            LedgerFailure.Phase.PHASE_1, declared + " != " + actual));
            }
            long slot = env.currentSlot();
            if (body.validityStart().isPresent() && Long.compareUnsigned(slot, body.validityStart().getAsLong()) < 0
                    || body.ttl().isPresent() && Long.compareUnsigned(slot, body.ttl().getAsLong()) >= 0)
                failures.add(BatchLimits.failure(child, "OutsideValidityIntervalUTxO",
                        "From " + (body.validityStart().isPresent() ? Long.toUnsignedString(body.validityStart().getAsLong()) : "absent")
                                + ", until " + (body.ttl().isPresent() ? Long.toUnsignedString(body.ttl().getAsLong()) : "absent")
                                + ", slot " + Long.toUnsignedString(slot)));

            var bad = new TreeSet<TxInRef>();
            for (var input : body.inputs()) {
                var ref = TxInRef.from(input);
                if (parent.isValid() && !spent.add(ref)) bad.add(ref);
                // Invalid batches never advance the threaded view. Valid children can see earlier outputs.
                if (missing.contains(ref) && ref.index() >= produced.getOrDefault(ref.txIdHex(), 0))
                    bad.add(ref);
            }
            if (child) {
                BatchLimits.outputs(member, true, pp, env, bad.isEmpty() ? null : badInput(bad, true), failures);
                if (parent.isValid() && !missing.isEmpty())
                    produced.put(HexUtil.encodeHexString(member.txId()), body.outputs().size());
            } else {
                if (body.inputs().isEmpty()) failures.add(BatchLimits.failure(false, "InputSetEmptyUTxO"));
                if (!missing.isEmpty()) failures.add(badInput(missing, false));
                if (!bad.isEmpty()) failures.add(badInput(bad, false));
            }
        }
    }

    /** W49 validateBatchCollateral checks the top-level collateral even when only a child has redeemers. */
    static Collateral collateral(RawTx parent, Map<TxInRef, UtxoEntry> inputs) {
        var body = parent.body(Era.Dijkstra);
        var returned = body.collateralReturn().map(output ->
                RawOutput.accepted(output, body.outputs().size(), true, Era.Dijkstra)).orElse(null);
        return Collateral.of(inputs, returned);
    }

    private static void checkCollateral(RawTx parent, Map<TxInRef, UtxoEntry> inputs, ConwayParams pp,
                                        List<LedgerFailure> failures) {
        var body = parent.body(Era.Dijkstra);
        var collateral = collateral(parent, inputs);
        for (var input : inputs.entrySet()) {
            if (!AddressBytes.isVKeyLocked(AddressBytes.fromCcl(input.getValue().output().getAddress()))) {
                failures.add(ConwayPredicate.SCRIPTS_NOT_PAID.failure(input.getKey().toString()));
                break;
            }
        }
        if (!collateral.total().isAdaOnly()) {
            failures.add(ConwayPredicate.COLLATERAL_CONTAINS_NON_ADA.failure(collateral.total().toString()));
        }
        var balance = collateral.adaBalance();
        var required = pp.collateralPercent().multiply(body.fee().orElseThrow());
        if (balance.multiply(BigInteger.valueOf(100)).compareTo(required) < 0) {
            failures.add(ConwayPredicate.INSUFFICIENT_COLLATERAL.failure("Balance " + balance + ", required "
                    + required.add(BigInteger.valueOf(99)).divide(BigInteger.valueOf(100))));
        }
        if (body.totalCollateral().filter(declared -> !balance.equals(declared)).isPresent()) {
            failures.add(ConwayPredicate.INCORRECT_TOTAL_COLLATERAL_FIELD.failure(
                    "Balance " + balance + ", declared " + body.totalCollateral().orElseThrow()));
        }
        if (inputs.isEmpty()) failures.add(ConwayPredicate.NO_COLLATERAL_INPUTS.failure(""));
    }

    private static LedgerFailure checkWitnesses(RawTx tx, DijkstraWitnessNeeds needs, Set<String> verifiedKeys) {
        byte[] id = tx.txId();
        var witnesses = tx.witnessSet(Era.Dijkstra);
        for (var witness : witnesses.vkeyWitnesses().orElse(List.of())) {
            if (!StrictEd25519.verify(witness.vkey(), witness.signature(), id)) return invalidSignature(witness.vkey());
            verifiedKeys.add(new VKeyWitness(witness.vkey(), witness.signature()).keyHashHex());
        }
        for (var witness : witnesses.bootstrapWitnesses().orElse(List.of())) {
            if (witness.chainCode().length != 32) throw new TxDecodingException("Invalid bootstrap chain code");
            if (!StrictEd25519.verify(witness.publicKey(), witness.signature(), id)) return invalidSignature(witness.publicKey());
            verifiedKeys.add(new BootstrapWitness(witness.publicKey(), witness.signature(),
                    witness.chainCode(), witness.attributes()).keyHashHex());
        }
        // A batch shares scripts, but spending and collateral keys must sign the member that uses them.
        var missing = needs.keys().stream().filter(key -> !verifiedKeys.contains(key)).toList();
        return missing.isEmpty() ? null : ConwayPredicate.MISSING_VKEY_WITNESSES.failure(missing.toString());
    }

    private static LedgerFailure checkNativeScripts(RawTx tx, Set<String> hashes, BatchScripts scripts,
                                                   Set<String> verifiedKeys, Set<Credential> guards) {
        var body = tx.body(Era.Dijkstra);
        for (var hash : hashes) {
            var script = scripts.get(hash);
            if (script == null || !script.isNative()) continue;
            var result = script.evaluateDijkstra(verifiedKeys,
                    body.validityStart().isPresent() ? body.validityStart().getAsLong() : null,
                    body.ttl().isPresent() ? body.ttl().getAsLong() : null, guards);
            if (!result) return new LedgerFailure(LedgerRuleName.UTXOW, "ScriptWitnessNotValidatingUTXOW",
                    LedgerFailure.Phase.PHASE_1, hash);
        }
        return null;
    }

    private static Rejected checkRedeemers(RawTx member, DijkstraWitnessNeeds needs, BatchScripts scripts,
                                           OptionalInt child, List<DijkstraScript> programs, LedgerFailure failure) {
        var needed = needs.purposes().stream().filter(purpose -> {
            var script = scripts.get(purpose.hash());
            return script != null && script.isPlutus();
        }).toList();
        var actual = member.witnessSet(Era.Dijkstra).redeemers().orElse(List.of()).stream()
                .map(RawRedeemer::from).sorted(Comparator.comparingLong(RawRedeemer::key)).toList();
        var difference = UtxowSubject.compareRedeemers(needed, actual);
        var witnesses = new ArrayList<LedgerFailure>();
        if (!difference.extra().isEmpty())
            witnesses.add(ConwayPredicate.EXTRA_REDEEMERS.failure(difference.extra().toString()));
        if (!difference.missing().isEmpty())
            witnesses.add(ConwayPredicate.MISSING_REDEEMERS.failure(difference.missing().toString()));
        if (failure != null) {
            if (child.isPresent()) witnesses.addFirst(failure);
            else witnesses.add(failure);
        }
        if (!witnesses.isEmpty()) {
            if (child.isPresent()) witnesses.replaceAll(DijkstraChecks::childFailure);
            collectErrors(member, child.isPresent(), scripts, needs.purposes(), needed, actual, witnesses);
            return new Rejected(witnesses);
        }
        if (!actual.isEmpty()) {
            String id = HexUtil.encodeHexString(member.txId());
            // W49 collects each member in reverse scripts-needed order, then evaluates
            // the parent before the children (Dijkstra/UTxO, Alonzo/Plutus/Evaluate).
            var byPointer = new HashMap<Long, RawRedeemer>();
            for (var redeemer : actual) byPointer.put(redeemer.key(), redeemer);
            var local = new ArrayList<DijkstraScript>(needed.size());
            for (var purpose : needed.reversed()) {
                var redeemer = byPointer.get(RawRedeemer.key(purpose.tag(), purpose.index()));
                local.add(new DijkstraScript(id, child, redeemer, scripts.get(purpose.hash())));
            }
            programs.addAll(child.isPresent() ? programs.size() : 0, local);
        }
        return null;
    }

    // W49 still collects contexts after witness failures. No VM runs on this path.
    private static void collectErrors(RawTx member, boolean child, BatchScripts scripts, List<NeededScript> purposes,
                                      List<NeededScript> needed, List<RawRedeemer> actual, List<LedgerFailure> failures) {
        if (needed.isEmpty()) return;
        var pointers = new HashSet<Long>();
        var hashes = new HashSet<Long>();
        for (var purpose : purposes) hashes.add(RawRedeemer.key(purpose.tag(), purpose.index()));
        RawRedeemer invalid = null;
        for (var redeemer : actual) {
            pointers.add(redeemer.key());
            if (invalid == null && !hashes.contains(redeemer.key())) invalid = redeemer;
        }
        var errors = new ArrayList<String>();
        for (var purpose : needed) {
            var script = scripts.get(purpose.hash());
            if (!pointers.contains(RawRedeemer.key(purpose.tag(), purpose.index()))) {
                errors.add("NoRedeemer " + ScriptCollection.purposeName(purpose.tag()) + "[" + purpose.index() + "]");
            } else if (child && script.language() < RawScript.PLUTUS_V4) {
                errors.add("BadTranslation UnsupportedScriptInSubTx " + script.languageName()
                        + " " + HexUtil.encodeHexString(member.txId()));
            } else if (invalid != null && script.language() >= RawScript.PLUTUS_V2) {
                String reason = !pointsToItem(member.body(Era.Dijkstra), invalid) ? "RedeemerPointerPointsToNothing"
                        : script.language() == RawScript.PLUTUS_V4 ? "ScriptHashNotFoundForPurpose" : null;
                if (reason != null) errors.add("BadTranslation " + reason + " "
                        + ScriptCollection.purposeName(invalid.tag()) + "[" + invalid.index() + "]");
            }
        }
        if (!errors.isEmpty()) failures.add(ScriptCollection.collectErrorsFailure(errors));
    }

    private static boolean pointsToItem(RawTxBody body, RawRedeemer pointer) {
        int count = switch (pointer.tag()) {
            case WitnessNeeds.SPEND -> body.inputs().size();
            case WitnessNeeds.MINT -> body.mint().size();
            case WitnessNeeds.CERT -> body.certificates().size();
            case WitnessNeeds.REWARD -> body.withdrawals().size();
            case WitnessNeeds.VOTING -> body.votingProcedures().map(votes -> votes.voters().size()).orElse(0);
            case WitnessNeeds.PROPOSING -> body.proposalProcedures().orElse(List.of()).size();
            case WitnessNeeds.GUARDING -> body.guards().orElse(List.of()).size();
            default -> 0;
        };
        return pointer.index() < count;
    }

    private static LedgerFailure checkDatums(RawTx member, Map<TxInRef, UtxoEntry> resolved,
                                             BatchScripts scripts, boolean legacy) {
        var body = member.body(Era.Dijkstra);
        var supplied = new TreeSet<String>();
        member.witnessSet(Era.Dijkstra).datums().orElse(List.of())
                .forEach(datum -> supplied.add(HexUtil.encodeHexString(datum.hash())));
        var allowed = new HashSet<String>();
        if (!supplied.isEmpty()) {
            collectSupplemental(member, resolved, allowed);
            // Legacy mode depends only on the parent's own Plutus languages.
            if (!legacy) {
                body.subTransactions().forEach(child -> collectSupplemental(child, resolved, allowed));
            }
        }
        var spending = body.inputs().stream().map(TxInRef::from).toList();
        var datums = UtxowSubject.resolveDatums(spending, ref -> Optional.of(resolved.get(ref)), scripts::get,
                supplied, allowed);
        if (!datums.noDataHash().isEmpty())
            return ConwayPredicate.UNSPENDABLE_UTXO_NO_DATUM_HASH.failure(datums.noDataHash().toString());
        var missing = UtxowSubject.difference(datums.inputHashes(), datums.txHashes());
        if (!missing.isEmpty()) return ConwayPredicate.MISSING_REQUIRED_DATUMS.failure(missing + " " + datums.txHashes());
        if (!datums.notAllowed().isEmpty())
            return ConwayPredicate.NOT_ALLOWED_SUPPLEMENTAL_DATUMS.failure(datums.notAllowed() + " " + datums.allowed());
        return null;
    }

    private static void collectSupplemental(RawTx member, Map<TxInRef, UtxoEntry> resolved, Set<String> allowed) {
        var body = member.body(Era.Dijkstra);
        Stream.concat(body.outputs().stream(), body.collateralReturn().stream())
                .flatMap(output -> output.datumHash().stream()).map(HexUtil::encodeHexString).forEach(allowed::add);
        for (var input : body.referenceInputs().orElse(List.of())) {
            var hash = resolved.get(TxInRef.from(input)).output().getDatumHash();
            if (hash != null) allowed.add(HexUtil.encodeHexString(hash));
        }
    }

    // Scripts may be supplied by any member, but language views and original witness bytes are local.
    private static LedgerFailure checkIntegrity(RawTx member, Set<Integer> languages, ProtocolParams params) {
        var preimage = ScriptIntegrity.preimage(member, languages, params);
        var computed = preimage.map(Hashes::blake2b256).orElse(null);
        var declared = member.body(Era.Dijkstra).scriptDataHash().orElse(null);
        if (Arrays.equals(declared, computed)) return null;
        return ConwayPredicate.SCRIPT_INTEGRITY_HASH_MISMATCH.failure(
                "Declared " + (declared == null ? "absent" : HexUtil.encodeHexString(declared))
                        + ", computed " + (computed == null ? "absent" : HexUtil.encodeHexString(computed))
                        + ", preimage " + preimage.map(HexUtil::encodeHexString).orElse("absent"));
    }

    // W49 SUBUTXOW injects local witness failures. Missing scripts are checked across the whole batch.
    private static LedgerFailure childFailure(LedgerFailure failure) {
        if (failure.rule() != LedgerRuleName.UTXOW)
            return failure;
        return new LedgerFailure(LedgerRuleName.SUBUTXOW, "Sub" + failure.constructor(),
                failure.phase(), failure.detail());
    }

    // Both W49 UTXOW and SUBUTXOW call Shelley.validateMetadata on their own original bytes.
    private static LedgerFailure checkMetadata(RawTx member) {
        var declared = member.body(Era.Dijkstra).auxDataHash().orElse(null);
        var computed = member.auxDataHash().orElse(null);
        if (Arrays.equals(declared, computed)) return null;
        if (declared == null)
            return ConwayPredicate.MISSING_TX_BODY_METADATA_HASH.failure(HexUtil.encodeHexString(computed));
        if (computed == null)
            return ConwayPredicate.MISSING_TX_METADATA.failure(HexUtil.encodeHexString(declared));
        return ConwayPredicate.CONFLICTING_METADATA_HASH.failure("declared " + HexUtil.encodeHexString(declared)
                + ", computed " + HexUtil.encodeHexString(computed));
    }

    private static Stream<RawScript> createdScripts(RawTx member) {
        // The collateral return supplies its script even when the output is never created.
        var body = member.body(Era.Dijkstra);
        return Stream.concat(body.outputs().stream(), body.collateralReturn().stream())
                .flatMap(output -> output.scriptRef().stream())
                .map(RawScript::accepted);
    }

    // Inspect declarations where they occur. Previously committed reference inputs belong to the
    // original ledger and are not new script declarations by this member.
    private static LedgerFailure checkDeclarations(RawTx member) {
        var auxiliary = member.auxData(Era.Dijkstra);
        if (auxiliary.isPresent()) {
            for (var script : auxiliary.get().scripts()) {
                var failure = checkProgram(RawScript.accepted(script), ConwayPredicate.INVALID_METADATA);
                if (failure != null) return failure;
            }
        }
        for (var script : member.witnessSet(Era.Dijkstra).scripts()) {
            var failure = checkProgram(RawScript.accepted(script), ConwayPredicate.MALFORMED_SCRIPT_WITNESSES);
            if (failure != null) return failure;
        }
        return createdScripts(member)
                .map(script -> checkProgram(script, ConwayPredicate.MALFORMED_REFERENCE_SCRIPTS))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static LedgerFailure checkProgram(RawScript script, ConwayPredicate predicate) {
        if (!script.isPlutus()) return null;
        return PlutusScriptDecoder.check(script.language(), script.bytes(), 12)
                .map(reason -> predicate.failure(script.hashHex() + " " + reason)).orElse(null);
    }

    private static LedgerFailure invalidSignature(byte[] publicKey) {
        return new LedgerFailure(LedgerRuleName.UTXOW, "InvalidWitnessesUTXOW",
                LedgerFailure.Phase.PHASE_1, HexUtil.encodeHexString(publicKey));
    }

    private static LedgerFailure badInput(Set<TxInRef> refs, boolean child) {
        return new LedgerFailure(child ? LedgerRuleName.SUBUTXO : LedgerRuleName.UTXO,
                child ? "SubBadInputsUTxO" : "BadInputsUTxO", LedgerFailure.Phase.PHASE_1, refs.toString());
    }

    private static String guardDetail(Credential guard) {
        return CredentialKey.of(guard).toString();
    }

    private static LedgerFailure checkGuardDatums(RawTx tx, Set<Credential> required, BatchScripts scripts) {
        var body = tx.body(Era.Dijkstra);
        var malformed = new TreeSet<String>();
        for (var entry : body.requiredTopLevelGuards()) {
            var guard = credential(entry.credential());
            required.add(guard);
            var script = guard.getType() == CredentialType.Script
                    ? scripts.get(HexUtil.encodeHexString(guard.getBytes())) : null;
            if (guard.getType() == CredentialType.Script && script == null) continue;
            if ((script != null && script.isPlutus()) != (entry.data() != null))
                malformed.add(guardDetail(guard));
        }
        return malformed.isEmpty() ? null : new LedgerFailure(LedgerRuleName.UTXOW, "MalformedGuardDatums",
                LedgerFailure.Phase.PHASE_1, malformed.toString());
    }
}
