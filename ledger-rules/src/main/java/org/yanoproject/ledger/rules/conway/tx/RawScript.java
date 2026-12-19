package org.yanoproject.ledger.rules.conway.tx;

import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScriptEvaluator;
import com.bloxbean.cardano.client.transaction.spec.script.RequireGuard;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptAll;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptAny;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptAtLeast;
import com.bloxbean.cardano.client.transaction.util.RawModels;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A script with its original bytes: a native script (language 0, the {@code Timelock} encoding) or a Plutus script
 * (languages 1–3, the {@code PlutusBinary}: the contents of the script's CBOR byte string, itself CBOR-wrapped flat).
 *
 * <p>It is CCL's raw script view ({@link com.bloxbean.cardano.client.transaction.raw.RawScript}), checked the way
 * Haskell decodes a script: a Plutus script is a definite-length byte string; a native script decodes as Haskell's
 * {@code TimelockRaw} decoder does ({@code Summands}, Allegra/Scripts.hs:235-245: {@code [0, keyhash]},
 * {@code [1, [scripts]]}, {@code [2, [scripts]]}, {@code [3, n, [scripts]]}, {@code [4, slot]}, {@code [5, slot]}),
 * with definite-length key hashes before Dijkstra. Historical PV12 networks also accept chunked key hashes. CCL's decoder also
 * reads Dijkstra's guard, type 6, in any era, and so does this class, so that sync can still hash a reference script
 * holding one; {@link HaskellPolicy} refuses it in Conway ({@link #requireConwayTypes()}). The hash is CCL's,
 * from the original bytes; a native script is decoded and evaluated by CCL without recursion, so any nesting depth
 * works on any thread.</p>
 */
public final class RawScript {

    public static final int NATIVE = 0;
    public static final int PLUTUS_V1 = 1;
    public static final int PLUTUS_V2 = 2;
    public static final int PLUTUS_V3 = 3;
    public static final int PLUTUS_V4 = 4;

    private final com.bloxbean.cardano.client.transaction.raw.RawScript view;
    private final byte[] bytes;
    private final NativeScript nativeScript;
    private final byte[] hash;

    private RawScript(com.bloxbean.cardano.client.transaction.raw.RawScript view, byte[] bytes,
                      NativeScript nativeScript) {
        this.view = view;
        this.bytes = bytes;
        this.nativeScript = nativeScript;
        this.hash = view.hash();
    }

    /**
     * Reads a script as Haskell decodes it.
     *
     * @param language 0 native, 1–3 Plutus V1–V3
     * @param span     the native script, or the Plutus script's byte string, as encoded
     * @param era the era that supplies the decoding rules
     * @throws TxDecodingException when Haskell would not decode it
     */
    static RawScript of(int language, CborSpan span, Era era) {
        if (language < NATIVE || language > PLUTUS_V3) {
            throw new TxDecodingException("script language " + language + " is not a Conway language");
        }
        if (language != NATIVE) {
            StrictCbor.definiteLength(span);
        } else if (era != Era.Dijkstra) {
            requireDefiniteByteStrings(span);
        }
        return accepted(new com.bloxbean.cardano.client.transaction.raw.RawScript(language, span));
    }

    /**
     * A script {@link HaskellPolicy} has accepted: a Plutus script's bytes, or a native script decoded.
     *
     * @param view CCL's view of the script
     * @throws TxDecodingException when a native script does not decode
     */
    public static RawScript accepted(com.bloxbean.cardano.client.transaction.raw.RawScript view) {
        CborSpan span = view.span();
        if (view.type() != NATIVE) {
            return new RawScript(view, span.byteString(), null);
        }
        try {
            return new RawScript(view, span.bytes(), (NativeScript) RawModels.toScript(view));
        } catch (CborDeserializationException | CborRuntimeException e) {
            throw new TxDecodingException("native script: " + e.getMessage(), e);
        }
    }

    /**
     * Conway's {@code TimelockRaw} has the types 0 to 5 (Allegra/Scripts.hs:235-245), at any depth. CCL's decoder also
     * reads Dijkstra's {@code RequireGuard}, type 6, in any era (its ADR 0004), so {@link HaskellPolicy} refuses a
     * Conway native script holding one. Without recursion, as scripts can be nested thousands deep. A Plutus script
     * passes.
     *
     * @throws TxDecodingException for a native script holding a guard
     */
    void requireConwayTypes() {
        if (nativeScript == null) {
            return;
        }
        Deque<NativeScript> pending = new ArrayDeque<>();
        pending.push(nativeScript);
        while (!pending.isEmpty()) {
            NativeScript next = pending.pop();
            if (next instanceof RequireGuard) {
                throw new TxDecodingException("native script: type 6, a guard, is not a Conway native script");
            }
            if (next instanceof ScriptAll all) {
                all.getScripts().forEach(pending::push);
            } else if (next instanceof ScriptAny any) {
                any.getScripts().forEach(pending::push);
            } else if (next instanceof ScriptAtLeast atLeast) {
                atLeast.getScripts().forEach(pending::push);
            }
        }
    }

    /**
     * Reads a reference script, {@code script_ref = #6.24(bytes .cbor script)} with
     * {@code script = [0, native_script] / [1, plutus_v1] / [2, plutus_v2] / [3, plutus_v3]}: CCL's
     * {@code TransactionOutput#getScriptRef()} holds the inner {@code script} (optionally still tag-24 wrapped).
     *
     * @throws TxDecodingException when the bytes are not a Conway script
     */
    public static RawScript fromScriptRef(byte[] scriptRef) {
        return fromScriptRef(scriptRef, Era.Conway);
    }

    public static RawScript fromScriptRef(byte[] scriptRef, Era era) {
        CborSpan ref = StrictCbor.span(scriptRef);
        if (StrictCbor.major(ref) == 6) {
            if (ref.tag() != 24) {
                throw new TxDecodingException("a script reference is wrapped in tag 24");
            }
            ref = StrictCbor.span(StrictCbor.definiteBytes(ref.untag()));
        }
        return readScript(ref, era);
    }

    /** Reads {@code script = [language, script]}, a reference script's content. */
    static RawScript readScript(CborSpan script) {
        return readScript(script, Era.Conway);
    }

    static RawScript readScript(CborSpan script, Era era) {
        List<CborSpan> fields = StrictCbor.array(script, 2, "a script is [language, script]");
        long language = StrictCbor.unsignedLong(fields.get(0));
        if (language == PLUTUS_V4 && era == Era.Dijkstra) {
            StrictCbor.definiteLength(fields.get(1));
            return accepted(new com.bloxbean.cardano.client.transaction.raw.RawScript(PLUTUS_V4, fields.get(1)));
        }
        if (language > PLUTUS_V3) {
            throw new TxDecodingException("script language " + language + " is not supported in Conway");
        }
        return of((int) language, fields.get(1), era);
    }

    // cardano-ledger #6326 restored definite key hashes in the 11.3 decoder.
    void requireDefiniteNativeKeys() {
        if (nativeScript != null) requireDefiniteByteStrings(view.span());
    }

    /**
     * Haskell's decoders take a native script's key hashes as definite-length byte strings below decoder version 12;
     * CCL's decoder joins the chunks of an indefinite one. A key hash is the only byte string a native script holds,
     * so one flat pass over the heads finds an indefinite one.
     */
    private static void requireDefiniteByteStrings(CborSpan script) {
        CborCursor c = new CborCursor(script.buffer(), script.offset(), script.offset() + script.length());
        while (!c.atEnd()) {
            int initial = c.peek();
            int major = initial >>> 5;
            boolean indefinite = (initial & 0x1f) == 31;
            if ((major == 2 || major == 3) && !indefinite) {
                c.definiteString(major);
            } else if (major == 2) {
                throw new TxDecodingException("an indefinite-length byte string in a native script");
            } else {
                c.next();
                if (!indefinite) {
                    c.argument(initial);
                }
            }
        }
    }

    /** @return 0 native, 1 PlutusV1, 2 PlutusV2, 3 PlutusV3 */
    public int language() {
        return view.type();
    }

    /** @return the native script's encoding, or the Plutus script's {@code PlutusBinary} */
    public byte[] bytes() {
        return bytes.clone();
    }

    public boolean isNative() {
        return language() == NATIVE;
    }

    public boolean isPlutus() {
        return language() != NATIVE;
    }

    /** @return {@code hashScript}: blake2b-224 of the language tag and the original bytes (CCL {@code RawScript}) */
    public byte[] hash() {
        return hash.clone();
    }

    public String hashHex() {
        return HexUtil.encodeHexString(hash);
    }

    /**
     * {@code evalTimelock} (Allegra/Scripts.hs:477-497) with {@code validateTimelock}'s inputs (Allegra/Tx.hs:104-110),
     * by CCL's {@link NativeScriptEvaluator}: the key hashes of the vkey witnesses only (not the bootstrap witnesses)
     * and the transaction's validity interval.
     *
     * @param vkeyHashes the vkey witnesses' key hashes, hex
     * @param txStart    the transaction's lower bound, or null
     * @param txExpire   the transaction's upper bound, or null
     */
    public boolean nativeScriptHolds(Set<String> vkeyHashes, BigInteger txStart, BigInteger txExpire) {
        if (!isNative()) {
            throw new IllegalStateException("not a native script");
        }
        return NativeScriptEvaluator.evaluate(nativeScript, vkeyHashes, slot(txStart), slot(txExpire));
    }

    /** A missing evaluator is distinct from a failing script. */
    public Optional<Boolean> evaluateDijkstra(Set<String> keys, Long start, Long end, Set<Credential> guards) {
        if (!isNative()) throw new IllegalStateException("not a native script");
        return DijkstraNativeEvaluator.evaluate(nativeScript, keys, start, end, guards);
    }

    /** A {@code Word64} slot as the evaluator's unsigned {@code long}. */
    private static Long slot(BigInteger slot) {
        return slot != null ? slot.longValue() : null;
    }

    /** @return {@code PlutusV1}, {@code PlutusV2}, {@code PlutusV3}, {@code PlutusV4} or {@code Native} */
    public String languageName() {
        return isNative() ? "Native" : "PlutusV" + language();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RawScript other && language() == other.language() && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return 31 * language() + Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return languageName() + " " + hashHex();
    }
}
