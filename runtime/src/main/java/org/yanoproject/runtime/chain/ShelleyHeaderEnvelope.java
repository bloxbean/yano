package org.yanoproject.runtime.chain;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

/** ChainSync and LeiosNotify both carry [header type, tag 24(original header bytes)]. */
public final class ShelleyHeaderEnvelope {
    private ShelleyHeaderEnvelope() {}

    public static byte[] encode(Era era, byte[] header) {
        // The two Byron block variants share one header type.
        var wrapped = new Array();
        wrapped.add(new UnsignedInteger(era.getValue() - 1));
        var bytes = new ByteString(header);
        bytes.setTag(24L);
        wrapped.add(bytes);
        return CborSerializationUtil.serialize(wrapped);
    }
}
