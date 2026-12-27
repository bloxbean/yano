package org.yanoproject.ledger.rules.conway.failure;

import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.conway.utxow.WitnessNeeds;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Dijkstra's guarding purpose (tag 6) comes after the six Conway purposes the redeemer payloads name. */
class GuardingPurposeTest {

    private static final String HASH = "ab".repeat(28);

    @Test
    void namesAMissingGuardingRedeemer() {
        var missing = new PredicatePayload.MissingRedeemer(
                new PurposeItem.Untyped(WitnessNeeds.GUARDING, HASH), HASH);

        assertEquals("(DijkstraGuarding (AsItem " + HASH + "), " + HASH + ")", missing.toString());
    }

    @Test
    void namesAnExtraGuardingRedeemer() {
        assertEquals("DijkstraGuarding (AsIx 2)",
                new PredicatePayload.RedeemerIndex(WitnessNeeds.GUARDING, 2).toString());
    }
}
