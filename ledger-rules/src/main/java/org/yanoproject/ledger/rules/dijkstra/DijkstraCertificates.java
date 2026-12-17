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

import java.util.List;

/** Dijkstra CERT and SUBCERT share Conway DELEG and GOVCERT and use the Dijkstra POOL rule. */
final class DijkstraCertificates {
    private DijkstraCertificates() {}

    static void check(CertSubject subject, boolean child, List<LedgerFailure> failures) {
        // Pin just the shared leaf predicates. Never run a Conway transition or its state step.
        var scope = CertsRule.scopeOf(subject.raw());
        for (var check : ConwayRuleSets.forProtocol(11).orElseThrow().units(scope)) {
            if (check instanceof PoolChecks.CostTooLow) continue;
            if (check instanceof PoolChecks.VrfKeyHashAlreadyRegistered) {
                checkKeys(subject, child, failures);
                continue;
            }
            for (var problem : check.apply(subject)) failures.add(failure(problem, child));
        }
    }

    // Dijkstra/Rules/Pool.hs checks possession before VRF and BLS uniqueness, in that order.
    private static void checkKeys(CertSubject subject, boolean child, List<LedgerFailure> failures) {
        var registration = (PoolRegistration) subject.certificate();
        var bls = registration.getBlsKey();
        String publicKey = null;
        String proof = null;
        if (bls != null) {
            publicKey = HexUtil.encodeHexString(bls.getPublicKey());
            proof = HexUtil.encodeHexString(bls.getProofOfPossession());
            try {
                LeiosBls.verifyPossession(publicKey, proof);
            } catch (IllegalArgumentException e) {
                failures.add(blsFailure("BlsKeyInvalidProofOfPossession", subject, publicKey, proof, child));
            }
        }
        String vrf = HexUtil.encodeHexString(registration.getVrfKeyHash());
        var keys = subject.state().poolRegistrationKeys().require("active and pending pool keys");
        boolean duplicateBls = false;
        boolean duplicateVrf = false;
        for (var entry : keys.entrySet()) {
            if (entry.getKey().equals(subject.poolId())) continue;
            duplicateVrf |= entry.getValue().holdsVrf(vrf);
            duplicateBls |= entry.getValue().holdsBls(publicKey);
        }
        if (duplicateVrf) failures.add(failure(ConwayPredicate.VRF_KEY_HASH_ALREADY_REGISTERED.failure(subject.poolId() + " VRF " + vrf), child));
        if (duplicateBls) failures.add(blsFailure("BlsKeyAlreadyRegistered", subject, publicKey, proof, child));
    }

    private static LedgerFailure blsFailure(String name, CertSubject subject, String key, String proof, boolean child) {
        return failure(new LedgerFailure(LedgerRuleName.POOL, name, LedgerFailure.Phase.PHASE_1,
                subject.poolId() + " BLS " + key + " proof " + proof), child);
    }

    private static LedgerFailure failure(LedgerFailure cause, boolean child) {
        var name = cause.constructor();
        if (cause.rule() == LedgerRuleName.GOVCERT) name = name.replaceFirst("^Conway", "Dijkstra");
        if (cause.rule() == LedgerRuleName.DELEG && name.equals("StakeKeyRegisteredDELEG"))
            name = "DelegAccountAlreadyRegistered";
        var rule = child ? LedgerRuleName.valueOf("SUB" + cause.rule().name()) : cause.rule();
        return new LedgerFailure(rule, name, cause.phase(), cause.detail());
    }
}
