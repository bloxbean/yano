package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawValue;
import com.bloxbean.cardano.client.transaction.spec.Value;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.ConwayParams;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.utxo.MinFee;
import org.yanoproject.ledger.rules.conway.utxo.ValueBalance;
import org.yanoproject.ledger.rules.view.LedgerStateUnavailableException;
import org.yanoproject.ledger.rules.view.LedgerView;
import org.yanoproject.ledger.rules.view.model.PoolId;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;

/** W49 Dijkstra/UTxO.hs. Resolve spending inputs once against the original view, then balance all bodies together. */
final class BatchBalance {
    private LedgerValue inputs = LedgerValue.ZERO;
    private long referenceBytes;

    void chargeReference(int size, int count) {
        referenceBytes += (long) size * count;
    }

    LedgerFailure checkFee(RawTx tx, int size, ExecutionUnitTotal units, ConwayParams pp, ProtocolParams params) {
        var minimum = MinFee.linearFee(pp, size)
                .add(MinFee.scriptFee(pp.priceMem(), pp.priceSteps(), units.memory(), units.steps()));
        if (referenceBytes > 0) {
            var stride = params.getRefScriptCostStride();
            var multiplier = params.getRefScriptCostMultiplier();
            if (stride == null || stride <= 0 || multiplier == null || multiplier.signum() <= 0) {
                throw new LedgerStateUnavailableException("Missing Dijkstra reference-script fee tiers");
            }
            minimum = minimum.add(MinFee.tierRefScriptFee(stride, multiplier, pp.minFeeRefScriptCostPerByte(),
                    referenceBytes));
        }
        var actual = tx.body(Era.Dijkstra).fee().orElseThrow();
        return actual.compareTo(minimum) < 0 ? ConwayPredicate.FEE_TOO_SMALL.failure(
                "Supplied " + actual + ", required " + minimum) : null;
    }

    void consume(Value value) {
        inputs = inputs.add(LedgerValue.of(value));
    }

    boolean conserved(List<RawTx> batch, LedgerView view, ConwayParams pp) {
        var net = inputs;
        var coin = batch.getLast().body(Era.Dijkstra).fee().orElseThrow().negate();
        var pools = new HashSet<PoolId>();
        int stake = 0;
        int dreps = 0;
        int proposals = 0;
        for (var member : batch) {
            var body = member.body(Era.Dijkstra);
            net = net.add(LedgerValue.signedMint(body.mint()));
            for (var output : body.outputs()) {
                net = net.subtract(LedgerValue.fromRaw(RawValue.of(output.value())));
            }
            for (var withdrawal : body.withdrawals()) coin = coin.add(withdrawal.coin());
            for (var deposit : body.directDeposits()) coin = coin.subtract(deposit.coin());
            coin = coin.subtract(body.donation().orElse(BigInteger.ZERO));
            proposals += body.proposalProcedures().orElse(List.of()).size();
            for (var cert : body.certificates()) {
                switch (cert.kind()) {
                    case REG_CERT, STAKE_REG_DELEG_CERT, VOTE_REG_DELEG_CERT, STAKE_VOTE_REG_DELEG_CERT -> stake++;
                    case REG_DREP_CERT -> dreps++;
                    case POOL_REGISTRATION -> {
                        var id = PoolId.of(cert.poolKeyHash());
                        if (view.pool(id).orElseThrowUnavailable().isEmpty()) pools.add(id);
                    }
                    // Both refunds are explicit in PV12. Certificate rules separately check entitlement.
                    case UNREG_CERT, UNREG_DREP_CERT -> coin = coin.add(cert.coin());
                    default -> { }
                }
            }
        }
        var deposits = ValueBalance.registrationDeposits(pp, stake, dreps, pools.size(), proposals);
        return net.assets().isEmpty() && net.coin().add(coin).equals(deposits);
    }
}
