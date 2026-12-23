package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgentListener;
import lombok.extern.slf4j.Slf4j;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.chain.ShelleyHeaderEnvelope;
import org.yanoproject.runtime.sync.validation.LeiosCommittee.Vote;

import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A single election. Only the first verified vote per seat can contribute weight across all peers. */
@Slf4j
final class LeiosPeerVotes implements AutoCloseable {
    private final LeiosProducer.Round round;
    private final InstantSource clock;
    private final Instant deadline;
    private final LeiosRawCbor announcement;
    private final byte[] hash;
    private final List<TCPNodeClient> clients = new ArrayList<>();
    private final Map<String, Vote> votes = new ConcurrentHashMap<>();

    LeiosPeerVotes(LeiosProducer.Round round, InstantSource clock) {
        this.round = round;
        this.clock = clock;
        this.deadline = round.window().closes().plusMillis(round.params().getLeiosDiffusionPeriodLength());
        announcement = LeiosRawCbor.of(ShelleyHeaderEnvelope.encode(Era.Dijkstra, round.parent().header().bytes()));
        hash = round.parent().rawHeader().hash();
    }

    void listen(PeerEndpoint peer) {
        var handshake = new HandshakeAgent(N2NVersionTableConstant.forLeiosFetch(peer.protocolMagic()));
        var notify = new LeiosNotifyAgent();
        var client = new TCPNodeClient(peer.host(), peer.port(), DefaultPeerClientFactory.supervisedNodeClientConfig(),
                handshake, notify);
        handshake.addListener(new HandshakeAgentListener() {
            @Override public void handshakeOk() {
                if (handshake.getProtocolVersion().getVersionNumber() == 16) notify.start();
            }
        });
        notify.addListener(new LeiosNotifyAgentListener() {
            private boolean announced;

            @Override public void onBlockAnnouncement(LeiosRawCbor value) {
                announced = announcement.equals(value);
            }

            @Override public void onVotes(List<LeiosRawCbor> incoming) {
                if (!announced) return;
                try {
                    accept(incoming);
                } catch (RuntimeException invalid) {
                    notify.stopAutoRequestNext();
                    log.debug("Rejected Leios vote from {}", peer.displayName(), invalid);
                }
            }
        });
        clients.add(client);
        try {
            client.start();
        } catch (RuntimeException unavailable) {
            log.warn("Cannot collect votes from {}", peer.displayName(), unavailable);
        }
    }

    void accept(List<LeiosRawCbor> incoming) {
        var now = clock.instant();
        if (now.isBefore(round.window().opens()) || !now.isBefore(deadline)) return;
        for (var encoded : incoming) {
            var vote = round.committee().decodeVote(hash, encoded);
            if (!clock.instant().isBefore(deadline)) return;
            votes.putIfAbsent(vote.poolId(), vote);
        }
    }

    Map<String, Vote> withLocal(Vote local) {
        var collected = new HashMap<>(votes);
        collected.put(local.poolId(), local);
        return collected;
    }

    @Override public void close() {
        clients.forEach(TCPNodeClient::shutdown);
    }
}
