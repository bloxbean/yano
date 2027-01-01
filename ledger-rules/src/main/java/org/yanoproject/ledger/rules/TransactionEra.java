package org.yanoproject.ledger.rules;

import com.bloxbean.cardano.client.spec.Era;
import org.yanoproject.ledger.rules.conway.ruleset.ConwayRuleSets;

import java.util.Optional;

/** Transaction formats supported by the active ledger. Use the effective protocol, never a header advertisement. */
public final class TransactionEra {
    private TransactionEra() {
    }

    /** Only map versions with a known transaction codec and rule set. */
    public static Optional<Era> forProtocol(long major) {
        if (major == 12) return Optional.of(Era.Dijkstra);
        var conway = ConwayRuleSets.SUPPORTED;
        if (major >= conway.min() && major <= conway.max()) return Optional.of(Era.Conway);
        return Optional.empty();
    }

    /** A lower bound for excluding newer transactions from legacy paths, not a decoder selection. */
    public static boolean isDijkstraOrLater(Era era) {
        // CCL leaves the era unset for a transaction with no era-specific fields.
        return era != null && era.getValue() >= Era.Dijkstra.getValue();
    }
}
