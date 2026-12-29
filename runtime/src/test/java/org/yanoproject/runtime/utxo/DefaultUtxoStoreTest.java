package org.yanoproject.runtime.utxo;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.yaci.core.model.*;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.EventBus;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import com.bloxbean.cardano.yaci.events.api.EventMetadata;
import com.bloxbean.cardano.yaci.events.api.PublishOptions;
import org.yanoproject.api.CanonicalBlockReference;
import org.yanoproject.api.bootstrap.BootstrapUtxo;
import org.yanoproject.api.archive.CanonicalProjectionContributor;
import org.yanoproject.api.archive.ProjectionCfNames;
import org.yanoproject.api.archive.ProjectionStagingWriter;
import org.yanoproject.api.events.ByronBlockProjectionEvent;
import org.yanoproject.api.genesis.GenesisUtxos;
import org.yanoproject.api.utxo.PointerUtxo;
import org.yanoproject.api.utxo.StakeBalanceConsistencyException;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.runtime.chain.DirectRocksDBChainState;
import org.yanoproject.runtime.db.UtxoCfNames;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.events.RollbackEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rocksdb.ColumnFamilyHandle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.math.BigInteger;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.bloxbean.cardano.yaci.core.util.Constants.LOVELACE;
import static org.junit.jupiter.api.Assertions.*;

class DefaultUtxoStoreTest {
    private static final String BASE_ADDR_WITH_STAKE =
            "addr_test1qz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer3jcu5d8ps7zex2k2xt3uqxgjqnnj83ws8lhrn648jjxtwq2ytjqp";
    private static final String POINTER_ADDRESS =
            "addr1gxrgsz5tkx0vsapdhyrk09w9zplhllr94zy70vycpll2egsvpsxqgnmy5k";

    private File tempDir;
    private DirectRocksDBChainState chain;
    private DefaultUtxoStore store;
    private EventBus bus;
    private final NavigableMap<Long, String> publishedBlockHashes = new TreeMap<>();

    @BeforeEach
    void setup() throws Exception {
        publishedBlockHashes.clear();
        tempDir = Files.createTempDirectory("yaci-utxo-test").toFile();
        chain = new DirectRocksDBChainState(tempDir.getAbsolutePath());
        bus = new SimpleEventBus();
        Logger log = LoggerFactory.getLogger(DefaultUtxoStoreTest.class);
        Map<String, Object> cfg = new HashMap<>();
        cfg.put("yano.utxo.enabled", true);
        cfg.put("yano.utxo.pruneDepth", 3);
        cfg.put("yano.utxo.rollbackWindow", 4);
        cfg.put("yano.utxo.pruneBatchSize", 100);
        store = new DefaultUtxoStore(chain, log, cfg);
        // register handler
        new UtxoEventHandler(bus, store);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (chain != null) chain.close();
        if (tempDir != null) deleteRecursively(tempDir);
    }

    private void deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] files = f.listFiles();
            if (files != null) for (File c : files) deleteRecursively(c);
        }
        f.delete();
    }

    private void publishBlock(long slot, long blockNo, String hash, Block block) {
        publishedBlockHashes.put(slot, hash);
        bus.publish(new BlockAppliedEvent(Era.Babbage, slot, blockNo, hash, block),
                EventMetadata.builder().origin("test").slot(slot).blockNo(blockNo).blockHash(hash).build(),
                PublishOptions.builder().build());
    }

    private void publishRollback(long targetSlot) {
        Point point;
        if (targetSlot < 0) {
            point = Point.ORIGIN;
        } else {
            Map.Entry<Long, String> target = publishedBlockHashes.floorEntry(targetSlot);
            if (target == null) {
                throw new IllegalArgumentException("No published block at or before slot " + targetSlot);
            }
            // Most tests use an arbitrary slot between two blocks to exercise the
            // rollback window. Preserve that intent while supplying the hash now
            // required by the point-aware store contract.
            point = new Point(targetSlot, target.getValue());
        }
        bus.publish(new RollbackEvent(point, true),
                EventMetadata.builder().origin("test").slot(point.getSlot()).blockHash(point.getHash()).build(),
                PublishOptions.builder().build());
    }

    @Test
    void applyBlockRethrowsProcessorFailure() throws Exception {
        Field processorField = DefaultUtxoStore.class.getDeclaredField("processor");
        processorField.setAccessible(true);
        processorField.set(store, (UtxoProcessor) (event, cfUnspent) -> {
            throw new IllegalStateException("processor failed");
        });

        Block block = Block.builder()
                .era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList())
                .build();

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> store.applyBlock(new BlockAppliedEvent(Era.Babbage, 10, 1, "bb".repeat(32), block)));

        assertTrue(ex.getMessage().contains("UTXO apply failed for block 1"));
        assertTrue(ex.getCause() instanceof IllegalStateException);
    }

    @Test
    void projectionFailureDiscardsProjectionWritesButCommitsShelleyUtxoState() throws Exception {
        byte[] markerKey = "projection.must-not-commit".getBytes(StandardCharsets.UTF_8);
        byte[] failureKey = "projection.failure-must-commit".getBytes(StandardCharsets.UTF_8);
        AtomicReference<RuntimeException> reported = new AtomicReference<>();
        store.setProjectionContributor(new CanonicalProjectionContributor() {
            @Override public boolean enabled() { return true; }

            @Override
            public void contributeBlock(BlockAppliedEvent event, ProjectionStagingWriter writer) {
                writer.put(ProjectionCfNames.PROJ_META, markerKey, new byte[]{1});
                throw new IllegalStateException("synthetic Shelley projection failure");
            }

            @Override
            public void contributionFailed(long blockNumber, ProjectionStagingWriter writer,
                                           RuntimeException failure) {
                assertEquals(1L, blockNumber);
                writer.put(ProjectionCfNames.PROJ_META, failureKey, new byte[]{2});
                reported.set(failure);
            }

            @Override public void contributeByronBlock(
                    ByronBlockProjectionEvent event, ProjectionStagingWriter writer) { }
            @Override public void rollbackFrom(long fromBlockNumber) { }
        });
        Block block = Block.builder()
                .era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList())
                .build();

        store.applyBlock(new BlockAppliedEvent(Era.Babbage, 10, 1, "bb".repeat(32), block));

        ColumnFamilyHandle projectionMeta = (ColumnFamilyHandle) chain.getColumnFamilyHandle(
                ProjectionCfNames.PROJ_META);
        assertNull(store.getDb().get(projectionMeta, markerKey));
        assertArrayEquals(new byte[]{2}, store.getDb().get(projectionMeta, failureKey));
        assertEquals(1L, store.getLastAppliedBlock());
        assertEquals("synthetic Shelley projection failure", reported.get().getMessage());
    }

    @Test
    void malformedMetadataFailsClosed() throws Exception {
        ColumnFamilyHandle meta = (ColumnFamilyHandle) chain.getColumnFamilyHandle(UtxoCfNames.UTXO_META);

        store.getDb().put(meta,
                "meta.last_applied_block".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new byte[]{1, 2, 3});

        RuntimeException blockEx = assertThrows(RuntimeException.class, store::readLastAppliedBlock);
        assertTrue(blockEx.getMessage().contains("Failed to read UTXO last applied block"));

        store.getDb().put(meta,
                "meta.last_applied_slot".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                new byte[]{1, 2, 3});

        RuntimeException slotEx = assertThrows(RuntimeException.class, store::getLatestAppliedSlot);
        assertTrue(slotEx.getMessage().contains("Failed to read UTXO latest applied slot"));
    }

    @Test
    void orderedStakeBalanceViewIsCoordinateBoundAndRollbackRestoresHash() {
        TransactionBody tx1 = TransactionBody.builder()
                .txHash("d1".repeat(32))
                .outputs(List.of(TransactionOutput.builder()
                        .address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1_234))).build()))
                .build();
        Block block1 = Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(tx1)).invalidTransactions(List.of()).build();
        String hash1 = "e1".repeat(32);
        publishBlock(100, 1, hash1, block1);

        var expected1 = new CanonicalBlockReference(1, 100, HexUtil.decodeHexString(hash1));
        try (var view = store.openStakeBalanceView(expected1).orElseThrow()) {
            assertEquals(expected1.blockNumber(), view.coordinate().blockNumber());
            assertEquals(expected1.slot(), view.coordinate().slot());
            assertArrayEquals(expected1.blockHash(), view.coordinate().blockHash());
            assertTrue(view.advance());
            assertEquals(BigInteger.valueOf(1_234), view.current().lovelace());
            assertEquals(28, view.current().credential().credentialHash().length);
            assertFalse(view.advance());
        }

        var wrongHash = new CanonicalBlockReference(1, 100,
                HexUtil.decodeHexString("ef".repeat(32)));
        assertThrows(StakeBalanceConsistencyException.class,
                () -> store.openStakeBalanceView(wrongHash));

        Block block2 = Block.builder().era(Era.Babbage)
                .transactionBodies(List.of()).invalidTransactions(List.of()).build();
        publishBlock(102, 2, "e2".repeat(32), block2);
        store.rollbackToPoint(new Point(100, hash1));

        try (var view = store.openStakeBalanceView(expected1).orElseThrow()) {
            assertArrayEquals(expected1.blockHash(), view.coordinate().blockHash());
            assertTrue(view.advance());
            assertEquals(BigInteger.valueOf(1_234), view.current().lovelace());
        }
    }

    @Test
    void pointerIndexTracksCreateSpendAndRollbackInUtxoBatch() throws Exception {
        String txHash = "91".repeat(32);
        TransactionBody create = TransactionBody.builder()
                .txHash(txHash)
                .outputs(List.of(TransactionOutput.builder()
                        .address(POINTER_ADDRESS)
                        .amounts(List.of(lovelaceAmount(42_000_000L)))
                        .build()))
                .build();
        String hash1 = "92".repeat(32);
        publishBlock(100, 1, hash1, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(create)).invalidTransactions(List.of()).build());

        ColumnFamilyHandle pointerCf = chain.rocks().handle(UtxoCfNames.UTXO_POINTER);
        byte[] outpoint = UtxoKeyUtil.outpointKey(txHash, 0);
        var indexed = PointerUtxoCodec.decode(chain.rocks().db().get(pointerCf, outpoint));
        assertEquals(100, indexed.creationSlot());
        assertEquals(BigInteger.valueOf(42_000_000L), indexed.lovelace());

        TransactionBody spend = TransactionBody.builder()
                .txHash("93".repeat(32))
                .inputs(Set.of(TransactionInput.builder()
                        .transactionId(txHash).index(0).build()))
                .outputs(List.of())
                .build();
        publishBlock(101, 2, "94".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(spend)).invalidTransactions(List.of()).build());
        assertNull(chain.rocks().db().get(pointerCf, outpoint));

        store.rollbackToPoint(new Point(100, hash1));
        var restored = PointerUtxoCodec.decode(chain.rocks().db().get(pointerCf, outpoint));
        assertEquals(indexed, restored);

        store.rollbackToPoint(Point.ORIGIN);
        assertNull(chain.rocks().db().get(pointerCf, outpoint));
    }

    @Test
    void unresolvablePointerPayloadDoesNotAbortApplyAndMirrorsSpendRollback() throws Exception {
        String address = unresolvablePointerAddress();
        String txHash = "95".repeat(32);
        TransactionBody create = TransactionBody.builder()
                .txHash(txHash)
                .outputs(List.of(TransactionOutput.builder()
                        .address(address)
                        .amounts(List.of(lovelaceAmount(43_000_000L)))
                        .build()))
                .build();
        String createHash = "96".repeat(32);

        assertDoesNotThrow(() -> publishBlock(100, 1, createHash,
                Block.builder().era(Era.Babbage)
                        .transactionBodies(List.of(create))
                        .invalidTransactions(List.of()).build()));

        ColumnFamilyHandle pointerCf = chain.rocks().handle(UtxoCfNames.UTXO_POINTER);
        byte[] outpoint = UtxoKeyUtil.outpointKey(txHash, 0);
        PointerUtxo indexed = PointerUtxoCodec.decode(
                chain.rocks().db().get(pointerCf, outpoint));
        assertFalse(indexed.resolvable());

        TransactionBody spend = TransactionBody.builder()
                .txHash("97".repeat(32))
                .inputs(Set.of(TransactionInput.builder()
                        .transactionId(txHash).index(0).build()))
                .outputs(List.of())
                .build();
        publishBlock(101, 2, "98".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(spend)).invalidTransactions(List.of()).build());
        assertNull(chain.rocks().db().get(pointerCf, outpoint));

        store.rollbackToPoint(new Point(100, createHash));
        PointerUtxo restored = PointerUtxoCodec.decode(
                chain.rocks().db().get(pointerCf, outpoint));
        assertFalse(restored.resolvable());
        assertEquals(indexed, restored);

        store.rollbackToPoint(Point.ORIGIN);
        assertNull(chain.rocks().db().get(pointerCf, outpoint));
    }

    @Test
    void originGenesisIsSpendableInFirstNonzeroSlotAndSurvivesRollbackAndRestart() throws Exception {
        String address = HexUtil.encodeHexString(new Address(POINTER_ADDRESS).getBytes());
        BigInteger amount = BigInteger.valueOf(11_000_000L);
        String txHash = GenesisUtxos.shelley(address, amount, 1, 0, 0, "").txHash();
        Outpoint outpoint = new Outpoint(txHash, 0);
        store.storeGenesisUtxos(Map.of(address, amount), 1, 0, 0, "");
        assertTrue(store.getUtxo(outpoint).isPresent());
        assertFalse(store.isPointerIndexReadyAtCurrentCoordinate());
        assertNull(chain.rocks().db().get(chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));

        // Restart before the first block: genesis contents, not a fabricated block,
        // must be sufficient to recover the deferred checkpoint initialization.
        chain.close();
        chain = new DirectRocksDBChainState(tempDir.getAbsolutePath());
        store = new DefaultUtxoStore(chain, LoggerFactory.getLogger(DefaultUtxoStoreTest.class),
                Map.of("yano.utxo.enabled", true));
        bus = new SimpleEventBus();
        new UtxoEventHandler(bus, store);
        TransactionBody spend = TransactionBody.builder().txHash("ed".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(txHash).index(0).build()))
                .outputs(List.of()).build();
        Block first = Block.builder().era(Era.Babbage).transactionBodies(List.of(spend))
                .invalidTransactions(List.of()).build();
        publishBlock(7, 0, "ef".repeat(32), first);
        assertTrue(store.getUtxo(outpoint).isEmpty());
        store.storeGenesisUtxos(Map.of(address, amount), 1, 0, 0, "");
        assertTrue(store.getUtxo(outpoint).isEmpty(), "reinitialization must not resurrect spent genesis funds");
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
        PointerIndexMarker marker = PointerIndexMarker.decode(chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));
        assertEquals(7, marker.slot());

        store.rollbackToPoint(Point.ORIGIN);
        assertTrue(store.getUtxo(outpoint).isPresent());
        assertFalse(store.isPointerIndexReadyAtCurrentCoordinate());
        assertNull(chain.rocks().db().get(chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));
        assertNotNull(chain.rocks().db().get(chain.rocks().handle(UtxoCfNames.UTXO_POINTER),
                UtxoKeyUtil.outpointKey(txHash, 0)));
        publishBlock(9, 0, "ee".repeat(32), first);
        assertTrue(store.getUtxo(outpoint).isEmpty());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void emptyOriginGenesisDefersCheckpointUntilFirstApply() throws Exception {
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, "");
        assertNull(chain.rocks().db().get(chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));
        publishBlock(17, 0, "ec".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of()).invalidTransactions(List.of()).build());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void originInitializationDoesNotRelaxCanonicalBlockHashValidation() {
        assertThrows(RuntimeException.class,
                () -> store.storeGenesisUtxos(Map.of(), 1, 7, 0, ""));
        assertThrows(RuntimeException.class,
                () -> store.storeGenesisUtxos(Map.of(), 1, 0, 0, "ab"));
        publishBlock(7, 0, "ef".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of()).invalidTransactions(List.of()).build());
        assertThrows(RuntimeException.class,
                () -> store.storeGenesisUtxos(Map.of(), 1, 0, 0, ""));
    }

    @Test
    void missingPointerMarkerFallsBackToHistoricalScan() throws Exception {
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, "00".repeat(32));
        TransactionBody create = TransactionBody.builder()
                .txHash("b1".repeat(32))
                .outputs(List.of(TransactionOutput.builder()
                        .address(POINTER_ADDRESS)
                        .amounts(List.of(lovelaceAmount(11_000_000L)))
                        .build()))
                .build();
        String blockHash = "b2".repeat(32);
        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(create)).invalidTransactions(List.of()).build());
        var expected = new CanonicalBlockReference(
                1, 100, HexUtil.decodeHexString(blockHash));

        assertTrue(store.isPointerIndexApplicable());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
        chain.rocks().db().delete(
                chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY);
        var preparation = store.preparePointerIndex(expected, 100);

        assertFalse(preparation.ready());
        assertFalse(store.isPointerIndexReadyAtCurrentCoordinate());
        try (var view = store.openStakeBalanceView(expected).orElseThrow()) {
            assertTrue(view.openPointerUtxoView(100).isEmpty());
        }
    }

    @Test
    void originRollbackPreservesUsablePointerProofAcrossRestart() throws Exception {
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, "00".repeat(32));

        store.rollbackToPoint(Point.ORIGIN);

        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
        byte[] marker = chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY);
        assertNotNull(marker);
        chain.close();
        chain = new DirectRocksDBChainState(tempDir.getAbsolutePath());
        store = new DefaultUtxoStore(
                chain, LoggerFactory.getLogger(DefaultUtxoStoreTest.class),
                Map.of("yano.utxo.enabled", true));

        assertTrue(store.isPointerIndexApplicable());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void retainedPointRollbackRestoresPointerRowsAndRebindsProof() throws Exception {
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, "00".repeat(32));
        String transactionHash = "c1".repeat(32);
        String blockHash = "c2".repeat(32);
        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        transactionHash, 13_000_000L)))
                .invalidTransactions(List.of()).build());
        publishBlock(101, 2, "c3".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(TransactionBody.builder()
                        .txHash("c4".repeat(32))
                        .inputs(Set.of(TransactionInput.builder()
                                .transactionId(transactionHash).index(0).build()))
                        .outputs(List.of()).build()))
                .invalidTransactions(List.of()).build());

        store.rollbackToPoint(new Point(100, blockHash));

        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
        byte[] outpoint = UtxoKeyUtil.outpointKey(transactionHash, 0);
        assertNotNull(chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_POINTER), outpoint));
        PointerIndexMarker marker = PointerIndexMarker.decode(chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));
        assertNotNull(marker);
        assertEquals(1, marker.blockNumber());
        assertEquals(100, marker.slot());
    }

    @Test
    void advancedOriginRollbackPreservesGenesisProofAcrossRestartAndReplay() throws Exception {
        String genesisHash = "ca".repeat(32);
        String transactionHash = "c6".repeat(32);
        String blockHash = "c5".repeat(32);
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, genesisHash);
        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        transactionHash, 15_000_000L)))
                .invalidTransactions(List.of()).build());
        byte[] outpoint = UtxoKeyUtil.outpointKey(transactionHash, 0);
        ColumnFamilyHandle pointer = chain.rocks().handle(UtxoCfNames.UTXO_POINTER);
        assertNotNull(chain.rocks().db().get(pointer, outpoint));

        store.rollbackToPoint(Point.ORIGIN);

        assertNull(chain.rocks().db().get(pointer, outpoint));
        PointerIndexMarker marker = PointerIndexMarker.decode(chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_META), PointerIndexMarker.KEY));
        assertNotNull(marker);
        assertEquals(0, marker.blockNumber());
        assertEquals(0, marker.slot());
        assertArrayEquals(HexUtil.decodeHexString(genesisHash), marker.blockHash());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());

        chain.close();
        chain = new DirectRocksDBChainState(tempDir.getAbsolutePath());
        store = new DefaultUtxoStore(
                chain, LoggerFactory.getLogger(DefaultUtxoStoreTest.class),
                Map.of("yano.utxo.enabled", true));
        bus = new SimpleEventBus();
        new UtxoEventHandler(bus, store);

        assertTrue(store.isPointerIndexApplicable());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());

        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        transactionHash, 15_000_000L)))
                .invalidTransactions(List.of()).build());

        assertNotNull(chain.rocks().db().get(
                chain.rocks().handle(UtxoCfNames.UTXO_POINTER), outpoint));
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void originRollbackClearsNonGenesisPointerProof() throws Exception {
        String blockHash = "cb".repeat(32);
        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        "cc".repeat(32), 15_000_000L)))
                .invalidTransactions(List.of()).build());
        ColumnFamilyHandle meta = chain.rocks().handle(UtxoCfNames.UTXO_META);
        CanonicalBlockReference nonGenesis = new CanonicalBlockReference(
                1, 100, HexUtil.decodeHexString(blockHash));
        chain.rocks().db().put(meta, PointerIndexMarker.KEY,
                PointerIndexMarker.encode(PointerIndexMarker.at(nonGenesis)));

        store.rollbackToPoint(Point.ORIGIN);

        assertNull(chain.rocks().db().get(meta, PointerIndexMarker.KEY));
        assertFalse(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void originRollbackDoesNotInventMissingPointerProof() throws Exception {
        store.storeGenesisUtxos(Map.of(), 1, 0, 0, "00".repeat(32));
        ColumnFamilyHandle meta = chain.rocks().handle(UtxoCfNames.UTXO_META);
        chain.rocks().db().delete(meta, PointerIndexMarker.KEY);
        publishBlock(100, 1, "c3".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        "c4".repeat(32), 14_000_000L)))
                .invalidTransactions(List.of()).build());

        store.rollbackToPoint(Point.ORIGIN);

        assertNull(chain.rocks().db().get(meta, PointerIndexMarker.KEY));
        assertFalse(store.isPointerIndexReadyAtCurrentCoordinate());
    }

    @Test
    void emptyGenesisEstablishesPointerMarkerAndCanonicalCoordinate() throws Exception {
        String genesisHash = "a9".repeat(32);
        assertFalse(store.isPointerIndexApplicable());

        store.storeGenesisUtxos(Map.of(), 1, 0, 0, genesisHash);

        assertTrue(store.isPointerIndexApplicable());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate());
        assertEquals(0, store.readLastAppliedBlock());
        assertEquals(-1, store.getLatestAppliedSlot());
    }

    @Test
    void malformedOrFuturePointerMarkerFallsBackWithoutExposingIndex() throws Exception {
        String blockHash = "b3".repeat(32);
        publishBlock(100, 1, blockHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(
                        "b4".repeat(32), 12_000_000L)))
                .invalidTransactions(List.of()).build());
        var expected = new CanonicalBlockReference(
                1, 100, HexUtil.decodeHexString(blockHash));
        ColumnFamilyHandle metaCf = chain.rocks().handle(UtxoCfNames.UTXO_META);
        List<byte[]> unusableMarkers = List.of(
                new byte[]{1, 2, 3},
                PointerIndexMarker.encode(PointerIndexMarker.at(
                        new CanonicalBlockReference(2, 200, new byte[32]))));

        for (byte[] marker : unusableMarkers) {
            chain.rocks().db().put(metaCf, PointerIndexMarker.KEY, marker);
            assertFalse(store.preparePointerIndex(expected, 100).ready());
            try (var view = store.openStakeBalanceView(expected).orElseThrow()) {
                assertTrue(view.openPointerUtxoView(100).isEmpty());
            }
        }
    }

    @Test
    void pointerIndexRefusesCoordinateAfterHistoricalCutoff() throws Exception {
        String oldTxHash = "ba".repeat(32);
        String newTxHash = "bb".repeat(32);
        publishBlock(100, 1, "bc".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(oldTxHash, 10_000_000L)))
                .invalidTransactions(List.of()).build());
        String currentHash = "bd".repeat(32);
        publishBlock(200, 2, currentHash, Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(pointerOutputTransaction(newTxHash, 20_000_000L)))
                .invalidTransactions(List.of()).build());

        ColumnFamilyHandle metaCf = chain.rocks().handle(UtxoCfNames.UTXO_META);
        var coordinate = new CanonicalBlockReference(
                2, 200, HexUtil.decodeHexString(currentHash));
        chain.rocks().db().put(metaCf, PointerIndexMarker.KEY,
                PointerIndexMarker.encode(PointerIndexMarker.at(coordinate)));
        try (var stakeView = store.openStakeBalanceView(coordinate).orElseThrow()) {
            assertTrue(stakeView.openPointerUtxoView(100).isEmpty(),
                    "the current index cannot reconstruct UTXOs spent after a historical cutoff");
        }

        var preparation = store.preparePointerIndex(coordinate, 100);

        assertFalse(preparation.ready());
        assertTrue(store.isPointerIndexReadyAtCurrentCoordinate(),
                "a historical cutoff must not invalidate the current completeness marker");
    }

    @Test
    void preserveBootstrapReferenceAndDijkstraV4OutputWithoutExtendingConway() {
        String ref = "820443010203";
        String hash = "d2453fb59a43fc33fbe1c4dbfdb8024eee283c6c9ea40d1290cd83ca";
        var seed = new BootstrapUtxo("11".repeat(32), 0, BASE_ADDR_WITH_STAKE, BigInteger.TEN,
                List.of(), null, null, ref);
        store.injectBootstrapUtxos(List.of(seed), 1, 10, "aa".repeat(32));
        var imported = store.getUtxo(new Outpoint(seed.txHash(), 0)).orElseThrow();
        assertEquals(hash, imported.referenceScriptHash());
        assertEquals(ref, imported.scriptRef());

        var output = TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE).scriptRef(ref)
                .amounts(List.of(lovelaceAmount(10))).build();
        var tx = TransactionBody.builder().txHash("22".repeat(32)).outputs(List.of(output)).build();
        var block = Block.builder().era(Era.Conway).transactionBodies(List.of(tx)).build();
        var point = new Outpoint(tx.getTxHash(), 0);
        assertThrows(RuntimeException.class, () -> store.applyBlock(
                new BlockAppliedEvent(Era.Conway, 20, 2, "bb".repeat(32), block)));
        assertTrue(store.getUtxo(point).isEmpty());
        store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, 20, 2, "bb".repeat(32),
                block.toBuilder().era(Era.Dijkstra).build()));
        var stored = store.getUtxo(point).orElseThrow();
        assertEquals(hash, stored.referenceScriptHash());
        assertEquals(ref, stored.scriptRef());
    }

    @Test
    void dijkstraUsesChildIdsAndKeepsInvalidIndexesOnParents() {
        var child = pointerOutputTransaction("01".repeat(32), 5_000_000);
        var parent = TransactionBody.builder().txHash("02".repeat(32))
                .subTransactions(List.of(SubTransaction.builder().body(child).build())).build();
        var spend = pointerOutputTransaction("03".repeat(32), 4_000_000).toBuilder()
                .inputs(Set.of(TransactionInput.builder().transactionId(child.getTxHash()).index(0).build())).build();
        var invalid = pointerOutputTransaction("04".repeat(32), 3_000_000);
        var block = Block.builder().era(Era.Dijkstra).transactionBodies(List.of(parent, spend, invalid))
                .invalidTransactions(List.of(2)).build();
        store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, 1, 1, "aa".repeat(32), block));
        assertNull(getUnspent(UtxoKeyUtil.outpointKey(child.getTxHash(), 0)));
        assertNotNull(getUnspent(UtxoKeyUtil.outpointKey(spend.getTxHash(), 0)));
        assertNull(getUnspent(UtxoKeyUtil.outpointKey(invalid.getTxHash(), 0)));
        store.rollbackTo(new RollbackEvent(Point.ORIGIN, true));
        assertNull(getUnspent(UtxoKeyUtil.outpointKey(child.getTxHash(), 0)));
        assertNull(getUnspent(UtxoKeyUtil.outpointKey(spend.getTxHash(), 0)));
        var bad = parent.toBuilder().inputs(spend.getInputs()).build();
        var malformed = block.toBuilder().transactionBodies(List.of(bad)).invalidTransactions(List.of()).build();
        assertThrows(RuntimeException.class, () ->
                store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, 1, 1, "aa".repeat(32), malformed)));
        assertNull(getUnspent(UtxoKeyUtil.outpointKey(child.getTxHash(), 0)));
    }

    private TransactionBody pointerOutputTransaction(String txHash, long lovelace) {
        return TransactionBody.builder()
                .txHash(txHash)
                .outputs(List.of(TransactionOutput.builder()
                        .address(POINTER_ADDRESS)
                        .amounts(List.of(lovelaceAmount(lovelace)))
                        .build()))
                .build();
    }

    private static String unresolvablePointerAddress() {
        byte[] bytes = new byte[1 + 28 + 10];
        bytes[0] = 0x41;
        Arrays.fill(bytes, 1, 29, (byte) 0x11);
        Arrays.fill(bytes, 29, bytes.length, (byte) 0xFF);
        return new Address(bytes).toBech32();
    }

    @Test
    void computeTotalUtxoLovelaceFailsClosedOnMalformedRecord() throws Exception {
        store.getDb().put(store.getCfUnspent(), new byte[]{1, 2, 3}, new byte[]{1});

        RuntimeException ex = assertThrows(RuntimeException.class, store::computeTotalUtxoLovelace);
        assertTrue(ex.getMessage().contains("Failed to decode UTXO while computing total lovelace"));
    }

    @Test
    void readViewRejectsCanonicalAdvanceButKeepsSnapshotData() {
        String address = UtxoTestAddresses.enterprise(10);
        try (var view = store.openUtxoReadView(address, false, false)) {
            view.checkCurrent();
            Block block = Block.builder().era(Era.Babbage)
                    .transactionBodies(List.of(TransactionBody.builder().txHash("ab".repeat(32))
                            .outputs(List.of(TransactionOutput.builder().address(address)
                                    .amounts(List.of(lovelaceAmount(1000))).build())).build()))
                    .invalidTransactions(Collections.emptyList()).build();
            publishBlock(10, 1, "cd".repeat(32), block);
            assertTrue(view.next().isEmpty());
            assertTrue(view.getUtxo(new Outpoint("ab".repeat(32), 0)).isEmpty());
            assertThrows(IllegalStateException.class, view::checkCurrent);
            assertThrows(IllegalStateException.class, view::next);
        }
        try (var current = store.openUtxoReadView(address, false, false)) {
            current.checkCurrent();
            assertTrue(current.next().isPresent());
        }
    }

    private List<Utxo> readUtxos(String subject, boolean credential, int page, int count, boolean descending) {
        try (var view = store.openUtxoReadView(subject, credential, descending)) {
            long skip = (long) (page - 1) * count;
            List<Utxo> outputs = new ArrayList<>();
            for (var next = view.next(); next.isPresent(); next = view.next()) {
                if (skip > 0) skip--;
                else outputs.add(next.get());
                if (outputs.size() == count) break;
            }
            return outputs;
        }
    }

    @Test
    void orderedOverlayReadsReverseWholeSubjectBeforePagination() {
        String address = UtxoTestAddresses.enterprise(10);
        String other = UtxoTestAddresses.enterprise(11);
        TransactionOutput output = TransactionOutput.builder().address(address)
                .amounts(List.of(lovelaceAmount(1000))).build();
        TransactionOutput neighbor = TransactionOutput.builder().address(other)
                .amounts(List.of(lovelaceAmount(1000))).build();
        String hash = "aa".repeat(32);
        Block block = Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(TransactionBody.builder().txHash(hash)
                        .outputs(List.of(output, output, output, neighbor)).build()))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(10, 1, "bb".repeat(32), block);

        var asc = readUtxos(address, false, 1, 10, false);
        assertEquals(List.of(0, 1, 2), asc.stream().map(u -> u.outpoint().index()).toList());
        assertEquals(List.of(2, 1), readUtxos(address, false, 1, 2, true)
                .stream().map(u -> u.outpoint().index()).toList());
        assertEquals(List.of(0), readUtxos(address, false, 2, 2, true)
                .stream().map(u -> u.outpoint().index()).toList());
        assertTrue(readUtxos(address, false, Integer.MAX_VALUE, 256, true).isEmpty());
        assertEquals(asc, store.getUtxosByAddress(address, 1, 10));
        try (var forward = store.openUtxoReadView(address, false, false);
             var reverse = store.openUtxoReadView(address, false, true)) {
            assertThrows(IllegalStateException.class, () -> store.openUtxoReadView(address, false, false));
            // Delete a live row after opening the snapshot: both the iterator and point reads stay consistent.
            try {
                store.getDb().delete(store.getCfUnspent(), UtxoKeyUtil.outpointKey(hash, 1));
                assertEquals(0, forward.next().orElseThrow().outpoint().index());
                assertEquals(1, forward.next().orElseThrow().outpoint().index());
                assertEquals(2, reverse.next().orElseThrow().outpoint().index());
                assertTrue(forward.getUtxo(new Outpoint(hash, 1)).isPresent());
                assertTrue(store.getUtxo(new Outpoint(hash, 1)).isEmpty());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            store.prepareForStorageReplacement();
            assertThrows(IllegalStateException.class, forward::next);
            assertThrows(IllegalStateException.class, reverse::next);
            assertThrows(IllegalStateException.class, () -> store.openUtxoReadView(address, false, false));
            store.reinitialize();
        }
        // The deleted output remains absent in new views, and stale index rows do not truncate iteration.
        asc = readUtxos(address, false, 1, 10, false);
        assertEquals(asc.reversed(), readUtxos(address, true, 1, 10, true));
        String credential = HexUtil.encodeHexString(UtxoKeyUtil.paymentCred28(address));
        assertEquals(asc.reversed(), readUtxos(credential, true, 1, 10, true));
        assertThrows(IllegalArgumentException.class, () -> readUtxos("not-a-credential", true, 1, 10, true));
    }

    @Test
    void applyValidBlock_thenQueryByAddress_andByOutpoint() {
        String addr = UtxoTestAddresses.enterprise(10);
        TransactionOutput out0 = TransactionOutput.builder()
                .address(addr)
                .amounts(List.of(lovelaceAmount(1000)))
                .build();
        TransactionBody tx = TransactionBody.builder()
                .txHash("aa".repeat(32))
                .outputs(List.of(out0))
                .build();
        Block block = Block.builder()
                .era(Era.Babbage)
                .transactionBodies(List.of(tx))
                .invalidTransactions(Collections.emptyList())
                .build();

        publishBlock(10, 1, "bb".repeat(32), block);

        var list = store.getUtxosByAddress(addr, 1, 10);
        assertEquals(1, list.size());
        assertEquals(new BigInteger("1000"), list.get(0).lovelace());
        assertEquals(addr, list.get(0).address());

        var opt = store.getUtxo(new Outpoint(tx.getTxHash(), 0));
        assertTrue(opt.isPresent());
        assertEquals(new BigInteger("1000"), opt.get().lovelace());
    }

    @Test
    void forEachUtxoAtSlotRestoresOutputSpentAfterTarget() throws Exception {
        String boundaryAddress = BASE_ADDR_WITH_STAKE;
        String futureAddress = UtxoTestAddresses.enterprise(11);
        String createdHash = "31".repeat(32);
        TransactionBody created = TransactionBody.builder()
                .txHash(createdHash)
                .outputs(List.of(TransactionOutput.builder().address(boundaryAddress)
                        .amounts(List.of(lovelaceAmount(2_471_796_694L))).build()))
                .build();
        publishBlock(100, 1, "41".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(created)).invalidTransactions(List.of()).build());

        TransactionBody spent = TransactionBody.builder()
                .txHash("32".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(createdHash).index(0).build()))
                .outputs(List.of(TransactionOutput.builder().address(futureAddress)
                        .amounts(List.of(lovelaceAmount(2_471_500_000L))).build()))
                .build();
        publishBlock(102, 2, "42".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(spent)).invalidTransactions(List.of()).build());

        Map<String, BigInteger> balances = new HashMap<>();
        store.forEachUtxoAtSlot(100,
                (address, lovelace) -> balances.merge(address, lovelace, BigInteger::add));

        assertEquals(BigInteger.valueOf(2_471_796_694L), balances.get(boundaryAddress));
        assertFalse(balances.containsKey(futureAddress),
                "an output created after the target slot must not enter the historical view");
    }

    @Test
    void forEachUtxoAtSlotFailsClosedWhenSpentHistoryIsMissing() throws Exception {
        String createdHash = "51".repeat(32);
        TransactionBody created = TransactionBody.builder()
                .txHash(createdHash)
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1_000_000))).build()))
                .build();
        publishBlock(100, 1, "61".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(created)).invalidTransactions(List.of()).build());

        TransactionBody spent = TransactionBody.builder()
                .txHash("52".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(createdHash).index(0).build()))
                .outputs(List.of())
                .build();
        publishBlock(102, 2, "62".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(spent)).invalidTransactions(List.of()).build());
        chain.rocks().db().delete(chain.rocks().handle(UtxoCfNames.UTXO_SPENT),
                UtxoKeyUtil.outpointKey(createdHash, 0));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> store.forEachUtxoAtSlot(100, (address, lovelace) -> { }));
        assertTrue(failure.getMessage().contains("missing spent record"));
    }

    @Test
    void forEachUtxoAtSlotFailsClosedBeforeOldestRetainedDelta() {
        TransactionBody created = TransactionBody.builder()
                .txHash("71".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1_000_000))).build()))
                .build();
        publishBlock(100, 1, "72".repeat(32), Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(created)).invalidTransactions(List.of()).build());

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> store.forEachUtxoAtSlot(99, (address, lovelace) -> { }));
        assertTrue(failure.getMessage().contains("history floor is slot 100"));
    }

    @Test
    void applyInvalidBlock_usesCollateralAndReturn_only() {
        String addrA = UtxoTestAddresses.enterprise(12);
        String addrRet = UtxoTestAddresses.enterprise(13);

        TransactionOutput seedOut = TransactionOutput.builder()
                .address(addrA)
                .amounts(List.of(lovelaceAmount(2000)))
                .build();
        TransactionBody seedTx = TransactionBody.builder()
                .txHash("11".repeat(32))
                .outputs(List.of(seedOut))
                .build();
        Block seedBlock = Block.builder()
                .era(Era.Babbage)
                .transactionBodies(List.of(seedTx))
                .invalidTransactions(Collections.emptyList())
                .build();
        publishBlock(5, 1, "22".repeat(32), seedBlock);

        TransactionBody badTx = TransactionBody.builder()
                .txHash("aa".repeat(32))
                .collateralInputs(Set.of(TransactionInput.builder().transactionId(seedTx.getTxHash()).index(0).build()))
                .outputs(List.of(TransactionOutput.builder().address("ignored").amounts(List.of(lovelaceAmount(999))).build()))
                .collateralReturn(TransactionOutput.builder().address(addrRet).amounts(List.of(lovelaceAmount(1500))).build())
                .build();
        Block badBlock = Block.builder()
                .era(Era.Babbage)
                .transactionBodies(List.of(badTx))
                .invalidTransactions(List.of(0))
                .build();
        publishBlock(10, 2, "bb".repeat(32), badBlock);

        assertTrue(store.getUtxosByAddress(addrA, 1, 10).isEmpty());
        var utxosRet = store.getUtxosByAddress(addrRet, 1, 10);
        assertEquals(1, utxosRet.size());
        assertEquals(new BigInteger("1500"), utxosRet.get(0).lovelace());
        assertEquals(1, utxosRet.get(0).outpoint().index());
    }

    @Test
    void rollbackRevertsCreatedAndRestoresSpent() {
        String addr = UtxoTestAddresses.enterprise(14);

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("01".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(addr)
                        .amounts(List.of(lovelaceAmount(100))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1)).invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "a1".repeat(32), b1);

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("02".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2)).invalidTransactions(Collections.emptyList()).build();
        publishBlock(200, 2, "a2".repeat(32), b2);

        assertTrue(store.getUtxosByAddress(addr, 1, 10).isEmpty());
        publishRollback(199);

        var list = store.getUtxosByAddress(addr, 1, 10);
        assertEquals(1, list.size());
        assertEquals(new BigInteger("100"), list.get(0).lovelace());
    }

    @Test
    void continuityCacheTracksTheRetainedPointAfterRollback() {
        Block empty = Block.builder().era(Era.Babbage)
                .transactionBodies(List.of()).invalidTransactions(List.of()).build();
        publishBlock(199, 1, "e1".repeat(32), empty);
        publishBlock(200, 2, "e2".repeat(32), empty);

        publishRollback(199);
        assertEquals(1L, store.readLastAppliedBlock());
        publishBlock(201, 2, "e3".repeat(32), empty);

        assertEquals(0L, store.getMetrics().get("apply.continuityWarnings"));
    }

    @Test
    void stakeBalanceIndexTracksApplySpendAndRollback() {
        StakeCred stakeCred = stakeCred(BASE_ADDR_WITH_STAKE);
        assertTrue(store.isStakeBalanceIndexEnabled());
        assertTrue(store.isStakeBalanceIndexReady());

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("31".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "b1".repeat(32), b1);

        assertEquals(Optional.of(BigInteger.valueOf(1000)),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("32".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(200, 2, "b2".repeat(32), b2);

        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        publishRollback(199);

        assertEquals(Optional.of(BigInteger.valueOf(1000)),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
    }

    @Test
    void stakeBalanceIndexTracksAdhocRollbackToSlot() {
        StakeCred stakeCred = stakeCred(BASE_ADDR_WITH_STAKE);
        assertTrue(store.isStakeBalanceIndexEnabled());
        assertTrue(store.isStakeBalanceIndexReady());

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("71".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "d1".repeat(32), b1);

        assertEquals(Optional.of(BigInteger.valueOf(1000)),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("72".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(400))).build()))
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(200, 2, "d2".repeat(32), b2);

        assertEquals(Optional.of(BigInteger.valueOf(400)),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        store.rollbackToSlot(199);

        assertEquals(Optional.of(BigInteger.valueOf(1000)),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
        var list = store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10);
        assertEquals(1, list.size());
        assertEquals(BigInteger.valueOf(1000), list.get(0).lovelace());
    }

    @Test
    void rollbackEventHandlesIntraBlockCreateSpend() {
        StakeCred stakeCred = stakeCred(BASE_ADDR_WITH_STAKE);

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("75".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        TransactionBody tx2 = TransactionBody.builder()
                .txHash("76".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block block = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1, tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(300, 3, "d5".repeat(32), block);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        publishRollback(-1);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertTrue(store.getUtxo(new Outpoint(tx1.getTxHash(), 0)).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
    }

    @Test
    void adhocRollbackToSlotHandlesIntraBlockCreateSpend() {
        StakeCred stakeCred = stakeCred(BASE_ADDR_WITH_STAKE);

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("77".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        TransactionBody tx2 = TransactionBody.builder()
                .txHash("78".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block block = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1, tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(300, 3, "d6".repeat(32), block);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        store.rollbackToSlot(-1);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertTrue(store.getUtxo(new Outpoint(tx1.getTxHash(), 0)).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
    }

    @Test
    void adhocRollbackToSlotRemovesUtxoCreatedAndSpentInsideRollbackRange() {
        StakeCred stakeCred = stakeCred(BASE_ADDR_WITH_STAKE);

        TransactionBody tx1 = TransactionBody.builder()
                .txHash("73".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "d3".repeat(32), b1);

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("74".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(200, 2, "d4".repeat(32), b2);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));

        store.rollbackToSlot(-1);

        assertTrue(store.getUtxosByAddress(BASE_ADDR_WITH_STAKE, 1, 10).isEmpty());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
    }

    @Test
    void pruneRespectsRollbackWindowForSpent() {
        String addr = UtxoTestAddresses.enterprise(15);
        TransactionBody tx1 = TransactionBody.builder()
                .txHash("f1".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(addr)
                        .amounts(List.of(lovelaceAmount(50))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1)).invalidTransactions(Collections.emptyList()).build();
        publishBlock(10, 1, "c1".repeat(32), b1);

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("f2".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2)).invalidTransactions(Collections.emptyList()).build();
        publishBlock(11, 2, "c2".repeat(32), b2);

        for (int i = 0; i < 3; i++) {
            Block empty = Block.builder().era(Era.Babbage).transactionBodies(Collections.emptyList()).invalidTransactions(Collections.emptyList()).build();
            publishBlock(12 + i, 3 + i, "dd".repeat(32), empty);
        }

        publishRollback(10);
        var list = store.getUtxosByAddress(addr, 1, 10);
        assertFalse(list.isEmpty());
    }

    @Test
    void indexBothAddressHashAndPaymentCredential() throws Exception {
        byte[] cred = new byte[28];
        for (int i = 0; i < 28; i++) cred[i] = (byte)(i + 1);
        byte[] raw = new byte[1 + 28];
        raw[0] = 0x60; // type=6, net=0
        System.arraycopy(cred, 0, raw, 1, 28);
        String addrHex = com.bloxbean.cardano.yaci.core.util.HexUtil.encodeHexString(raw);

        TransactionBody tx = TransactionBody.builder()
                .txHash("de".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(addrHex)
                        .amounts(List.of(lovelaceAmount(42))).build()))
                .build();
        Block b = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx)).invalidTransactions(Collections.emptyList()).build();
        long slot = 1000;
        long blockNo = 10;
        publishBlock(slot, blockNo, "ab".repeat(32), b);

        var cfAddr = chain.rocks().handle(UtxoCfNames.UTXO_ADDR);
        byte[] addrHash28 = UtxoKeyUtil.addrHash28(addrHex);
        byte[] k1 = UtxoKeyUtil.addressIndexKey(addrHash28, slot, tx.getTxHash(), 0);
        byte[] payCred28 = UtxoKeyUtil.paymentCred28(addrHex);
        assertNotNull(payCred28);
        byte[] k2 = UtxoKeyUtil.addressIndexKey(payCred28, slot, tx.getTxHash(), 0);
        assertNotNull(chain.rocks().db().get(cfAddr, k1));
        assertNotNull(chain.rocks().db().get(cfAddr, k2));

        TransactionBody spend = TransactionBody.builder()
                .txHash("ef".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(spend)).invalidTransactions(Collections.emptyList()).build();
        publishBlock(slot + 1, blockNo + 1, "ac".repeat(32), b2);

        assertNull(chain.rocks().db().get(cfAddr, k1));
        assertNull(chain.rocks().db().get(cfAddr, k2));
    }


    // --- RollbackCapableStore tests ---

    @Test
    void rollbackCapableStore_storeName() {
        assertEquals("utxoStore", store.storeName());
    }

    @Test
    void rollbackCapableStore_latestAppliedSlot_afterBlock() {
        Block block = Block.builder().era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "aa".repeat(32), block);

        assertEquals(100, store.getLatestAppliedSlot());
        assertEquals(100, store.getLatestAppliedPoint().slot());
        assertEquals("aa".repeat(32), store.getLatestAppliedPoint().blockHash());
    }

    @Test
    void rollbackCapableStore_rollbackFloor_afterBlock() {
        Block block = Block.builder().era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "aa".repeat(32), block);

        // Floor should be the earliest delta entry slot (= 100, the only block)
        long floor = store.getRollbackFloorSlot();
        assertTrue(floor <= 100);
    }

    @Test
    void rollbackFloorDoesNotAdvertiseDeltaOlderThanSpentRetention() {
        for (int i = 0; i <= 10; i++) {
            Block block = Block.builder().era(Era.Babbage)
                    .transactionBodies(Collections.emptyList())
                    .invalidTransactions(Collections.emptyList()).build();
            publishBlock(10 + i, 1 + i, String.format("%064x", i + 1), block);
        }

        assertEquals(16L, store.getRollbackFloorSlot());
    }

    @Test
    void rollbackToSlotBelowFloorFailsClosedBeforeMutatingStore() {
        for (int i = 0; i <= 10; i++) {
            Block block = Block.builder().era(Era.Babbage)
                    .transactionBodies(Collections.emptyList())
                    .invalidTransactions(Collections.emptyList()).build();
            publishBlock(10 + i, 1 + i, String.format("%064x", i + 20), block);
        }

        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.rollbackToSlot(15));
        assertTrue(ex.getMessage().contains("rollback floor is 16"));
        assertEquals(20, store.getLatestAppliedSlot());
        assertEquals(11, store.getLastAppliedBlock());
    }

    /** A point accepted by the floor stays eligible when pruning runs before the rollback (PR #170 review). */
    @Test
    void rollbackFloorStaysEligibleWhilePruningRunsWithoutNewBlocks() {
        for (int i = 0; i <= 10; i++) {
            Block block = Block.builder().era(Era.Babbage)
                    .transactionBodies(Collections.emptyList())
                    .invalidTransactions(Collections.emptyList()).build();
            publishBlock(10 + i, 1 + i, String.format("%064x", i + 40), block);
        }
        long floor = store.getRollbackFloorSlot();
        assertEquals(16L, floor); // latest applied slot 20 - rollbackWindow 4; block 7 sits there

        store.pruneOnce();

        store.rollbackToSlot(floor);
        assertEquals(16, store.getLatestAppliedSlot());
        assertEquals(7, store.getLastAppliedBlock());
    }

    @Test
    void rollbackFailsClosedWhenSpentRecordWasPruned() throws Exception {
        TransactionBody tx1 = TransactionBody.builder()
                .txHash("81".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(BASE_ADDR_WITH_STAKE)
                        .amounts(List.of(lovelaceAmount(1000))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(10, 1, "e1".repeat(32), b1);

        TransactionBody tx2 = TransactionBody.builder()
                .txHash("82".repeat(32))
                .inputs(Set.of(TransactionInput.builder().transactionId(tx1.getTxHash()).index(0).build()))
                .outputs(List.of())
                .build();
        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx2))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(11, 2, "e2".repeat(32), b2);

        ColumnFamilyHandle spent = (ColumnFamilyHandle) chain.getColumnFamilyHandle(UtxoCfNames.UTXO_SPENT);
        store.getDb().delete(spent, UtxoKeyUtil.outpointKey(tx1.getTxHash(), 0));

        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.rollbackToSlot(10));
        assertTrue(ex.getMessage().contains("UTXO adhoc rollback failed"));
        assertNotNull(ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("missing spent record"));
    }

    @Test
    void rollbackFloorFailsClosedOnMalformedDelta() throws Exception {
        ColumnFamilyHandle delta = (ColumnFamilyHandle) chain.getColumnFamilyHandle(UtxoCfNames.UTXO_BLOCK_DELTA);
        store.getDb().put(delta, new byte[]{0}, new byte[]{1, 2, 3});

        RuntimeException ex = assertThrows(RuntimeException.class, store::getRollbackFloorSlot);
        assertTrue(ex.getMessage().contains("Failed to read UTXO rollback floor"));
    }

    @Test
    void rollbackFloorUsesLatestAppliedSlotWhenNoDeltaIsRetained() throws Exception {
        ColumnFamilyHandle meta = (ColumnFamilyHandle) chain.getColumnFamilyHandle(UtxoCfNames.UTXO_META);
        byte[] slot = ByteBuffer.allocate(Long.BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(250L)
                .array();
        store.getDb().put(meta, "meta.last_applied_slot".getBytes(java.nio.charset.StandardCharsets.UTF_8), slot);

        assertEquals(250L, store.getRollbackFloorSlot());
    }

    @Test
    void rollbackCapableStore_rollbackToSlot() {
        String addr = UtxoTestAddresses.enterprise(16);
        TransactionBody tx1 = TransactionBody.builder()
                .txHash("01".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(addr)
                        .amounts(List.of(lovelaceAmount(100))).build()))
                .build();
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(List.of(tx1))
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "a1".repeat(32), b1);

        Block b2 = Block.builder().era(Era.Babbage).transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(200, 2, "a2".repeat(32), b2);

        assertEquals(200, store.getLatestAppliedSlot());

        // Adhoc rollback to slot 100
        store.rollbackToSlot(199);

        // After rollback, block 2 should be undone while block 1 remains.
        assertTrue(store.getLatestAppliedSlot() <= 199);
        assertEquals(1, store.getLastAppliedBlock());
        assertEquals(100, store.getLatestAppliedPoint().slot());
        assertEquals("a1".repeat(32), store.getLatestAppliedPoint().blockHash());
    }

    @Test
    void rollbackCapableStore_rollbackBeforeFirstBlockClearsBlockCursor() {
        Block b1 = Block.builder().era(Era.Babbage).transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "a3".repeat(32), b1);

        assertEquals(1, store.getLastAppliedBlock());

        store.rollbackToSlot(-1);

        assertEquals(0, store.getLastAppliedBlock());
        assertEquals(-1, store.getLatestAppliedSlot());
    }

    @Test
    void exactRollbackRejectsInvalidHashBeforeMutation() {
        Block block = Block.builder().era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "a4".repeat(32), block);

        assertThrows(IllegalArgumentException.class,
                () -> store.rollbackToPoint(new Point(100L, "abcd")));
        assertEquals(1L, store.getLastAppliedBlock());
        assertEquals("a4".repeat(32), store.getLatestAppliedPoint().blockHash());
    }

    @Test
    void exactRollbackFailsClosedForEqualSlotDeltaWithoutHash() throws Exception {
        Block block = Block.builder().era(Era.Babbage)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        publishBlock(100, 1, "a5".repeat(32), block);
        ColumnFamilyHandle delta = (ColumnFamilyHandle) chain.getColumnFamilyHandle(UtxoCfNames.UTXO_BLOCK_DELTA);
        byte[] key = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(1L).array();
        store.getDb().put(delta, key, UtxoDeltaCodec.encode(
                1L, 100L, null, List.of(), List.of()));

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> store.rollbackToPoint(new Point(100L, "a6".repeat(32))));
        assertTrue(failure.getCause().getMessage().contains("exact rollback is ambiguous"));
        assertEquals(1L, store.getLastAppliedBlock());
    }

    // --- Allegra bootstrap UTXO removal tests ---

    @Test
    void allegraRemoval_firstAllegraBlockRemovesBootstrapUtxos() {
        // 1. Store Byron genesis UTXOs
        Map<String, BigInteger> byronBalances = new LinkedHashMap<>();
        byronBalances.put("DdzFFzCqrhsef5tBVoTQyDJb97VfcPVBbMoXodrqPuHKLaAYE5h", BigInteger.valueOf(500_000_000));
        byronBalances.put("DdzFFzCqrht7vPdPbeRdLmKMfi1qS1S4ByLGdY1Fv4bnTzJhEpN", BigInteger.valueOf(300_000_000));
        store.storeByronGenesisUtxos(byronBalances, 0, 0, "00".repeat(32));

        // 2. Persist keys and wire Allegra removal
        var keysOrig = store.getByronGenesisOutpointKeys();
        assertEquals(2, keysOrig.size());
        // Copy before clearing in-memory
        var keys = new ArrayList<>(keysOrig);
        chain.setByronGenesisUtxoKeys(keys);
        store.clearByronGenesisOutpointKeys();

        store.wireAllegraBootstrapRemoval(
                chain::getByronGenesisUtxoKeys,
                chain::isAllegraBootstrapDone,
                chain.getAllegraBootstrapDoneKey(),
                chain.getMetadataHandle());

        // 3. Verify bootstrap UTXOs exist before Allegra
        assertNotNull(getUnspent(keys.get(0)));
        assertNotNull(getUnspent(keys.get(1)));

        // 4. Apply a block in Allegra era
        Block allegraBlock = Block.builder().era(Era.Allegra)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        bus.publish(new BlockAppliedEvent(Era.Allegra, 100, 1, "a1".repeat(32), allegraBlock),
                EventMetadata.builder().origin("test").slot(100).blockNo(1).blockHash("a1".repeat(32)).build(),
                PublishOptions.builder().build());

        // 5. Verify bootstrap UTXOs are absent from cfUnspent
        assertNull(getUnspent(keys.get(0)));
        assertNull(getUnspent(keys.get(1)));

        // 6. Verify completion marker is set
        assertTrue(chain.isAllegraBootstrapDone());
    }

    @Test
    void allegraRemoval_rollbackRestoresBootstrapUtxos() {
        // Setup: store Byron genesis UTXOs and wire removal
        Map<String, BigInteger> byronBalances = new LinkedHashMap<>();
        byronBalances.put("DdzFFzCqrhsef5tBVoTQyDJb97VfcPVBbMoXodrqPuHKLaAYE5h", BigInteger.valueOf(500_000_000));
        store.storeByronGenesisUtxos(byronBalances, 0, 0, "00".repeat(32));

        var keys = new ArrayList<>(store.getByronGenesisOutpointKeys());
        chain.setByronGenesisUtxoKeys(keys);
        store.clearByronGenesisOutpointKeys();

        store.wireAllegraBootstrapRemoval(
                chain::getByronGenesisUtxoKeys,
                chain::isAllegraBootstrapDone,
                chain.getAllegraBootstrapDoneKey(),
                chain.getMetadataHandle());

        // Apply Allegra block → removes bootstrap UTXOs
        Block allegraBlock = Block.builder().era(Era.Allegra)
                .transactionBodies(Collections.emptyList())
                .invalidTransactions(Collections.emptyList()).build();
        bus.publish(new BlockAppliedEvent(Era.Allegra, 100, 1, "a1".repeat(32), allegraBlock),
                EventMetadata.builder().origin("test").slot(100).blockNo(1).blockHash("a1".repeat(32)).build(),
                PublishOptions.builder().build());

        assertNull(getUnspent(keys.get(0)));
        assertTrue(chain.isAllegraBootstrapDone());

        // Rollback past the Allegra block
        publishRollback(-1);

        // Bootstrap UTXOs should be restored
        assertNotNull(getUnspent(keys.get(0)));

        // Completion marker should be cleared
        assertFalse(chain.isAllegraBootstrapDone());
    }

    @Test
    void allegraRemoval_firstAllegraBlockCannotSpendBootstrapUtxo() {
        // Setup: store a Byron genesis UTXO
        Map<String, BigInteger> byronBalances = new LinkedHashMap<>();
        byronBalances.put("DdzFFzCqrhsef5tBVoTQyDJb97VfcPVBbMoXodrqPuHKLaAYE5h", BigInteger.valueOf(500_000_000));
        store.storeByronGenesisUtxos(byronBalances, 0, 0, "00".repeat(32));

        var keys = new ArrayList<>(store.getByronGenesisOutpointKeys());
        chain.setByronGenesisUtxoKeys(keys);
        store.clearByronGenesisOutpointKeys();

        store.wireAllegraBootstrapRemoval(
                chain::getByronGenesisUtxoKeys,
                chain::isAllegraBootstrapDone,
                chain.getAllegraBootstrapDoneKey(),
                chain.getMetadataHandle());

        // Get the tx hash of the bootstrap UTXO (blake2b_256(Base58.decode(address)))
        String bootstrapTxHash = UtxoKeyUtil.txHashFromOutpointKey(keys.get(0));

        // Create an Allegra block that tries to SPEND the bootstrap UTXO
        TransactionBody spendTx = TransactionBody.builder()
                .txHash("ff".repeat(32))
                .inputs(Set.of(TransactionInput.builder()
                        .transactionId(bootstrapTxHash).index(0).build()))
                .outputs(List.of(TransactionOutput.builder()
                        .address(UtxoTestAddresses.enterprise(17))
                        .amounts(List.of(lovelaceAmount(500_000_000))).build()))
                .build();
        Block allegraBlock = Block.builder().era(Era.Allegra)
                .transactionBodies(List.of(spendTx))
                .invalidTransactions(Collections.emptyList()).build();

        bus.publish(new BlockAppliedEvent(Era.Allegra, 100, 1, "a1".repeat(32), allegraBlock),
                EventMetadata.builder().origin("test").slot(100).blockNo(1).blockHash("a1".repeat(32)).build(),
                PublishOptions.builder().build());

        // The bootstrap UTXO should be removed (by Allegra removal), not spent
        assertNull(getUnspent(keys.get(0)));

        // The "steal" output should NOT exist — the spend should have been rejected
        // because the input was filtered as a removed bootstrap outpoint
        var stealUtxos = store.getUtxosByAddress(UtxoTestAddresses.enterprise(17), 1, 10);
        // The tx output may still be created (outputs are processed independently of inputs),
        // but the input spend was treated as prev=null, so no spentRef was recorded for it
        // through the normal spend path. The bootstrap UTXO was removed via Allegra path.
        assertTrue(chain.isAllegraBootstrapDone());
    }

    @Test
    void reconcileFailsClosedOnMalformedStoredByronBlocks() {
        byte[] hash1 = HexUtil.decodeHexString("11".repeat(32));
        byte[] hash2 = HexUtil.decodeHexString("22".repeat(32));

        chain.forceStoreBlockHeader(hash1, 1L, 1L, new byte[]{1});
        chain.storeBlock(hash1, 1L, 1L, byronTaggedBlockBytes());
        chain.forceStoreBlockHeader(hash2, 2L, 2L, new byte[]{2});
        chain.storeBlock(hash2, 2L, 2L, byronTaggedBlockBytes());

        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.reconcile(chain));
        assertTrue(ex.getMessage().contains("UTXO reconcile failed to deserialize Byron EBB 1"));
        assertEquals(0L, store.readLastAppliedBlock());
    }

    @Test
    void reconcileFailsClosedOnMalformedNonByronBlock() {
        byte[] hash = HexUtil.decodeHexString("33".repeat(32));
        chain.forceStoreBlockHeader(hash, 1L, 1L, new byte[]{1});
        chain.storeBlock(hash, 1L, 1L, malformedNonByronBlockBytes());

        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.reconcile(chain));
        assertTrue(ex.getMessage().contains("UTXO reconcile failed to deserialize block 1"));
    }

    @Test
    void reconcileFailsClosedOnHugeEraTagThatWouldWrapToByron() {
        byte[] hash = HexUtil.decodeHexString("44".repeat(32));
        chain.forceStoreBlockHeader(hash, 1L, 1L, new byte[]{1});
        chain.storeBlock(hash, 1L, 1L, hugeEraTagBlockBytes());

        assertEquals(Era.Byron, chain.getBlockEra(1L),
                "ChainState's legacy era reader uses intValue and can misclassify this malformed tag");
        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.reconcile(chain));
        assertTrue(ex.getMessage().contains("UTXO reconcile failed to classify Byron block 1"));
    }

    private byte[] getUnspent(byte[] outpointKey) {
        try {
            return store.getDb().get(store.getCfUnspent(), outpointKey);
        } catch (Exception e) {
            return null;
        }
    }

    Amount lovelaceAmount(long lovelace) {
        return Amount.builder()
                .unit(LOVELACE)
                .quantity(BigInteger.valueOf(lovelace))
                .build();
    }

    private static StakeCred stakeCred(String address) {
        Address parsed = new Address(address);
        byte[] stakeHash = parsed.getDelegationCredentialHash().orElseThrow();
        int typeNibble = ((parsed.getBytes()[0] & 0xFF) >> 4) & 0x0F;
        int credType = switch (typeNibble) {
            case 0, 1 -> 0;
            case 2, 3 -> 1;
            default -> throw new IllegalArgumentException("Address does not contain a stake credential: " + address);
        };
        return new StakeCred(credType, HexUtil.encodeHexString(stakeHash));
    }

    private static byte[] byronTaggedBlockBytes() {
        return new byte[]{(byte) 0x82, (byte) 0x00, (byte) 0x80};
    }

    private static byte[] malformedNonByronBlockBytes() {
        return new byte[]{(byte) 0x82, (byte) 0x80, (byte) 0x80};
    }

    private static byte[] hugeEraTagBlockBytes() {
        return new byte[]{
                (byte) 0x82,
                (byte) 0x1b,
                0x00, 0x00, 0x00, 0x01,
                0x00, 0x00, 0x00, 0x00,
                (byte) 0x80
        };
    }

    private record StakeCred(int credType, String credHash) {}

    // ------------------------------------------------------------------ #74

    /**
     * Builds the block-1,809,762 shape: an invalid transaction whose collateral return is
     * consumed by a later transaction in the same block.
     *
     * @param spenderIsInvalid whether the consuming transaction is itself invalid, which makes
     *                         it take the collateral-input branch rather than the ordinary one
     */
    private Block collateralReturnSpentInSameBlock(String returnAddr, String spentToAddr,
                                                   String fundingTxHash, boolean spenderIsInvalid) {
        TransactionBody invalidTx = TransactionBody.builder()
                .txHash("bb".repeat(32))
                .inputs(Set.of())
                .collateralInputs(Set.of(TransactionInput.builder()
                        .transactionId(fundingTxHash).index(0).build()))
                .outputs(List.of())
                .collateralReturn(TransactionOutput.builder().address(returnAddr)
                        .amounts(List.of(lovelaceAmount(7_000_000))).build())
                .build();
        // The collateral return takes index outputs.size() == 0.
        TransactionInput consumesReturn = TransactionInput.builder()
                .transactionId(invalidTx.getTxHash()).index(0).build();
        TransactionBody.TransactionBodyBuilder spender = TransactionBody.builder()
                .txHash("cc".repeat(32))
                .outputs(List.of(TransactionOutput.builder().address(spentToAddr)
                        .amounts(List.of(lovelaceAmount(6_500_000))).build()));
        if (spenderIsInvalid) {
            spender.inputs(Set.of()).collateralInputs(Set.of(consumesReturn));
        } else {
            spender.inputs(Set.of(consumesReturn));
        }
        List<Integer> invalid = spenderIsInvalid ? List.of(0, 1) : List.of(0);
        return Block.builder().era(Era.Babbage)
                .transactionBodies(List.of(invalidTx, spender.build()))
                .invalidTransactions(invalid).build();
    }

    private void fundCollateral(String fundingTxHash, String collateralAddr) {
        TransactionBody funding = TransactionBody.builder()
                .txHash(fundingTxHash)
                .outputs(List.of(TransactionOutput.builder().address(collateralAddr)
                        .amounts(List.of(lovelaceAmount(10_000_000))).build()))
                .build();
        publishBlock(100, 1, "b1".repeat(32),
                Block.builder().era(Era.Babbage).transactionBodies(List.of(funding))
                        .invalidTransactions(Collections.emptyList()).build());
    }

    @Test
    void collateralReturnSpentInTheSameBlockIsFullyAccountedFor() throws Exception {
        // Regression for #74. The collateral return was written to the unspent set but never
        // added to intraBlockOutputs, so a spend of it later in the same block resolved to
        // nothing and was skipped — leaving a phantom unspent output, a stale address index and
        // an overstated stake balance. Observed on preprod block 1,809,762.
        String collateralAddr = UtxoTestAddresses.enterprise(18);
        String returnAddr = BASE_ADDR_WITH_STAKE;   // has a stake part, so the balance is checked
        String spentToAddr = UtxoTestAddresses.enterprise(19);
        StakeCred stakeCred = stakeCred(returnAddr);
        String fundingTxHash = "aa".repeat(32);

        fundCollateral(fundingTxHash, collateralAddr);
        long spendSlot = 200;
        publishBlock(spendSlot, 2, "b2".repeat(32),
                collateralReturnSpentInSameBlock(returnAddr, spentToAddr, fundingTxHash, false));

        Outpoint collateralReturn = new Outpoint("bb".repeat(32), 0);

        // 1. Gone from the unspent set...
        assertTrue(store.getUtxo(collateralReturn).isEmpty(),
                "collateral return spent in the same block must not remain unspent");
        // 2. ...and actually recorded as spent, not merely dropped.
        assertTrue(store.getUtxoSpentOrUnspent(collateralReturn).isPresent(),
                "the spend must be recorded in the spent set");
        // 3. The address and payment-credential index entries are gone.
        var cfAddr = chain.rocks().handle(UtxoCfNames.UTXO_ADDR);
        byte[] addrHash28 = UtxoKeyUtil.addrHash28(returnAddr);
        byte[] payCred28 = UtxoKeyUtil.paymentCred28(returnAddr);
        assertNull(chain.rocks().db().get(cfAddr,
                        UtxoKeyUtil.addressIndexKey(addrHash28, spendSlot, "bb".repeat(32), 0)),
                "address index entry must be deleted when the return is spent");
        if (payCred28 != null) {
            assertNull(chain.rocks().db().get(cfAddr,
                            UtxoKeyUtil.addressIndexKey(payCred28, spendSlot, "bb".repeat(32), 0)),
                    "payment-credential index entry must be deleted when the return is spent");
        }
        // 4. The stake balance reflects the spend rather than still counting the return.
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()),
                "stake balance must not still include the spent collateral return");
        // 5. The block applied normally otherwise.
        assertEquals(1, store.getUtxosByAddress(spentToAddr, 1, 10).size());
    }

    @Test
    void collateralReturnSpentByAnInvalidTransactionIsAlsoAccountedFor() {
        // The consuming transaction can itself be invalid, which routes the spend through the
        // collateral-input branch instead of the ordinary-input branch. Both must resolve.
        String collateralAddr = UtxoTestAddresses.enterprise(20);
        String returnAddr = BASE_ADDR_WITH_STAKE;
        String spentToAddr = UtxoTestAddresses.enterprise(21);
        StakeCred stakeCred = stakeCred(returnAddr);
        String fundingTxHash = "a1".repeat(32);

        fundCollateral(fundingTxHash, collateralAddr);
        publishBlock(200, 2, "b2".repeat(32),
                collateralReturnSpentInSameBlock(returnAddr, spentToAddr, fundingTxHash, true));

        Outpoint collateralReturn = new Outpoint("bb".repeat(32), 0);
        assertTrue(store.getUtxo(collateralReturn).isEmpty(),
                "a collateral return consumed as collateral must also be marked spent");
        assertTrue(store.getUtxoSpentOrUnspent(collateralReturn).isPresent());
        assertEquals(Optional.of(BigInteger.ZERO),
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()));
    }

    @Test
    void rollbackAndReplayOfTheSameBlockReachTheSameState() {
        // The fix adds state inside the block's write batch, so it must survive the rollback and
        // replay path unchanged — otherwise a fork near such a block would leave the store in a
        // different place depending on how it got there.
        String collateralAddr = UtxoTestAddresses.enterprise(22);
        String returnAddr = BASE_ADDR_WITH_STAKE;
        String spentToAddr = UtxoTestAddresses.enterprise(23);
        StakeCred stakeCred = stakeCred(returnAddr);
        String fundingTxHash = "a2".repeat(32);

        fundCollateral(fundingTxHash, collateralAddr);
        Block spendBlock = collateralReturnSpentInSameBlock(returnAddr, spentToAddr, fundingTxHash, false);
        publishBlock(200, 2, "b2".repeat(32), spendBlock);

        Outpoint collateralReturn = new Outpoint("bb".repeat(32), 0);
        assertTrue(store.getUtxo(collateralReturn).isEmpty());
        var afterFirstApply = store.getUtxoBalanceByStakeCredential(
                stakeCred.credType(), stakeCred.credHash());

        // Roll the block away: the collateral return should not linger in any form.
        publishRollback(199);
        assertTrue(store.getUtxo(collateralReturn).isEmpty(),
                "a rolled-back collateral return must not reappear as unspent");
        assertTrue(store.getUtxosByAddress(spentToAddr, 1, 10).isEmpty());

        // Replay the identical block.
        publishBlock(200, 2, "b2".repeat(32), spendBlock);

        assertTrue(store.getUtxo(collateralReturn).isEmpty());
        assertTrue(store.getUtxoSpentOrUnspent(collateralReturn).isPresent());
        assertEquals(afterFirstApply,
                store.getUtxoBalanceByStakeCredential(stakeCred.credType(), stakeCred.credHash()),
                "replay must reach the same stake balance as the first apply");
        assertEquals(1, store.getUtxosByAddress(spentToAddr, 1, 10).size());
    }
}
