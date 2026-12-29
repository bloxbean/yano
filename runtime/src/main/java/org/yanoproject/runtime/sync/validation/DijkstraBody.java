package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawHeader;
import com.bloxbean.cardano.client.util.HexUtil;
import org.yanoproject.ledger.rules.conway.tx.HaskellPolicy;
import org.yanoproject.ledger.rules.conway.tx.TxDecodingException;

import java.util.Arrays;

/** ADR-066. Commitments to the ranking block alone, before any endorser transactions are attached. */
public record DijkstraBody(RawHeader header, int size, byte[] hash) {
    /** Ledger 3fba3781, Dijkstra/BlockBody/Internal.hs. TxIx is a Word16. */
    public static final int MAX_TRANSACTIONS = 65_535;

    public static void checkTransactionCount(int count) {
        if (count > MAX_TRANSACTIONS) throw new IllegalArgumentException("Dijkstra transaction count exceeds 65535");
    }

    static RawHeader readHeader(CborSpan span) {
        // Reuse the existing strict binary field checks with the Dijkstra layout table.
        RawHeader.walk(span, Era.Dijkstra, HaskellPolicy.INSTANCE);
        RawHeader header = RawHeader.of(span, Era.Dijkstra);
        header.ebReferencesAnnouncement().ifPresent(announcement -> {
            if (announcement.hash().length != 32 || announcement.size() < 0 || announcement.size() > 0xffff_ffffL) {
                throw new IllegalArgumentException("Invalid endorser block announcement");
            }
        });
        return header;
    }

    public static DijkstraBody read(RawBlock block) {
        if (block.era() != Era.Dijkstra) throw new IllegalArgumentException("Expected Dijkstra block");
        var span = block.header();
        var header = readHeader(span);
        // The second item of [header, body] immediately follows the header, even in a tag-24 envelope.
        var body = CborSpan.at(span.buffer(), span.offset() + span.length());
        var certificate = block.leiosCertificate();
        checkEnvelope(header.protocolMajor(), block.perasCertificate().isPresent(),
                header.leiosCertInBody().orElse(false), certificate.isPresent(), block.txCount());
        // Imp's synthetic headers only assert the flag when testing a missing certificate.
        // On the wire a present certificate must also have been signalled to the fetcher.
        if (certificate.isPresent() && !header.leiosCertInBody().orElse(false))
            throw new IllegalArgumentException("Leios certificate flag disagrees with body");
        certificate.ifPresent(cert -> {
            if (cert.signers().length > 8192 || cert.signature().length != 48) {
                throw new IllegalArgumentException("Invalid Leios certificate length");
            }
        });
        return new DijkstraBody(header, body.length(), block.bodyHash());
    }

    static void checkEnvelope(long highestSupported, boolean peras, boolean flagged, boolean certified, int count) {
        checkTransactionCount(count);
        // W49 BBODY requires PV12 support. Its validatePerasCert rejects every certificate.
        if (highestSupported < 12) throw new IllegalArgumentException("HeaderProtVerTooLow");
        if (peras) throw new IllegalArgumentException("PerasCertValidationFailed");
        if (flagged && !certified) throw new IllegalArgumentException("Leios certificate flag disagrees with body");
        if (certified && count != 0) throw new IllegalArgumentException("Certifier carries inline transactions");
    }

    public RawHeader verifiedHeader() {
        if (header.bodySize() != size) {
            throw new IllegalArgumentException("Dijkstra body size mismatch");
        }
        if (!Arrays.equals(header.bodyHash(), hash)) {
            throw new IllegalArgumentException("Dijkstra body hash mismatch");
        }
        return header;
    }

    public static RawBlock verify(byte[] bytes, String expectedPoint) {
        try {
            var raw = RawBlock.of(bytes, Era.Dijkstra);
            var body = read(raw);
            if (!HexUtil.encodeHexString(body.header.hash()).equalsIgnoreCase(expectedPoint)) {
                throw new IllegalArgumentException("Dijkstra header hash mismatch");
            }
            body.verifiedHeader();
            return raw;
        } catch (TxDecodingException | CborRuntimeException | IllegalArgumentException failure) {
            throw new BodyValidationException(BodyValidationResult.rejected(
                    "dijkstra", "ranking-block", failure.getMessage()));
        }
    }
}
