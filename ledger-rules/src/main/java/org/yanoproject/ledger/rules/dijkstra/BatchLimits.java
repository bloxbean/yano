package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawValue;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.ConwayParams;
import org.yanoproject.ledger.rules.conway.tx.AddressBytes;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.RawTransaction;
import org.yanoproject.ledger.rules.conway.utxo.UtxoRule;

import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;

/** W49 SUBUTXO checks value size first. UTXO checks the minimum coin first and includes collateral return. */
final class BatchLimits {
    private BatchLimits() {}

    static LedgerFailure outputs(RawTx member, boolean child, ConwayParams pp, ValidationEnv env) {
        var body = member.body(Era.Dijkstra);
        int network = env.networkId() == NetworkId.MAINNET ? 1 : 0;
        boolean small = false;
        boolean large = false;
        boolean bootstrap = false;
        boolean wrong = false;
        for (var output : Stream.concat(body.outputs().stream(), body.collateralReturn().stream()).toList()) {
            var value = LedgerValue.fromRaw(RawValue.of(output.value()));
            var minimum = UtxoRule.minUtxo(pp, output.span().length());
            small |= value.coin().compareTo(minimum) < 0 || !value.assetsNonNegative();
            large |= BigInteger.valueOf(value.serializedSize()).compareTo(pp.maxValSize()) > 0;
            byte[] address = output.addressBytes().orElseThrow();
            bootstrap |= AddressBytes.isBootstrap(address)
                    && AddressBytes.bootstrapAttrsSize(address) > AddressBytes.MAX_BOOTSTRAP_ATTRS_SIZE;
            wrong |= AddressBytes.network(address) != network;
        }
        if (small && !child) return failure(child, "BabbageOutputTooSmallUTxO");
        if (large) return failure(child, "OutputTooBigUTxO");
        if (bootstrap) return failure(child, "OutputBootAddrAttrsTooBig");
        if (small) return failure(child, "BabbageOutputTooSmallUTxO");
        if (wrong) return failure(child, "WrongNetwork");
        if (body.networkId().orElse(network) != network) return failure(child, "WrongNetworkInTxBody");
        if (body.collateralReturn().isPresent()) {
            int type = (body.collateralReturn().get().addressBytes().orElseThrow()[0] & 0xff) >>> 4;
            if (type == 4 || type == 5) return failure(child, "PtrPresentInCollateralReturn");
        }
        return null;
    }

    static LedgerFailure transaction(RawTx tx, ConwayParams pp) {
        if (BigInteger.valueOf(RawTransaction.sizeForFee(tx)).compareTo(pp.maxTxSize()) > 0) {
            return failure(false, "MaxTxSizeUTxO");
        }
        var total = ExecutionUnitTotal.dijkstra(tx);
        if (total.memory().compareTo(pp.maxTxExMem()) > 0 || total.steps().compareTo(pp.maxTxExSteps()) > 0) {
            return failure(false, "ExUnitsTooBigUTxO");
        }
        int count = tx.body(Era.Dijkstra).collateral().orElse(List.of()).size();
        if (BigInteger.valueOf(count).compareTo(pp.maxCollateralInputs()) > 0) {
            return failure(false, "TooManyCollateralInputs");
        }
        return null;
    }

    static LedgerFailure failure(boolean child, String name) {
        return new LedgerFailure(child ? LedgerRuleName.SUBUTXO : LedgerRuleName.UTXO,
                child ? "Sub" + name : name, LedgerFailure.Phase.PHASE_1, "Dijkstra");
    }
}
