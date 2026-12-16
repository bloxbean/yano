package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.transaction.spec.cert.PoolRegistration;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.api.util.LeiosBls;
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
                var problem = checkKeys(subject);
                if (problem != null) return failure(problem, child);
                continue;
            }
            var failures = check.apply(subject);
            if (!failures.isEmpty()) return failure(failures.getFirst(), child);
        }
        return null;
    }

    // Dijkstra/Rules/Pool.hs checks possession before VRF and BLS uniqueness, in that order.
    private static LedgerFailure checkKeys(CertSubject subject) {
        var registration = (PoolRegistration) subject.certificate();
        var bls = registration.getBlsKey();
        String publicKey = null;
        if (bls != null) {
            publicKey = HexUtil.encodeHexString(bls.getPublicKey());
            try {
                LeiosBls.verifyPossession(publicKey, HexUtil.encodeHexString(bls.getProofOfPossession()));
            } catch (IllegalArgumentException e) {
                return new LedgerFailure(LedgerRuleName.POOL, "BlsKeyInvalidProofOfPossession",
                        LedgerFailure.Phase.PHASE_1, subject.poolId().toString());
            }
        }
        String vrf = HexUtil.encodeHexString(registration.getVrfKeyHash());
        var keys = subject.state().poolRegistrationKeys().require("active and pending pool keys");
        boolean duplicateBls = false;
        for (var entry : keys.entrySet()) {
            if (entry.getKey().equals(subject.poolId())) continue;
            if (entry.getValue().holdsVrf(vrf))
                return ConwayPredicate.VRF_KEY_HASH_ALREADY_REGISTERED.failure(vrf);
            duplicateBls |= entry.getValue().holdsBls(publicKey);
        }
        return duplicateBls ? new LedgerFailure(LedgerRuleName.POOL, "BlsKeyAlreadyRegistered",
                LedgerFailure.Phase.PHASE_1, subject.poolId().toString()) : null;
    }

    private static LedgerFailure failure(LedgerFailure cause, boolean child) {
        var name = cause.constructor();
        if (cause.rule() == LedgerRuleName.GOVCERT) name = name.replaceFirst("^Conway", "Dijkstra");
        var rule = child ? LedgerRuleName.valueOf("SUB" + cause.rule().name()) : cause.rule();
        return new LedgerFailure(rule, name, cause.phase(), cause.detail());
    }
}
