package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlockBody;
import com.bloxbean.cardano.client.transaction.raw.RawLeiosCertificate;

final class CertifyingBody {
    private CertifyingBody() {}

    static RawBlockBody encode(RawLeiosCertificate certificate) {
        throw new UnsupportedOperationException("Certifying blocks require the CCL #774 unified writer");
    }
}
