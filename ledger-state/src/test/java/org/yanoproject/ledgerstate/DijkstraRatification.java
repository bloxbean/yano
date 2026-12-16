package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.DrepVoteThresholds;
import com.bloxbean.cardano.yaci.core.model.PoolVotingThresholds;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionId;
import com.bloxbean.cardano.yaci.core.model.governance.GovActionType;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.yanoproject.ledgerstate.DefaultAccountStateStore.DeltaOp;
import org.yanoproject.ledgerstate.DijkstraRewardUpdate.Ratio;
import org.yanoproject.ledgerstate.governance.GovernanceStateStore;
import org.yanoproject.ledgerstate.governance.model.CommitteeMemberRecord;

import java.math.BigInteger;
import java.util.List;

/** Inputs frozen before the boundary and the decisions of the next completed W49 pulser. */
record DijkstraRatification(List<Ratio> poolThresholds, List<Ratio> drepThresholds, int minSize, int maxTerm,
                            Ratio quorum, List<Member> committee, int dormant, BigInteger donations,
                            List<String> roots, List<Vote> votes, List<String> ratified, List<String> expired,
                            BigInteger treasury, BigInteger reserves) {
    record Member(int kind, String hash, int expiry, int hotType, String hot, boolean resigned) {}
    record Vote(String tx, int index, int role, String voter, int choice) {}

    ProtocolParamUpdate parameters(int size) {
        var d = drepThresholds;
        var p = poolThresholds;
        return ProtocolParamUpdate.builder().leiosCommitteeSize(size)
                .committeeMinSize(minSize).committeeMaxTermLength(maxTerm)
                .drepVotingThresholds(DrepVoteThresholds.builder()
                        .dvtMotionNoConfidence(d.get(0).unit()).dvtCommitteeNormal(d.get(1).unit())
                        .dvtCommitteeNoConfidence(d.get(2).unit()).dvtUpdateToConstitution(d.get(3).unit())
                        .dvtHardForkInitiation(d.get(4).unit()).dvtPPNetworkGroup(d.get(5).unit())
                        .dvtPPEconomicGroup(d.get(6).unit()).dvtPPTechnicalGroup(d.get(7).unit())
                        .dvtPPGovGroup(d.get(8).unit()).dvtTreasuryWithdrawal(d.get(9).unit()).build())
                .poolVotingThresholds(PoolVotingThresholds.builder()
                        .pvtMotionNoConfidence(p.get(0).unit()).pvtCommitteeNormal(p.get(1).unit())
                        .pvtCommitteeNoConfidence(p.get(2).unit()).pvtHardForkInitiation(p.get(3).unit())
                        .pvtPPSecurityGroup(p.get(4).unit()).build()).build();
    }

    void seed(GovernanceStateStore gov, int epoch, WriteBatch batch, List<DeltaOp> delta) throws RocksDBException {
        gov.storeNumDormantEpochs(dormant, batch, delta);
        gov.accumulateDonation(epoch, donations, batch, delta);
        gov.storeCommitteePresent(quorum != null, batch, delta);
        if (quorum != null) gov.storeCommitteeThreshold(quorum.numerator(), quorum.denominator(), batch, delta);
        for (var member : committee) {
            gov.storeCommitteeMember(member.kind(), member.hash(), new CommitteeMemberRecord(member.hotType(),
                    member.hot(), member.expiry(), member.resigned()), batch, delta);
        }
        var purposes = List.of(GovActionType.PARAMETER_CHANGE_ACTION, GovActionType.HARD_FORK_INITIATION_ACTION,
                GovActionType.UPDATE_COMMITTEE, GovActionType.NEW_CONSTITUTION);
        for (int i = 0; i < roots.size(); i++) {
            if (roots.get(i) == null) continue;
            var parts = roots.get(i).split("#");
            gov.storeLastEnactedAction(purposes.get(i), parts[0], Integer.parseInt(parts[1]), batch, delta);
        }
        for (var vote : votes) {
            gov.storeVote(vote.tx(), vote.index(), vote.role(), vote.voter(), vote.choice(), batch, delta, null);
        }
    }

    static String id(GovActionId action) {
        return action.getTransactionId() + "#" + action.getGov_action_index();
    }
}
