package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.conway.certs.CertSubject;
import org.yanoproject.ledger.rules.conway.certs.CertsRule;
import org.yanoproject.ledger.rules.conway.certs.PoolChecks;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.ruleset.ConwayRuleSets;

/** Dijkstra CERT and SUBCERT share Conway DELEG and GOVCERT and use the Dijkstra POOL rule. */
final class DijkstraCertificates {
    private DijkstraCertificates() {}

    static LedgerFailure check(CertSubject subject, boolean child) {
        // Pin just the shared leaf predicates. Never run a Conway transition or its state step.
        var scope = CertsRule.scopeOf(subject.raw());
        for (var check : ConwayRuleSets.forProtocol(11).orElseThrow().units(scope)) {
            if (check instanceof PoolChecks.CostTooLow) continue;
            if (check instanceof PoolChecks.VrfKeyHashAlreadyRegistered) {
                String vrf = HexUtil.encodeHexString(subject.raw().pool().vrfKeyHash());
                var owner = subject.state().poolByVrfKeyHash(vrf).orElseThrowUnavailable();
                if (owner.isPresent() && !owner.get().equals(subject.poolId()))
                    return failure(ConwayPredicate.VRF_KEY_HASH_ALREADY_REGISTERED.failure(vrf), child);
                continue;
            }
            var failures = check.apply(subject);
            if (!failures.isEmpty()) return failure(failures.getFirst(), child);
        }
        return null;
    }

    private static LedgerFailure failure(LedgerFailure cause, boolean child) {
        var name = cause.constructor();
        if (cause.rule() == LedgerRuleName.GOVCERT) name = name.replaceFirst("^Conway", "Dijkstra");
        var rule = child ? LedgerRuleName.valueOf("SUB" + cause.rule().name()) : cause.rule();
        return new LedgerFailure(rule, name, cause.phase(), cause.detail());
    }
}
