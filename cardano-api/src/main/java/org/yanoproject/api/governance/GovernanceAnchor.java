package org.yanoproject.api.governance;

import java.util.HexFormat;
import java.util.Objects;

/** A governance metadata reference. Keep the exact URL and the 32-byte data hash. */
public record GovernanceAnchor(String url, String dataHash) {
    public GovernanceAnchor {
        Objects.requireNonNull(url, "url");
        if (dataHash.length() != 64) throw new IllegalArgumentException("Expected a 32-byte anchor data hash");
        dataHash = HexFormat.of().formatHex(HexFormat.of().parseHex(dataHash));
    }
}
