package org.yanoproject.ledger.rules.dijkstra;

import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.conway.utxow.UtxowSubject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** The batch shares script bytes. Keep their sources separate even when the hashes match. */
final class BatchScripts {
    private final Map<String, RawScript> provided = new HashMap<>();
    private final Set<String> witnessed = new HashSet<>();
    private final Set<String> referenced = new HashSet<>();
    private final Set<String> needed = new HashSet<>();

    void witness(RawScript script) {
        witnessed.add(script.hashHex());
        provided.put(script.hashHex(), script);
    }

    void reference(RawScript script) {
        referenced.add(script.hashHex());
        provided.put(script.hashHex(), script);
    }

    RawScript get(String hash) {
        return provided.get(hash);
    }

    Set<Integer> languages(Set<String> hashes) {
        var languages = new HashSet<Integer>();
        for (var hash : hashes) {
            var script = provided.get(hash);
            if (script != null && script.isPlutus()) languages.add(script.language());
        }
        return languages;
    }

    void require(Set<String> hashes) {
        needed.addAll(hashes);
    }

    // Dijkstra/Rules/Utxow.hs passes the union across all levels to babbageMissingScripts.
    LedgerFailure checkCoverage() {
        var required = UtxowSubject.difference(needed, referenced);
        var extra = UtxowSubject.difference(witnessed, required);
        if (!extra.isEmpty()) return ConwayPredicate.EXTRANEOUS_SCRIPT_WITNESSES.failure(extra.toString());
        var missing = UtxowSubject.difference(required, witnessed);
        return missing.isEmpty() ? null : ConwayPredicate.MISSING_SCRIPT_WITNESSES.failure(missing.toString());
    }
}
