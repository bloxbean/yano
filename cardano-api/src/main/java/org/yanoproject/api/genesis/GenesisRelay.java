package org.yanoproject.api.genesis;

/** A Shelley relay. Address relays may carry both IP families in a single entry. */
public record GenesisRelay(String type, String host, Integer port, String ipv6) {
    public GenesisRelay(String type, String host, Integer port) {
        this(type, host, port, host != null && host.contains(":") ? host : null);
    }
}
