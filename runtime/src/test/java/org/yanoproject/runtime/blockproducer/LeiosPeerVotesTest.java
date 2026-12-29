package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosCommittee.Vote;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.*;

class LeiosPeerVotesTest {
    @Test
    void combineDistinctSeatsOnlyInTheSelectedRoundAndCheckAggregate() throws Exception {
        var first = secret(1);
        var second = secret(2);
        var a = candidate("11", first, first);
        var b = candidate("22", second, second);
        var committee = new LeiosCommittee(new LeiosStakeSnapshot(30, 374, 2, List.of(b, a)));
        var parent = read(31395);
        var hash = parent.rawHeader().hash();
        var params = enactedParameters();
        var txs = transactions31396();
        var window = new LeiosVoteSigner.Window(Instant.EPOCH, Instant.EPOCH.plusSeconds(4));
        var round = new LeiosProducer.Round(parent, EndorserCandidate.references(txs, params), txs,
                params, committee, window, 655229);
        var time = new AtomicReference<>(Instant.EPOCH.minusMillis(1));
        var local = new Vote(a.poolId(), sign(hash, first).compress());
        var remote = new Vote(b.poolId(), sign(hash, second).compress());
        var encoded = committee.encodeVote(hash, remote);
        var wrong = committee.encodeVote(new byte[32], new Vote(b.poolId(), sign(new byte[32], second).compress()));
        try (var peers = new LeiosPeerVotes(round, time::get)) {
            peers.accept(List.of(encoded));
            assertThat(peers.withLocal(local)).hasSize(1);
            time.set(Instant.EPOCH);
            assertThatThrownBy(() -> peers.accept(List.of(wrong))).hasMessageContaining("point");
            var badSeat = encoded.getCbor();
            badSeat[35] = 0;
            assertThatThrownBy(() -> peers.accept(List.of(LeiosRawCbor.of(badSeat)))).hasMessageContaining("signature");
            assertThat(peers.withLocal(local)).hasSize(1);
            peers.accept(List.of(encoded, encoded, committee.encodeVote(hash, local)));
            var collected = peers.withLocal(local);
            assertThat(collected).hasSize(2);
            assertThat(committee.hasQuorum(collected.keySet(), params)).isTrue();
            var cert = committee.certify(parent, round.firstSlot(), List.copyOf(collected.values()), params,
                    1000, LeiosVoteFixture::musashiEpoch);
            assertThat(cert.signers()).containsExactly((byte) 0xc0);
        }
        time.set(window.closes().plusMillis(params.getLeiosDiffusionPeriodLength()));
        try (var peers = new LeiosPeerVotes(round, time::get)) {
            peers.accept(List.of(encoded));
            assertThat(peers.withLocal(local)).hasSize(1);
        }
    }
}
