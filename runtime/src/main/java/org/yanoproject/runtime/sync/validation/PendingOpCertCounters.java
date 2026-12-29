package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.yaci.core.storage.ChainState;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Praos updates the issue number after each accepted header. The account store
 * only sees applied bodies. Index the selected suffix between those cursors,
 * never a candidate that is still being validated.
 */
final class PendingOpCertCounters {
    private final ChainState chain;
    private final Map<String, Long> counters = new HashMap<>();
    private byte[] indexedHash;
    private int indexedEpoch;

    PendingOpCertCounters(ChainState chain) {
        this.chain = chain;
    }

    synchronized Long forParent(long number, byte[] parentHash, int epoch, String issuer) {
        var body = chain.getTip();
        var head = chain.getHeaderTip();
        if (body == null || head == null || head.getBlockNumber() <= body.getBlockNumber()
                || head.getBlockNumber() != number - 1 || !Arrays.equals(head.getBlockHash(), parentHash)) {
            return null;
        }
        if (epoch == indexedEpoch && Arrays.equals(parentHash, indexedHash)) return counters.get(issuer);

        var parent = ShelleyHeaderView.read(chain.getBlockHeader(parentHash));
        byte[] previous = parent.prevHash().orElseThrow();
        if (epoch != indexedEpoch || !Arrays.equals(previous, indexedHash)) {
            // First use, epoch change or branch switch. Walk the selected ancestry
            // newest first so an older rotation cannot overwrite a later one.
            indexedHash = null;
            counters.clear();
            for (long height = number - 2; height > body.getBlockNumber(); height--) {
                var earlier = ShelleyHeaderView.read(chain.getBlockHeader(previous));
                counters.putIfAbsent(LedgerStateHeaderValidationLedgerViewProvider.poolHash(earlier.issuerVkey()),
                        earlier.sequenceNumber());
                previous = earlier.prevHash().orElseThrow();
            }
        }
        counters.put(LedgerStateHeaderValidationLedgerViewProvider.poolHash(parent.issuerVkey()),
                parent.sequenceNumber());
        indexedHash = parentHash.clone();
        indexedEpoch = epoch;
        return counters.get(issuer);
    }
}
