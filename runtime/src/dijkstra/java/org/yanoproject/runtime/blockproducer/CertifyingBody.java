package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlockBody;
import com.bloxbean.cardano.client.transaction.raw.RawLeiosCertificate;

import java.util.List;

final class CertifyingBody {
    private CertifyingBody() {}

    static RawBlockBody encode(RawLeiosCertificate certificate) {
        return RawBlockBody.dijkstra(List.of(), certificate, null);
    }
}
