package org.yanoproject.ledger.rules;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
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

    /** Only a compatibility check. An ambiguous envelope (e.g. a V4 script_ref) still needs ledger validation. */
    public static boolean hasPostConwayFields(byte[] txBytes) {
        return RawTx.eraOf(txBytes, Era.Conway).getValue() >= Era.Dijkstra.getValue();
    }
}
