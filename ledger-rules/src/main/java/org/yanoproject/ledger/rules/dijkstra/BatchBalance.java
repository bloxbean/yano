package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawValue;
import org.yanoproject.api.model.ReferenceScriptParams;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.conway.ConwayParams;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.ledger.rules.conway.utxo.MinFee;
import org.yanoproject.ledger.rules.conway.utxo.ValueBalance;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.PoolId;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** W49 Dijkstra/UTxO.hs. Resolve spending inputs once against the original view, then balance all bodies together. */
final class BatchBalance {
    private long referenceBytes;
    private ReferenceScriptParams referenceParams;

    void chargeReference(int size, int count) {
        referenceBytes = Math.addExact(referenceBytes, (long) size * count);
    }

    long referenceBytes() {
        return referenceBytes;
    }

    LedgerFailure checkReferenceLimit(LedgerView view) {
        if (referenceBytes == 0) return null;
        var params = view.referenceScripts().require("Dijkstra reference script parameters");
        if (referenceBytes > params.maxBytesPerTx()) {
            return new LedgerFailure(LedgerRuleName.LEDGER, "DijkstraTxRefScriptsSizeTooBig",
                    LedgerFailure.Phase.PHASE_1, "Supplied " + referenceBytes + ", maximum " + params.maxBytesPerTx());
        }
        referenceParams = params;
        return null;
    }

    LedgerFailure checkFee(RawTx tx, int size, ExecutionUnitTotal units, ConwayParams pp) {
        var minimum = MinFee.linearFee(pp, size)
                .add(MinFee.scriptFee(pp.priceMem(), pp.priceSteps(), units.memory(), units.steps()));
        if (referenceBytes > 0) {
            minimum = minimum.add(MinFee.tierRefScriptFee(referenceParams, pp.minFeeRefScriptCostPerByte(), referenceBytes));
        }
        var actual = tx.body(Era.Dijkstra).fee().orElseThrow();
        return actual.compareTo(minimum) < 0 ? ConwayPredicate.FEE_TOO_SMALL.failure(
                "Supplied " + actual + ", required " + minimum) : null;
    }

    // Process children first. New pools cost a single deposit and are already registered for the parent.
    static void checkConservation(List<RawTx> batch, Map<TxInRef, UtxoEntry> resolved,
                                           LedgerView view, ConwayParams pp, boolean legacy, List<LedgerFailure> failures) {
        if (!batch.getLast().isValid()) return;
        var total = LedgerValue.ZERO;
        var pools = new HashSet<PoolId>();
        for (var member : batch) {
            var body = member.body(Era.Dijkstra);
            var net = LedgerValue.signedMint(body.mint());
            for (var input : body.inputs()) {
                var output = resolved.get(TxInRef.from(input)).output();
                net = net.add(LedgerValue.of(output.getValue()));
            }
            var coin = body.fee().orElse(BigInteger.ZERO).negate();
            int stake = 0;
            int dreps = 0;
            int newPools = 0;
            for (var output : body.outputs()) {
                net = net.subtract(LedgerValue.fromRaw(RawValue.of(output.value())));
            }
            for (var withdrawal : body.withdrawals()) coin = coin.add(withdrawal.coin());
            for (var deposit : body.directDeposits()) coin = coin.subtract(deposit.coin());
            coin = coin.subtract(body.donation().orElse(BigInteger.ZERO));
            int proposals = body.proposalProcedures().orElse(List.of()).size();
            for (var cert : body.certificates()) {
                switch (cert.kind()) {
                    case REG_CERT, STAKE_REG_DELEG_CERT, VOTE_REG_DELEG_CERT, STAKE_VOTE_REG_DELEG_CERT -> stake++;
                    case REG_DREP_CERT -> dreps++;
                    case POOL_REGISTRATION -> {
                        var id = PoolId.of(cert.poolKeyHash());
                        if (pools.add(id) && view.pool(id).orElseThrowUnavailable().isEmpty()) newPools++;
                    }
                    // Both refunds are explicit in PV12. Certificate rules separately check entitlement.
                    case UNREG_CERT, UNREG_DREP_CERT -> coin = coin.add(cert.coin());
                    default -> { }
                }
            }
            var deposits = ValueBalance.registrationDeposits(pp, stake, dreps, newPools, proposals);
            net = net.add(LedgerValue.ofCoin(coin.subtract(deposits)));
            total = total.add(net);
            if (member == batch.getLast()) {
                if (!total.equals(LedgerValue.ZERO)) failures.add(imbalance("ValueNotConservedUTxO", total));
                if (legacy && !net.equals(LedgerValue.ZERO)) failures.add(imbalance("ValueNotConservedInLegacyMode", net));
            }
        }
    }

    private static LedgerFailure imbalance(String constructor, LedgerValue net) {
        return new LedgerFailure(LedgerRuleName.UTXO, constructor, LedgerFailure.Phase.PHASE_1, net.toString());
    }
}
