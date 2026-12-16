package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.types.UnitInterval;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import static java.math.BigInteger.*;
import static org.assertj.core.api.Assertions.*;

class LeiosCommitteeTest {
    private final ProtocolParamUpdate params = ProtocolParamUpdate.builder()
            .leiosAnnouncementPeriodLength(300L).leiosVotePeriodLength(99L).leiosDiffusionPeriodLength(2L)
            .leiosQuorumStakeThreshold(new UnitInterval(TWO, valueOf(3))).build();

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

    private RawBlock read(int n) throws IOException {
        try (var stream = getClass().getResourceAsStream("/dijkstra/musashi-w49/block-" + n + ".cbor")) {
            return RawBlock.of(stream.readAllBytes());
        }
    }

    private static SecretKey secret(int id) {
        var key = new SecretKey();
        byte[] seed = new byte[32];
        seed[0] = (byte) id;
        key.keygen(seed);
        return key;
    }

    private static P1 sign(byte[] message, SecretKey key) {
        return new P1().hash_to(message, "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(key);
    }

    private static Candidate candidate(String id, SecretKey key, SecretKey prover) {
        var vk = key == null ? null : new P2(key);
        var proof = vk == null ? null : new P1().hash_to(vk.compress(),
                "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(prover);
        return new Candidate(id.repeat(28), ONE, new PoolRegistrationData(ZERO, ZERO, ONE, ZERO, ZERO, "",
                Set.of(), null, vk == null ? null : HexUtil.encodeHexString(vk.serialize()),
                proof == null ? null : HexUtil.encodeHexString(proof.serialize()), 5));
    }
}
