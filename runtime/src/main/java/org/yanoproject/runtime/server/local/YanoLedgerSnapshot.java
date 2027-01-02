package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.client.address.util.AddressUtil;
import com.bloxbean.cardano.client.exception.AddressExcepion;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.model.EraSummary;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LedgerSnapshot;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.ledger.rules.view.Lookup;
import org.yanoproject.runtime.ledger.canonical.CanonicalSnapshot;
import org.yanoproject.runtime.server.local.EraHistory.EraBoundsInput;
import org.yanoproject.runtime.server.local.YanoLocalStateProvider.Sources;
import org.yanoproject.runtime.utxo.UtxoSnapshotReader;
import org.yanoproject.runtime.utxo.UtxoSnapshotReader.StoredAsset;
import org.yanoproject.runtime.utxo.UtxoSnapshotReader.StoredOutput;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The ledger state at the canonical tip a local client acquired, over one {@link CanonicalSnapshot}. UTxO reads by
 * input belong to the snapshot's state and the protocol parameters were resolved with it; the reads by address do
 * not (see {@link #utxoByAddress(Set)}).
 */
final class YanoLedgerSnapshot implements LedgerSnapshot {
    private static final Logger log = LoggerFactory.getLogger(YanoLedgerSnapshot.class);
    private static final long PICOS_PER_NANO = 1000;

    private final CanonicalSnapshot snapshot;
    private final Point point;
    private final OptionalLong blockNo;
    private final ProtocolParamUpdate pparams;
    private final EraBoundsInput eraBounds;
    private final Sources sources;
    private final Runnable release;
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * @param pparams   the Conway protocol parameters of the tip's epoch, resolved when the snapshot was acquired
     * @param eraBounds the genesis era parameters and the era starts recorded when the snapshot was acquired
     * @param release   releases the caller's reference to {@code snapshot}; {@link #close()} runs it once
     */
    YanoLedgerSnapshot(CanonicalSnapshot snapshot, Point point, OptionalLong blockNo, ProtocolParamUpdate pparams,
                       EraBoundsInput eraBounds, Sources sources, Runnable release) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.point = Objects.requireNonNull(point, "point");
        this.blockNo = Objects.requireNonNull(blockNo, "blockNo");
        this.pparams = Objects.requireNonNull(pparams, "pparams");
        this.eraBounds = Objects.requireNonNull(eraBounds, "eraBounds");
        this.sources = Objects.requireNonNull(sources, "sources");
        this.release = Objects.requireNonNull(release, "release");
    }

    @Override
    public Point point() {
        return point;
    }

    @Override
    public OptionalLong blockNo() {
        return blockNo;
    }

    @Override
    public SystemStartResult systemStart() {
        ZonedDateTime start = sources.systemStart().get().atZone(ZoneOffset.UTC);
        long picosOfDay = start.toLocalTime().toNanoOfDay() * PICOS_PER_NANO;
        return new SystemStartResult(start.getYear(), start.getDayOfYear(), picosOfDay);
    }

    @Override
    public Era currentEra() {
        Map<com.bloxbean.cardano.yaci.core.model.Era, Long> starts = eraStarts();
        return Era.valueOf(Collections.max(starts.keySet()).name());
    }

    /**
     * From the era starts recorded up to the acquired tip: a hard fork scheduled but not yet enacted is not modelled,
     * so the tip's era keeps its safe-zone bound until the new era's first block is stored.
     */
    @Override
    public List<EraSummary> interpreter() {
        EraBoundsInput bounds = new EraBoundsInput(eraBounds.byronEpochLength(), eraBounds.byronSlotLengthMs(),
                eraBounds.byronSecurityParam(), eraBounds.shelleyEpochLength(), eraBounds.shelleySlotLengthMs(),
                eraBounds.shelleySecurityParam(), eraBounds.activeSlotsCoeff(), eraStarts());
        return EraHistory.build(bounds, snapshot.tip().slot());
    }

    private Map<com.bloxbean.cardano.yaci.core.model.Era, Long> eraStarts() {
        return EraStarts.resolve(sources.protocolMagic(), eraBounds.eraStartSlots(), snapshot.tip().slot(),
                eraBounds.shelleyEpochLength());
    }

    /** The parameters of the tip's epoch, as the ledger tracked them when the snapshot was acquired. */
    @Override
    public ProtocolParamUpdate currentPParams() {
        return pparams;
    }

    @Override
    public Map<TransactionInput, byte[]> utxoByTxIn(Set<TransactionInput> in) {
        Lookup<Map<TransactionInput, byte[]>> found = snapshot.read("UTxO by input", state -> {
            UtxoSnapshotReader utxo = state.utxo();
            if (utxo == null) {
                return Lookup.unavailable("the UTxO store is disabled");
            }
            Map<TransactionInput, byte[]> outputs = new HashMap<>();
            for (TransactionInput input : in) {
                Optional<StoredOutput> stored = utxo.unspent(input.getTransactionId(), input.getIndex());
                if (stored.isPresent()) {
                    Outpoint outpoint = new Outpoint(input.getTransactionId(), input.getIndex());
                    StoredOutput output = stored.get();
                    outputs.put(input, TxOutEncoder.encode(toUtxo(outpoint, output), hash -> output.referenceScript()));
                }
            }
            return Lookup.present(outputs);
        });
        if (found instanceof Lookup.Present<Map<TransactionInput, byte[]>>(Map<TransactionInput, byte[]> outputs)) {
            return outputs;
        }
        String reason = ((Lookup.Unavailable<?>) found).reason();
        log.warn("Local state query for {} input(s) failed: {}", in.size(), reason);
        throw new IllegalStateException(reason);
    }

    /**
     * Read from the live UTxO store, not the snapshot: Yano indexes outputs by address only there, so an output
     * spent or created after the acquired tip can show up differently than in {@link #utxoByTxIn(Set)}.
     */
    @Override
    public Map<TransactionInput, byte[]> utxoByAddress(Set<byte[]> addrs) {
        UtxoState utxos = sources.utxos().get();
        if (utxos == null) {
            throw new IllegalStateException("the UTxO store is not available");
        }
        Map<TransactionInput, byte[]> outputs = new HashMap<>();
        for (byte[] addr : addrs) {
            String address;
            try {
                address = AddressUtil.bytesToAddress(addr);
            } catch (AddressExcepion e) {
                continue; // not an address, so nothing is held at it
            }
            for (Utxo utxo : utxos.getUtxosByAddress(address, 1, Integer.MAX_VALUE)) {
                byte[] script = utxo.scriptRef() != null ? HexUtil.decodeHexString(utxo.scriptRef()) : null;
                outputs.put(new TransactionInput(utxo.outpoint().txHash(), utxo.outpoint().index()),
                        TxOutEncoder.encode(utxo, hash -> script));
            }
        }
        return outputs;
    }

    private static Utxo toUtxo(Outpoint outpoint, StoredOutput stored) {
        List<AssetAmount> assets = new ArrayList<>(stored.assets().size());
        for (StoredAsset asset : stored.assets()) {
            assets.add(new AssetAmount(asset.policyIdHex(), HexUtil.encodeHexString(asset.assetName()),
                    asset.quantity()));
        }
        return new Utxo(outpoint, stored.address(), stored.lovelace(), assets, stored.datumHashHex(),
                stored.inlineDatum(), null, stored.referenceScriptHashHex(), false, 0, 0, null);
    }

    /** Releases the snapshot; later calls do nothing. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            release.run();
        }
    }
}
