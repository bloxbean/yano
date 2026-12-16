package org.yanoproject.ledger.rules.fixtures.blueprint;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.common.model.SlotConfig;
import com.bloxbean.cardano.client.spec.NetworkId;
import org.yanoproject.api.model.ReferenceScriptParams;
import org.yanoproject.ledger.rules.ValidationEnv;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;

/** The W49 Imp LEDGER environment and the state projection used by the three sub-transaction suites. */
public final class DijkstraLedgerDecoder {
    private DijkstraLedgerDecoder() {}

    // Shelley.ImpTest.initGenesis supplies fixedEpochInfo to the Dijkstra tests.
    private static final SlotConfig SLOTS = new SlotConfig(1000, 0, Instant.parse("2017-09-23T21:44:51Z").toEpochMilli());

    public record Input(ValidationEnv env, ProtocolParams params, BigInteger treasury,
                        ReferenceScriptParams referenceScripts) {}

    public record State(NewEpochStateDecoder.Decoded ledger, BigInteger fees, BigInteger donation) {}

    public static Input input(byte[] environment) {
        var r = new CborReader(environment);
        r.readArray(5, "LedgerEnv");
        long slot = r.readUint();
        long epoch = r.readStrictMaybeHeader() ? r.readUint() : slot / 4320;
        r.readUint(); // transaction index
        r.readArray(54, "W49 Dijkstra PParams");
        var params = ConwayPParamsDecoder.readCommonFields(r, new ArrayList<>(), 4);
        if (params.getProtocolMajorVer() != 12) throw new IllegalArgumentException("Expected PV12");
        r.readUint(); // block reference script limit
        long limit = r.readUint();
        int stride = Math.toIntExact(r.readUint());
        var multiplier = r.readRationalDecimal();
        params.setRefScriptCostStride(stride);
        params.setRefScriptCostMultiplier(multiplier);
        for (int i = 35; i < 54; i++) r.skip(); // pool, Leios, Peras and reference input parameters
        r.readArray(2, "ChainAccountState");
        var treasury = r.readBigInteger();
        r.readBigInteger(); // reserves
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing LedgerEnv data");

        var env = new ValidationEnv(slot, epoch, 12, params.getProtocolMinorVer(), NetworkId.TESTNET, SLOTS, new byte[32]);
        return new Input(env, params, treasury, ReferenceScriptParams.decimal(limit, stride, multiplier));
    }

    public static State state(Input input, byte[] ledger, byte[] utxo) {
        var r = new CborReader(ledger);
        r.readArray(3, "W49 LedgerState");
        byte[] certificates = r.readRaw();
        r.readArray(6, "UTxOState");
        r.skip(); // the exporter also supplies the same UTxO without MemPack
        r.readBigInteger(); // deposits
        var fees = r.readBigInteger();
        byte[] governance = r.readRaw();
        r.skip(); // instant stake
        var donation = r.readBigInteger();
        r.skip(); // last EB announcement
        if (!r.atEnd()) throw new IllegalArgumentException("Trailing LedgerState data");

        return new State(NewEpochStateDecoder.dijkstraView(input, certificates, governance, utxo), fees, donation);
    }
}
