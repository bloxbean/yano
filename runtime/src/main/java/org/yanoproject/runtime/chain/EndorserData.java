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
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.EndorserLimits;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosPoint;
import com.bloxbean.cardano.yaci.core.protocol.leios.LeiosRawCbor;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxsRequest;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.function.LongToIntFunction;

/** Versioned companion for a certifying RB. The embedded parent header authenticates the
 * announcement even after pruning. Decoding checks availability. Call verifyEnvelope for limits and BLS. */
final class EndorserData {
    private static final byte VERSION = 1;
    private final RawHeader parent;
    private final LeiosPoint point;
    private final byte[] references;
    private final List<byte[]> transactions;

    private EndorserData(RawHeader parent, byte[] references, List<byte[]> transactions) {
        this.parent = parent;
        this.point = new LeiosPoint(parent.slot(), parent.ebReferencesAnnouncement().orElseThrow().hash());
        this.references = references;
        this.transactions = transactions;
    }

    static EndorserData pending(RawHeader parent, byte[] references, List<byte[]> transactions) {
        var bytes = ByteBuffer.allocate(transactions.stream().mapToInt(tx -> tx.length).reduce(0, Math::addExact));
        transactions.forEach(bytes::put);
        var refs = references.clone();
        return new EndorserData(parent, refs, readTransactions(parent, refs, bytes.flip()));
    }

    boolean announcedBy(byte[] hash) {
        return Arrays.equals(parent.hash(), hash);
    }

    LeiosPoint point() {
        return point;
    }

    private static ByteString tagged(byte[] bytes) {
        var item = new ByteString(bytes);
        item.setTag(24L);
        return item;
    }

    LeiosRawCbor announcement(LeiosPoint requested) {
        if (!point.equals(requested)) throw new IllegalArgumentException("Unknown endorser point");
        return LeiosRawCbor.of(ShelleyHeaderEnvelope.encode(Era.Dijkstra, parent.span().bytes()));
    }

    MsgLeiosBlock references(LeiosPoint requested, int maxBytes) {
        if (!point.equals(requested)) throw new IllegalArgumentException("Unknown endorser point");
        if (references.length > maxBytes) throw new IllegalArgumentException("Reference reply exceeds budget");
        var reply = new MsgLeiosBlock(LeiosRawCbor.of(CborSerializationUtil.serialize(tagged(references))));
        if (reply.serialize().length > maxBytes) throw new IllegalArgumentException("Reference reply exceeds budget");
        return reply;
    }

    MsgLeiosBlockTxs transactions(MsgLeiosBlockTxsRequest request, int maxBytes) {
        if (!point.equals(request.getPoint())) throw new IllegalArgumentException("Unknown endorser point");
        if (request.getEncoding() != MsgLeiosBlockTxsRequest.BitmapEncoding.BYTE_STRING)
            throw new IllegalArgumentException("Expected V16 bitmap");
        var selected = new Array();
        long size = 0;
        for (var window : request.getBitmap().getWindows().entrySet()) {
            long mask = window.getValue();
            while (mask != 0) {
                int bit = Long.numberOfLeadingZeros(mask);
                int index = window.getKey() * Long.SIZE + bit;
                if (index >= transactions.size()) throw new IllegalArgumentException("Transaction index out of range");
                byte[] tx = transactions.get(index);
                size += tx.length;
                if (size > maxBytes) throw new IllegalArgumentException("Transaction reply exceeds budget");
                selected.add(tagged(tx));
                mask &= ~(Long.MIN_VALUE >>> bit);
            }
        }
        var reply = new MsgLeiosBlockTxs(LeiosRawCbor.of(CborSerializationUtil.serialize(selected)));
        if (reply.serialize().length > maxBytes) throw new IllegalArgumentException("Transaction reply exceeds budget");
        return reply;
    }

    static void requireStandalone(byte[] raw) {
        if (certifies(raw)) throw new IllegalArgumentException("Certifying block requires endorser data");
    }

    static boolean certifies(byte[] raw) {
        if (raw == null || raw.length < 3 || (raw[0] == (byte) 0x82 && Byte.toUnsignedInt(raw[1]) < 8)) return false;
        // Only recognizable Dijkstra envelopes are subject to companion ownership.
        // Legacy storage also accepts opaque recovery records. Reconciliation validates those.
        Long index;
        try {
            index = EraBoundary.envelopeIndex(raw);
        } catch (CborRuntimeException unrecognized) {
            return false;
        }
        if (index == null || index != 8) return false;
        var envelope = BlockEnvelope.of(raw);
        // Historical bootstrap markers contain only the era and an empty array. There is
        // no certificate to persist. Checked restart requires an actual ranking header.
        if (envelope.block().majorType() == 4 && envelope.block().size() == 0) return false;
        return RawBlock.of(envelope).leiosCertificate().isPresent();
    }

    static byte[] key(byte[] child) {
        return ByteBuffer.allocate(1 + child.length).put((byte) 'L').put(child).array();
    }

    // Layout: version, length-prefixed announcing header and references, then full transactions.
    // Their exact lengths and order are committed by the references.
    static byte[] prepare(byte[] parent, byte[] child, byte[] references, List<byte[]> transactions) {
        if (parent == null) throw new IllegalArgumentException("Missing announcing parent");
        var header = RawBlock.of(parent, Era.Dijkstra).header().bytes();
        var entries = checkedEntries(RawEbReferences.of(references));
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
        return decode(child, data).assemble(child);
    }

    Block assemble(byte[] child) {
        var ref = new LeiosEndorserBlockRef(HexUtil.encodeHexString(point.getEbHash()),
                point.getSlot(), references.length, transactions.size());
        return BlockSerializer.withEndorserBlockTxs(BlockSerializer.INSTANCE.deserialize(child), ref, transactions);
    }

    static EndorserData decode(byte[] child, byte[] data) {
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
        var references = read(in, size);
        return new EndorserData(parent, references, readTransactions(parent, references, in));
    }

    static List<RawEbReferences.Entry> checkedEntries(RawEbReferences refs) {
        var entries = refs.entries();
        EndorserLimits.checkCount(entries.size());
        return entries;
    }

    static List<byte[]> readTransactions(RawHeader parent, byte[] references, ByteBuffer in) {
        var announcement = parent.ebReferencesAnnouncement().orElseThrow();
        if (references.length != announcement.size()) throw new IllegalArgumentException("Wrong reference size");
        var refs = RawEbReferences.of(references);
        if (!Arrays.equals(refs.hash(), announcement.hash())) throw new IllegalArgumentException("Wrong reference hash");
        var transactions = new ArrayList<byte[]>();
        var seen = new HashSet<String>();
        for (var entry : checkedEntries(refs)) {
            var tx = read(in, Math.toIntExact(entry.size()));
            if (!seen.add(HexUtil.encodeHexString(entry.txHash()))
                    || !Arrays.equals(entry.txHash(), Blake2bUtil.blake2bHash256(tx)))
                throw new IllegalArgumentException("Duplicate or incorrect endorser transaction " + transactions.size());
            transactions.add(tx);
        }
        if (in.hasRemaining()) throw new IllegalArgumentException("Trailing companion data");
        return transactions;
    }

    static Block verifyEnvelope(byte[] child, byte[] data, LeiosCommittee committee, ProtocolParamUpdate params,
                               long slotMs, LongToIntFunction epochAt) {
        return verify(child, data, committee, params, slotMs, epochAt).assemble(child);
    }

    List<byte[]> transactions() {
        return transactions;
    }

    static EndorserData verify(byte[] child, byte[] data, LeiosCommittee committee, ProtocolParamUpdate params,
                               long slotMs, LongToIntFunction epochAt) {
        var verified = decode(child, data);
        EndorserLimits.checkReferences(verified.references.length, params);
        EndorserLimits.checkTransactions(verified.transactions, params);
        committee.verify(verified.parent, RawBlock.of(child, Era.Dijkstra), params, slotMs, epochAt);
        return verified;
    }

    private static byte[] read(ByteBuffer in, int size) {
        if (size <= 0 || size > in.remaining()) throw new IllegalArgumentException("Invalid companion length");
        var result = new byte[size];
        in.get(result);
        return result;
    }
}
