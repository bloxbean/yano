package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.State;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.keepalive.KeepAliveAgent;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.leiosnotify.LeiosNotifyState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Live availability probe. Offers are untrusted and never select or certify a block. */
class LeiosNotifyTest {
    private record Offer(LeiosPoint point, long size) {}

    @Test
    @EnabledIfSystemProperty(named = "yano.musashi", matches = "true")
    void liveOfferAndFetchOnOneConnection() throws Exception {
        verifyOffer("leios-node.play.dev.cardano.org", 3001, 240);
    }

    static LeiosPoint verifyOffer(String host, int port, int waitSeconds) throws Exception {
        var handshake = new HandshakeAgent(N2NVersionTableConstant.forLeiosFetch(164));
        var notifications = new LeiosNotifyAgent();
        var fetch = new PipelinedLeiosFetchAgent();
        var keepAlive = new KeepAliveAgent();
        var client = new TCPNodeClient(host, port,
                DefaultPeerClientFactory.supervisedNodeClientConfig(), handshake, keepAlive, notifications, fetch);
        var accepted = new CompletableFuture<Long>();
        var offered = new CompletableFuture<Offer>();
        var done = new CompletableFuture<Void>();
        handshake.addListener(new HandshakeAgentListener() {
            public void handshakeOk() { accepted.complete(handshake.getProtocolVersion().getVersionNumber()); }
        });
        notifications.addListener(new LeiosNotifyAgentListener() {
            private Offer latest;
            private LeiosPoint transactions;

            @Override public void onBlockTxsOffer(LeiosPoint point) {
                transactions = point;
                match();
            }

            @Override public void onBlockOffer(LeiosPoint point, long size) {
                latest = new Offer(point, size);
                match();
            }

            private void match() {
                if (latest != null && latest.point().equals(transactions)) {
                    notifications.stopAutoRequestNext();
                    offered.complete(latest);
                }
            }
            @Override public void onDisconnect() {
                // Session.start() resets agents through disconnected() before attaching the first channel.
                if (accepted.isDone()) onNotifyError(new IllegalStateException("LeiosNotify disconnected"));
            }
            @Override public void onNotifyError(Throwable error) {
                offered.completeExceptionally(error);
                done.completeExceptionally(error);
            }
            @Override public void onStateUpdate(State before, State after) {
                if (after == LeiosNotifyState.StDone) done.complete(null);
            }
        });
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            client.start();
            assertThat(accepted.get(20, TimeUnit.SECONDS)).isEqualTo(16L);
            // A quiet relay can take several slots to advertise a matching pair.
            timer.scheduleWithFixedDelay(keepAlive::sendNextMessage, 10, 10, TimeUnit.SECONDS);
            notifications.start();
            var offer = offered.get(waitSeconds, TimeUnit.SECONDS);
            assertThat(offer.size()).isBetween(1L, 1_000_000L);
            var references = fetch.fetchBlock(offer.point(), offer.size()).get(20, TimeUnit.SECONDS).getCbor();
            assertThat(references.length).isEqualTo(offer.size());
            var raw = RawEbReferences.of(references);
            assertThat(raw.hash()).isEqualTo(offer.point().getEbHash());
            assertThat(raw.entries()).isNotEmpty();
            var entry = raw.entries().getLast();
            assertThat(entry.size()).isBetween(1L, 500_000L);
            var window = LeiosTxBitmap.fromIndices(raw.entries().size() - 1);
            var replies = fetch.fetchBlockTxs(offer.point(), List.of(new TxsBatch(window, entry.size())));
            var txs = new MsgLeiosBlockTxs(replies.getFirst().get(20, TimeUnit.SECONDS)).getTransactions();
            assertThat(txs).hasSize(1);
            assertThat(txs.getFirst().length).isEqualTo(entry.size());
            assertThat(Blake2bUtil.blake2bHash256(txs.getFirst())).isEqualTo(entry.txHash());
            notifications.shutdown();
            done.get(10, TimeUnit.SECONDS);
            return offer.point();
        } finally {
            client.shutdown();
        }
    }
}
