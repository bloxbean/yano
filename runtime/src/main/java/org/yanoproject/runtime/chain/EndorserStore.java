package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockRequest;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongToIntFunction;

/** Chain storage only. The validation and era gate still owns live application. */
public interface EndorserStore extends ChainState, PointRollbackCapable, ArchiveChainStateCapabilities {
    void storeCertifiedBlock(byte[] child, byte[] references, List<byte[]> transactions);
    byte[] companion(byte[] hash);

    static Block readCertifiedBlock(ChainState state, byte[] hash) {
        if (!(state instanceof EndorserStore store))
            throw new IllegalStateException("Chain storage does not support certified blocks");
        return store.readCertifiedBlock(hash);
    }

    static Block decodeCompleteBlock(ChainState state, byte[] bytes) {
        return StoredBlockUtil.decodeCompleteBlock(bytes, hash -> readCertifiedBlock(state, hash));
    }

    /** Discard speculative headers before requesting new ranges on a replacement connection. */
    default void resumeAt(Point point) {
        synchronized (this) {
            var tip = getTip();
            var headers = getHeaderTip();
            if (tip == null || tip.getSlot() != point.getSlot()
                    || !Arrays.equals(tip.getBlockHash(), HexUtil.decodeHexString(point.getHash()))
                    || headers == null || headers.getBlockNumber() < tip.getBlockNumber()
                    || getBlockHeader(tip.getBlockHash()) == null
                    || !Arrays.equals(getBlockHeaderByNumber(tip.getBlockNumber()), getBlockHeader(tip.getBlockHash())))
                throw new IllegalStateException("Invalid availability cursor");
            if (headers.getBlockNumber() > tip.getBlockNumber()) rollbackTo(point);
        }
    }

    default Block readCertifiedBlock(byte[] hash) {
        synchronized (this) {
            return readSelected(hash, canonicalMutationSequence().orElseThrow(), EndorserData::assemble);
        }
    }

    /** Check the selected envelope against the announcement's voting set and limits before returning its contents.
     * Transaction validity and referenced script sizes still require the ledger at that point. */
    default Block readVerifiedEnvelope(byte[] hash, LeiosCommittee committee, ProtocolParamUpdate params,
                                       long slotMs, LongToIntFunction epochAt) {
        synchronized (this) {
            return readSelected(hash, canonicalMutationSequence().orElseThrow(),
                    (child, data) -> EndorserData.verifyEnvelope(child, data, committee, params, slotMs, epochAt));
        }
    }

    /** A private producer may offer a live election before it has a durable certificate. */
    default Optional<EndorserData> pendingEndorser() {
        return Optional.empty();
    }

    default Optional<LeiosRawCbor> pendingVote(LeiosPoint point) {
        return Optional.empty();
    }

    default Optional<LeiosPoint> availableTip() {
        return pendingEndorser().map(EndorserData::point).or(this::certifiedTip);
    }

    /** Return only durable certified data. */
    default Optional<LeiosPoint> certifiedTip() {
        synchronized (this) {
            var tip = getTip();
            if (tip == null || !EndorserData.certifies(getBlock(tip.getBlockHash()))) return Optional.empty();
            return Optional.of(readSelected(tip.getBlockHash(), canonicalMutationSequence().orElseThrow(),
                    (child, data) -> EndorserData.decode(child, data).point()));
        }
    }

    default LeiosRawCbor announcement(LeiosPoint point) {
        return reply(point, data -> data.announcement(point));
    }

    /** W49 data source only. A runtime must separately authorize the peer and the served chain. */
    default MsgLeiosBlock references(MsgLeiosBlockRequest request, int maxBytes) {
        return reply(request.getPoint(), data -> data.references(request.getPoint(), maxBytes));
    }

    default MsgLeiosBlockTxs transactions(MsgLeiosBlockTxsRequest request, int maxBytes) {
        return reply(request.getPoint(), data -> data.transactions(request, maxBytes));
    }

    /** Offer pending data only while its announcer is selected. Historical replies require a durable companion. */
    private <T> T reply(LeiosPoint point, Function<EndorserData, T> encode) {
        synchronized (this) {
            long before = canonicalMutationSequence().orElseThrow();
            var pending = pendingEndorser().filter(data -> data.point().equals(point));
            if (pending.isPresent()) return encode.apply(pending.get());
            var number = getBlockNumberBySlot(point.getSlot());
            if (number == null) throw new IllegalArgumentException("Unknown endorser point");
            var parent = getCanonicalBlockReference(number).orElseThrow(
                    () -> new IllegalArgumentException("Missing announcing header"));
            var child = getCanonicalBlockReference(Math.addExact(number, 1L)).orElseThrow(
                    () -> new IllegalArgumentException("No selected certifier"));
            if (parent.slot() != point.getSlot()) throw new IllegalArgumentException("Unknown endorser point");
            return readSelected(child.blockHash(), before, (bytes, companion) -> {
                var header = RawBlock.of(bytes).rawHeader();
                if (header.blockNumber() != number + 1 || !Arrays.equals(header.prevHash().orElseThrow(), parent.blockHash()))
                    throw new IllegalArgumentException("Wrong selected parent");
                return encode.apply(EndorserData.decode(bytes, companion));
            });
        }
    }

    private <T> T readSelected(byte[] hash, long before, BiFunction<byte[], byte[], T> read) {
        var bytes = getBlock(hash);
        if (bytes == null) throw new IllegalStateException("Missing certifying block");
        var header = RawBlock.of(bytes).rawHeader();
        var point = getCanonicalBlockReference(header.blockNumber());
        if ((before & 1) != 0 || !Arrays.equals(header.hash(), hash) || point.isEmpty()
                || point.get().slot() != header.slot() || !Arrays.equals(point.get().blockHash(), hash))
            throw new IllegalStateException("Certifying block is outside the selected chain");
        var result = read.apply(bytes, companion(hash));
        if (before != canonicalMutationSequence().orElseThrow())
            throw new IllegalStateException("Chain changed during certified block read");
        return result;
    }

    /** Append only to the selected header chain in a dedicated availability database. */
    default void appendRankingBlock(byte[] bytes, String hash, long number, long slot,
                                    byte[] references, List<byte[]> transactions) {
        var raw = DijkstraBody.verify(bytes, hash);
        var header = raw.rawHeader();
        if (header.blockNumber() != number || header.slot() != slot
                || raw.leiosCertificate().isPresent() != (references != null)
                || (references == null && !transactions.isEmpty()))
            throw new IllegalArgumentException("Mismatched ranking block metadata");
        synchronized (this) {
            var tip = getTip();
            var selected = getBlockHeaderByNumber(number);
            if (tip == null || tip.getBlockNumber() + 1 != number || tip.getSlot() >= slot
                    || !Arrays.equals(tip.getBlockHash(), header.prevHash().orElseThrow())
                    || selected == null || !Arrays.equals(selected, getBlockHeader(header.hash())))
                throw new IllegalStateException("Ranking block does not extend the selected chain");
            if (references != null) storeCertifiedBlock(bytes, references, transactions);
            else storeBlock(header.hash(), number, slot, bytes);
        }
    }
}
