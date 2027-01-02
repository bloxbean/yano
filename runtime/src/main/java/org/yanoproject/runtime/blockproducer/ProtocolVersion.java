package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.spec.Era;
import org.yanoproject.ledger.rules.TransactionEra;
import org.yanoproject.runtime.era.EraBoundary;

/**
 * Protocol version stamped into produced block headers.
 */
public record ProtocolVersion(long major, long minor) {
    public ProtocolVersion {
        if (major <= 0) {
            throw new IllegalArgumentException("protocol major version must be positive");
        }
        if (minor < 0) {
            throw new IllegalArgumentException("protocol minor version must be non-negative");
        }
    }

    Era requireWriterEra() {
        return TransactionEra.forProtocol(major).orElseThrow(() ->
                new EraBoundary.UnsupportedEra("Unsupported block production protocol " + major));
    }
}
