package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.GovActionKind;
import com.bloxbean.cardano.client.transaction.raw.RawCredential;
import com.bloxbean.cardano.client.transaction.raw.RawProposal;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.conway.gov.GovChecks;
import org.yanoproject.ledger.rules.conway.tx.HaskellPolicy;
import org.yanoproject.ledger.rules.conway.tx.RawParamUpdate;
import org.yanoproject.ledger.rules.conway.tx.StrictCbor;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Stream;

/** Partial PV12 predicates. Passing them is insufficient to issue a ValidatedTx. */
public final class DijkstraChecks {
    // Dijkstra/PParams.hs ppuWellFormed also requires nonzero UTxO byte cost, nOpt and eMax.
    private static final List<Integer> NON_ZERO_KEYS =
            Stream.concat(GovChecks.NON_ZERO_KEYS.stream(), Stream.of(17, 8, 7)).toList();

    private DijkstraChecks() {}

    private record Guard(boolean script, String hash) {
        static Guard of(RawCredential credential) {
            return new Guard(credential.isScript(), HexUtil.encodeHexString(credential.hash()));
        }
    }

    public static LedgerFailure check(byte[] bytes, long slot, LedgerView view) {
        try {
            var tx = RawTx.of(bytes);
            var body = tx.body(Era.Dijkstra);
            var guards = new LinkedHashSet<Guard>();
            for (var guard : body.guards().orElse(List.of())) {
                if (!guards.add(Guard.of(guard))) throw new TxDecodingException("Duplicate guard");
            }
            var required = new LinkedHashSet<Guard>();
            for (var child : body.subTransactions()) {
                var failure = checkBody(child, required, slot, view);
                if (failure != null) return failure;
            }
            var failure = checkBody(tx, required, slot, view);
            if (failure != null) return failure;
            required.removeAll(guards);
            if (!required.isEmpty()) return new LedgerFailure(LedgerRuleName.UTXOW,
                    "MissingRequiredGuards", LedgerFailure.Phase.PHASE_1, required.toString());
            return LedgerFailure.eraNotSupported("PV12 state transition and script contexts are unavailable");
        } catch (CborRuntimeException | IllegalArgumentException e) {
            throw new TxDecodingException("Invalid Dijkstra transaction: " + e.getMessage(), e);
        }
    }

    private static LedgerFailure checkBody(RawTx tx, LinkedHashSet<Guard> required, long slot, LedgerView view) {
        var body = tx.body(Era.Dijkstra);
        for (var item : body.certificateItems()) {
            long tag = StrictCbor.word64(StrictCbor.array(item).getFirst());
            if (tag == 0 || tag == 1 || tag == 5 || tag == 6)
                throw new TxDecodingException("Removed certificate tag " + tag);
        }
        var scripts = new HashMap<String, Integer>();
        for (var script : tx.witnessSet(Era.Dijkstra).scripts()) {
            scripts.put(HexUtil.encodeHexString(script.hash()), script.type());
        }
        for (var entry : body.requiredTopLevelGuards()) {
            var guard = Guard.of(entry.credential());
            required.add(guard);
            // A missing witness may be a reference script. Defer its datum check to resolution.
            Integer language = guard.script() ? scripts.get(guard.hash()) : Integer.valueOf(0);
            if (language != null && (language != 0) != (entry.data() != null))
                return new LedgerFailure(LedgerRuleName.UTXOW, "MalformedGuardDatums",
                        LedgerFailure.Phase.PHASE_1, guard.toString());
        }
        if (body.validityStart().isPresent() && Long.compareUnsigned(slot, body.validityStart().getAsLong()) < 0
                || body.ttl().isPresent() && Long.compareUnsigned(slot, body.ttl().getAsLong()) >= 0) {
            return new LedgerFailure(LedgerRuleName.UTXO, "OutsideValidityIntervalUTxO",
                    LedgerFailure.Phase.PHASE_1, "slot " + slot);
        }
        if (body.inputs().isEmpty()) return new LedgerFailure(LedgerRuleName.UTXO,
                "InputSetEmptyUTxO", LedgerFailure.Phase.PHASE_1, "");
        for (var proposal : body.proposalProcedures().orElse(List.of())) {
            var failure = checkProposal(proposal, view);
            if (failure != null) return failure;
        }
        return null;
    }

    private static LedgerFailure checkProposal(RawProposal proposal, LedgerView view) {
        HaskellPolicy.checkDijkstraProposal(proposal.span());
        var action = proposal.govAction();
        if (action.kind() == GovActionKind.PARAMETER_CHANGE) {
            var bad = RawParamUpdate.malformedDijkstraKeys(action.protocolParamUpdate(), NON_ZERO_KEYS);
            if (!bad.isEmpty()) return new LedgerFailure(LedgerRuleName.GOV, "MalformedProposal",
                    LedgerFailure.Phase.PHASE_1, "Malformed parameter keys " + bad);
        }
        if (action.kind() == GovActionKind.PARAMETER_CHANGE || action.kind() == GovActionKind.TREASURY_WITHDRAWALS) {
            var expected = view.guardrailScriptHash().orElseThrowUnavailable();
            if (!action.policyHash().map(HexUtil::encodeHexString).equals(expected)) {
                return new LedgerFailure(LedgerRuleName.GOV, "InvalidGuardrailsScriptHash",
                        LedgerFailure.Phase.PHASE_1, action.kind().name());
            }
        }
        return null;
    }
}
