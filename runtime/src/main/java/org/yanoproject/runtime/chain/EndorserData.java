package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.transaction.raw.BlockEnvelope;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.sync.validation.DijkstraBody;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Versioned companion for a certifying RB. The embedded parent header authenticates the
 * announcement even after pruning. This verifies data availability, not the BLS signature. */
final class EndorserData {
    private static final byte VERSION = 1;
    private EndorserData() {}

    static void requireStandalone(byte[] raw) {
        if (raw == null || raw.length < 3 || (raw[0] == (byte) 0x82 && Byte.toUnsignedInt(raw[1]) < 8)) return;
        // Only recognizable Dijkstra envelopes are subject to companion ownership.
        // Legacy storage also accepts opaque recovery records. Reconciliation validates those.
        Long index;
        try {
            index = EraBoundary.envelopeIndex(raw);
        } catch (CborRuntimeException unrecognized) {
            return;
        }
        if (index == null || index != 8) return;
        var envelope = BlockEnvelope.of(raw);
        // Historical bootstrap markers contain only the era and an empty array. There is
        // no certificate to persist. The startup era boundary still rejects these points.
        if (envelope.block().majorType() == 4 && envelope.block().size() == 0) return;
        if (RawBlock.of(envelope).leiosCertificate().isPresent()) {
            throw new IllegalArgumentException("Certifying block requires endorser data");
        }
    }

    static byte[] key(byte[] child) {
        return ByteBuffer.allocate(1 + child.length).put((byte) 'L').put(child).array();
    }

    // Layout: version, length-prefixed announcing header and references, then full transactions.
    // Their exact lengths and order are committed by the references.
    static byte[] prepare(byte[] parent, byte[] child, byte[] references, List<byte[]> transactions) {
        if (parent == null) throw new IllegalArgumentException("Missing announcing parent");
        var header = RawBlock.of(parent, Era.Dijkstra).header().bytes();
        var entries = RawEbReferences.of(references).entries();
        if (entries.size() != transactions.size()) throw new IllegalArgumentException("Wrong transaction count");
        int length = Math.addExact(9, Math.addExact(header.length, references.length));
        for (int i = 0; i < entries.size(); i++) {
            var tx = transactions.get(i);
            if (tx.length != entries.get(i).size()) throw new IllegalArgumentException("Wrong transaction length");
            length = Math.addExact(length, tx.length);
        }
        var out = ByteBuffer.allocate(length).put(VERSION).putInt(header.length).put(header)
                .putInt(references.length).put(references);
        transactions.forEach(out::put);
        byte[] data = out.array();
        assemble(child, data);
        return data;
    }

    static Block assemble(byte[] child, byte[] data) {
        if (child == null || data == null) throw new IllegalStateException("Missing certified block or companion");
        var block = RawBlock.of(child, Era.Dijkstra);
        var certifier = block.rawHeader();
        DijkstraBody.verify(child, HexUtil.encodeHexString(certifier.hash()));
        if (block.leiosCertificate().isEmpty()) throw new IllegalArgumentException("Missing certificate");
        var in = ByteBuffer.wrap(data);
        if (!in.hasRemaining() || in.get() != VERSION) throw new IllegalArgumentException("Unknown companion format");
        var parent = RawHeader.of(CborSpan.of(read(in, in.getInt())), Era.Dijkstra);
        if (!Arrays.equals(certifier.prevHash().orElseThrow(), parent.hash())
                || certifier.blockNumber() != parent.blockNumber() + 1 || certifier.slot() <= parent.slot()) {
            throw new IllegalArgumentException("Wrong announcing parent");
        }
        var announcement = parent.ebReferencesAnnouncement().orElseThrow();
        int size = in.getInt();
        if (size != announcement.size()) throw new IllegalArgumentException("Wrong reference size");
        var refs = RawEbReferences.of(read(in, size));
        if (!Arrays.equals(refs.hash(), announcement.hash())) throw new IllegalArgumentException("Wrong reference hash");
        var transactions = new ArrayList<byte[]>();
        var seen = new HashSet<String>();
        for (var entry : refs.entries()) {
            var tx = read(in, Math.toIntExact(entry.size()));
            if (!seen.add(HexUtil.encodeHexString(entry.txHash()))
                    || !Arrays.equals(entry.txHash(), Blake2bUtil.blake2bHash256(tx)))
                throw new IllegalArgumentException("Duplicate or incorrect endorser transaction " + transactions.size());
            transactions.add(tx);
        }
        if (in.hasRemaining()) throw new IllegalArgumentException("Trailing companion data");
        var ref = new LeiosEndorserBlockRef(HexUtil.encodeHexString(announcement.hash()),
                parent.slot(), size, transactions.size());
        return BlockSerializer.withEndorserBlockTxs(BlockSerializer.INSTANCE.deserialize(child), ref, transactions);
    }

    private static byte[] read(ByteBuffer in, int size) {
        if (size <= 0 || size > in.remaining()) throw new IllegalArgumentException("Invalid companion length");
        var result = new byte[size];
        in.get(result);
        return result;
    }
}
