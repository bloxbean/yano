package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.conway.tx.AddressBytes;
import org.yanoproject.ledger.rules.conway.tx.LedgerValue;
import org.yanoproject.ledger.rules.conway.tx.RawOutput;
import org.yanoproject.ledger.rules.conway.tx.RawScript;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;

import java.math.BigInteger;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Encodes an output the way cardano-node does when it answers a local state query: from its ledger types, not from
 * the bytes on chain. The rules are those of the ledger cardano-node 11.0.1 builds with (CHaP index-state 2026-05-02:
 * cardano-ledger-babbage 1.13.0.0, -mary 1.10.0.0, -alonzo 1.15.0.1, -allegra 1.9.0.0, -core 1.20.0.0, -binary
 * 1.8.1.0):
 * <ul>
 *   <li>{@code EncCBOR (BabbageTxOut era)}, eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:506-511: without an
 *       inline datum or a reference script the array {@code [addr, value]} or {@code [addr, value, datumHash]};
 *       otherwise {@code encodeTxOut}, :594-600, the map {@code {0: addr, 1: value, 2: datum, 3: tag24(script)}}
 *       with absent fields left out. The compact constructors for ada-only base addresses
 *       ({@code TxOut_AddrHash28_AdaOnly*}) are matched through the {@code TxOutCompact}/{@code TxOutCompactDH}
 *       patterns (:474-494), so they encode the same way.</li>
 *   <li>The address is its bytes as a byte string ({@code EncCBOR CompactAddr},
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:950-951).</li>
 *   <li>A value is a {@code MaryValue} ({@link LedgerCborWriter#value}).</li>
 *   <li>A datum is {@code [0, hash]} or {@code [1, tag24(bytes)]} with the datum's own bytes
 *       (libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:151-152, 231-235).</li>
 *   <li>A reference script is {@code encodeNestedCbor} of the script
 *       (libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:82-85): tag 24 over {@code [language,
 *       script]} (eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:605-613), a native script with its own bytes
 *       (memoized, eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:229-240) and a Plutus script as a
 *       definite byte string of its {@code PlutusBinary}.</li>
 * </ul>
 */
public final class TxOutEncoder {
    private static final int ENCODED_CBOR = 24;

    private TxOutEncoder() {
    }

    /**
     * @param utxo              the output
     * @param scriptBytesByHash the stored reference script by its hash: {@code [language, script]}, as on chain
     * @return the output's {@code TxOut} CBOR
     * @throws IllegalStateException when the output's reference script is not in the store
     */
    public static byte[] encode(Utxo utxo, Function<String, byte[]> scriptBytesByHash) {
        RawScript script = utxo.referenceScriptHash() == null ? null
                : referenceScript(utxo.outpoint(), utxo.referenceScriptHash(), scriptBytesByHash);
        return encode(AddressBytes.fromCcl(utxo.address()), value(utxo),
                utxo.datumHash() == null ? null : HexUtil.decodeHexString(utxo.datumHash()), utxo.inlineDatum(), script);
    }

    /** @return the {@code TxOut} CBOR of a transaction's own output */
    public static byte[] encode(RawOutput output) {
        return encode(output.address(), output.value(), output.datumHash(), output.inlineDatum(), output.scriptRef());
    }

    /** @return the {@code TxOut} CBOR of an output in the ledger view */
    public static byte[] encode(UtxoEntry entry) {
        TransactionOutput output = entry.output();
        byte[] inlineDatum = entry.inlineDatumCbor();
        if (inlineDatum == null && output.getInlineDatum() != null) {
            inlineDatum = output.getInlineDatum().serializeToBytes();
        }
        return encode(AddressBytes.fromCcl(output.getAddress()), LedgerValue.of(output.getValue()),
                output.getDatumHash(), inlineDatum,
                output.getScriptRef() == null ? null : RawScript.fromScriptRef(output.getScriptRef()));
    }

    private static byte[] encode(byte[] address, LedgerValue value, byte[] datumHash, byte[] inlineDatum,
                                 RawScript script) {
        LedgerCborWriter out = new LedgerCborWriter();
        if (inlineDatum == null && script == null) {
            out.array(datumHash == null ? 2 : 3).bytes(address).value(value);
            return datumHash == null ? out.toByteArray() : out.bytes(datumHash).toByteArray();
        }
        boolean datum = inlineDatum != null || datumHash != null;
        out.map(2 + (datum ? 1 : 0) + (script == null ? 0 : 1))
                .unsigned(0).bytes(address)
                .unsigned(1).value(value);
        if (datum) {
            out.unsigned(2).array(2);
            if (inlineDatum != null) {
                out.unsigned(1).tag(ENCODED_CBOR).bytes(inlineDatum);
            } else {
                out.unsigned(0).bytes(datumHash);
            }
        }
        if (script != null) {
            out.unsigned(3).tag(ENCODED_CBOR).bytes(script(script));
        }
        return out.toByteArray();
    }

    private static RawScript referenceScript(Outpoint outpoint, String hash,
                                             Function<String, byte[]> scriptBytesByHash) {
        byte[] stored = scriptBytesByHash.apply(hash);
        if (stored == null) {
            throw new IllegalStateException("reference script " + hash + " of output " + outpoint.txHash() + "#"
                    + outpoint.index() + " is not in the script store");
        }
        return RawScript.fromScriptRef(stored);
    }

    /** @return {@code [language, script]} as the ledger encodes it */
    private static byte[] script(RawScript script) {
        LedgerCborWriter out = new LedgerCborWriter().array(2).unsigned(script.language());
        if (script.isNative()) {
            out.raw(script.bytes());
        } else {
            out.bytes(script.bytes());
        }
        return out.toByteArray();
    }

    /** The output's value, its assets merged by policy and name. */
    private static LedgerValue value(Utxo utxo) {
        Map<String, Map<String, BigInteger>> assets = new TreeMap<>();
        if (utxo.assets() != null) {
            for (AssetAmount asset : utxo.assets()) {
                assets.computeIfAbsent(asset.policyId().toLowerCase(Locale.ROOT), policy -> new TreeMap<>())
                        .merge(asset.assetName() == null ? "" : asset.assetName().toLowerCase(Locale.ROOT),
                                asset.quantity(), BigInteger::add);
            }
        }
        return new LedgerValue(utxo.lovelace(), assets);
    }
}
