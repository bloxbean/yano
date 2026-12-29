package org.yanoproject.ledger.rules.phase2;

import org.yanoproject.ledger.rules.conway.tx.RawRedeemer;
import org.yanoproject.ledger.rules.conway.tx.RawScript;

import java.util.OptionalInt;

/** One phase-one-resolved purpose. The child index is empty for the parent. */
public record DijkstraScript(String bodyId, OptionalInt child, RawRedeemer redeemer, RawScript script) {}
