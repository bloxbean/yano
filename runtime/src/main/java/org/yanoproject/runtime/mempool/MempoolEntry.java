package org.yanoproject.runtime.mempool;

import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import org.yanoproject.api.model.MemPoolTransaction;
import org.yanoproject.ledger.rules.TransactionEra;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.ValidatedTx;
import org.yanoproject.ledger.rules.conway.tx.RawTransaction;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.Set;

/**
 * One transaction of a {@link MempoolLedgerState}: its stored record, UTxO projection, the provenance of its last
 * successful validation (ADR-056 §6, "Re-application and invalidation") and the mempool parents whose outputs it
 * reads. Immutable.
 *
 * @param transaction the stored transaction (bytes owned by the mempool, never mutated)
 * @param projection  its UTxO projection
 * @param validated   the provenance passed back as {@code previous} on re-validation
 * @param origin      where the transaction came from ({@code LOCAL} or {@code PEER})
 * @param parents     ids of earlier mempool transactions whose outputs it spends or references
 */
public record MempoolEntry(MemPoolTransaction transaction, TxProjection projection, ValidatedTx validated,
                           TxValidationRequest.Origin origin, Set<String> parents) {

    public MempoolEntry {
        Objects.requireNonNull(transaction, "transaction");
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(validated, "validated");
        Objects.requireNonNull(origin, "origin");
        if (projection.requiresDijkstra() && wireEra(validated) != TxBodyType.DIJKSTRA) {
            throw new IllegalArgumentException("Dijkstra transaction requires PV12 validation");
        }
        parents = Set.copyOf(parents);
    }

    /**
     * W49 MempoolTx uses [body, witnesses, auxiliary data or null]. The producer's
     * phase-2 flag belongs only in a block. Keep all signed spans byte-for-byte.
     */
    public static byte[] submissionBytes(byte[] bytes, TxBodyType era) {
        if (era != TxBodyType.DIJKSTRA) return bytes;
        var tx = RawTx.of(bytes);
        if (!tx.isValid()) throw new IllegalArgumentException("Cannot relay a phase-2-invalid transaction");
        if (tx.span().size() == 3) return bytes;
        var out = new ByteArrayOutputStream(RawTransaction.sizeForFee(tx));
        out.write(0x83);
        out.writeBytes(tx.body().bytes());
        out.writeBytes(tx.witnessSet().bytes());
        tx.auxData().ifPresentOrElse(aux -> out.writeBytes(aux.bytes()), () -> out.write(0xf6));
        return out.toByteArray();
    }

    static TxBodyType wireEra(ValidatedTx provenance) {
        int major = provenance.validatedProtocolMajor();
        var era = TransactionEra.forProtocol(major)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported submission protocol " + major));
        return switch (era) {
            case Conway -> TxBodyType.CONWAY;
            case Dijkstra -> TxBodyType.DIJKSTRA;
            default -> throw new IllegalArgumentException("Unsupported submission era " + era);
        };
    }

    public String txHash() {
        return projection.txHash();
    }

    /** @return the stored bytes (not copied: callers treat them as read-only) */
    public byte[] txBytes() {
        return transaction.txBytes();
    }

    public int size() {
        return transaction.size();
    }

    /** @return this entry after a re-validation that produced {@code provenance} */
    public MempoolEntry revalidated(ValidatedTx provenance, Set<String> newParents) {
        var era = wireEra(provenance);
        var updated = transaction.txBodyType() == era ? transaction : new MemPoolTransaction(
                transaction.seqId(), transaction.txHash(), transaction.txBytes(), era, transaction.insertedAt());
        return new MempoolEntry(updated, projection, provenance, origin, newParents);
    }
}
