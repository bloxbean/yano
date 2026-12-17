package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.chain.ChainPoint;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.ledgerstate.DefaultAccountStateStore;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DijkstraAtomicCommitTest {
    private static final ChainPoint PARENT = new ChainPoint(1, 10, "11".repeat(32));
    private static final ChainPoint CHILD = new ChainPoint(2, 20, "22".repeat(32));
    private static final byte[] HASH = HexUtil.decodeHexString(CHILD.blockHash());
    private static final byte[] COMPANION = {3, 4};

    private static BlockAppliedEvent event(ChainPoint point, TransactionBody... transactions) {
        var block = Block.builder().era(Era.Dijkstra).transactionBodies(List.of(transactions)).build();
        return new BlockAppliedEvent(Era.Dijkstra, point.slot(), point.blockNumber(), point.blockHash(), block);
    }

    private static DefaultAccountStateStore accounts(DirectRocksDBChainState chain) {
        return new DefaultAccountStateStore((RocksDB) chain.getDb(),
                name -> (ColumnFamilyHandle) chain.getColumnFamilyHandle(name),
                LoggerFactory.getLogger(DijkstraAtomicCommitTest.class), true);
    }

    @Test
    void failureAtLastProjectionLeavesNoPartialBodyCompanionFeeOrCursor(@TempDir Path dir) throws Exception {
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var db = (RocksDB) chain.getDb();
            var state = accounts(chain);
            chain.forceStoreBlock(HexUtil.decodeHexString(PARENT.blockHash()), 1L, 10L, new byte[]{0});
            state.applyBlock(event(PARENT));
            utxos.applyBlock(event(PARENT));
            var spend = TransactionBody.builder().txHash("33".repeat(32)).inputs(Set.of(
                    TransactionInput.builder().transactionId("44".repeat(32)).index(1).build())).build();
            var child = event(CHILD, spend);
            try (var batch = new WriteBatch()) {
                chain.stageBody(batch, HASH, 2, 20, new byte[]{1}, COMPANION);
                state.stageDijkstraBlock(db, batch, PARENT, child, BigInteger.TEN);
                assertThatThrownBy(() -> utxos.applyDijkstraBlock(db, batch, PARENT, child))
                        .hasRootCauseMessage("Missing checked input " + "44".repeat(32) + ":1");
            }
        }
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain)) {
            var db = (RocksDB) chain.getDb();
            var state = accounts(chain);
            assertThat(chain.getBlock(HASH)).isNull();
            assertThat(chain.companion(HASH)).isNull();
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(1);
            assertThat(state.getEpochFees(0)).isZero();
            assertThat(state.getLatestAppliedSlot()).isEqualTo(10);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(1);
            try (var batch = new WriteBatch()) {
                chain.stageBody(batch, HASH, 2, 20, new byte[]{1}, COMPANION);
                state.stageDijkstraBlock(db, batch, PARENT, event(CHILD), BigInteger.TEN);
                utxos.applyDijkstraBlock(db, batch, PARENT, event(CHILD));
            }
        }
        try (var chain = new DirectRocksDBChainState(dir.toString()); var utxos = MusashiUtxoReplay.open(chain);
             var batch = new WriteBatch()) {
            var state = accounts(chain);
            assertThat(chain.getBlock(HASH)).containsExactly(1);
            assertThat(chain.companion(HASH)).isEqualTo(COMPANION);
            assertThat(chain.getTip().getBlockNumber()).isEqualTo(2);
            assertThat(utxos.getLastAppliedBlock()).isEqualTo(2);
            assertThat(state.getLatestAppliedSlot()).isEqualTo(20);
            assertThat(state.getEpochFees(0)).isEqualTo(BigInteger.TEN);
            var fork = new ChainPoint(2, 20, "ff".repeat(32));
            var next = event(new ChainPoint(3, 30, "33".repeat(32)));
            var db = (RocksDB) chain.getDb();
            assertThatThrownBy(() -> state.stageDijkstraBlock(db, batch, fork, next, BigInteger.ONE))
                    .hasMessageContaining("Account cursor");
            assertThatThrownBy(() -> utxos.applyDijkstraBlock(db, batch, fork, next))
                    .hasMessageContaining("UTxO cursor");
        }
    }
}
