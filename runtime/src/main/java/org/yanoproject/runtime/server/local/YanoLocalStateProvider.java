package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.AcquireTarget;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.ledger.rules.view.Lookup;
import org.yanoproject.runtime.blockproducer.GenesisConfig;
import org.yanoproject.runtime.chain.EraMetadataStore;
import org.yanoproject.runtime.genesis.ByronGenesisData;
import org.yanoproject.runtime.genesis.ShelleyGenesisData;
import org.yanoproject.runtime.ledger.canonical.CanonicalSnapshot;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.ledger.canonical.CanonicalTip;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import org.yanoproject.runtime.server.local.EraHistory.EraBoundsInput;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.Semaphore;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Serves local state queries from the canonical ledger state. Yano keeps the ledger state of its canonical tip only,
 * so that is the one state a client can acquire:
 * <ul>
 *   <li>the volatile tip acquires the canonical tip;</li>
 *   <li>a specific point is acquired when it is the canonical tip; otherwise it fails with
 *       {@code AcquireFailurePointNotOnChain} when the chain does not hold it, else {@code AcquireFailurePointTooOld};</li>
 *   <li>the immutable tip, k blocks behind the canonical tip, always fails with {@code AcquireFailurePointTooOld}.</li>
 * </ul>
 * When no snapshot can be taken (the canonical gate has no snapshot source, or {@code yano.utxo.applyAsync=true}
 * leaves the UTxO store without a consistent read), every acquire fails with {@code AcquireFailurePointTooOld}: the
 * node holds no ledger state it can serve at any point. The reason is logged. The same failure answers an acquire
 * when the tip's epoch has no tracked protocol parameters, as on every acquire while
 * {@code yano.epoch-params.tracking-enabled} is off (they are resolved at acquire, for the epoch of the tip's slot, so
 * every query of the session sees the same ones), and when {@link #MAX_SESSIONS} sessions already hold a
 * snapshot.
 */
public final class YanoLocalStateProvider implements LocalStateProvider {
    private static final Logger log = LoggerFactory.getLogger(YanoLocalStateProvider.class);
    /**
     * Sessions that may hold a ledger snapshot at once. Each pins a RocksDB snapshot for as long as its client stays
     * acquired, so they are bounded here rather than by the gate's cap on shadow snapshots.
     */
    static final int MAX_SESSIONS = 16;

    /**
     * What a snapshot answers from besides the canonical state; each supplier is read at acquire or when a
     * query needs it, since the genesis and the stores are loaded after the provider is built.
     *
     * @param protocolMagic the network's protocol magic
     * @param systemStart   the chain's system start
     * @param eraBounds     the genesis era parameters and the era starts the node recorded
     * @param paramsByEpoch the protocol parameters the ledger tracks for an epoch, or {@code null}
     * @param utxos         the live UTxO store, or {@code null} when disabled
     */
    public record Sources(long protocolMagic, Supplier<Instant> systemStart, Supplier<EraBoundsInput> eraBounds,
                          IntFunction<ProtocolParamUpdate> paramsByEpoch, Supplier<UtxoState> utxos) {
        public Sources {
            Objects.requireNonNull(systemStart, "systemStart");
            Objects.requireNonNull(eraBounds, "eraBounds");
            Objects.requireNonNull(paramsByEpoch, "paramsByEpoch");
            Objects.requireNonNull(utxos, "utxos");
        }
    }

    private final Supplier<CanonicalStateGate> gate;
    private final ChainState chain;
    private final Sources sources;
    private final Semaphore sessions = new Semaphore(MAX_SESSIONS);

    public YanoLocalStateProvider(Supplier<CanonicalStateGate> gate, ChainState chain, Sources sources) {
        this.gate = Objects.requireNonNull(gate, "gate");
        this.chain = Objects.requireNonNull(chain, "chain");
        this.sources = Objects.requireNonNull(sources, "sources");
    }

    @Override
    public AcquireResult acquire(AcquireTarget target) {
        if (target instanceof AcquireTarget.ImmutableTip) {
            return failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
        }
        if (!sessions.tryAcquire()) {
            log.warn("Local state query acquire refused: {} sessions already hold a ledger snapshot", MAX_SESSIONS);
            return failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
        }
        Lookup<CanonicalSnapshot> acquired;
        try {
            acquired = gate.get().acquireSnapshot(SnapshotPurpose.LOCAL_STATE_QUERY);
        } catch (RuntimeException | Error e) {
            sessions.release();
            throw e;
        }
        if (!(acquired instanceof Lookup.Present<CanonicalSnapshot>(CanonicalSnapshot snapshot))) {
            sessions.release();
            log.warn("Local state query acquire failed: {}", ((Lookup.Unavailable<?>) acquired).reason());
            return failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
        }
        boolean handedOver = false;
        try {
            CanonicalTip tip = snapshot.tip();
            Point point = tip.isEmpty() ? Point.ORIGIN : new Point(tip.slot(), tip.blockHash());
            if (target instanceof AcquireTarget.SpecificPoint(Point wanted) && !samePoint(wanted, point)) {
                return failure(chain.hasPoint(wanted)
                        ? MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD
                        : MsgFailure.Reason.ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN);
            }
            OptionalLong blockNo = OptionalLong.empty();
            if (!tip.isEmpty()) {
                Long number = chain.getBlockNumberBySlot(tip.slot());
                if (number == null) {
                    log.warn("Local state query acquire failed: no block number for the canonical tip {}", point);
                    return failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
                }
                blockNo = OptionalLong.of(number);
            }
            int epoch = tip.isEmpty() ? 0 : tip.tipSlotEpoch();
            ProtocolParamUpdate tracked = epoch >= 0 ? sources.paramsByEpoch().apply(epoch) : null;
            if (tracked == null) {
                log.warn("Local state query acquire failed: no protocol parameters are tracked for epoch {} of the "
                        + "canonical tip {}", epoch, point);
                return failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD);
            }
            AcquireResult result = new AcquireResult.Acquired(new YanoLedgerSnapshot(snapshot, point, blockNo,
                    PParamsMapper.toLedger(tracked), sources.eraBounds().get(), sources, () -> release(snapshot)));
            handedOver = true;
            return result;
        } finally {
            if (!handedOver) {
                release(snapshot);
            }
        }
    }

    /** Releases a session's snapshot and its place among the {@link #MAX_SESSIONS}. */
    private void release(CanonicalSnapshot snapshot) {
        try {
            snapshot.release();
        } finally {
            sessions.release();
        }
    }

    private static boolean samePoint(Point a, Point b) {
        return a.getSlot() == b.getSlot()
                && (a.getHash() == null ? b.getHash() == null : a.getHash().equalsIgnoreCase(b.getHash()));
    }

    private static AcquireResult failure(MsgFailure.Reason reason) {
        return new AcquireResult.Failure(reason);
    }

    /**
     * @param genesis the loaded genesis
     * @param eras    the recorded era starts, or {@code null} when the chain store keeps none
     * @return the era history's input with the era starts recorded so far
     */
    public static EraBoundsInput eraBounds(GenesisConfig genesis, EraMetadataStore eras) {
        ShelleyGenesisData shelley = genesis.getShelleyGenesisData();
        if (shelley == null) {
            throw new IllegalStateException("no Shelley genesis is loaded");
        }
        ByronGenesisData byron = genesis.getByronGenesisData();
        long byronK = byron != null ? byron.k() : shelley.securityParam();
        Map<Era, Long> starts = new EnumMap<>(Era.class);
        if (eras != null) {
            for (Era era : Era.values()) {
                eras.getEraStartSlot(era.getValue()).ifPresent(slot -> starts.put(era, slot));
            }
        }
        return new EraBoundsInput(byronK * 10, genesis.getByronSlotDurationSeconds() * 1000, byronK,
                shelley.epochLength(), genesis.getSlotLengthMillis(), shelley.securityParam(),
                shelley.activeSlotsCoeff(), starts);
    }
}
