package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

import java.util.HashSet;
import java.util.List;

/** Build the ordered availability commitment after selection. Does not reserve transactions or vote. */
final class EndorserCandidate {
    private EndorserCandidate() {}

    static RawEbReferences references(List<byte[]> selected, ProtocolParamUpdate params) {
        var entries = new Map();
        var ids = new HashSet<String>();
        long total = 0;
        for (var tx : selected) {
            total = Math.addExact(total, tx.length);
            if (total > params.getMaxEndorserBlockTxsSize())
                throw new IllegalArgumentException("Endorser transaction byte limit");
            if (!ids.add(HexUtil.encodeHexString(RawTx.of(tx).txId())))
                throw new IllegalArgumentException("Duplicate endorser transaction ID");
            entries.put(new ByteString(Blake2bUtil.blake2bHash256(tx)), new UnsignedInteger(tx.length));
        }
        // The ledger uses an ordered map. Canonical key sorting would change execution order.
        var encoded = CborSerializationUtil.serialize(entries, false);
        if (encoded.length > params.getMaxEndorserBlockReferencesSize())
            throw new IllegalArgumentException("Endorser reference byte limit");
        return RawEbReferences.of(encoded);
    }
}
