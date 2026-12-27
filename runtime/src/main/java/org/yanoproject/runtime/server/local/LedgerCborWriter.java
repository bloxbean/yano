package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Writes CBOR the way cardano-ledger-binary 1.8.1.0 does at Conway's version: shortest heads, and a list, set or map
 * with a definite length up to 23 items and an indefinite one above
 * (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:395-400, 428-436, 445-461, 472-484).
 * A record ({@code encodeListLen}) is always definite.
 */
final class LedgerCborWriter {
    private static final int UNSIGNED = 0;
    private static final int NEGATIVE = 1;
    private static final int BYTES = 2;
    private static final int FALSE = 0xf4;
    private static final int TRUE = 0xf5;
    private static final int TEXT = 3;
    private static final int ARRAY = 4;
    private static final int MAP = 5;
    private static final int TAG = 6;
    private static final int POSITIVE_BIGNUM = 2;
    private static final int NEGATIVE_BIGNUM = 3;
    private static final int SET = 258;
    private static final int INDEFINITE_ARRAY = 0x9f;
    private static final int INDEFINITE_MAP = 0xbf;
    private static final int BREAK = 0xff;
    private static final int DEFINITE_LENGTH_THRESHOLD = 23;
    private static final BigInteger WORD64_LIMIT = BigInteger.ONE.shiftLeft(64);

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    byte[] toByteArray() {
        return out.toByteArray();
    }

    /** A record or a fixed-size array: always a definite length. */
    LedgerCborWriter array(int size) {
        head(ARRAY, size);
        return this;
    }

    /** A record map: always a definite length. */
    LedgerCborWriter map(int size) {
        head(MAP, size);
        return this;
    }

    /** Opens a list of {@code size} items ({@code encodeList}); close it with {@link #listEnd}. */
    LedgerCborWriter list(int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(INDEFINITE_ARRAY);
        } else {
            head(ARRAY, size);
        }
        return this;
    }

    /** Closes a list or a set opened with {@code size} items. */
    LedgerCborWriter listEnd(int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(BREAK);
        }
        return this;
    }

    /** Opens a set of {@code size} elements ({@code encodeSet}: tag 258 over a list); close it with {@link #listEnd}. */
    LedgerCborWriter set(int size) {
        head(TAG, SET);
        return list(size);
    }

    /** Opens a map of {@code size} entries ({@code encodeMap}); close it with {@link #mapEnd}. */
    LedgerCborWriter variableMap(int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(INDEFINITE_MAP);
        } else {
            head(MAP, size);
        }
        return this;
    }

    /** Closes a map opened by {@link #variableMap}. */
    LedgerCborWriter mapEnd(int size) {
        if (size > DEFINITE_LENGTH_THRESHOLD) {
            out.write(BREAK);
        }
        return this;
    }

    LedgerCborWriter tag(long tag) {
        head(TAG, tag);
        return this;
    }

    LedgerCborWriter unsigned(long value) {
        head(UNSIGNED, value);
        return this;
    }

    /** An {@code Integer} as cborg writes it: a (negative) integer within 64 bits, else a bignum. */
    LedgerCborWriter integer(BigInteger value) {
        if (value.signum() >= 0 && value.compareTo(WORD64_LIMIT) < 0) {
            head(UNSIGNED, value.longValue());
        } else if (value.signum() < 0 && value.negate().compareTo(WORD64_LIMIT) <= 0) {
            head(NEGATIVE, value.negate().subtract(BigInteger.ONE).longValue());
        } else {
            BigInteger magnitude = value.signum() >= 0 ? value : value.negate().subtract(BigInteger.ONE);
            head(TAG, value.signum() >= 0 ? POSITIVE_BIGNUM : NEGATIVE_BIGNUM);
            byte[] bytes = magnitude.toByteArray();
            int skip = bytes[0] == 0 ? 1 : 0;
            head(BYTES, bytes.length - skip);
            out.write(bytes, skip, bytes.length - skip);
        }
        return this;
    }

    LedgerCborWriter bytes(byte[] bytes) {
        head(BYTES, bytes.length);
        out.writeBytes(bytes);
        return this;
    }

    LedgerCborWriter text(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        head(TEXT, utf8.length);
        out.writeBytes(utf8);
        return this;
    }

    LedgerCborWriter bool(boolean value) {
        out.write(value ? TRUE : FALSE);
        return this;
    }

    /** Bytes that are already CBOR. */
    LedgerCborWriter raw(byte[] cbor) {
        out.writeBytes(cbor);
        return this;
    }

    /**
     * A {@code MaryValue}: its coin when it has no assets, else {@code [coin, multiAsset]}
     * (eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:334-341). {@code MultiAsset} is a
     * {@code Map PolicyID (Map AssetName Integer)} (:154-155), so its keys come in their {@code Ord} order: a policy id
     * by its bytes, an asset name by {@code ShortByteString}'s order (:107-114), lexicographic and then by length, not
     * CBOR's length-first canonical order. {@link LedgerValue} keeps lowercase hex keys sorted, which is that order.
     */
    LedgerCborWriter value(LedgerValue value) {
        if (value.assets().isEmpty()) {
            return integer(value.coin());
        }
        array(2).integer(value.coin()).variableMap(value.assets().size());
        for (Map.Entry<String, Map<String, BigInteger>> policy : value.assets().entrySet()) {
            bytes(HexUtil.decodeHexString(policy.getKey())).variableMap(policy.getValue().size());
            policy.getValue().forEach((name, quantity) -> bytes(HexUtil.decodeHexString(name)).integer(quantity));
            mapEnd(policy.getValue().size());
        }
        return mapEnd(value.assets().size());
    }

    /** Writes a CBOR head with the shortest argument; {@code argument} is unsigned. */
    private void head(int major, long argument) {
        int type = major << 5;
        if (Long.compareUnsigned(argument, 24) < 0) {
            out.write(type | (int) argument);
        } else if (Long.compareUnsigned(argument, 0x100) < 0) {
            out.write(type | 24);
            out.write((int) argument);
        } else if (Long.compareUnsigned(argument, 0x1_0000) < 0) {
            out.write(type | 25);
            writeBigEndian(argument, 2);
        } else if (Long.compareUnsigned(argument, 0x1_0000_0000L) < 0) {
            out.write(type | 26);
            writeBigEndian(argument, 4);
        } else {
            out.write(type | 27);
            writeBigEndian(argument, 8);
        }
    }

    private void writeBigEndian(long value, int length) {
        for (int shift = (length - 1) * 8; shift >= 0; shift -= 8) {
            out.write((int) (value >>> shift));
        }
    }
}
