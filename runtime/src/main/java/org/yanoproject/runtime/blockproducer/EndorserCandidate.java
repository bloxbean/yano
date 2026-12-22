package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.runtime.sync.validation.EndorserLimits;

import java.util.List;

/** Build the ordered availability commitment after selection. Does not reserve transactions or vote. */
final class EndorserCandidate {
    private EndorserCandidate() {}

    static RawEbReferences references(List<byte[]> selected, ProtocolParamUpdate params) {
        EndorserLimits.checkCount(selected.size());
        EndorserLimits.checkTransactions(selected, params);
        var entries = new Map();
        for (var tx : selected) {
            entries.put(new ByteString(Blake2bUtil.blake2bHash256(tx)), new UnsignedInteger(tx.length));
        }
        // The ledger uses an ordered map. Canonical key sorting would change execution order.
        var encoded = CborSerializationUtil.serialize(entries, false);
        EndorserLimits.checkReferences(encoded.length, params);
        return RawEbReferences.of(encoded);
    }
}
