package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.runtime.blockproducer.NonceStateSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

import java.lang.reflect.Field;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectRocksDBChainStateRollbackTest {

    @TempDir
    Path tempDir;

    private DirectRocksDBChainState chainState;

    @BeforeEach
    void setUp() {
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());
    }

    @AfterEach
    void tearDown() {
        if (chainState != null) {
            chainState.close();
        }
    }

    @Test
    void restartBeforeDijkstraKeepsHeaderSyncAndBlocksAdmissionUntilRealRewind() {
        chainState.storeBlock(hash(1), 1L, 10L, new byte[]{1});
        chainState.storeBlockHeader(hash(1), 1L, 10L, new byte[]{1});
        chainState.storeBlockHeader(hash(2), 2L, 20L, HexUtil.decodeHexString("8207d8184180"));
        chainState.storeBlockHeader(hash(3), 3L, 30L, HexUtil.decodeHexString("8207d8184180"));
        chainState.close();
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());
        var boundary = chainState.canonicalStateGate().eraBoundary();
        boundary.checkStoredTip(chainState);
        assertThat(boundary.reason()).contains("ChainSync era 7");
        assertThat(chainState.getTip().getSlot()).isEqualTo(10);
        assertThat(chainState.getHeaderTip().getSlot()).isEqualTo(30);
        chainState.rollbackTo(new Point(20L, HexUtil.encodeHexString(hash(2))));
        assertThat(boundary.ready()).isFalse();
        chainState.rollbackTo(new Point(10L, HexUtil.encodeHexString(hash(1))));
        assertThat(boundary.ready()).isTrue();
    }

    @Test
    void fullRollbackRemovesOnlyEraStartsPastTheRetainedPointAcrossRestart() {
        chainState.storeBlock(hash(1), 1L, 10L, new byte[]{1});
        chainState.storeBlockHeader(hash(1), 1L, 10L, new byte[]{1});
        chainState.storeBlock(hash(2), 2L, 20L, new byte[]{2});
        chainState.storeBlockHeader(hash(2), 2L, 20L, new byte[]{2});
        chainState.setEraStartSlot(7, 10L);
        chainState.setEraStartSlot(8, 20L);
        chainState.rollbackTo(10L);
        chainState.close();
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());
        assertThat(chainState.getEraStartSlot(7)).hasValue(10L);
        assertThat(chainState.getEraStartSlot(8)).isEmpty();
        chainState.setEraStartSlot(8, 24L);
        assertThat(chainState.getEraStartSlot(8)).hasValue(24L);
    }

    @Test
    void rollbackToOriginOnEmptyChainStateIsNoop() {
        assertThatCode(() -> chainState.rollbackTo(0L)).doesNotThrowAnyException();
    }

    @Test
    void rollbackToOriginClearsStoredTipsAndIndexes() {
        byte[] hash = hash(1);
        chainState.storeBlock(hash, 1L, 10L, new byte[]{1});
        chainState.storeBlockHeader(hash, 1L, 10L, new byte[]{1});
        chainState.storeEpochNonceState(new byte[]{9});
        chainState.storeEpochNonce(1, new byte[]{8});
        chainState.storeEpochNonceCheckpoint(1, new NonceStateSnapshot(10L, 1L, hash, new byte[]{7}));
        chainState.setEraStartSlot(2, 10L);

        chainState.rollbackToOrigin();

        assertThat(chainState.getTip()).isNull();
        assertThat(chainState.getHeaderTip()).isNull();
        assertThat(chainState.getBlock(hash)).isNull();
        assertThat(chainState.getBlockHeader(hash)).isNull();
        assertThat(chainState.getBlockByNumber(1L)).isNull();
        assertThat(chainState.getBlockHeaderByNumber(1L)).isNull();
        assertThat(chainState.getBlockNumberBySlot(10L)).isNull();
        assertThat(chainState.getSlotByBlockNumber(1L)).isNull();
        assertThat(chainState.getEpochNonceState()).isNull();
        assertThat(chainState.getEpochNonce(1)).isNull();
        assertThat(chainState.getEpochNonceCheckpointsAtOrBeforeSlot(10L)).isEmpty();
        assertThat(chainState.getEraStartSlot(2)).isEmpty();
    }

    @Test
    void theLastForgedSlotOnlyIncreasesAndSurvivesRollbacksAndReopen() {
        assertThat(chainState.getLastForgedSlot()).isEqualTo(-1);
        storeMain(hash(1), 1L, 5L);
        storeMain(hash(2), 2L, 10L);
        chainState.storeLastForgedSlot(10L);
        chainState.storeLastForgedSlot(7L);
        assertThat(chainState.getLastForgedSlot()).as("a lower slot is ignored").isEqualTo(10);

        chainState.rollbackTo(5L);
        assertThat(chainState.getTip().getSlot()).isEqualTo(5);
        assertThat(chainState.getLastForgedSlot()).isEqualTo(10);
        chainState.close();
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());

        assertThat(chainState.getTip().getSlot()).isEqualTo(5);
        assertThat(chainState.getLastForgedSlot()).isEqualTo(10);
    }

    @Test
    void aRollbackToOriginClearsTheLastForgedSlot() {
        storeMain(hash(1), 1L, 5L);
        chainState.storeLastForgedSlot(5L);

        chainState.rollbackToOrigin();
        chainState.close();
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());

        assertThat(chainState.getTip()).isNull();
        assertThat(chainState.getLastForgedSlot()).isEqualTo(-1);
        chainState.storeLastForgedSlot(3L);
        assertThat(chainState.getLastForgedSlot()).as("a new chain forges from its own slots").isEqualTo(3);
    }

    @Test
    void pointRollbackToEbbRemovesSameSlotSuccessorMain() {
        byte[] main1 = hash(1);
        byte[] ebb = hash(2);
        byte[] main2 = hash(3);
        storeMain(main1, 1L, 30L);
        storeEbb(ebb, 1L, 40L);
        storeMain(main2, 2L, 40L);

        chainState.rollbackTo(new Point(40L, HexUtil.encodeHexString(ebb)));

        assertThat(chainState.getTip().getBlockHash()).isEqualTo(ebb);
        assertThat(chainState.getHeaderTip().getBlockHash()).isEqualTo(ebb);
        assertThat(chainState.getBlock(ebb)).isNotNull();
        assertThat(chainState.getBlockHeader(ebb)).isNotNull();
        assertThat(chainState.getBlock(main2)).isNull();
        assertThat(chainState.getBlockHeader(main2)).isNull();
        assertThat(chainState.getBlockByNumber(2L)).isNull();
    }

    @Test
    void pointRollbackToSameSlotMainRetainsMainAndEbb() {
        byte[] main1 = hash(4);
        byte[] ebb = hash(5);
        byte[] main2 = hash(6);
        storeMain(main1, 1L, 30L);
        storeEbb(ebb, 1L, 40L);
        storeMain(main2, 2L, 40L);

        chainState.rollbackTo(new Point(40L, HexUtil.encodeHexString(main2)));

        assertThat(chainState.getTip().getBlockHash()).isEqualTo(main2);
        assertThat(chainState.getHeaderTip().getBlockHash()).isEqualTo(main2);
        assertThat(chainState.getBlock(ebb)).isNotNull();
        assertThat(chainState.getBlock(main2)).isNotNull();
    }

    @Test
    void headerOnlyPointRollbackToEbbRemovesSameSlotMainHeader() {
        byte[] main1 = hash(7);
        byte[] ebb = hash(8);
        byte[] main2 = hash(9);
        storeMain(main1, 1L, 30L);
        storeEbb(ebb, 1L, 40L);
        chainState.storeBlockHeader(main2, 2L, 40L, new byte[]{9});

        chainState.rollbackTo(new Point(40L, HexUtil.encodeHexString(ebb)));

        assertThat(chainState.getTip().getBlockHash()).isEqualTo(ebb);
        assertThat(chainState.getHeaderTip().getBlockHash()).isEqualTo(ebb);
        assertThat(chainState.getBlockHeader(main2)).isNull();
        assertThat(chainState.getBlock(ebb)).isNotNull();
    }

    @Test
    void pointOriginClearsEbbBodiesAndHeaders() {
        byte[] main = hash(10);
        byte[] ebb = hash(11);
        storeMain(main, 1L, 30L);
        storeEbb(ebb, 1L, 40L);

        chainState.rollbackTo(Point.ORIGIN);

        assertThat(chainState.getTip()).isNull();
        assertThat(chainState.getHeaderTip()).isNull();
        assertThat(chainState.getBlock(ebb)).isNull();
        assertThat(chainState.getBlockHeader(ebb)).isNull();
    }

    @Test
    void slotZeroWithHashIsARealPointNotOrigin() {
        byte[] genesisEbb = hash(12);
        storeEbb(genesisEbb, 0L, 0L);

        chainState.rollbackTo(new Point(0L, HexUtil.encodeHexString(genesisEbb)));

        assertThat(chainState.getTip()).isNotNull();
        assertThat(chainState.getTip().getBlockHash()).isEqualTo(genesisEbb);
    }

    @Test
    void epochNonceCheckpointsRoundTripOrderAndPrune() {
        NonceStateSnapshot checkpoint1 = new NonceStateSnapshot(10L, 1L, hash(1), new byte[]{1});
        NonceStateSnapshot checkpoint2 = new NonceStateSnapshot(20L, 2L, hash(2), new byte[]{2});
        NonceStateSnapshot checkpoint3 = new NonceStateSnapshot(30L, 3L, hash(3), new byte[]{3});

        chainState.storeLatestNonceSnapshot(checkpoint3);
        chainState.storeEpochNonceCheckpoint(1, checkpoint1);
        chainState.storeEpochNonceCheckpoint(2, checkpoint2);
        chainState.storeEpochNonceCheckpoint(3, checkpoint3);

        assertThat(chainState.getLatestNonceSnapshot().orElseThrow().blockNumber()).isEqualTo(3L);
        assertThat(chainState.getLatestNonceSnapshot().orElseThrow().nonceState()).isEqualTo(new byte[]{3});
        assertThat(chainState.getEpochNonceCheckpointsAtOrBeforeSlot(25L))
                .extracting(NonceStateSnapshot::blockNumber)
                .containsExactly(2L, 1L);

        chainState.close();
        chainState = new DirectRocksDBChainState(tempDir.resolve("testdb").toString());

        assertThat(chainState.getLatestNonceSnapshot().orElseThrow().blockNumber()).isEqualTo(3L);
        assertThat(chainState.getLatestNonceSnapshot().orElseThrow().nonceState()).isEqualTo(new byte[]{3});
        assertThat(chainState.getEpochNonceCheckpointsAtOrBeforeSlot(30L))
                .extracting(NonceStateSnapshot::blockNumber)
                .containsExactly(3L, 2L, 1L);

        chainState.pruneEpochNonceCheckpointsAfter(1);

        assertThat(chainState.getEpochNonceCheckpointsAtOrBeforeSlot(30L))
                .extracting(NonceStateSnapshot::blockNumber)
                .containsExactly(1L);
    }

    @Test
    void rollbackToBodyTipDiscardsHeaderOnlyCacheAndAllowsRefetch() {
        byte[] hash1 = hash(1);
        byte[] hash2 = hash(2);
        byte[] hash3 = hash(3);

        chainState.storeBlockHeader(hash1, 1L, 10L, new byte[]{1});
        chainState.storeBlock(hash1, 1L, 10L, new byte[]{1});
        chainState.storeBlockHeader(hash2, 2L, 20L, new byte[]{2});
        chainState.storeBlockHeader(hash3, 3L, 30L, new byte[]{3});

        chainState.rollbackTo(10L);

        assertThat(chainState.getTip().getBlockNumber()).isEqualTo(1L);
        assertThat(chainState.getHeaderTip().getBlockNumber()).isEqualTo(1L);
        assertThat(chainState.getBlockHeaderByNumber(2L)).isNull();
        assertThat(chainState.getBlockHeaderByNumber(3L)).isNull();

        assertThatCode(() -> chainState.storeBlockHeader(hash2, 2L, 20L, new byte[]{2}))
                .doesNotThrowAnyException();
        assertThat(chainState.getHeaderTip().getBlockNumber()).isEqualTo(2L);
    }

    @Test
    void canonicalMutationSequenceBracketsRollbacksAndReplacementsButNotAppends() {
        long start = sequence();
        assertThat(start % 2).isZero();
        storeMain(hash(1), 1L, 10L);
        storeMain(hash(2), 2L, 20L);
        assertThat(sequence()).as("appends are not mutations").isEqualTo(start);

        chainState.rollbackTo(new Point(10L, HexUtil.encodeHexString(hash(1))));
        assertThat(sequence()).as("one rollback, one odd/even pair").isEqualTo(start + 2);

        chainState.storeBlockHeader(hash(3), 2L, 25L, new byte[]{3});
        assertThat(sequence()).as("refilling a number freed by the rollback is an append").isEqualTo(start + 2);
        chainState.storeBlockHeader(hash(4), 2L, 26L, new byte[]{4});
        assertThat(sequence()).as("replacing a canonical entry is a mutation").isEqualTo(start + 4);

        chainState.rollbackTo(new Point(0L, null));
        assertThat(sequence()).as("a nested rollback to origin still counts once").isEqualTo(start + 6);
    }

    @Test
    void hasBlockPropagatesReadFailure() throws Exception {
        // A failed read reported as "absent" would let BodyFetchManager apply a duplicate body a second time.
        Field dbField = DirectRocksDBChainState.class.getDeclaredField("db");
        dbField.setAccessible(true);
        RocksDB realDb = (RocksDB) dbField.get(chainState);
        dbField.set(chainState, new RocksDB(0L) {
            @Override
            public byte[] get(ColumnFamilyHandle handle, ReadOptions options, byte[] key) throws RocksDBException {
                throw new RocksDBException("synthetic read failure");
            }
        });
        try {
            assertThatThrownBy(() -> chainState.hasBlock(hash(1)))
                    .hasRootCauseMessage("synthetic read failure");
        } finally {
            dbField.set(chainState, realDb);
        }
    }

    private long sequence() {
        return chainState.canonicalMutationSequence().orElseThrow();
    }

    private byte[] hash(int suffix) {
        byte[] bytes = new byte[32];
        bytes[31] = (byte) suffix;
        return bytes;
    }

    private void storeMain(byte[] hash, long number, long slot) {
        chainState.storeBlockHeader(hash, number, slot, new byte[]{hash[31]});
        chainState.storeBlock(hash, number, slot, new byte[]{hash[31]});
    }

    private void storeEbb(byte[] hash, long number, long slot) {
        chainState.storeByronEbHeader(hash, number, slot, new byte[]{hash[31]});
        chainState.storeBlock(hash, number, slot, new byte[]{hash[31]});
    }
}
