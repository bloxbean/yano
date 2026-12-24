package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.PipelinedLeiosFetchAgent.TxsBatch;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.api.SubscriptionHandle;
import com.bloxbean.cardano.yaci.events.api.SubscriptionOptions;
import lombok.extern.slf4j.Slf4j;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.p2p.peer.DefaultPeerClientFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.chain.DijkstraFollower;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** A voter on a private PV12 network. Only a fully applied ranking block starts an election. */
@Slf4j
public final class LeiosDevnetVoter implements AutoCloseable {
    private final DijkstraFollower ledger;
    private final PeerEndpoint upstream;
    private final Supplier<NodeServer> server;
    private final Instant genesis;
    private final long slotMs;
    private final SecretKey key;
    private final byte[] publicKey;
    private final LeiosVoteSigner signer;
    private final SubscriptionHandle subscription;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile LeiosProducer producer;
    private volatile String latestHash;

    public LeiosDevnetVoter(DijkstraFollower ledger, PeerEndpoint upstream, Supplier<NodeServer> server,
                             Instant genesis, long slotMs, Path keyFile, Path journal, byte[] genesisHash, EventBus events) {
        this.ledger = ledger;
        this.upstream = upstream;
        this.server = server;
        this.genesis = genesis;
        this.slotMs = slotMs;
        this.key = LeiosVoteSigner.readKey(keyFile);
        publicKey = new P2(key).serialize();
        signer = LeiosVoteSigner.open(ledger, journal, genesisHash, InstantSource.system());
        try {
            subscription = events.subscribe(BlockAppliedEvent.class, ctx -> onBlock(ctx.event()),
                    SubscriptionOptions.builder().build());
        } catch (RuntimeException failure) {
            signer.close();
            throw failure;
        }
    }

    LeiosProducer attach(SignedBlockBuilder writer) {
        if (producer != null) throw new IllegalStateException("Leios producer already attached");
        writer.enableDijkstraDevnet();
        producer = new LeiosProducer(ledger, writer, genesis.toEpochMilli(), slotMs, InstantSource.system(),
                List.of(upstream), key, signer);
        return producer;
    }

    private void onBlock(BlockAppliedEvent event) {
        latestHash = event.blockHash();
        if (!event.ledgerCommitted() || event.block().getHeader().getHeaderBody().getEbAnnouncement() == null) return;
        if (producer != null && producer.localIssuer(event.block().getHeader().getHeaderBody().getIssuerVkey())) return;
        var arrival = Instant.now();
        long slot = event.slot();
        var hash = event.blockHash();
        worker.execute(() -> {
            try {
                if (hash.equals(latestHash)) consider(hash, slot, arrival);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                log.warn("Skipped devnet vote at slot {}", slot, failure);
            }
        });
    }

    private void consider(String hash, long slot, Instant arrival) throws Exception {
        var tracker = ledger.accounts().getParamTracker();
        int epoch = tracker.getEpochSlotCalc().slotToEpoch(slot);
        var params = tracker.getResolvedParams(epoch);
        var onset = genesis.plusMillis(Math.multiplyExact(slot, slotMs));
        if (arrival.isBefore(onset) || arrival.isAfter(onset.plusMillis(params.getLeiosAnnouncementPeriodLength()))) return;
        var window = LeiosVoteSigner.Window.at(onset, params);
        var committee = new LeiosCommittee(ledger.accounts().leiosStakeForVotingEpoch(epoch));
        var pool = committee.votingPool(publicKey);
        if (pool.isEmpty()) return;
        var parent = RawBlock.of(ledger.chain().getBlock(HexUtil.decodeHexString(hash)));
        var header = parent.rawHeader();
        var announcement = header.ebReferencesAnnouncement().orElseThrow();
        EndorserLimits.checkReferences(Math.toIntExact(announcement.size()), params);
        var point = new LeiosPoint(slot, announcement.hash());
        var handshake = new HandshakeAgent(N2NVersionTableConstant.forLeiosFetch(upstream.protocolMagic()));
        var accepted = new CompletableFuture<Long>();
        handshake.addListener(new HandshakeAgentListener() {
            @Override public void handshakeOk() {
                accepted.complete(handshake.getProtocolVersion().getVersionNumber());
            }
        });
        var fetch = new PipelinedLeiosFetchAgent();
        var client = new TCPNodeClient(upstream.host(), upstream.port(),
                DefaultPeerClientFactory.supervisedNodeClientConfig(), handshake, fetch);
        try {
            client.start();
            if (await(accepted, window) != 16) return;
            var refs = RawEbReferences.of(await(fetch.fetchBlock(point, announcement.size()), window).getCbor());
            if (!Arrays.equals(refs.hash(), announcement.hash()) || refs.span().length() != announcement.size())
                throw new IllegalArgumentException("Wrong endorser references");
            var entries = refs.entries();
            EndorserLimits.checkCount(entries.size());
            long size = 0;
            for (var entry : entries) {
                if (entry.size() <= 0) throw new IllegalArgumentException("Empty transaction");
                size = Math.addExact(size, entry.size());
            }
            if (size > params.getMaxEndorserBlockTxsSize()) throw new IllegalArgumentException("Endorser byte limit");
            var batch = new TxsBatch(LeiosTxBitmap.firstN(entries.size()), size);
            var reply = await(fetch.fetchBlockTxs(point, List.of(batch)).getFirst(), window);
            var txs = new MsgLeiosBlockTxs(reply).getTransactions();
            if (!hash.equals(latestHash)) return;
            var pending = producer;
            if (pending != null) {
                long first = LeiosCommittee.firstCertificateSlot(slot, params, slotMs);
                if (tracker.getEpochSlotCalc().slotToEpoch(first) == epoch)
                    pending.receive(new LeiosProducer.Round(parent, refs, txs, params, committee, window, first));
                return;
            }
            ledger.chain().offerEndorser(header.hash(), refs.span().bytes(), txs);
            BlockProducerHelper.notifyServer(server.get());
            Thread.sleep(Duration.between(Instant.now(), window.opens()));
            if (!hash.equals(latestHash)) return;
            signer.validateAndVote(ledger, pool.get(), key, committee, window, parent, txs, params);
            log.info("Leios vote signed for slot {} by devnet voter", slot);
            BlockProducerHelper.notifyServer(server.get());
        } finally {
            client.shutdown();
        }
    }

    private static <T> T await(CompletableFuture<T> reply, LeiosVoteSigner.Window window) throws Exception {
        return reply.get(Duration.between(Instant.now(), window.closes()).toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override public void close() {
        subscription.close();
        worker.shutdownNow();
        worker.close();
        signer.close();
        ledger.chain().clearElection();
    }
}
