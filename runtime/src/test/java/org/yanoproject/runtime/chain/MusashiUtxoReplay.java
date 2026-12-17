package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawOutput;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.RocksDB;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.bootstrap.BootstrapAsset;
import org.yanoproject.api.bootstrap.BootstrapUtxo;
import org.yanoproject.api.chain.BlockTransactions;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.runtime.validation.UtxoConversions;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Independent W49a immutable → volatile UTxO difference, excluding entries unchanged across the two points. */
final class MusashiUtxoReplay {
    static final Point START = new Point(654650, "3f1ba65e8c03faa17fb45822f88536d024215e700c22830346e2f596bbaea229");
    static final long FIRST = 31368;
    static final long LAST = 31476;
    private static final HexFormat HEX = HexFormat.of();
    static final String INPUTS = "85fa4b37f029eff5762a5a81d994244dc6bb0b547b2bc6f13ca95d08664c7960";
    static final String OUTPUTS = "dbe0a15e9fa26b323098e6d53f11743835958c9c8ba5374167783815300f94a7";

    private MusashiUtxoReplay() {}

    static DefaultUtxoStore open(DirectRocksDBChainState db) {
        return new DefaultUtxoStore(db, LoggerFactory.getLogger(MusashiUtxoReplay.class),
                Map.of("yano.utxo.enabled", true));
    }

    static void bootstrapAndApply(DirectRocksDBChainState db, LeiosCommittee committee) throws Exception {
        try (var store = open(db)) {
            store.injectBootstrapUtxos(inputs(), FIRST, START.getSlot(), START.getHash());
            compare(store, FIRST, 21_812, INPUTS);
            apply(store, db, committee);
        }
    }

    static void verifyAfterRestart(DirectRocksDBChainState db, LeiosCommittee committee) throws Exception {
        try (var store = open(db)) {
            compare(store, LAST, 22_632, OUTPUTS);
            store.rollbackToPoint(START);
            compare(store, FIRST, 21_812, INPUTS);
            apply(store, db, committee);
            // Put the projection behind the separate peer rewind before dropping ranking blocks.
            store.rollbackToPoint(START);
            compare(store, FIRST, 21_812, INPUTS);
        }
    }

    /** Simulate a projection catching up with durable ranking blocks while an EB is unavailable. */
    static void interruptRecovery(DirectRocksDBChainState db, byte[] hash) throws Exception {
        // The last protocol batch can extend beyond the frozen comparison point.
        if (db.getTip().getBlockNumber() > LAST) {
            var end = RawBlock.of(db.getBlockByNumber(LAST)).rawHeader();
            db.rollbackTo(new Point(end.slot(), HEX.formatHex(end.hash())));
        }
        var rocks = (RocksDB) db.getDb();
        var metadata = (ColumnFamilyHandle) db.getColumnFamilyHandle("metadata");
        var key = EndorserData.key(hash);
        var saved = db.companion(hash);
        assertThat(saved).isNotEmpty();
        try (var store = open(db)) {
            rocks.delete(metadata, key);
            try {
                assertThatThrownBy(() -> store.reconcile(db))
                        .hasMessageContaining("31399")
                        .hasRootCauseMessage("Missing certified block or companion");
                assertThat(store.getLastAppliedBlock()).isEqualTo(31398);
                var parent = RawBlock.of(db.getBlockByNumber(31398L)).rawHeader();
                assertThat(store.getLastAppliedSlot()).isEqualTo(parent.slot());
            } finally {
                rocks.put(metadata, key, saved);
            }
        }
    }

    /** Restart from the last complete block. Repeated reconciliation must leave the same point and outputs. */
    static void resumeRecovery(DirectRocksDBChainState db) throws Exception {
        try (var store = open(db)) {
            assertThat(store.getLastAppliedBlock()).isEqualTo(31398);
            store.reconcile(db);
            compare(store, LAST, 22_632, OUTPUTS);
            store.reconcile(db);
            compare(store, LAST, 22_632, OUTPUTS);
            store.rollbackToPoint(START);
            compare(store, FIRST, 21_812, INPUTS);
        }
    }

    private static void apply(DefaultUtxoStore store, EndorserStore db, LeiosCommittee committee) throws Exception {
        var params = LeiosVoteFixture.enactedParameters();
        var fees = BigInteger.ZERO;
        var ledger = Boolean.getBoolean("yano.qualifyJulcDijkstra") ? new MusashiLedgerReplay(store) : null;
        var parent = RawBlock.of(db.getBlockByNumber(FIRST)).rawHeader();
        int certified = 0;
        int endorsed = 0;
        int inline = 0;
        var previous = START.getHash();
        for (long n = FIRST + 1; n <= LAST; n++) {
            var bytes = db.getBlockByNumber(n);
            var raw = RawBlock.of(bytes);
            var header = raw.rawHeader();
            assertThat(header.blockNumber()).isEqualTo(n);
            assertThat(HEX.formatHex(header.prevHash().orElseThrow())).isEqualTo(previous);
            var block = ledger != null
                    ? ledger.apply(parent, bytes, db.companion(header.hash()), params, committee)
                    : raw.leiosCertificate().isPresent()
                    ? db.readVerifiedEnvelope(header.hash(), committee, params, 1000, LeiosVoteFixture::musashiEpoch)
                    : EndorserStore.decodeCompleteBlock(db, bytes);
            if (raw.leiosCertificate().isPresent()) {
                certified++;
                endorsed += block.getLeiosEndorserBlock().getTxCount();
            } else {
                inline += raw.txCount();
            }
            parent = header;
            for (var entry : BlockTransactions.effects(block, Era.Dijkstra)) {
                if (entry.topLevel()) fees = fees.add(entry.fee());
            }
            previous = HEX.formatHex(header.hash());
            store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, header.slot(), n, previous, block));
        }
        assertThat(previous).isEqualTo("9e02bd20884e0c1b887f4ae6fff55a90a0d095f53f951e80896795064bb135f4");
        assertThat(store.getMetrics()).containsEntry("apply.shelley.unresolvedInputs", 0L);
        assertThat(certified).isEqualTo(49);
        assertThat(endorsed).isEqualTo(30_864);
        assertThat(inline).isEqualTo(1_657);
        assertThat(fees).isEqualTo(BigInteger.valueOf(34_942_263_446L));
        compare(store, LAST, 22_632, OUTPUTS);
        if (ledger != null) ledger.compare(store);
    }

    static List<BootstrapUtxo> inputs() throws Exception {
        try (var stream = MusashiUtxoReplay.class.getResourceAsStream("/dijkstra/musashi-w49/spent-31368.cbor.gz");
             var gzip = new GZIPInputStream(stream)) {
            var bytes = gzip.readAllBytes();
            assertThat(HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                    .isEqualTo("368fe956eed6a2bbdbf42b353d41ae86637e18e67b151b598b8da4e37ce1a5df");
            return bootstrap(CborSpan.of(bytes));
        }
    }

    static CborSpan readOnlyFixture() throws Exception {
        var path = LeiosVoteFixture.checked("read-31368.cbor",
                "8554d42b114472f807388ea6b7eb80db4340d805007689afabb8e57ff4b743a3");
        return CborSpan.of(Files.readAllBytes(path));
    }

    static List<BootstrapUtxo> bootstrap(CborSpan entries) {
        var inputs = new ArrayList<BootstrapUtxo>();
        for (var entry : entries.entries()) {
            var key = entry.getKey();
            var output = RawOutput.of(entry.getValue());
            var value = output.amount().orElseThrow();
            var assets = new ArrayList<BootstrapAsset>();
            for (var policy : value.multiAssets()) {
                for (var asset : policy.assets()) {
                    assets.add(new BootstrapAsset(HEX.formatHex(policy.policyId()), HEX.formatHex(asset.name()),
                            asset.quantity()));
                }
            }
            var address = new Address(output.addressBytes().orElseThrow()).toBech32();
            inputs.add(new BootstrapUtxo(HEX.formatHex(key.get(0).byteString()), Math.toIntExact(key.get(1).asLong()),
                    address, value.coin(), assets, output.datumHash().map(HEX::formatHex).orElse(null),
                    output.inlineDatumBytes().map(HEX::formatHex).orElse(null),
                    output.scriptRefBytes().map(HEX::formatHex).orElse(null)));
        }
        return inputs;
    }

    static void compare(DefaultUtxoStore store, long block, int expected, String digest) throws Exception {
        compare(store, block, expected, digest, Map.of());
    }

    static void compare(DefaultUtxoStore store, long block, int expected, String digest,
                        Map<Outpoint, UtxoEntry> fixed) throws Exception {
        var untouched = new HashMap<>(fixed);
        var hash = MessageDigest.getInstance("SHA-256");
        var assets = Comparator.comparing(AssetAmount::policyId).thenComparing(AssetAmount::assetName);
        var count = new int[1];
        long tip = store.forEachUtxoRecord(utxo -> {
            var original = untouched.remove(utxo.outpoint());
            if (original != null) {
                assertThat(UtxoConversions.toEntry(utxo.outpoint(), utxo)).isEqualTo(original);
                return;
            }
            var line = new StringBuilder(utxo.outpoint().txHash()).append('#').append(utxo.outpoint().index())
                    .append(' ').append(HEX.formatHex(new Address(utxo.address()).getBytes()))
                    .append(' ').append(utxo.lovelace());
            utxo.assets().stream().sorted(assets).forEach(a -> line.append(' ').append(a.policyId()).append('.')
                    .append(a.assetName()).append('=').append(a.quantity()));
            if (utxo.datumHash() != null) line.append(" h=").append(utxo.datumHash());
            if (utxo.inlineDatum() != null) line.append(" i=").append(HEX.formatHex(utxo.inlineDatum()));
            if (utxo.referenceScriptHash() != null) {
                assertThat(utxo.scriptRef()).isNotEmpty();
                line.append(" s=").append(utxo.scriptRef());
            }
            hash.update(line.append('\n').toString().getBytes(StandardCharsets.US_ASCII));
            count[0]++;
        });
        assertThat(untouched).isEmpty();
        assertThat(tip).isEqualTo(block);
        assertThat(count[0]).isEqualTo(expected);
        assertThat(HEX.formatHex(hash.digest())).isEqualTo(digest);
    }
}
