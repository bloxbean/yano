package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.p2p.peer.PeerEndpoint;
import org.yanoproject.runtime.chain.DijkstraFollower;
import org.yanoproject.runtime.chain.MemPool;
import org.yanoproject.runtime.tx.BlockTransactionSelector;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.time.InstantSource;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Produces blocks for a standalone devnet node.
 * Drains transactions from the mempool and builds ordinary blocks in the configured era
 * at a configured interval.
 */
@Slf4j
public class DevnetBlockProducer implements BlockProducerService {

    private final ChainState chainState;
    private final BlockTransactionSelector transactions;
    private final Supplier<NodeServer> nodeServerSupplier;
    private final EventBus eventBus;
    private final ScheduledExecutorService scheduler;
    private final DevnetBlockBuilder blockBuilder;
    private DijkstraFollower dijkstraDevnet;
    private LeiosProducer leios;

    private final int blockTimeMillis;
    private final boolean lazy;
    private final long genesisTimestamp;
    private final int slotLengthMillis;
    private final GenesisConfig genesisConfig;

    private ScheduledFuture<?> scheduledTask;
    private long nextBlockNumber;
    private byte[] prevBlockHash;
    private long lastUsedSlot = -1;
    private volatile boolean running;
    private volatile boolean forceSequentialSlots = false;
    private volatile int backfillBlockIntervalSlots = 1;

    public DevnetBlockProducer(ChainState chainState, MemPool memPool, NodeServer nodeServer,
                         EventBus eventBus, ScheduledExecutorService scheduler,
                         int blockTimeMillis, boolean lazy,
                         long genesisTimestamp, int slotLengthMillis,
                         GenesisConfig genesisConfig) {
        this(chainState, memPool, () -> nodeServer, eventBus, scheduler, new DevnetBlockBuilder(),
                blockTimeMillis, lazy, genesisTimestamp, slotLengthMillis,
                genesisConfig, null, null);
    }

    public DevnetBlockProducer(ChainState chainState, MemPool memPool, NodeServer nodeServer,
                         EventBus eventBus, ScheduledExecutorService scheduler,
                         int blockTimeMillis, boolean lazy,
                         long genesisTimestamp, int slotLengthMillis,
                         GenesisConfig genesisConfig,
                         TransactionValidationService transactionValidatorService,
                         UtxoState utxoState) {
        this(chainState, memPool, () -> nodeServer, eventBus, scheduler, new DevnetBlockBuilder(),
                blockTimeMillis, lazy, genesisTimestamp, slotLengthMillis,
                genesisConfig, transactionValidatorService, utxoState);
    }

    public DevnetBlockProducer(ChainState chainState, MemPool memPool, NodeServer nodeServer,
                         EventBus eventBus, ScheduledExecutorService scheduler,
                         DevnetBlockBuilder blockBuilder,
                         int blockTimeMillis, boolean lazy,
                         long genesisTimestamp, int slotLengthMillis,
                         GenesisConfig genesisConfig,
                         TransactionValidationService transactionValidatorService,
                         UtxoState utxoState) {
        this(chainState, memPool, () -> nodeServer, eventBus, scheduler, blockBuilder,
                blockTimeMillis, lazy, genesisTimestamp, slotLengthMillis,
                genesisConfig, transactionValidatorService, utxoState);
    }

    public static DevnetBlockProducer withServerSupplier(
            ChainState chainState, MemPool memPool, Supplier<NodeServer> nodeServerSupplier,
            EventBus eventBus, ScheduledExecutorService scheduler,
            DevnetBlockBuilder blockBuilder,
            int blockTimeMillis, boolean lazy,
            long genesisTimestamp, int slotLengthMillis,
            GenesisConfig genesisConfig,
            TransactionValidationService transactionValidatorService,
            UtxoState utxoState) {
        return new DevnetBlockProducer(chainState, memPool, nodeServerSupplier, eventBus, scheduler, blockBuilder,
                blockTimeMillis, lazy, genesisTimestamp, slotLengthMillis,
                genesisConfig, transactionValidatorService, utxoState);
    }

    public static DevnetBlockProducer withTransactionSelector(
            ChainState chainState, BlockTransactionSelector transactions, Supplier<NodeServer> nodeServerSupplier,
            EventBus eventBus, ScheduledExecutorService scheduler,
            DevnetBlockBuilder blockBuilder,
            int blockTimeMillis, boolean lazy,
            long genesisTimestamp, int slotLengthMillis,
            GenesisConfig genesisConfig) {
        return new DevnetBlockProducer(chainState, transactions, nodeServerSupplier, eventBus, scheduler, blockBuilder,
                blockTimeMillis, lazy, genesisTimestamp, slotLengthMillis, genesisConfig);
    }

    private DevnetBlockProducer(ChainState chainState, MemPool memPool, Supplier<NodeServer> nodeServerSupplier,
                         EventBus eventBus, ScheduledExecutorService scheduler,
                         DevnetBlockBuilder blockBuilder,
                         int blockTimeMillis, boolean lazy,
                         long genesisTimestamp, int slotLengthMillis,
                         GenesisConfig genesisConfig,
                         TransactionValidationService transactionValidatorService,
                         UtxoState utxoState) {
        this(chainState,
                BlockProducerHelper.transactionSelector(memPool, transactionValidatorService, utxoState),
                nodeServerSupplier,
                eventBus,
                scheduler,
                blockBuilder,
                blockTimeMillis,
                lazy,
                genesisTimestamp,
                slotLengthMillis,
                genesisConfig);
    }

    private DevnetBlockProducer(ChainState chainState, BlockTransactionSelector transactions,
                         Supplier<NodeServer> nodeServerSupplier,
                         EventBus eventBus, ScheduledExecutorService scheduler,
                         DevnetBlockBuilder blockBuilder,
                         int blockTimeMillis, boolean lazy,
                         long genesisTimestamp, int slotLengthMillis,
                         GenesisConfig genesisConfig) {
        this.chainState = chainState;
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.nodeServerSupplier = nodeServerSupplier != null ? nodeServerSupplier : () -> null;
        this.eventBus = eventBus;
        this.scheduler = scheduler;
        this.blockBuilder = blockBuilder;
        this.blockTimeMillis = blockTimeMillis;
        this.lazy = lazy;
        if (genesisTimestamp <= 0) {
            throw new IllegalArgumentException("genesisTimestamp must be > 0, got: " + genesisTimestamp);
        }
        this.genesisTimestamp = genesisTimestamp;
        this.slotLengthMillis = slotLengthMillis;
        this.genesisConfig = genesisConfig;
    }

    /** Bind a signed private producer to the checked PV12 ledger before its first block. */
    public synchronized void enableDijkstraDevnet(DijkstraFollower ledger) {
        if (running || !(blockBuilder instanceof SignedBlockBuilder signed) || ledger.chain() != chainState
                || !ledger.accounts().getParamTracker().startsInDijkstra())
            throw new IllegalStateException("Dijkstra devnet requires a stopped, signed producer with direct PV12 genesis");
        signed.enableDijkstraDevnet();
        dijkstraDevnet = ledger;
    }

    public synchronized void enableLeios(Path key, Path journal, byte[] genesisHash, List<PeerEndpoint> peers) {
        if (running || dijkstraDevnet == null || leios != null || forceSequentialSlots)
            throw new IllegalStateException("Leios requires a stopped live Dijkstra devnet producer");
        leios = new LeiosProducer(dijkstraDevnet, (SignedBlockBuilder) blockBuilder, key, journal,
                genesisHash, genesisTimestamp, slotLengthMillis, InstantSource.system(), peers);
    }

    /**
     * Start block production. Checks existing chain state for restart scenario,
     * or produces a genesis block for fresh start.
     */
    public synchronized void start() {
        if (running) {
            log.warn("Block producer is already running");
            return;
        }

        // Check for existing tip (restart scenario)
        ChainTip existingTip = chainState.getTip();
        if (existingTip != null) {
            nextBlockNumber = existingTip.getBlockNumber() + 1;
            prevBlockHash = existingTip.getBlockHash();
            lastUsedSlot = existingTip.getSlot();
            BlockProducerHelper.resetEpochTrackingToSlot(existingTip.getSlot());
            log.info("Block producer resuming from existing tip: block={}, slot={}",
                    existingTip.getBlockNumber(), existingTip.getSlot());
        } else {
            // Fresh start — produce genesis block
            produceGenesisBlock();
        }

        running = true;

        // Schedule periodic block production
        scheduledTask = scheduler.scheduleWithFixedDelay(() -> {
            try {
                produceBlock();
            } catch (Exception e) {
                log.error("Error producing block", e);
            }
        }, blockTimeMillis, blockTimeMillis, TimeUnit.MILLISECONDS);

        log.info("Block producer started: interval={}ms, lazy={}, slotLength={}ms",
                blockTimeMillis, lazy, slotLengthMillis);
    }

    /**
     * Stop block production.
     */
    public synchronized void stop() {
        running = false;
        if (scheduledTask != null) {
            scheduledTask.cancel(false);
            scheduledTask = null;
        }
        if (leios != null) leios.close();
        log.info("Block producer stopped");
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Reset block producer state to resume from the current chain tip.
     * Called after an external rollback to sync nextBlockNumber/prevBlockHash.
     */
    public synchronized void resetToChainTip() {
        if (leios != null) leios.clear();
        ChainTip tip = chainState.getTip();
        if (tip != null) {
            this.nextBlockNumber = tip.getBlockNumber() + 1;
            this.prevBlockHash = tip.getBlockHash();
            this.lastUsedSlot = tip.getSlot();
            BlockProducerHelper.resetEpochTrackingToSlot(tip.getSlot());
            log.info("Block producer reset to chain tip: block={}, slot={}",
                    tip.getBlockNumber(), tip.getSlot());
        } else {
            BlockProducerHelper.resetEpochTrackingToSlot(-1);
        }
    }

    /**
     * Produce an empty genesis block (block 0).
     * Genesis UTXOs are NOT embedded as transactions; they are stored directly
     * in the UTXO store using tx_hash = blake2b(address) to match the Cardano
     * protocol convention used by yaci-store and wallets.
     */
    /**
     * Enable or disable sequential slot mode.
     * When enabled, slots increment sequentially from lastUsedSlot instead of using wall-clock time.
     * Used in past-time-travel mode where blocks must start at slot 0.
     */
    public void setForceSequentialSlots(boolean force) {
        this.forceSequentialSlots = force;
    }

    private void produceGenesisBlock() {
        long slot = calculateCurrentSlot();
        var proof = leios == null ? null : leios.leadership(slot, genesisConfig.getActiveSlotsCoeff());
        if (leios != null && proof == null) return;

        if (genesisConfig != null && genesisConfig.hasInitialFunds()) {
            log.info("Genesis funds ({} addresses) will be stored directly in UTXO store (not embedded in block)",
                    genesisConfig.getInitialFunds().size());
        }

        var result = proof == null ? blockBuilder.buildBlock(0, slot, null, List.of())
                : ((SignedBlockBuilder) blockBuilder).buildBlock(0, slot, null, List.of(), proof);
        // ADR-056: genesis bootstrap, block store and apply form one canonical write section.
        try (var ignored = BlockProducerHelper.enterCanonicalWrite(chainState)) {
            try {
                BlockProducerHelper.publishGenesisBlockEvent(eventBus, result, "devnet-genesis");
            } catch (RuntimeException | Error e) {
                rollbackPendingProducedBlock();
                throw e;
            }

            BlockProducerHelper.storeAndApply(chainState, blockBuilder, result, dijkstraDevnet);
            nextBlockNumber = 1;
            prevBlockHash = result.blockHash();

            log.info("Genesis block produced: slot={}, hash={}",
                    slot, HexUtil.encodeHexString(result.blockHash()));

            BlockProducerHelper.publishEvent(eventBus, result, 0, "block-producer", false);
        }
        notifyServer();
    }

    private void rollbackPendingProducedBlock() {
        if (blockBuilder instanceof SignedBlockBuilder signedBlockBuilder) {
            signedBlockBuilder.rollbackPendingNonceState();
        }
    }

    /**
     * Produce a block by draining the mempool.
     * In lazy mode, skips production when mempool is empty.
     */
    synchronized void produceBlock() {
        if (!running) {
            return;
        }

        if (leios != null) {
            long wallSlot = (System.currentTimeMillis() - genesisTimestamp) / slotLengthMillis;
            if (wallSlot <= lastUsedSlot) return;
            if (nextBlockNumber == 0) {
                produceGenesisBlock();
                return;
            }
        }

        // In lazy mode, skip boundary work and block production when no transactions exist.
        if (lazy && (leios == null || !leios.pending()) && !transactions.hasPendingTransactions()) {
            return;
        }

        long slot = calculateCurrentSlot();
        boolean finishing = leios != null && leios.pending();
        if (finishing && leios.waiting(slot)) {
            notifyServer();
            return;
        }
        var proof = leios == null ? null : leios.leadership(slot, genesisConfig.getActiveSlotsCoeff());
        if (leios != null && proof == null) return;
        // ADR-056: boundary section, then block selection, then the store-and-apply section.
        BlockProducerHelper.prepareEpochTransitionInWriteSection(
                chainState, eventBus, slot, nextBlockNumber, "devnet-block-producer");

        try {
            var result = finishing ? leios.certify(slot, proof) : null;
            var certified = result == null ? null : leios.candidate();
            int count;
            boolean announcing = false;
            if (certified != null) {
                count = certified.transactions().size();
            } else {
                var txList = blockBuilder.fitTransactions(slot, drainMempool(slot));
                if (lazy && txList.isEmpty()) {
                    transactions.blockSelectionFailed();
                    return;
                }
                if (leios != null && !finishing) result = leios.announce(nextBlockNumber, slot, prevBlockHash, txList, proof);
                announcing = result != null;
                count = announcing ? 0 : txList.size();
                if (!announcing) {
                    result = proof == null ? blockBuilder.buildBlock(nextBlockNumber, slot, prevBlockHash, txList)
                            : ((SignedBlockBuilder) blockBuilder).buildBlock(nextBlockNumber, slot, prevBlockHash, txList, proof);
                }
            }
            try (var section = BlockProducerHelper.enterCanonicalWrite(chainState)) {
                BlockProducerHelper.requireCurrentSelection(transactions, section, blockBuilder, slot);
                var applied = BlockProducerHelper.storeAndApply(chainState, blockBuilder, result, dijkstraDevnet,
                        certified == null ? null : certified.refs().span().bytes(),
                        certified == null ? List.of() : certified.transactions());
                long producedBlockNumber = nextBlockNumber++;
                prevBlockHash = result.blockHash();
                log.info("Block #{} produced: slot={}, txs={}{}", producedBlockNumber, slot, count,
                        announcing ? " Leios announcement" : certified != null ? " Leios certificate" : "");
                BlockProducerHelper.publishEvent(eventBus, result, count, "block-producer", true, applied);
            }
            if (announcing) {
                transactions.blockSelectionCompleted();
                leios.publish();
            } else transactions.blockCandidatePublished();
            notifyServer();
        } catch (UnfitBlockTransactionException e) {
            int removed;
            try {
                removed = transactions.invalidateSelectedTransaction(e.transactionHash());
            } finally {
                transactions.blockSelectionFailed();
            }
            log.warn("Discarded {} mempool transaction(s) after block resource rejection: {}",
                    removed, e.getMessage());
        } catch (StaleBlockSelectionException e) {
            // The slot was consumed (lastUsedSlot); the next tick selects again on the new canonical state.
            if (leios != null) leios.clear();
            transactions.blockSelectionFailed();
            log.info(e.getMessage());
        } catch (RuntimeException | Error e) {
            if (leios != null) leios.clear();
            transactions.blockSelectionFailed();
            throw e;
        } finally {
            if (finishing) leios.clear();
        }
    }

    private List<byte[]> drainMempool(long slot) {
        return transactions.drainForBlock(slot);
    }

    private long calculateCurrentSlot() {
        if (forceSequentialSlots) {
            // Past-time-travel mode: produce blocks sequentially, don't jump to wall-clock
            lastUsedSlot = lastUsedSlot + 1;
            return lastUsedSlot;
        }
        long wallClockSlot = (System.currentTimeMillis() - genesisTimestamp) / slotLengthMillis;
        long slot = Math.max(wallClockSlot, lastUsedSlot + 1);
        lastUsedSlot = slot;
        return slot;
    }

    /**
     * Set how many slots apart empty-block backfills place their blocks. 1 (default) places a block
     * in every slot. Larger values thin the backfill; the first slot of every epoch and the target
     * slot always get a block. Keep it below the stability window (3k/f) so a Haskell relay can
     * still validate the chain.
     */
    public void setBackfillBlockIntervalSlots(int backfillBlockIntervalSlots) {
        if (backfillBlockIntervalSlots < 1) {
            throw new IllegalArgumentException("backfillBlockIntervalSlots must be at least 1, got "
                    + backfillBlockIntervalSlots);
        }
        this.backfillBlockIntervalSlots = backfillBlockIntervalSlots;
    }

    public int getBackfillBlockIntervalSlots() {
        return backfillBlockIntervalSlots;
    }

    /**
     * Slot of the next backfill block after {@code fromSlot}: {@code fromSlot + interval}, pulled back
     * to the first slot of the next epoch when the step would cross an epoch boundary, and never past
     * {@code targetSlot}. With interval 1 this is always {@code fromSlot + 1}.
     */
    long nextBackfillSlot(long fromSlot, long targetSlot) {
        long next = Math.min(fromSlot + backfillBlockIntervalSlots, targetSlot);
        if (backfillBlockIntervalSlots > 1) {
            long epochStart = BlockProducerHelper.firstSlotOfNextEpoch(fromSlot);
            if (epochStart > fromSlot && epochStart < next) {
                next = epochStart;
            }
        }
        return next;
    }

    /**
     * Produce empty blocks rapidly from the current tip slot up to (and including) targetSlot.
     * By default each block advances by one slot; with a backfill block interval above 1, blocks are
     * placed every interval slots plus the first slot of each epoch and the target slot.
     * Used for time/slot advance and catch-up in devnet mode.
     *
     * @param targetSlot the slot to advance to
     * @return number of blocks produced
     */
    public synchronized int produceEmptyBlocksToSlot(long targetSlot) {
        if (targetSlot <= lastUsedSlot) {
            log.warn("Target slot {} is not ahead of last used slot {}", targetSlot, lastUsedSlot);
            return 0;
        }

        int blocksProduced = 0;
        long currentSlot = nextBackfillSlot(lastUsedSlot, targetSlot);
        if (backfillBlockIntervalSlots > 1) {
            log.info("Sparse backfill: one block every {} slots from slot {} to {}",
                    backfillBlockIntervalSlots, lastUsedSlot + 1, targetSlot);
        }

        while (currentSlot <= targetSlot) {
            BlockProducerHelper.prepareEpochTransitionInWriteSection(
                    chainState, eventBus, currentSlot, nextBlockNumber, "devnet-time-advance");

            var result = blockBuilder.buildBlock(nextBlockNumber, currentSlot, prevBlockHash, List.of());
            try (var ignored = BlockProducerHelper.enterCanonicalWrite(chainState)) {
                var applied = BlockProducerHelper.storeAndApply(chainState, blockBuilder, result, dijkstraDevnet);

                nextBlockNumber++;
                prevBlockHash = result.blockHash();
                lastUsedSlot = currentSlot;
                blocksProduced++;

                BlockProducerHelper.publishEvent(eventBus, result, 0, "block-producer", true, applied);
            }

            if (blocksProduced % 1000 == 0) {
                log.info("Time advance progress: {} blocks produced, current slot={}", blocksProduced, currentSlot);
            }

            if (currentSlot >= targetSlot) {
                break;
            }
            currentSlot = nextBackfillSlot(currentSlot, targetSlot);
        }

        // Notify server once at the end
        notifyServer();

        log.info("Time advance complete: {} empty blocks produced, new tip slot={}, block={}",
                blocksProduced, lastUsedSlot, nextBlockNumber - 1);

        return blocksProduced;
    }

    public int getSlotLengthMillis() {
        return slotLengthMillis;
    }

    private void notifyServer() {
        BlockProducerHelper.notifyServer(nodeServerSupplier.get());
    }
}
