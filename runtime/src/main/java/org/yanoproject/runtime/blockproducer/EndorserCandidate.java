package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.runtime.sync.validation.EndorserLimits;

import com.bloxbean.cardano.client.transaction.raw.RawTx;
import java.io.ByteArrayOutputStream;
import java.util.List;

/** Build the ordered availability commitment after selection. Does not reserve transactions or vote. */
final class EndorserCandidate {
    private EndorserCandidate() {}

    /** Commit to Dijkstra block form, preserving the signed components byte for byte. */
    static byte[] blockTransaction(byte[] submission) {
        var tx = RawTx.of(submission);
        var out = new ByteArrayOutputStream(submission.length + 1);
        out.write(0x84);
        out.writeBytes(tx.body().bytes());
        out.writeBytes(tx.witnessSet().bytes());
        tx.auxData().ifPresentOrElse(aux -> out.writeBytes(aux.bytes()), () -> out.write(0xf6));
        out.write(tx.isValid() ? 0xf5 : 0xf4);
        return out.toByteArray();
    }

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
