package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosTxBitmap;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.util.StoredBlockUtil;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

class EndorserStoreTest {
    private final byte[] parent = fixture("block-31395");
    private final byte[] child = fixture("block-31396");
    private final byte[] parentHash = RawBlock.of(parent).rawHeader().hash();
    private final byte[] hash = RawBlock.of(child).rawHeader().hash();
    private final byte[] references = ((MsgLeiosBlock) LeiosFetchStateBase.deserialize(
            fixture("msg-leios-block-d0a14566"))).getEndorserBlock().getCbor();
    private final ArrayList<byte[]> txs = new ArrayList<>(((MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(
            fixture("msg-leios-block-txs-d0a14566"))).getTransactions());

    EndorserStoreTest() throws IOException {}

    @Test
    void exactV16RepliesAndSparseWindows() throws Exception {
        var data = EndorserData.decode(child, EndorserData.prepare(parent, child, references, txs));
        var point = new LeiosPoint(655205, RawBlock.of(parent).rawHeader().ebReferencesAnnouncement().orElseThrow().hash());
        var encoding = MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING;
        assertThat(data.references(point, 9000).serialize()).isEqualTo(fixture("msg-leios-block-d0a14566"));
        var all = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.firstN(236), encoding);
        assertThat(data.transactions(all, 310000).serialize()).isEqualTo(fixture("msg-leios-block-txs-d0a14566"));
        var sparse = new MsgLeiosBlockTxsRequest(point, LeiosTxBitmap.fromIndices(235, 64, 63, 0), encoding);
        var reply = data.transactions(sparse, 310000);
        assertThat(reply.getTransactions()).containsExactly(txs.get(0), txs.get(63), txs.get(64), txs.get(235));
        assertThatThrownBy(() -> data.transactions(sparse, reply.serialize().length - 1)).hasMessageContaining("budget");
        assertThatThrownBy(() -> data.transactions(new MsgLeiosBlockTxsRequest(point,
                LeiosTxBitmap.fromIndices(236), encoding), 310000)).hasMessageContaining("range");
        assertThatThrownBy(() -> data.references(new LeiosPoint(655206, point.getEbHash()), 9000))
                .hasMessageContaining("point");
        assertThatThrownBy(() -> data.transactions(new MsgLeiosBlockTxsRequest(point, all.getBitmap()), 310000))
                .hasMessageContaining("V16");
    }

    @Test
    void rocksRestartAndRollback(@TempDir Path dir) throws Exception {
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            seedParent(db);
            assertThatThrownBy(() -> db.readCertifiedBlock(parentHash)).hasMessageContaining("Missing");
            apply(db);
        }
        try (var db = new DirectRocksDBChainState(dir.toString())) {
            check(db);
            var rocks = (RocksDB) db.getDb();
            var metadata = (ColumnFamilyHandle) db.getColumnFamilyHandle("metadata");
            byte[] key = EndorserData.key(hash);
            byte[] saved = rocks.get(metadata, key);
            rocks.delete(metadata, key);
            assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                    .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class).hasRootCauseMessage("Missing certified block or companion");
            byte[] broken = saved.clone();
            broken[broken.length - 1] ^= 1;
            rocks.put(metadata, key, broken);
            assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                    .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
            rocks.put(metadata, key, saved);
            rewind(db);
        }
    }

    @Test
    void pruneAndRestoreKeepCompanionWithItsCertifier(@TempDir Path dir) throws Exception {
        var snapshot = dir.resolve("snapshot").toString();
        try (var db = new DirectRocksDBChainState(dir.resolve("chain").toString())) {
            seedParent(db);
            apply(db);
            var pruner = new BlockPruner(db, db, 1, 100);
            pruner.pruneOnce();
            assertThat(db.getBlock(parentHash)).isNull();
            check(db);
            db.createSnapshot(snapshot);

            byte[] next = new byte[32];
            db.forceStoreBlockHeader(next, 31397L, 655234L, new byte[]{1});
            db.forceStoreBlock(next, 31397L, 655234L, new byte[]{2});
            pruner.pruneOnce();
            assertThat(db.getBlock(hash)).isNull();
            assertThat(db.companion(hash)).isNull();
            assertThat(db.getBlockHeader(hash)).isNotNull();
            db.restoreFromSnapshot(snapshot);
            assertThat(db.getTip().getBlockHash()).isEqualTo(hash);
            assertThat(db.getBlock(parentHash)).isNull();
            check(db);
        }
    }

    @Test
    void ordinaryBodyNeedsNoResolver() throws Exception {
        byte[] inline = fixture("block-31573");
        var block = StoredBlockUtil.decodeCompleteBlock(inline, ignored -> {
            throw new AssertionError("Unexpected EB lookup");
        });
        assertThat(block.getTransactionBodies()).isNotEmpty();
    }

    @Test
    void memoryRollback() throws Exception {
        var db = new InMemoryChainState() {
            @Override public byte[] getBlockByNumber(Long number) {
                return number == 31395L ? parent : super.getBlockByNumber(number);
            }
        };
        db.storeBlock(parentHash, 31395L, 655205L, new byte[]{0});
        apply(db);
        rewind(db);
        db.storeBlockHeader(new byte[32], 31396L, 655229L, new byte[]{1});
        assertThatThrownBy(() -> EndorserStore.decodeCompleteBlock(db, child))
                .hasRootCauseMessage("Certifying block is outside the selected chain");
    }

    private void seedParent(DirectRocksDBChainState db) throws Exception {
        db.forceStoreBlockHeader(parentHash, 31395L, 655205L, RawBlock.of(parent).header().bytes());
        // The historical fixture starts at an authenticated predecessor. Its earlier EB
        // is absent. Seed the historical body row directly, never through the new writer.
        db.forceStoreBlock(parentHash, 31395L, 655205L, new byte[]{0});
        ((RocksDB) db.getDb()).put((ColumnFamilyHandle) db.getColumnFamilyHandle("blocks"), parentHash, parent);
    }

    private void apply(EndorserStore db) throws Exception {
        db.storeBlockHeader(hash, 31396L, 655229L, RawBlock.of(child).header().bytes());
        assertThatThrownBy(() -> db.storeBlock(hash, 31396L, 655229L, child))
                .hasMessageContaining("requires endorser data");
        assertThatThrownBy(() -> db.storeCertifiedBlock(child, references, txs.subList(1, txs.size())))
                .hasMessageContaining("count");
        Collections.swap(txs, 0, 1);
        assertThatThrownBy(() -> db.storeCertifiedBlock(child, references, txs))
                .isInstanceOf(IllegalArgumentException.class);
        Collections.swap(txs, 0, 1);
        assertThat(db.getBlock(hash)).isNull();
        assertThat(db.companion(hash)).isNull();
        String expected = HexFormat.of().formatHex(hash);
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655229, null, List.of()))
                .hasMessageContaining("metadata");
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655230, references, txs))
                .hasMessageContaining("metadata");
        db.appendRankingBlock(child, expected, 31396, 655229, references, txs);
        assertThatThrownBy(() -> db.appendRankingBlock(child, expected, 31396, 655229, references, txs))
                .hasMessageContaining("selected chain");
        assertThatThrownBy(() -> db.resumeAt(new Point(655205L, expected)))
                .hasMessageContaining("cursor");
        db.resumeAt(new Point(655229L, expected));
        check(db);
    }

    private void rewind(EndorserStore db) throws Exception {
        db.rollbackTo(655205L);
        assertThat(db.companion(hash)).isNull();
        assertThat(db.getBlock(hash)).isNull();
        assertThat(db.getBlockByNumber(31395L)).isEqualTo(parent);
        apply(db);
    }

    private void check(EndorserStore db) throws Exception {
        assertThat(db.getBlock(hash)).isEqualTo(child);
        var complete = EndorserStore.decodeCompleteBlock(db, db.getBlockByNumber(31396L));
        assertThat(complete.getLeiosEndorserBlock().getTxCount()).isEqualTo(236);
        assertThatThrownBy(() -> StoredBlockUtil.decodeCompleteBlock(child, ignored -> null))
                .isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
        assertThatThrownBy(() -> StoredBlockUtil.decodeCompleteBlock(child, ignored -> complete.toBuilder()
                .transactionBodies(List.of()).build())).isInstanceOf(StoredBlockUtil.IncompleteBlockException.class);
        assertThat(complete.getTransactionBodies()).hasSize(236);
        String ids = complete.getTransactionBodies().stream().map(tx -> tx.getTxHash())
                .collect(Collectors.joining("\n", "", "\n"));
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(ids.getBytes(StandardCharsets.US_ASCII))))
                .isEqualTo("26cc23b6553f065602a01445e2bf6c3e6122c779be4eb039f74d097c997ae46a");
        var corrupt = db.companion(hash);
        corrupt[corrupt.length - 1] ^= 1;
        assertThatThrownBy(() -> EndorserData.assemble(child, corrupt)).hasMessageContaining("transaction");
        assertThatThrownBy(() -> EndorserData.assemble(child, null)).hasMessageContaining("Missing");
    }

    private static byte[] fixture(String name) throws IOException {
        try (var in = EndorserStoreTest.class.getResourceAsStream("/dijkstra/musashi-w49/" + name + ".cbor")) {
            return in.readAllBytes();
        }
    }
}
