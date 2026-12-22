package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.effects.IntraTxFold;
import org.yanoproject.ledger.rules.effects.TxEffects;
import org.yanoproject.ledger.rules.view.model.Outpoints;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One atomic batch. Output indices restart at zero under each member's own original body hash. */
final class DijkstraEffects {
    private DijkstraEffects() {}

    static DijkstraChecks.Applied derive(RawTx parent, List<RawTx> batch, IntraTxFold fold,
                                         Map<TxInRef, UtxoEntry> collateral, long referenceBytes,
                                         ExecutionUnitTotal units, boolean legacyMode) {
        TransactionBody decoded;
        try {
            decoded = Transaction.deserialize(parent.span().bytes(), Era.Dijkstra).getBody();
        } catch (CborDeserializationException e) {
            throw new TxDecodingException("Cannot decode Dijkstra effects", e);
        }
        String id = fold.txId();
        var top = parent.body(Era.Dijkstra);
        List<UtxoEntry> produced = new ArrayList<>();
        if (!parent.isValid()) {
            var consumed = collateral.keySet().stream().map(TxInRef::outpoint).toList();
            top.collateralReturn().ifPresent(raw -> produced.add(new UtxoEntry(
                    Outpoints.of(id, Math.min(top.outputs().size(), 0xffff)), decoded.getCollateralReturn(),
                    raw.inlineDatumBytes().orElse(null))));
            return new DijkstraChecks.Applied(new TxEffects(id, false, consumed, produced, List.of()),
                    DijkstraChecks.collateral(parent, collateral).adaBalance(), BigInteger.ZERO, referenceBytes, units, false);
        }
        List<Outpoint> consumed = new ArrayList<>();
        BigInteger donation = BigInteger.ZERO;
        for (int i = 0; i < batch.size(); i++) {
            var member = batch.get(i);
            var body = member.body(Era.Dijkstra);
            var typed = member == parent ? decoded : decoded.getSubTransactions().get(i).getBody();
            var hash = HexUtil.encodeHexString(member.txId());
            donation = donation.add(body.donation().orElse(BigInteger.ZERO));
            body.inputs().forEach(input -> consumed.add(TxInRef.from(input).outpoint()));
            var outputs = body.outputs();
            for (int j = 0; j < outputs.size(); j++) {
                TransactionOutput output = typed.getOutputs().get(j);
                produced.add(new UtxoEntry(Outpoints.of(hash, j), output, outputs.get(j).inlineDatumBytes().orElse(null)));
            }
        }
        return new DijkstraChecks.Applied(new TxEffects(id, true, consumed, produced, fold.changes()),
                top.fee().orElseThrow(), donation, referenceBytes, units, legacyMode);
    }
}
