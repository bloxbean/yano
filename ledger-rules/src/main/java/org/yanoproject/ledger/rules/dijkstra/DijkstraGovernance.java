package org.yanoproject.ledger.rules.dijkstra;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.conway.gov.GovChecks;
import org.yanoproject.ledger.rules.conway.gov.GovRule;
import org.yanoproject.ledger.rules.conway.gov.GovSubject;
import org.yanoproject.ledger.rules.conway.gov.ProposalSubject;
import org.yanoproject.ledger.rules.conway.gov.Proposals;
import org.yanoproject.ledger.rules.conway.ruleset.ConwayRuleSet;
import org.yanoproject.ledger.rules.conway.ruleset.ConwayRuleSets;
import org.yanoproject.ledger.rules.conway.ruleset.ConwayScopes;
import org.yanoproject.ledger.rules.conway.ruleset.Scope;
import org.yanoproject.ledger.rules.conway.tx.RawGovernance;
import org.yanoproject.ledger.rules.effects.TxEffectsDeriver;
import org.yanoproject.ledger.rules.view.model.GovActionId;

import java.util.List;
import java.util.stream.Stream;

/** Dijkstra/Rules/{Gov,SubGov}.hs both use conwayGovTransition, with Dijkstra's ppuWellFormed. */
final class DijkstraGovernance {
    private static final ConwayRuleSet RULES = ConwayRuleSets.forProtocol(11).orElseThrow();
    private static final List<Integer> NON_ZERO_KEYS =
            Stream.concat(GovChecks.NON_ZERO_KEYS.stream(), Stream.of(17, 8, 7)).toList();

    private DijkstraGovernance() {}

    static LedgerFailure apply(RawTx member, boolean child, DijkstraEntities entities, Proposals proposals) {
        var body = member.body(Era.Dijkstra);
        if (body.votingProcedures().isEmpty() && body.proposalProcedures().isEmpty()) return null;
        var raw = RawGovernance.accepted(body);
        var inputs = new GovSubject.TransitionContext(entities.env(), entities.params(), 12, entities.preState(), raw);
        var id = HexUtil.encodeHexString(member.txId());
        var gov = new GovSubject(inputs, entities.certState().current(), proposals, id);
        var failure = check(ConwayScopes.GOV, gov, child);
        if (failure != null) return failure;
        for (var proposal : raw.proposals()) {
            var subject = new ProposalSubject(gov, proposal, new GovActionId(id, proposal.index()));
            failure = check(ConwayScopes.GOV_PROPOSAL, subject, child);
            if (failure != null) return failure;
        }
        if (!raw.votes().isEmpty()) {
            failure = check(ConwayScopes.GOV_VOTES, GovRule.votes(gov, raw.votes()), child);
            if (failure != null) return failure;
        }
        entities.certState(entities.certState().step(TxEffectsDeriver.governanceChanges(
                id, body, raw, entities.params(), entities.env())));
        return null;
    }

    private static <S> LedgerFailure check(Scope<S> scope, S subject, boolean child) {
        var rule = child ? LedgerRuleName.SUBGOV : LedgerRuleName.GOV;
        for (var unit : RULES.units(scope)) {
            if (unit instanceof GovChecks.MalformedProposal && subject instanceof ProposalSubject p) {
                var update = p.proposal().paramUpdate();
                if (update == null) continue;
                var bad = update.malformedDijkstraKeys(p.proposal().paramUpdateSpan(), NON_ZERO_KEYS);
                if (!bad.isEmpty()) return new LedgerFailure(rule, "MalformedProposal",
                        LedgerFailure.Phase.PHASE_1, "Malformed parameter keys " + bad);
                continue;
            }
            var failures = unit.apply(subject);
            if (failures.isEmpty()) continue;
            var first = failures.getFirst();
            return new LedgerFailure(rule, first.constructor(), first.phase(), first.detail());
        }
        return null;
    }
}
