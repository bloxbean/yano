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
import org.yanoproject.ledger.rules.conway.utxo.UtxoRule;

import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;

/** W49 SUBUTXO checks value size first. UTXO checks the minimum coin first and includes collateral return. */
final class BatchLimits {
    private BatchLimits() {}

    static void outputs(RawTx member, boolean child, ConwayParams pp, ValidationEnv env,
                        LedgerFailure childSpend, List<LedgerFailure> failures) {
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
        if (small && !child) failures.add(failure(false, "BabbageOutputTooSmallUTxO"));
        if (large) failures.add(failure(child, "OutputTooBigUTxO"));
        if (child && body.inputs().isEmpty()) failures.add(failure(true, "InputSetEmptyUTxO"));
        if (childSpend != null) failures.add(childSpend);
        if (bootstrap) failures.add(failure(child, "OutputBootAddrAttrsTooBig"));
        if (small && child) failures.add(failure(true, "BabbageOutputTooSmallUTxO"));
        if (wrong) failures.add(failure(child, "WrongNetwork"));
        if (body.networkId().orElse(network) != network) failures.add(failure(child, "WrongNetworkInTxBody"));
        if (body.collateralReturn().isPresent()) {
            int type = (body.collateralReturn().get().addressBytes().orElseThrow()[0] & 0xff) >>> 4;
            if (type == 4 || type == 5) failures.add(failure(child, "PtrPresentInCollateralReturn"));
        }
    }

    static LedgerFailure transaction(RawTx tx, ConwayParams pp, ExecutionUnitTotal total, int size) {
        if (BigInteger.valueOf(size).compareTo(pp.maxTxSize()) > 0) {
            return failure(false, "MaxTxSizeUTxO");
        }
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
