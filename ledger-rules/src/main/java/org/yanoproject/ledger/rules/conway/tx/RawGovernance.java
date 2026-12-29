package org.yanoproject.ledger.rules.conway.tx;

import com.bloxbean.cardano.client.transaction.raw.RawTxBody;
import org.yanoproject.ledger.rules.view.model.GovActionId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/** The GOV signal shared by Conway and Dijkstra, after the era-specific decoder has checked the body. */
public record RawGovernance(Map<RawVoter, SortedMap<GovActionId, Integer>> votes, List<RawProposal> proposals) {
    public static RawGovernance accepted(RawTxBody body) {
        var votes = new TreeMap<RawVoter, SortedMap<GovActionId, Integer>>();
        body.votingProcedures().ifPresent(view -> {
            for (var voter : view.voters()) {
                var ids = new TreeMap<GovActionId, Integer>(RawTransaction.GOV_ACTION_ID_ORDER);
                voter.votes().forEach(vote -> ids.put(RawProposal.govActionId(vote.getKey()), vote.getValue().vote()));
                votes.put(RawVoter.of(voter.voter()), Collections.unmodifiableSortedMap(ids));
            }
        });
        List<RawProposal> proposals = new ArrayList<>();
        body.proposalProcedures().ifPresent(views -> views
                .forEach(view -> proposals.add(RawProposal.accepted(view, proposals.size()))));
        return new RawGovernance(Collections.unmodifiableMap(votes), List.copyOf(proposals));
    }
}
