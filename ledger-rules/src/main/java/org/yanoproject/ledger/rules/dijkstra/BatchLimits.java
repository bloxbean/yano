package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.spec.NetworkId;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawValue;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.ConwayParams;
import org.yanoproject.ledger.rules.conway.tx.AddressBytes;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.utxo.UtxoRule;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

/** W49 SUBUTXO checks value size first. UTXO checks the minimum coin first and includes collateral return. */
final class BatchLimits {
    private BatchLimits() {}

    static void outputs(RawTx member, boolean child, ConwayParams pp, ValidationEnv env,
                        LedgerFailure childSpend, List<LedgerFailure> failures) {
        var body = member.body(Era.Dijkstra);
        int network = env.networkId() == NetworkId.MAINNET ? 1 : 0;
        var small = new ArrayList<String>();
        var large = new ArrayList<String>();
        var bootstrap = new ArrayList<String>();
        var wrong = new TreeSet<String>();
        for (var output : Stream.concat(body.outputs().stream(), body.collateralReturn().stream()).toList()) {
            var value = LedgerValue.fromRaw(RawValue.of(output.value()));
            var minimum = UtxoRule.minUtxo(pp, output.span().length());
            byte[] address = output.addressBytes().orElseThrow();
            if (value.coin().compareTo(minimum) < 0 || !value.assetsNonNegative())
                small.add(HexUtil.encodeHexString(address) + " " + value + " minimum Coin " + minimum);
            if (BigInteger.valueOf(value.serializedSize()).compareTo(pp.maxValSize()) > 0)
                large.add("(" + value.serializedSize() + "," + pp.maxValSize() + ") "
                        + HexUtil.encodeHexString(address) + " " + value);
            if (AddressBytes.isBootstrap(address)
                    && AddressBytes.bootstrapAttrsSize(address) > AddressBytes.MAX_BOOTSTRAP_ATTRS_SIZE)
                bootstrap.add(HexUtil.encodeHexString(AddressBytes.bootstrapRoot(address)));
            if (AddressBytes.network(address) != network) {
                var hash = AddressBytes.isBootstrap(address) ? AddressBytes.bootstrapRoot(address)
                        : Arrays.copyOfRange(address, 1, 29);
                wrong.add(HexUtil.encodeHexString(hash));
            }
        }
        if (!small.isEmpty() && !child) failures.add(failure(false, "BabbageOutputTooSmallUTxO", small.toString()));
        if (!large.isEmpty()) failures.add(failure(child, "OutputTooBigUTxO", large.reversed().toString()));
        if (child && body.inputs().isEmpty()) failures.add(failure(true, "InputSetEmptyUTxO"));
        if (childSpend != null) failures.add(childSpend);
        if (!bootstrap.isEmpty()) failures.add(failure(child, "OutputBootAddrAttrsTooBig", bootstrap.toString()));
        if (!small.isEmpty() && child) failures.add(failure(true, "BabbageOutputTooSmallUTxO", small.toString()));
        if (!wrong.isEmpty()) failures.add(failure(child, "WrongNetwork", wrong.toString()));
        if (body.networkId().orElse(network) != network)
            failures.add(failure(child, "WrongNetworkInTxBody", network == 0 ? "Mainnet, Testnet" : "Testnet, Mainnet"));
        if (body.collateralReturn().isPresent()) {
            var address = body.collateralReturn().get().addressBytes().orElseThrow();
            int type = (address[0] & 0xff) >>> 4;
            if (type == 4 || type == 5) failures.add(failure(child, "PtrPresentInCollateralReturn",
                    HexUtil.encodeHexString(Arrays.copyOfRange(address, 1, 29))));
        }
    }

    static LedgerFailure transaction(RawTx tx, ConwayParams pp, ExecutionUnitTotal total, int size) {
        if (BigInteger.valueOf(size).compareTo(pp.maxTxSize()) > 0) {
            return failure(false, "MaxTxSizeUTxO", "Size " + size + ", maximum " + pp.maxTxSize());
        }
        if (total.memory().compareTo(pp.maxTxExMem()) > 0 || total.steps().compareTo(pp.maxTxExSteps()) > 0) {
            return failure(false, "ExUnitsTooBigUTxO", "Used " + total.memory() + " memory, " + total.steps()
                    + " steps, maximum " + pp.maxTxExMem() + " memory, " + pp.maxTxExSteps() + " steps");
        }
        int count = tx.body(Era.Dijkstra).collateral().orElse(List.of()).size();
        if (BigInteger.valueOf(count).compareTo(pp.maxCollateralInputs()) > 0) {
            return failure(false, "TooManyCollateralInputs", "Count " + count + ", maximum " + pp.maxCollateralInputs());
        }
        return null;
    }

    static LedgerFailure failure(boolean child, String name) {
        return failure(child, name, "Dijkstra");
    }

    static LedgerFailure failure(boolean child, String name, String detail) {
        return new LedgerFailure(child ? LedgerRuleName.SUBUTXO : LedgerRuleName.UTXO,
                child ? "Sub" + name : name, LedgerFailure.Phase.PHASE_1, detail);
    }
}
