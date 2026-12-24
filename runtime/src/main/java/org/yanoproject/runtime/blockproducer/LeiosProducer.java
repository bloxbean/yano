package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import lombok.extern.slf4j.Slf4j;
import org.rocksdb.RocksDBException;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.chain.DijkstraFollower;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongToIntFunction;

/** One election on the selected Dijkstra tip. Only the producer thread advances the round. */
@Slf4j
final class LeiosProducer implements AutoCloseable {
    private final DijkstraFollower ledger;
    private final SignedBlockBuilder writer;
    private final SecretKey key;
    private final byte[] publicKey;
    private final LeiosVoteSigner signer;
    private final LongToIntFunction epochAt;
    private final SlotClock slots;
    private final long slotMs;
    private final InstantSource clock;
    private final List<PeerEndpoint> peers;
    private final LedgerStakeDataProvider stake;
    private volatile Round received;
    private LeiosPeerVotes remote;
    private Round round;
    private LeiosCommittee.Vote vote;

    record Round(RawBlock parent, RawEbReferences refs, List<byte[]> transactions, ProtocolParamUpdate params,
                 LeiosCommittee committee, LeiosVoteSigner.Window window, long firstSlot) {}

    LeiosProducer(DijkstraFollower ledger, SignedBlockBuilder writer, Path keyFile, Path journal, byte[] genesisHash,
                  long genesisMs, long slotMs, InstantSource clock, List<PeerEndpoint> peers) {
        this(ledger, writer, SlotClock.shelleyOnly(genesisMs, slotMs), clock, peers, LeiosVoteSigner.readKey(keyFile),
                LeiosVoteSigner.open(ledger.chain(), journal, genesisHash, clock));
    }

    LeiosProducer(DijkstraFollower ledger, SignedBlockBuilder writer, SlotClock slots, InstantSource clock,
                  List<PeerEndpoint> peers, SecretKey key, LeiosVoteSigner signer) {
        this.peers = List.copyOf(peers);
        this.ledger = ledger;
        this.stake = new LedgerStakeDataProvider(ledger.accounts());
        this.writer = writer;
        this.slots = slots;
        this.slotMs = slots.slotMillis();
        this.clock = clock;
        this.epochAt = ledger.accounts().getParamTracker().getEpochSlotCalc()::slotToEpoch;
        this.key = key;
        publicKey = new P2(key).serialize();
        this.signer = signer;
    }

    /** Epoch zero precedes genesis materialization. Later slots use the same frozen set as the Praos validator. */
    BlockSigner.VrfSignResult leadership(long slot, double coefficient) {
        int epoch = epochAt.applyAsInt(slot);
        String pool = writer.getIssuerPoolHashHex();
        BigDecimal sigma;
        if (epoch == 0) {
            var initial = DefaultAccountStateStore.genesisPoolStake(BlockProducerHelper.genesisData().shelley());
            sigma = SlotLeaderCheck.relativeStake(initial.get(pool),
                    initial.values().stream().reduce(BigInteger.ZERO, BigInteger::add));
        } else {
            sigma = SlotLeaderCheck.relativeStake(stake.getPoolStake(pool, epoch), stake.getTotalStake(epoch));
        }
        return writer.electedVrf(slot, BigDecimal.valueOf(coefficient), sigma);
    }

    /** Check the active registration before draining the mempool or signing a candidate. */
    void requireRegisteredVrf(long slot) {
        requireRegisteredVrf(ledger, writer, slot);
    }

    static void requireRegisteredVrf(DijkstraFollower ledger, SignedBlockBuilder writer, long slot) {
        int epoch = ledger.accounts().getParamTracker().getEpochSlotCalc().slotToEpoch(slot);
        String pool = writer.getIssuerPoolHashHex();
        var registered = epoch == 0
                ? BlockProducerHelper.genesisData().shelley().pools().stream()
                        .filter(p -> pool.equals(p.poolHash())).map(p -> p.vrfKeyHash()).findFirst()
                : ledger.accounts().getPoolParams(pool, epoch).map(p -> p.vrfKeyHash());
        writer.requireRegisteredVrf(registered.orElseThrow(
                () -> new IllegalStateException("No VRF registration for pool " + pool + " in epoch " + epoch)));
    }

    boolean localIssuer(String issuer) {
        return writer.getIssuerVkeyHex().equalsIgnoreCase(issuer);
    }

    void receive(Round candidate) {
        received = candidate;
    }

    /** A fetched candidate can only replace a round once its announcing block is our selected tip. */
    void select(byte[] tip) {
        if (round != null && !Arrays.equals(tip, round.parent().rawHeader().hash())) clear();
        var candidate = received;
        if (round == null && candidate != null && Arrays.equals(tip, candidate.parent().rawHeader().hash())
                && clock.instant().isBefore(candidate.window().closes())) {
            received = null;
            round = candidate;
            publish();
        }
    }

    boolean pending() {
        return round != null;
    }

    /** Preserve the ordinary block path before the pool registration reaches the voting snapshot. */
    DevnetBlockBuilder.BlockBuildResult announce(long number, long slot, byte[] previous, List<byte[]> selected,
                                                    BlockSigner.VrfSignResult proof) {
        if (selected.isEmpty()) return null;
        int epoch = epochAt.applyAsInt(slot);
        var tracker = ledger.accounts().getParamTracker();
        // The first Dijkstra boundary freezes the mark for the following epoch.
        // A direct PV12 start already has its genesis committee.
        if (epoch > 0 && tracker.getProtocolMajor(epoch - 1) == 11) return null;
        var params = tracker.getResolvedParams(epoch);
        long first = LeiosCommittee.firstCertificateSlot(slot, params, slotMs);
        if (epochAt.applyAsInt(first) != epoch) return null;
        var committee = new LeiosCommittee(ledger.accounts().leiosStakeForVotingEpoch(epoch));
        if (!committee.eligible(writer.getIssuerPoolHashHex(), publicKey)) return null;
        var onset = Instant.ofEpochMilli(slots.slotStartMillis(slot));
        long period = params.getLeiosAnnouncementPeriodLength();
        if (clock.instant().isAfter(onset.plusMillis(period))) return null;
        var window = LeiosVoteSigner.Window.at(onset, params);
        var txs = selected.stream().map(EndorserCandidate::blockTransaction).toList();
        RawEbReferences refs;
        try {
            refs = EndorserCandidate.references(txs, params);
        } catch (IllegalArgumentException exceedsEndorserLimits) {
            return null;
        }
        var result = writer.buildAnnouncingBlock(number, slot, previous, refs, proof);
        round = new Round(RawBlock.of(result.blockCbor()), refs, txs, params, committee, window, first);
        return result;
    }

    /** A missed round releases the mempool for ordinary inclusion. */
    boolean waiting(long slot) {
        if (round == null) return false;
        var parent = round.parent().rawHeader();
        var tip = ledger.chain().getTip();
        if (tip == null || !Arrays.equals(tip.getBlockHash(), parent.hash())
                || epochAt.applyAsInt(slot) != epochAt.applyAsInt(parent.slot())) {
            clear();
            return false;
        }
        var now = clock.instant();
        if (vote == null && !now.isBefore(round.window().opens())) {
            if (!now.isBefore(round.window().closes())) return false;
            try {
                vote = signer.validateAndVote(ledger, writer.getIssuerPoolHashHex(), key, round.committee(),
                        round.window(), round.parent(), round.transactions(), round.params());
                log.info("Leios vote signed for slot {}", parent.slot());
            } catch (RocksDBException | RuntimeException failure) {
                vote = null;
                log.warn("Skipping Leios vote at slot {}", parent.slot(), failure);
                return false;
            }
        }
        return slot < round.firstSlot();
    }

    Round candidate() {
        return round;
    }

    DevnetBlockBuilder.BlockBuildResult certify(long slot, BlockSigner.VrfSignResult proof) {
        if (vote == null) return null;
        var votes = remote.withLocal(vote);
        if (!round.committee().hasQuorum(votes.keySet(), round.params())) {
            log.info("No Leios quorum for slot {}, resuming ordinary inclusion", round.parent().rawHeader().slot());
            return null;
        }
        return writer.buildCertifyingBlock(round.parent(), slot, round.committee(), List.copyOf(votes.values()),
                round.params(), slotMs, epochAt, proof);
    }

    void publish() {
        ledger.chain().offerEndorser(round.parent().rawHeader().hash(), round.refs().span().bytes(), round.transactions());
        remote = new LeiosPeerVotes(round, clock);
        peers.forEach(remote::listen);
    }

    void clear() {
        if (remote != null) remote.close();
        remote = null;
        ledger.chain().clearElection();
        round = null;
        vote = null;
    }

    @Override public void close() {
        clear();
        signer.close();
    }
}
