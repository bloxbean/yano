package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.CanonicalBlockReference;
import org.yanoproject.runtime.blockproducer.ForgedSlotStore;
import org.yanoproject.runtime.blockproducer.NonceStateStore;
import org.yanoproject.runtime.blockproducer.NonceStateSnapshot;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGateOwner;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory implementation of chain-state capabilities for tests, devnet, and
 * non-persistent runtime profiles.
 */
@Slf4j
public class InMemoryChainState implements EndorserStore, NonceStateStore,
        ByronEbHeaderStore, OriginRollbackCapable, PointRollbackCapable,
        NearestPointLookup, ArchiveChainStateCapabilities, CanonicalStateGateOwner, ForgedSlotStore {
    private final CanonicalStateGate canonicalStateGate = new CanonicalStateGate(this::getTip);
    // Use hex string keys instead of byte[] to ensure proper equals/hashCode behavior
    private final Map<String, byte[]> companions = new ConcurrentHashMap<>();
    private Map<String, byte[]> blockStore = new ConcurrentHashMap<>();
    private Map<String, byte[]> blockHeaderStore = new ConcurrentHashMap<>();
    private Map<Long, byte[]> blockHashByNumber = new ConcurrentHashMap<>();
    private ConcurrentSkipListMap<Long, Long> blockNumberBySlot = new ConcurrentSkipListMap<>();
    private Map<Long, byte[]> headerHashByNumber = new ConcurrentHashMap<>();
    private ConcurrentSkipListMap<Long, Long> headerNumberBySlot = new ConcurrentSkipListMap<>();
    private ConcurrentSkipListMap<Long, byte[]> headerHashBySlot = new ConcurrentSkipListMap<>();
    private ConcurrentSkipListMap<Long, byte[]> ebbHeaderHashBySlot = new ConcurrentSkipListMap<>();
    private ConcurrentSkipListMap<Long, Long> ebbHeaderNumberBySlot = new ConcurrentSkipListMap<>();

    private static String toHex(byte[] bytes) {
        return HexUtil.encodeHexString(bytes);
    }

    private ChainTip tip;
    private ChainTip headerTip;
    private final CanonicalMutationSequence mutationSequence = new CanonicalMutationSequence();
    private volatile byte[] epochNonceState;
    private final AtomicLong lastForgedSlot = new AtomicLong(-1);
    private final Map<Integer, byte[]> epochNonces = new ConcurrentHashMap<>();
    private final Map<Integer, NonceStateSnapshot> epochNonceCheckpoints = new ConcurrentHashMap<>();

    @Override
    public CanonicalStateGate canonicalStateGate() {
        return canonicalStateGate;
    }

    @Override
    public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {
        EndorserData.requireStandalone(block);
        writeBlock(blockHash, blockNumber, slot, block, null);
    }

    @Override
    public synchronized void storeCertifiedBlock(byte[] child, byte[] references, List<byte[]> transactions) {
        byte[] raw = child.clone();
        var header = RawBlock.of(raw).rawHeader();
        var parent = getBlockByNumber(header.blockNumber() - 1);
        byte[] data = EndorserData.prepare(parent, raw, references, transactions);
        writeBlock(header.hash(), header.blockNumber(), header.slot(), raw, data);
    }

    @Override
    public byte[] companion(byte[] hash) {
        var data = companions.get(toHex(hash));
        return data == null ? null : data.clone();
    }

    private void writeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block, byte[] data) {
        boolean replaces = replacesEntry(headerHashByNumber, blockNumber, blockHash)
                || replacesEntry(blockHashByNumber, blockNumber, blockHash);
        if (replaces) {
            mutationSequence.begin();
        }
        try {
            if (data != null) companions.put(toHex(blockHash), data);
            storeBlockUnsequenced(blockHash, blockNumber, slot, block);
        } finally {
            if (replaces) {
                mutationSequence.end();
            }
        }
    }

    private void storeBlockUnsequenced(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {
        String key = toHex(blockHash);
        blockStore.put(key, block);
        boolean ebb = slot != null && java.util.Arrays.equals(ebbHeaderHashBySlot.get(slot), blockHash);
        if (!ebb) {
            blockHeaderStore.put(key, block);
            blockHashByNumber.put(blockNumber, blockHash);
            blockNumberBySlot.put(slot, blockNumber);
            indexMainHeader(blockHash, blockNumber, slot);
        }
        tip = new ChainTip(slot, blockHash, blockNumber);
    }

    @Override
    public byte[] getBlock(byte[] blockHash) {
        return blockStore.get(toHex(blockHash));
    }

    @Override
    public boolean hasBlock(byte[] blockHash) {
        return blockStore.containsKey(toHex(blockHash));
    }

    @Override
    public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) {
        boolean replaces = replacesEntry(headerHashByNumber, blockNumber, blockHash);
        if (replaces) {
            mutationSequence.begin();
        }
        try {
            blockHeaderStore.put(toHex(blockHash), blockHeader);
            indexMainHeader(blockHash, blockNumber, slot);
            headerTip = new ChainTip(slot, blockHash, blockNumber);
        } finally {
            if (replaces) {
                mutationSequence.end();
            }
        }
    }

    private static boolean replacesEntry(Map<Long, byte[]> index, Long blockNumber, byte[] blockHash) {
        byte[] existing = blockNumber != null ? index.get(blockNumber) : null;
        return existing != null && !java.util.Arrays.equals(existing, blockHash);
    }

    @Override
    public OptionalLong canonicalMutationSequence() {
        return OptionalLong.of(mutationSequence.current());
    }

    public void storeByronEbHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) {
        blockHeaderStore.put(toHex(blockHash), blockHeader);
        if (slot != null) {
            ebbHeaderHashBySlot.put(slot, blockHash);
            if (blockNumber != null) {
                ebbHeaderNumberBySlot.put(slot, blockNumber);
            }
        }
        headerTip = new ChainTip(slot, blockHash, blockNumber);
    }

    @Override
    public byte[] getBlockHeader(byte[] blockHash) {
        return blockHeaderStore.get(toHex(blockHash));
    }

    @Override
    public byte[] getBlockByNumber(Long number) {
        byte[] blockHash = blockHashByNumber.get(number);
        if (blockHash != null) {
            return blockStore.get(toHex(blockHash));
        }
        return null;
    }

    @Override
    public Optional<CanonicalBlockReference> getCanonicalBlockReference(long blockNumber) {
        // Header index, like DirectRocksDBChainState: header-only blocks ahead of the body tip are canonical too
        byte[] hash = headerHashByNumber.get(blockNumber);
        if (hash == null) {
            if (blockNumber != 0) return Optional.empty();
            return ebbHeaderNumberBySlot.entrySet().stream()
                    .filter(entry -> entry.getValue() == blockNumber)
                    .findFirst()
                    .map(entry -> new CanonicalBlockReference(
                            blockNumber, entry.getKey(), ebbHeaderHashBySlot.get(entry.getKey())));
        }
        Long slot = getSlotByBlockNumber(blockNumber);
        return slot == null ? Optional.empty() : Optional.of(new CanonicalBlockReference(blockNumber, slot, hash));
    }

    @Override
    public OptionalLong getEarliestRetainedBodyBlockNumber() {
        return blockHashByNumber.entrySet().stream()
                .filter(entry -> blockStore.containsKey(toHex(entry.getValue())))
                .mapToLong(Map.Entry::getKey)
                .min();
    }

    @Override
    public void rollbackTo(Long slot) {
        Point target = findNearestPointAtOrBefore(slot);
        if (target == null) {
            if (slot != null && slot == 0L && tip == null && headerTip == null) return;
            throw new IllegalArgumentException("No canonical main-block point at or before slot " + slot);
        }
        rollbackTo(target);
    }

    @Override
    public synchronized void rollbackTo(Point target) {
        mutationSequence.begin();
        try {
            rollbackToUnsequenced(target);
            canonicalStateGate.eraBoundary().rollback(target.getHash() == null ? -1 : target.getSlot());
        } finally {
            mutationSequence.end();
        }
    }

    private void rollbackToUnsequenced(Point target) {
        if (target == null) throw new IllegalArgumentException("Rollback target is required");
        if (target.getHash() == null) {
            rollbackToOrigin();
            return;
        }

        ResolvedPoint resolved = resolvePoint(target);
        ChainTip currentBodyTip = tip;
        boolean headerOnly = currentBodyTip == null || compare(resolved, resolveTip(currentBodyTip)) > 0;

        if (!headerOnly) {
            removeMainBodiesAfter(resolved);
            removeEbbBodiesAfter(resolved);
            tip = resolved.toTip();
        }

        removeMainHeadersAfter(resolved);
        removeEbbHeadersAfter(resolved);
        headerTip = resolved.toTip();

        if (!samePoint(headerTip, resolved) || (!headerOnly && !samePoint(tip, resolved))) {
            throw new IllegalStateException("In-memory rollback did not finish at requested point " + target);
        }
    }

    private ChainTip bodyTipAtOrBefore(Long slot) {
        var lastEntry = blockNumberBySlot.floorEntry(slot);
        if (lastEntry == null) return null;
        Long tipSlot = lastEntry.getKey();
        Long blockNumber = lastEntry.getValue();
        byte[] blockHash = blockHashByNumber.get(blockNumber);
        return blockHash != null && blockStore.containsKey(toHex(blockHash))
                ? new ChainTip(tipSlot, blockHash, blockNumber)
                : null;
    }

    private ChainTip headerTipAtOrBefore(Long slot) {
        HeaderPoint headerPoint = lastHeaderPointAtOrBefore(slot);
        return headerPoint != null
                ? new ChainTip(headerPoint.slot(), headerPoint.hash(), headerPoint.blockNumber())
                : null;
    }

    public void rollbackToOrigin() {
        mutationSequence.begin();
        try {
            rollbackToOriginUnsequenced();
            canonicalStateGate.eraBoundary().rollback(-1);
        } finally {
            mutationSequence.end();
        }
    }

    private void rollbackToOriginUnsequenced() {
        blockStore.clear();
        companions.clear();
        blockHeaderStore.clear();
        blockHashByNumber.clear();
        blockNumberBySlot.clear();
        headerHashByNumber.clear();
        headerNumberBySlot.clear();
        headerHashBySlot.clear();
        ebbHeaderHashBySlot.clear();
        ebbHeaderNumberBySlot.clear();
        tip = null;
        headerTip = null;
        epochNonceState = null;
        epochNonces.clear();
        epochNonceCheckpoints.clear();
        lastForgedSlot.set(-1);
    }

    @Override
    public ChainTip getTip() {
        return tip;
    }

    @Override
    public ChainTip getHeaderTip() {
        return headerTip;
    }

    @Override
    public byte[] getBlockHeaderByNumber(Long blockNumber) {
        byte[] blockHash = headerHashByNumber.get(blockNumber);
        if (blockHash != null) {
            return blockHeaderStore.get(toHex(blockHash));
        }
        return null;
    }

    @Override
    public Point findNextBlockHeader(Point currentPoint) {
        // Slot-first: iterate by slot order up to header tip, independent of block number continuity
        if (currentPoint == null) return null;

        long currentSlot = currentPoint.getSlot();
        ChainTip headerTip = getHeaderTip();

        if (headerTip == null || currentSlot >= headerTip.getSlot()) return null;

        HeaderPoint next = nextHeaderPointAfter(currentSlot, currentPoint.getHash());
        return next != null ? new Point(next.slot(), HexUtil.encodeHexString(next.hash())) : null;
    }

    @Override
    public Point findNextBlock(Point currentPoint) {
        // Slot-first: behave like findNextBlockHeader but bounded by body tip
        if (currentPoint == null) return null;

        // If ORIGIN, return the first block we have
        if (currentPoint.getSlot() == 0 && currentPoint.getHash() == null) {
            return getFirstBlock();
        }

        long currentSlot = currentPoint.getSlot();
        ChainTip bodyTip = getTip();
        if (bodyTip == null || currentSlot >= bodyTip.getSlot()) return null;

        Long nextSlot = blockNumberBySlot.higherKey(currentSlot);
        if (nextSlot == null) return null;

        Long blockNumber = blockNumberBySlot.get(nextSlot);
        if (blockNumber == null) return null;

        byte[] blockHash = blockHashByNumber.get(blockNumber);
        if (blockHash == null) return null;

        return new Point(nextSlot, HexUtil.encodeHexString(blockHash));
    }

    /**
     * Find the first (earliest) block in our chain
     */
    public Point getFirstBlock() {
        HeaderPoint first = firstHeaderPoint();
        return first != null ? new Point(first.slot(), HexUtil.encodeHexString(first.hash())) : null;
    }

    @Override
    public List<Point> findBlocksInRange(Point from, Point to) {
        // Slot-first: return points between slots [min(from.slot, to.slot), max] inclusive
        List<Point> out = new ArrayList<>();
        if (from == null || to == null) return out;

        try {
            // Resolve start slot (handle ORIGIN)
            Long startSlot = from.getSlot() == 0 && from.getHash() == null
                    ? firstHeaderSlot()
                    : from.getSlot();
            Long endSlot = to.getSlot();
            if (startSlot == null || endSlot == null) return out;

            long minSlot = Math.min(startSlot, endSlot);
            long maxSlot = Math.max(startSlot, endSlot);

            headerPointsInRange(minSlot, maxSlot).forEach(headerPoint ->
                    out.add(new Point(headerPoint.slot(), HexUtil.encodeHexString(headerPoint.hash()))));
        } catch (Exception e) {
            if (log.isDebugEnabled()) log.debug("Error finding blocks in range: {}", e.getMessage());
        }
        return out;
    }

    @Override
    public boolean hasPoint(Point point) {
        if (point == null) {
            return false;
        }

        // Handle genesis point (Point.ORIGIN with slot=0, hash=null)
        if (point.getSlot() == 0 && point.getHash() == null) {
            // Genesis point is always considered valid if we have any blocks
            return tip != null;
        }

        // Handle normal points with hash
        if (point.getHash() == null) {
            return false;
        }

        try {
            String key = point.getHash();
            return blockStore.containsKey(key) || blockHeaderStore.containsKey(key);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public Point findLastPointAfterNBlocks(Point from, long batchSize) {
        if (from == null) {
            return null;
        }

        try {
            long fromSlot = from.getSlot();

            List<HeaderPoint> points = headerPointsInRange(fromSlot, Long.MAX_VALUE).stream()
                    .limit(batchSize)
                    .toList();

            if (points.isEmpty()) {
                return null;
            }

            HeaderPoint lastPoint = points.get(points.size() - 1);
            return new Point(lastPoint.slot(), HexUtil.encodeHexString(lastPoint.hash()));
        } catch (Exception e) {
            if (log.isDebugEnabled()) {
                log.debug("Error finding last point after N blocks: {}", e.getMessage());
            }
            return null;
        }
    }

    @Override
    public Long getBlockNumberBySlot(Long slot) {
        Long blockNumber = headerNumberBySlot.get(slot);
        return blockNumber != null ? blockNumber : blockNumberBySlot.get(slot);
    }

    @Override
    public Long getSlotByBlockNumber(Long blockNumber) {
        for (Map.Entry<Long, Long> entry : headerNumberBySlot.entrySet()) {
            if (entry.getValue().equals(blockNumber)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private void indexMainHeader(byte[] blockHash, Long blockNumber, Long slot) {
        if (blockNumber != null) {
            headerHashByNumber.put(blockNumber, blockHash);
        }
        if (slot != null) {
            headerHashBySlot.put(slot, blockHash);
            if (blockNumber != null) {
                headerNumberBySlot.put(slot, blockNumber);
            }
        }
    }

    @Override
    public Point findNearestPointAtOrBefore(long slot) {
        var entry = headerHashBySlot.floorEntry(slot);
        if (entry == null) return null;
        return new Point(entry.getKey(), HexUtil.encodeHexString(entry.getValue()));
    }

    private ResolvedPoint resolvePoint(Point point) {
        byte[] requested;
        try {
            requested = HexUtil.decodeHexString(point.getHash());
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid rollback hash: " + point.getHash(), e);
        }
        if (requested.length != 32) {
            throw new IllegalArgumentException("Rollback hash must be exactly 32 bytes");
        }

        long slot = point.getSlot();
        byte[] mainHash = headerHashBySlot.get(slot);
        if (java.util.Arrays.equals(mainHash, requested)) {
            long number = headerNumberBySlot.getOrDefault(slot, -1L);
            return new ResolvedPoint(slot, number, requested, false);
        }
        byte[] ebbHash = ebbHeaderHashBySlot.get(slot);
        if (java.util.Arrays.equals(ebbHash, requested)) {
            long number = ebbHeaderNumberBySlot.getOrDefault(slot, inferEbbNumber(slot));
            return new ResolvedPoint(slot, number, requested, true);
        }
        throw new IllegalArgumentException("Rollback point is not canonical at slot " + slot);
    }

    private ResolvedPoint resolveTip(ChainTip chainTip) {
        if (chainTip == null || chainTip.getBlockHash() == null) return null;
        boolean ebb = java.util.Arrays.equals(
                ebbHeaderHashBySlot.get(chainTip.getSlot()), chainTip.getBlockHash());
        return new ResolvedPoint(chainTip.getSlot(), chainTip.getBlockNumber(),
                chainTip.getBlockHash(), ebb);
    }

    private long inferEbbNumber(long slot) {
        Long sameSlotMain = headerNumberBySlot.get(slot);
        if (sameSlotMain != null) return Math.max(0L, sameSlotMain - 1L);
        var previous = headerNumberBySlot.lowerEntry(slot);
        return previous != null ? previous.getValue() : 0L;
    }

    private void removeMainHeadersAfter(ResolvedPoint target) {
        for (var entry : new ArrayList<>(headerHashBySlot.tailMap(target.slot(), true).entrySet())) {
            if (!isMainAfter(entry.getKey(), entry.getValue(), target)) continue;
            long slot = entry.getKey();
            byte[] hash = entry.getValue();
            blockHeaderStore.remove(toHex(hash));
            removeHashValue(headerHashByNumber, hash);
            headerNumberBySlot.remove(slot);
            headerHashBySlot.remove(slot);
        }
    }

    private void removeEbbHeadersAfter(ResolvedPoint target) {
        for (var entry : new ArrayList<>(ebbHeaderHashBySlot.tailMap(target.slot(), true).entrySet())) {
            if (!isEbbAfter(entry.getKey(), entry.getValue(), target)) continue;
            blockHeaderStore.remove(toHex(entry.getValue()));
            ebbHeaderNumberBySlot.remove(entry.getKey());
            ebbHeaderHashBySlot.remove(entry.getKey());
        }
    }

    private void removeMainBodiesAfter(ResolvedPoint target) {
        for (var entry : new ArrayList<>(blockNumberBySlot.tailMap(target.slot(), true).entrySet())) {
            long slot = entry.getKey();
            long number = entry.getValue();
            byte[] hash = blockHashByNumber.get(number);
            if (!isMainAfter(slot, hash, target)) continue;
            if (hash != null) {
                blockStore.remove(toHex(hash));
                companions.remove(toHex(hash));
            }
            blockHashByNumber.remove(number);
            blockNumberBySlot.remove(slot);
        }
    }

    private void removeEbbBodiesAfter(ResolvedPoint target) {
        for (var entry : new ArrayList<>(ebbHeaderHashBySlot.tailMap(target.slot(), true).entrySet())) {
            if (isEbbAfter(entry.getKey(), entry.getValue(), target)) {
                blockStore.remove(toHex(entry.getValue()));
            }
        }
    }

    private static boolean isMainAfter(long slot, byte[] hash, ResolvedPoint target) {
        if (slot != target.slot()) return slot > target.slot();
        return target.ebb() || !java.util.Arrays.equals(hash, target.hash());
    }

    private static boolean isEbbAfter(long slot, byte[] hash, ResolvedPoint target) {
        if (slot != target.slot()) return slot > target.slot();
        return target.ebb() && !java.util.Arrays.equals(hash, target.hash());
    }

    private static int compare(ResolvedPoint left, ResolvedPoint right) {
        if (right == null) return 1;
        int slot = Long.compare(left.slot(), right.slot());
        if (slot != 0) return slot;
        if (left.ebb() == right.ebb()) return 0;
        return left.ebb() ? -1 : 1;
    }

    private static boolean samePoint(ChainTip tip, ResolvedPoint point) {
        return tip != null
                && tip.getSlot() == point.slot()
                && java.util.Arrays.equals(tip.getBlockHash(), point.hash());
    }

    private record ResolvedPoint(long slot, long blockNumber, byte[] hash, boolean ebb) {
        ChainTip toTip() {
            return new ChainTip(slot, hash, blockNumber);
        }
    }

    private static void removeHashValue(Map<Long, byte[]> map, byte[] hash) {
        if (hash == null) return;
        map.entrySet().removeIf(entry -> java.util.Arrays.equals(entry.getValue(), hash));
    }

    private Long firstHeaderSlot() {
        HeaderPoint first = firstHeaderPoint();
        return first != null ? first.slot() : null;
    }

    private HeaderPoint firstHeaderPoint() {
        HeaderPoint main = firstHeaderPoint(headerHashBySlot, headerNumberBySlot);
        HeaderPoint ebb = firstHeaderPoint(ebbHeaderHashBySlot, ebbHeaderNumberBySlot);
        return earlier(main, ebb);
    }

    private HeaderPoint lastHeaderPointAtOrBefore(long slot) {
        HeaderPoint main = floorHeaderPoint(headerHashBySlot, headerNumberBySlot, slot);
        HeaderPoint ebb = floorHeaderPoint(ebbHeaderHashBySlot, ebbHeaderNumberBySlot, slot);
        return later(main, ebb);
    }

    private HeaderPoint nextHeaderPointAfter(long currentSlot, String currentHash) {
        HeaderPoint main = nextHeaderPoint(headerHashBySlot, headerNumberBySlot, currentSlot, currentHash);
        HeaderPoint ebb = nextHeaderPoint(ebbHeaderHashBySlot, ebbHeaderNumberBySlot, currentSlot, currentHash);
        return earlier(main, ebb);
    }

    private List<HeaderPoint> headerPointsInRange(long minSlot, long maxSlot) {
        List<HeaderPoint> points = new ArrayList<>();
        headerHashBySlot.subMap(minSlot, true, maxSlot, true).forEach((slot, hash) ->
                points.add(new HeaderPoint(slot, headerNumberBySlot.getOrDefault(slot, -1L), hash)));
        ebbHeaderHashBySlot.subMap(minSlot, true, maxSlot, true).forEach((slot, hash) ->
                points.add(new HeaderPoint(slot, ebbHeaderNumberBySlot.getOrDefault(slot, -1L), hash)));
        points.sort((left, right) -> {
            int slotCompare = Long.compare(left.slot(), right.slot());
            if (slotCompare != 0) return slotCompare;
            boolean leftEbb = ebbHeaderHashBySlot.get(left.slot()) != null
                    && java.util.Arrays.equals(ebbHeaderHashBySlot.get(left.slot()), left.hash());
            boolean rightEbb = ebbHeaderHashBySlot.get(right.slot()) != null
                    && java.util.Arrays.equals(ebbHeaderHashBySlot.get(right.slot()), right.hash());
            if (leftEbb != rightEbb) return leftEbb ? -1 : 1;
            return left.blockHashHex().compareTo(right.blockHashHex());
        });
        return points;
    }

    private static HeaderPoint firstHeaderPoint(ConcurrentSkipListMap<Long, byte[]> hashes,
                                                ConcurrentSkipListMap<Long, Long> numbers) {
        var entry = hashes.firstEntry();
        return entry != null ? new HeaderPoint(entry.getKey(), numbers.getOrDefault(entry.getKey(), -1L), entry.getValue()) : null;
    }

    private static HeaderPoint floorHeaderPoint(ConcurrentSkipListMap<Long, byte[]> hashes,
                                                ConcurrentSkipListMap<Long, Long> numbers,
                                                long slot) {
        var entry = hashes.floorEntry(slot);
        return entry != null ? new HeaderPoint(entry.getKey(), numbers.getOrDefault(entry.getKey(), -1L), entry.getValue()) : null;
    }

    private static HeaderPoint nextHeaderPoint(ConcurrentSkipListMap<Long, byte[]> hashes,
                                               ConcurrentSkipListMap<Long, Long> numbers,
                                               long currentSlot,
                                               String currentHash) {
        var entry = hashes.ceilingEntry(currentSlot);
        while (entry != null && entry.getKey() == currentSlot && currentHash != null
                && currentHash.equals(HexUtil.encodeHexString(entry.getValue()))) {
            entry = hashes.higherEntry(currentSlot);
        }
        return entry != null ? new HeaderPoint(entry.getKey(), numbers.getOrDefault(entry.getKey(), -1L), entry.getValue()) : null;
    }

    private static HeaderPoint earlier(HeaderPoint left, HeaderPoint right) {
        if (left == null) return right;
        if (right == null) return left;
        return left.slot() <= right.slot() ? left : right;
    }

    private static HeaderPoint later(HeaderPoint left, HeaderPoint right) {
        if (left == null) return right;
        if (right == null) return left;
        return left.slot() >= right.slot() ? left : right;
    }

    /**
     * Header index entry used to locate nearest rollback points by slot.
     */
    private record HeaderPoint(long slot, long blockNumber, byte[] hash) {
        String blockHashHex() {
            return HexUtil.encodeHexString(hash);
        }
    }

    // --- ForgedSlotStore implementation ---

    @Override
    public long getLastForgedSlot() {
        return lastForgedSlot.get();
    }

    @Override
    public void storeLastForgedSlot(long slot) {
        lastForgedSlot.accumulateAndGet(slot, Math::max);
    }

    // --- NonceStateStore implementation ---

    @Override
    public void storeEpochNonceState(byte[] serialized) {
        this.epochNonceState = serialized;
    }

    @Override
    public byte[] getEpochNonceState() {
        return epochNonceState;
    }

    @Override
    public void storeEpochNonce(int epoch, byte[] nonce) {
        if (nonce != null) {
            epochNonces.put(epoch, nonce.clone());
        }
    }

    @Override
    public byte[] getEpochNonce(int epoch) {
        byte[] nonce = epochNonces.get(epoch);
        return nonce != null ? nonce.clone() : null;
    }

    @Override
    public void pruneEpochNoncesAfter(int epoch) {
        epochNonces.keySet().removeIf(storedEpoch -> storedEpoch > epoch);
    }

    @Override
    public void storeEpochNonceCheckpoint(int epoch, NonceStateSnapshot snapshot) {
        if (snapshot != null) {
            epochNonceCheckpoints.put(epoch, snapshot);
        }
    }

    @Override
    public List<NonceStateSnapshot> getEpochNonceCheckpointsAtOrBeforeSlot(long slot) {
        return epochNonceCheckpoints.values().stream()
                .filter(snapshot -> snapshot.slot() <= slot)
                .sorted(java.util.Comparator
                        .comparingLong(NonceStateSnapshot::slot)
                        .thenComparingLong(NonceStateSnapshot::blockNumber)
                        .reversed())
                .toList();
    }

    @Override
    public void pruneEpochNonceCheckpointsAfter(int epoch) {
        epochNonceCheckpoints.keySet().removeIf(storedEpoch -> storedEpoch > epoch);
    }
}
