package org.yanoproject.runtime.mempool;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.AddressKeyUtil;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.TransactionEra;
import org.yanoproject.ledger.rules.TxIdentity;
import org.yanoproject.ledger.rules.conway.tx.HaskellPolicy;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.view.model.Outpoints;
import org.yanoproject.runtime.chain.TransactionOutputProjector;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The UTxO-facing projection of a mempool transaction (the same projection {@code DefaultMemPool} indexes): its
 * id, the regular inputs it claims, every input it reads, and its outputs as query-model {@link Utxo}s.
 * Immutable by convention.
 *
 * @param txHash        lowercase hex transaction id
 * @param regularInputs spending inputs (normalized)
 * @param allInputs     spending, reference and collateral inputs (normalized)
 * @param outputs       outputs by outpoint in body and index order
 * @param requiresDijkstra whether the encoding requires PV12 (ambiguous bytes still need validation)
 * @param subjects      address and payment-credential keys of the outputs, by address
 */
public record TxProjection(String txHash, Set<Outpoint> regularInputs, Set<Outpoint> allInputs,
                           Map<Outpoint, Utxo> outputs, Map<String, SubjectKey> subjects, boolean requiresDijkstra) {

    /** Address hash and payment credential of an output address, for subject queries. */
    public record SubjectKey(byte[] address, byte[] payment) {
    }

    /**
     * @throws Exception when the bytes are not a decodable transaction
     */
    public static TxProjection of(byte[] txBytes) throws Exception {
        return of(txBytes, TxIdentity.txIdHex(txBytes), null);
    }

    static TxProjection of(byte[] txBytes, String txHash, Era era) throws Exception {
        // CBOR carries no era tag. Only infer a format for a detached projection without a ledger view.
        Era decodeEra = era != null ? era : RawTx.eraOf(txBytes, Era.Conway);
        Transaction transaction = Transaction.deserialize(txBytes, decodeEra);
        if (transaction.getBody() == null) {
            throw new IllegalArgumentException("transaction body is null");
        }
        Set<Outpoint> regular;
        Set<Outpoint> all = new LinkedHashSet<>();
        Map<Outpoint, Utxo> outputs = new LinkedHashMap<>();
        var body = transaction.getBody();
        // Admission and rollback need the minimum era of the bytes, independent of the node's decoding era.
        // Envelope fields identify batches and direct deposits. The language tag lives inside script_ref.
        boolean requiresDijkstra = TransactionEra.hasPostConwayFields(txBytes)
                || hasV4Reference(body.getCollateralReturn())
                || (body.getOutputs() != null && body.getOutputs().stream().anyMatch(TxProjection::hasV4Reference));
        if (decodeEra == Era.Dijkstra) {
            regular = new LinkedHashSet<>();
            var raw = RawTx.of(txBytes);
            HaskellPolicy.checkDijkstraTransaction(raw);
            var ids = new HashSet<String>();
            var parent = raw.body(Era.Dijkstra);
            var children = parent.subTransactions();
            for (int i = 0; i < children.size(); i++) {
                projectMember(children.get(i), body.getSubTransactions().get(i).getBody(), ids, regular, all, outputs);
            }
            projectMember(raw, body, ids, regular, all, outputs);
            if (all.stream().anyMatch(input -> ids.contains(input.txHash()))) {
                throw new IllegalArgumentException("A batch cannot consume or reference its own outputs");
            }
        } else {
            regular = inputs(body.getInputs());
            all.addAll(regular);
            all.addAll(inputs(body.getReferenceInputs()));
            all.addAll(inputs(body.getCollateral()));
            for (Utxo output : TransactionOutputProjector.projectOutputs(txHash, txBytes, transaction)) {
                outputs.put(output.outpoint(), output);
            }
        }
        Map<String, SubjectKey> subjects = new HashMap<>();
        outputs.values().forEach(output -> subjects.computeIfAbsent(output.address(), address ->
                new SubjectKey(AddressKeyUtil.addrHash28(address), AddressKeyUtil.paymentCred28(address))));
        return new TxProjection(txHash, Collections.unmodifiableSet(regular), Collections.unmodifiableSet(all),
                Collections.unmodifiableMap(outputs), Map.copyOf(subjects), requiresDijkstra);
    }

    private static boolean hasV4Reference(TransactionOutput output) {
        return output != null && output.getScriptRef() != null
                && RawScript.fromScriptRef(output.getScriptRef(), Era.Dijkstra).language() == RawScript.PLUTUS_V4;
    }

    private static void projectMember(RawTx raw, TransactionBody body, Set<String> ids,
                                      Set<Outpoint> regular, Set<Outpoint> all, Map<Outpoint, Utxo> outputs) {
        String id = HexUtil.encodeHexString(raw.txId());
        if (!ids.add(id)) throw new IllegalArgumentException("Duplicate batch id");
        var member = raw.body(Era.Dijkstra);
        for (var input : member.inputs()) {
            var point = TxInRef.from(input).outpoint();
            if (!regular.add(point)) throw new IllegalArgumentException("Duplicate spend " + point);
            all.add(point);
        }
        member.referenceInputs().orElse(List.of()).forEach(input -> all.add(TxInRef.from(input).outpoint()));
        member.collateral().orElse(List.of()).forEach(input -> all.add(TxInRef.from(input).outpoint()));
        var encoded = member.outputs();
        for (int i = 0; i < encoded.size(); i++) {
            var output = TransactionOutputProjector.project(id, i, body.getOutputs().get(i),
                    encoded.get(i).inlineDatumBytes().orElse(null), Era.Dijkstra);
            outputs.put(output.outpoint(), output);
        }
    }

    private static Set<Outpoint> inputs(Collection<TransactionInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return new LinkedHashSet<>();
        }
        Set<Outpoint> projected = new LinkedHashSet<>();
        for (TransactionInput input : inputs) {
            projected.add(Outpoints.of(input.getTransactionId(), input.getIndex()));
        }
        return projected;
    }
}
