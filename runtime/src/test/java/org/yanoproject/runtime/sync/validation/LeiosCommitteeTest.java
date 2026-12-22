package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;

import java.io.IOException;
import java.math.BigInteger;
import java.util.List;

import static java.math.BigInteger.*;
import static org.assertj.core.api.Assertions.*;
import static org.yanoproject.runtime.sync.validation.LeiosVoteFixture.*;

class LeiosCommitteeTest {
    private final ProtocolParamUpdate params = ProtocolParamUpdate.builder()
            .leiosAnnouncementPeriodLength(300L).leiosVotePeriodLength(99L).leiosDiffusionPeriodLength(2L)
            .leiosQuorumStakeThreshold(new UnitInterval(TWO, valueOf(3))).build();

    @Test
    void verifiesHistoricalMusashiCertificateAgainstFrozenStakeAndRegistrationProofs() throws Exception {
        var effective = enactedParameters();
        var snapshot = epoch14Snapshot();
        assertThat(snapshot.pools()).hasSize(109);
        assertThat(snapshot.pools()).filteredOn(p -> p.registration().blsPublicKey() != null).hasSize(106);
        assertThat(snapshot.pools().stream().map(pool -> pool.stake()).reduce(ZERO, BigInteger::add))
                .isEqualTo(valueOf(345_255_629_213_869L));
        var committee = new LeiosCommittee(snapshot);
        var parent = checkedBlock(14498, "6a1e3953e3b70080a7f3495ef1ab37ef69ed941cdb7ea338ab5b0ff5668a74ff");
        var child = checkedBlock(14499, "e610636b4431f6fbed71f8a4444365d34c62b5737cf0da4c9520f9dac28c8b02");
        committee.verify(parent, child, effective, 1000, LeiosVoteFixture::musashiEpoch);
        var certificate = child.leiosCertificate().orElseThrow();
        var belowThreshold = certificate.signers().clone();
        belowThreshold[0] &= 0x7f;
        assertThatThrownBy(() -> committee.verifySigners(belowThreshold, certificate.signature(),
                parent.rawHeader().hash(), effective)).hasMessageContaining("quorum");
        assertThatThrownBy(() -> committee.verifySigners(certificate.signers(), certificate.signature(),
                child.rawHeader().hash(), effective)).hasMessageContaining("signature");
    }

    @Test
    void verifiesTheOriginalReplayPairOnlyWithItsFrozenCommittee() throws Exception {
        var parent = checkedBlock(31395, "1d73a1bfef1098e730613e3bd7c7bf69dac4601b75819dc0a98710f1604c9541");
        var child = checkedBlock(31396, "87e58b937624d22eaf29d48e316655f4b8ed576d17b6ce3bb7cea1a4911e28e2");
        var effective = enactedParameters();
        var snapshot = epoch30Snapshot();
        var committee = new LeiosCommittee(snapshot);
        committee.verify(parent, child, effective, 1000, LeiosVoteFixture::musashiEpoch);
        var old = new LeiosCommittee(epoch14Snapshot());
        assertThatThrownBy(() -> old.verify(parent, child, effective, 1000, LeiosVoteFixture::musashiEpoch))
                .hasMessageContaining("epoch");
    }

    @Test
    void exactQuorumAndSigningPoint() {
        var key1 = secret(1);
        var key2 = secret(2);
        var first = candidate("11", key1, key1);
        var second = candidate("22", key2, key2);
        var empty = candidate("33", null, null);
        var committee = new LeiosCommittee(6, 2, 2, List.of(empty, second, first));
        var msg = new byte[32];
        byte[] sig = sign(msg, key1).add(sign(msg, key2)).compress();
        byte[] both = {(byte) 0xc0};
        committee.verifySigners(both, sig, msg, params);
        assertThatThrownBy(() -> committee.verifySigners(new byte[]{(byte) 0x80}, sig, msg, params))
                .hasMessageContaining("quorum");
        assertThatThrownBy(() -> committee.verifySigners(new byte[2], sig, msg, params))
                .hasMessageContaining("bitmap");
        msg[0] = 1;
        assertThatThrownBy(() -> committee.verifySigners(both, sig, msg, params))
                .hasMessageContaining("signature");
        var expired = new LeiosCommittee(7, 2, 3, List.of(first, second, empty));
        assertThatThrownBy(() -> expired.verifySigners(both, sig, msg, params)).hasMessageContaining("without key");
        assertThatThrownBy(() -> new LeiosCommittee(6, 2, 3, List.of(first, candidate("44", key1, key1))))
                .hasMessageContaining("ownership");
        assertThatThrownBy(() -> new LeiosCommittee(6, 2, 3, List.of(candidate("44", key1, key2))))
                .hasMessageContaining("proof");
    }

    @Test
    void rotatingKeysAreBoundToTheirOwnVotingSet() {
        var oldKey = secret(1);
        var newKey = secret(2);
        var old = candidate("11", oldKey, oldKey);
        var next = candidate("11", newKey, newKey);
        var before = new LeiosCommittee(new LeiosStakeSnapshot(6, 4, 1, List.of(old)));
        var after = new LeiosCommittee(new LeiosStakeSnapshot(7, 4, 1, List.of(next)));
        byte[] signer = {(byte) 0x80};
        byte[] message = new byte[32];
        var previousVote = sign(message, oldKey).compress();
        var newVote = sign(message, newKey).compress();
        before.verifySigners(signer, previousVote, message, params);
        after.verifySigners(signer, newVote, message, params);
        assertThatThrownBy(() -> before.verifySigners(signer, newVote, message, params)).hasMessageContaining("signature");
        assertThatThrownBy(() -> after.verifySigners(signer, previousVote, message, params)).hasMessageContaining("signature");
    }

    @Test
    void roundsUpAndRejectsCrossEpochBeforeSignature() throws Exception {
        assertThatThrownBy(() -> LeiosCommittee.checkTiming(1, 2, params, 1000)).hasMessageContaining("early");
        LeiosCommittee.checkTiming(1, 3, params, 1000);
        var committee = new LeiosCommittee(6, 2, 0, List.of());
        var parent = read(31395);
        var child = read(31396);
        assertThatThrownBy(() -> committee.verify(parent, child, params, 1000, slot -> slot < 655229 ? 6 : 7))
                .hasMessageContaining("epoch");
        assertThatThrownBy(() -> committee.verify(parent, child, params, 1000, slot -> 6))
                .hasMessageContaining("bitmap");
    }

    @Test
    void buildAnOrderIndependentCertificateAndRejectMisattributedOrStaleVotes() throws IOException {
        var parent = read(31395);
        var first = secret(1);
        var second = secret(2);
        var a = candidate("11", first, first);
        var b = candidate("22", second, second);
        var committee = new LeiosCommittee(6, 2, 3, List.of(b, candidate("33", null, null), a));
        var v1 = new LeiosCommittee.Vote(a.poolId(), sign(parent.rawHeader().hash(), first).compress());
        var v2 = new LeiosCommittee.Vote(b.poolId(), sign(parent.rawHeader().hash(), second).compress());
        var cert = committee.certify(parent, 655229, List.of(v2, v1), params, 1000, slot -> 6);
        assertThat(cert.signers()).containsExactly((byte) 0xc0);
        var expected = committee.certify(parent, 655229, List.of(v1, v2), params, 1000, slot -> 6);
        assertThat(cert.signature()).isEqualTo(expected.signature());
        var swapped = List.of(new LeiosCommittee.Vote(a.poolId(), v2.signature()),
                new LeiosCommittee.Vote(b.poolId(), v1.signature()));
        assertThatThrownBy(() -> committee.certify(parent, 655229, swapped, params, 1000, slot -> 6))
                .hasMessageContaining("signature");
        var outsider = new LeiosCommittee.Vote("44".repeat(28), v1.signature());
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(outsider, v2), params, 1000, slot -> 6))
                .hasMessageContaining("outside committee");
        var missingKey = new LeiosCommittee.Vote("33".repeat(28), v1.signature());
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(missingKey, v2), params, 1000, slot -> 6))
                .hasMessageContaining("without key");
        var stale = new LeiosCommittee.Vote(a.poolId(), sign(new byte[32], first).compress());
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(stale, v2), params, 1000, slot -> 6))
                .hasMessageContaining("signature");
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(v1, v1), params, 1000, slot -> 6))
                .hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(v1), params, 1000, slot -> 6))
                .hasMessageContaining("quorum");
        assertThatThrownBy(() -> committee.certify(parent, 655206, List.of(v1, v2), params, 1000, slot -> 6))
                .hasMessageContaining("early");
        assertThatThrownBy(() -> committee.certify(parent, 655229, List.of(v1, v2), params, 1000,
                slot -> slot < 655229 ? 6 : 7)).hasMessageContaining("epoch");
    }
}
