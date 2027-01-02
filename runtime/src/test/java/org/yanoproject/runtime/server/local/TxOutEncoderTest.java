package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.client.address.util.AddressUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ledger sources cited are those cardano-node 11.0.1 builds with (its CHaP index-state 2026-05-02):
 * cardano-ledger-babbage 1.13.0.0, -mary 1.10.0.0, -alonzo 1.15.0.1, -allegra 1.9.0.0, -core 1.20.0.0 and
 * -binary 1.8.1.0.
 */
class TxOutEncoderTest {
    private static final String TX = "f727a7049182955ce826841636f2e6ad43664d09aeab0a48c4432f9c16fca294";
    private static final String GOLDEN_POLICY = "919d4c2c9455016289341b1a14dedf697687af31751170d56a31466e";
    private static final BigInteger GOLDEN_QUANTITY = BigInteger.valueOf(1_000_000_000_000_000L);

    /** An enterprise key address on the test network: header 0x60 and a 28-byte key hash. */
    private static final String ADDRESS_HEX = "60" + "11".repeat(28);
    private static final String ADDRESS_CBOR = "581d" + ADDRESS_HEX;
    private static final BigInteger ONE_ADA = BigInteger.valueOf(1_000_000);
    private static final String ONE_ADA_CBOR = "1a000f4240";
    private static final Function<String, byte[]> NO_SCRIPTS = hash -> null;

    /*
     * Golden transcript node-11.0.1-preview, conn 11: GetUTxOByTxIn for f727a704...#0..2 answered by cardano-node
     * 11.0.1. On chain each output lists its assets tUSDC, tSNEK, tDJED; the node returns them tDJED, tSNEK, tUSDC,
     * its MultiAsset map order (Mary/Value.hs:107-114, 154-155) under the array form of BabbageTxOut
     * (Babbage/TxOut.hs:511).
     */
    @Test
    void matchesGoldenUtxoByTxIn() throws Exception {
        String[] golden = {
                "82583900e6f00c2d64de674fc6d155ee4aa91e808cddae317edab85f361487de0ecda940539c8202b2568ec1deefc522e4b2"
                        + "aef558e227e5a7bfc530821a001e8480a1581c919d4c2c9455016289341b1a14dedf697687af31751170d56a3146"
                        + "6ea34574444a45441b00038d7ea4c680004574534e454b1b00038d7ea4c680004574555344431b00038d7ea4c68000",
                "8258390047df44613bffc3d3d01d874e1038f808199cbc471ea92dd029dccec274e4bedad19e434191d20d82383e35c32b"
                        + "5d367b1f4aec88ad65483b821a001e8480a1581c919d4c2c9455016289341b1a14dedf697687af31751170d56a3146"
                        + "6ea34574444a45441b00038d7ea4c680004574534e454b1b00038d7ea4c680004574555344431b00038d7ea4c68000",
                "82583900ad3dd68031b212acd9238b2521eacc894aa1250c4ed4f935972a50e2180d74f49ac614c11153d138bcc3e5f38f"
                        + "cbe4ebf3ac2c12543e9a1e821a001e8480a1581c919d4c2c9455016289341b1a14dedf697687af31751170d56a3146"
                        + "6ea34574444a45441b00038d7ea4c680004574534e454b1b00038d7ea4c680004574555344431b00038d7ea4c68000"
        };
        String[] addressHex = {
                "00e6f00c2d64de674fc6d155ee4aa91e808cddae317edab85f361487de0ecda940539c8202b2568ec1deefc522e4b2aef558e"
                        + "227e5a7bfc530",
                "0047df44613bffc3d3d01d874e1038f808199cbc471ea92dd029dccec274e4bedad19e434191d20d82383e35c32b5d367b1f"
                        + "4aec88ad65483b",
                "00ad3dd68031b212acd9238b2521eacc894aa1250c4ed4f935972a50e2180d74f49ac614c11153d138bcc3e5f38fcbe4ebf3"
                        + "ac2c12543e9a1e"
        };
        for (int index = 0; index < golden.length; index++) {
            List<AssetAmount> onChainOrder = List.of(
                    new AssetAmount(GOLDEN_POLICY, hex("tUSDC"), GOLDEN_QUANTITY),
                    new AssetAmount(GOLDEN_POLICY, hex("tSNEK"), GOLDEN_QUANTITY),
                    new AssetAmount(GOLDEN_POLICY, hex("tDJED"), GOLDEN_QUANTITY));
            Utxo utxo = utxo(new Outpoint(TX, index),
                    AddressUtil.bytesToAddress(HexUtil.decodeHexString(addressHex[index])),
                    BigInteger.valueOf(2_000_000), onChainOrder, null, null, null);

            assertThat(HexUtil.encodeHexString(TxOutEncoder.encode(utxo, NO_SCRIPTS))).isEqualTo(golden[index]);
        }
    }

    /* No datum, no script: [addr, coin], Babbage/TxOut.hs:511; a value without assets is its coin, Mary/Value.hs:334-337. */
    @Test
    void adaOnlyIsTheArrayForm() {
        Utxo utxo = utxo(List.of(), null, null, null);

        assertThat(encode(utxo, NO_SCRIPTS)).isEqualTo("82" + ADDRESS_CBOR + ONE_ADA_CBOR);
    }

    /* A datum hash and no script: [addr, value, datumHash], Babbage/TxOut.hs:510. */
    @Test
    void datumHashIsTheArrayFormWithThreeFields() {
        Utxo utxo = utxo(List.of(), "22".repeat(32), null, null);

        assertThat(encode(utxo, NO_SCRIPTS)).isEqualTo("83" + ADDRESS_CBOR + ONE_ADA_CBOR + "5820" + "22".repeat(32));
    }

    /*
     * An inline datum: the map form, Babbage/TxOut.hs:509 and encodeTxOut :594-600; the datum is [1, BinaryData]
     * (Plutus/Data.hs:231-235) and BinaryData is tag 24 over the datum's own bytes (Plutus/Data.hs:151-152), so a
     * non-canonical datum (an indefinite-length list) is kept as it is.
     */
    @Test
    void inlineDatumIsTheMapFormWithTheDatumBytesAsGiven() {
        Utxo utxo = utxo(List.of(), null, HexUtil.decodeHexString("9f0102ff"), null);

        assertThat(encode(utxo, NO_SCRIPTS))
                .isEqualTo("a3" + "00" + ADDRESS_CBOR + "01" + ONE_ADA_CBOR + "02" + "8201d818449f0102ff");
    }

    /*
     * A reference script: key 3 is encodeNestedCbor of the script (Babbage/TxOut.hs:600, Binary/Encoding.hs:82-85),
     * the script [2, PlutusBinary] (Alonzo/Scripts.hs:605-613) and PlutusBinary a definite byte string
     * (Plutus/Language.hs:203-205). The stored script's byte string has a longer head than it needs; the ledger keeps
     * the script's bytes, not that head, so the output carries the shortest one.
     */
    @Test
    void referenceScriptIsTheMapFormWithTheScriptReencoded() {
        String plutus = "01000033222220051200120011";
        String hash = "33".repeat(28);
        Map<String, byte[]> store = Map.of(hash, HexUtil.decodeHexString("8202580d" + plutus));
        Utxo utxo = utxo(List.of(), null, null, hash);

        assertThat(encode(utxo, store::get))
                .isEqualTo("a3" + "00" + ADDRESS_CBOR + "01" + ONE_ADA_CBOR + "03" + "d81850" + "82024d" + plutus);
    }

    /* A native script is memoized (Allegra/Scripts.hs:229-240, MemoBytes/Internal.hs:166-167): its bytes are kept. */
    @Test
    void nativeReferenceScriptKeepsItsBytes() {
        String nativeScript = "8200581c" + "44".repeat(28);
        String hash = "55".repeat(28);
        Map<String, byte[]> store = Map.of(hash, HexUtil.decodeHexString("8200" + nativeScript));
        Utxo utxo = utxo(List.of(), "66".repeat(32), null, hash);

        assertThat(encode(utxo, store::get)).isEqualTo("a4" + "00" + ADDRESS_CBOR + "01" + ONE_ADA_CBOR
                + "02" + "82005820" + "66".repeat(32) + "03" + "d8185822" + "8200" + nativeScript);
    }

    /* Review focus: a reference script missing from the store fails the output, naming it. */
    @Test
    void missingReferenceScriptFails() {
        Utxo utxo = utxo(List.of(), null, null, "77".repeat(28));

        assertThatThrownBy(() -> TxOutEncoder.encode(utxo, NO_SCRIPTS))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("77".repeat(28))
                .hasMessageContaining(TX + "#0");
    }

    /* MultiAsset is a Map PolicyID ...: policies in byte order (Mary/Value.hs:137-155), whatever the stored order. */
    @Test
    void policiesAreInByteOrder() {
        Utxo utxo = utxo(List.of(
                new AssetAmount("ff".repeat(28), "", BigInteger.ONE),
                new AssetAmount("00".repeat(28), "", BigInteger.TWO)), null, null, null);

        assertThat(encode(utxo, NO_SCRIPTS)).isEqualTo("82" + ADDRESS_CBOR + "82" + ONE_ADA_CBOR
                + "a2" + "581c" + "00".repeat(28) + "a14002" + "581c" + "ff".repeat(28) + "a14001");
    }

    /*
     * AssetName's Ord is ShortByteString's (Mary/Value.hs:107-114), lexicographic and then by length (bytestring
     * 0.12.1.0 Data/ByteString/Short/Internal.hs:300-301, 613-623), not CBOR's length-first canonical order: "aa"
     * comes before "b".
     */
    @Test
    void assetNamesAreInLexicographicOrderNotLengthFirst() {
        String policy = "88".repeat(28);
        Utxo utxo = utxo(List.of(
                new AssetAmount(policy, hex("b"), BigInteger.ONE),
                new AssetAmount(policy, hex("aa"), BigInteger.TWO)), null, null, null);

        assertThat(encode(utxo, NO_SCRIPTS)).isEqualTo("82" + ADDRESS_CBOR + "82" + ONE_ADA_CBOR
                + "a1" + "581c" + policy + "a2" + "426161" + "02" + "4162" + "01");
    }

    /*
     * A Map is encoded by encodeMap (Binary/Encoding/EncCBOR.hs:315-316): from version 2 a definite length up to 23
     * entries and an indefinite one above (Binary/Encoding/Encoder.hs:395-400, 428-436).
     */
    @Test
    void aMapAboveTwentyThreeEntriesIsIndefinite() {
        String policy = "99".repeat(28);
        StringBuilder definite = new StringBuilder();
        List<AssetAmount> assets = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            String name = "%02x".formatted(i);
            assets.add(new AssetAmount(policy, name, BigInteger.ONE));
            definite.append("41").append(name).append("01");
        }

        assertThat(encode(utxo(assets.subList(0, 23), null, null, null), NO_SCRIPTS)).isEqualTo("82" + ADDRESS_CBOR
                + "82" + ONE_ADA_CBOR + "a1" + "581c" + policy + "b7" + definite.substring(0, 23 * 6));
        assertThat(encode(utxo(assets, null, null, null), NO_SCRIPTS)).isEqualTo("82" + ADDRESS_CBOR
                + "82" + ONE_ADA_CBOR + "a1" + "581c" + policy + "bf" + definite + "ff");
    }

    private static String encode(Utxo utxo, Function<String, byte[]> scripts) {
        return HexUtil.encodeHexString(TxOutEncoder.encode(utxo, scripts));
    }

    private static Utxo utxo(List<AssetAmount> assets, String datumHash, byte[] inlineDatum, String scriptHash) {
        try {
            return utxo(new Outpoint(TX, 0), AddressUtil.bytesToAddress(HexUtil.decodeHexString(ADDRESS_HEX)), ONE_ADA,
                    assets, datumHash, inlineDatum, scriptHash);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Utxo utxo(Outpoint outpoint, String address, BigInteger lovelace, List<AssetAmount> assets,
                             String datumHash, byte[] inlineDatum, String scriptHash) {
        return new Utxo(outpoint, address, lovelace, assets, datumHash, inlineDatum, null, scriptHash, false,
                0, 0, null);
    }

    private static String hex(String ascii) {
        return HexUtil.encodeHexString(ascii.getBytes());
    }
}
