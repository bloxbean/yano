package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.runtime.sync.validation.DijkstraBody;

import java.util.Arrays;
import java.util.List;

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
            long before = canonicalMutationSequence().orElseThrow();
            var bytes = getBlock(hash);
            if (bytes == null) throw new IllegalStateException("Missing certifying block");
            var header = RawBlock.of(bytes).rawHeader();
            var point = getCanonicalBlockReference(header.blockNumber());
            if ((before & 1) != 0 || !Arrays.equals(header.hash(), hash) || point.isEmpty()
                    || point.get().slot() != header.slot() || !Arrays.equals(point.get().blockHash(), hash))
                throw new IllegalStateException("Certifying block is outside the selected chain");
            var complete = EndorserData.assemble(bytes, companion(hash));
            if (before != canonicalMutationSequence().orElseThrow())
                throw new IllegalStateException("Chain changed during certified block read");
            return complete;
        }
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
