package org.yanoproject.ledger.rules.conway.tx;

import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScriptEvaluator;

import java.util.Optional;
import java.util.Set;

final class DijkstraNativeEvaluator {
    private DijkstraNativeEvaluator() {}

    static Optional<Boolean> evaluate(NativeScript script, Set<String> keys, Long start, Long end, Set<Credential> guards) {
        return Optional.of(NativeScriptEvaluator.evaluateDijkstra(script, keys, start, end, guards));
    }
}
