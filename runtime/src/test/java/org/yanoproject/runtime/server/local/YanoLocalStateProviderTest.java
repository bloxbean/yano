package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.client.address.util.AddressUtil;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.localstate.messages.MsgFailure;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.SystemStartResult;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.AcquireTarget;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LedgerSnapshot;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.LocalStateProvider.AcquireResult;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.RocksDB;
import org.slf4j.LoggerFactory;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.runtime.chain.DirectRocksDBChainState;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.ledger.canonical.CanonicalSnapshot;
import org.yanoproject.runtime.ledger.canonical.CanonicalStateGate;
import org.yanoproject.runtime.ledger.canonical.RocksCanonicalSnapshotSource;
import org.yanoproject.runtime.ledger.canonical.SnapshotPurpose;
import org.yanoproject.runtime.server.local.EraHistory.EraBoundsInput;
import org.yanoproject.runtime.utxo.DefaultUtxoStore;
import org.yanoproject.runtime.utxo.UtxoTestRecords;

import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YanoLocalStateProviderTest {
    private static final long DEVNET = 42;
    private static final long EPOCH_LENGTH = 100;
    private static final String TX = "ab".repeat(32);
    private static final String POLICY = "cd".repeat(28);
    private static final String SCRIPT_HASH = "ef".repeat(28);
    private static final byte[] SCRIPT_REF = HexUtil.decodeHexString("82024401020304"); // [2, h'01020304']

    @TempDir
    Path dir;

    private final InMemoryChainState chain = new InMemoryChainState();
    private final AtomicBoolean asyncUtxoApply = new AtomicBoolean();
    private final List<Integer> paramEpochs = new ArrayList<>();
    private final Map<Integer, ProtocolParamUpdate> tracked = new ConcurrentHashMap<>();
    private final Map<Era, Long> eraStarts = new ConcurrentHashMap<>(Map.of(Era.Conway, 0L));
    private DirectRocksDBChainState rocks;
    private DefaultUtxoStore utxos;
    private CanonicalStateGate gate;
    private YanoLocalStateProvider.Sources sources;
    private YanoLocalStateProvider provider;
    private String address;

    @BeforeEach
    void setUp() throws Exception {
        rocks = new DirectRocksDBChainState(dir.toString());
        utxos = new DefaultUtxoStore(rocks, LoggerFactory.getLogger(YanoLocalStateProviderTest.class),
                Map.of("yano.utxo.enabled", true));
        for (int n = 1; n <= 2; n++) {
            chain.storeBlock(hash(n), (long) n, 10L * n + 200, new byte[]{(byte) n});
        }
        gate = new CanonicalStateGate(chain::getTip);
        gate.configureEpochCalculator(slot -> (int) (slot / EPOCH_LENGTH));
        gate.installSnapshotSource(new RocksCanonicalSnapshotSource(() -> (RocksDB) rocks.getDb(), () -> null,
                () -> utxos, epoch -> Optional.empty(), asyncUtxoApply::get));
        gate.refreshTip();
        tracked.put(2, params(44)); // the tip, slot 220, is in epoch 2

        byte[] enterprise = new byte[29];
        enterprise[0] = 0x60;
        Arrays.fill(enterprise, 1, 29, (byte) 7);
        address = AddressUtil.bytesToAddress(enterprise);

        sources = new YanoLocalStateProvider.Sources(DEVNET,
                () -> Instant.parse("2022-10-25T00:00:00Z"),
                () -> new EraBoundsInput(4320, 20000, 432, 86400, 1000, 432, 0.05, eraStarts),
                epoch -> {
                    paramEpochs.add(epoch);
                    return tracked.get(epoch);
                },
                () -> utxos);
        provider = new YanoLocalStateProvider(() -> gate, chain, sources);
    }

    @AfterEach
    void tearDown() {
        utxos.close();
        rocks.close();
    }

    @Test
    void volatileTipAcquiresTheCanonicalTip() {
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            assertThat(snapshot.point()).isEqualTo(new Point(220, HexUtil.encodeHexString(hash(2))));
            assertThat(snapshot.blockNo()).isEqualTo(OptionalLong.of(2));
            assertThat(gate.liveSnapshotCount()).isOne();
        }
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void specificPointIsAcquiredOnlyAtTheTip() {
        Point tip = new Point(220, HexUtil.encodeHexString(hash(2)).toUpperCase());
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.SpecificPoint(tip)))) {
            assertThat(snapshot.blockNo()).isEqualTo(OptionalLong.of(2));
        }

        assertThat(provider.acquire(new AcquireTarget.SpecificPoint(
                new Point(210, HexUtil.encodeHexString(hash(1))))))
                .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
        assertThat(provider.acquire(new AcquireTarget.SpecificPoint(
                new Point(215, HexUtil.encodeHexString(hash(9))))))
                .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_NOT_ON_CHAIN));
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void immutableTipIsTooOld() {
        assertThat(provider.acquire(new AcquireTarget.ImmutableTip()))
                .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void noSnapshotUnderAsyncUtxoApplyFailsTheAcquire() {
        asyncUtxoApply.set(true);
        assertThat(provider.acquire(new AcquireTarget.VolatileTip()))
                .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
    }

    @Test
    void closeTwiceReleasesOnce() {
        CanonicalSnapshot canonical = gate.acquireSnapshot(SnapshotPurpose.LOCAL_STATE_QUERY).require("snapshot");
        canonical.retain();
        YanoLedgerSnapshot snapshot = new YanoLedgerSnapshot(canonical, Point.ORIGIN, OptionalLong.empty(),
                params(44), sources.eraBounds().get(), sources, canonical::release);

        snapshot.close();
        snapshot.close();

        assertThat(canonical.refCount()).isOne();
        canonical.release();
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void utxoBytesAreTxOutEncoderOutput() throws Exception {
        byte[] datum = HexUtil.decodeHexString("d87980");
        UtxoTestRecords.putUnspent(rocks, TX, 0, address, BigInteger.valueOf(2_000_000),
                List.of(new Amount(null, POLICY, null, HexUtil.decodeHexString("4142"), BigInteger.TEN)), null, datum, SCRIPT_HASH, SCRIPT_REF);
        UtxoTestRecords.putUnspent(rocks, TX, 1, address, BigInteger.ONE, List.of(), "aa".repeat(32), null, null,
                null);
        TransactionInput withScript = new TransactionInput(TX, 0);
        TransactionInput plain = new TransactionInput(TX, 1);
        TransactionInput missing = new TransactionInput(TX, 2);

        Map<TransactionInput, byte[]> found;
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            found = snapshot.utxoByTxIn(new LinkedHashSet<>(List.of(withScript, plain, missing)));
        }

        assertThat(found).containsOnlyKeys(withScript, plain);
        assertThat(found.get(withScript)).isEqualTo(TxOutEncoder.encode(
                new Utxo(new Outpoint(TX, 0), address, BigInteger.valueOf(2_000_000),
                        List.of(new AssetAmount(POLICY, "4142", BigInteger.TEN)), null, datum, null, SCRIPT_HASH,
                        false, 0, 0, null),
                hash -> hash.equals(SCRIPT_HASH) ? SCRIPT_REF : null));
        assertThat(found.get(plain)).isEqualTo(TxOutEncoder.encode(
                new Utxo(new Outpoint(TX, 1), address, BigInteger.ONE, List.of(), "aa".repeat(32), null, null, null,
                        false, 0, 0, null),
                hash -> null));
    }

    @Test
    void utxoWithItsReferenceScriptMissingFailsTheQueryNamingTheOutpoint() throws Exception {
        UtxoTestRecords.putUnspent(rocks, TX, 0, address, BigInteger.ONE, List.of(), null, null, SCRIPT_HASH, null);

        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            assertThatThrownBy(() -> snapshot.utxoByTxIn(Set.of(new TransactionInput(TX, 0))))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(TX + "#0");
        }
    }

    @Test
    void chainFactsComeFromTheSources() {
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            SystemStartResult start = snapshot.systemStart();
            assertThat(List.of(start.getYear(), start.getDayOfYear(), start.getPicoSecondsOfDay()))
                    .containsExactly(2022, 298, 0L);
            assertThat(snapshot.currentEra())
                    .isEqualTo(com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era.Conway);
            assertThat(snapshot.currentPParams().getMinFeeA()).isEqualTo(44);
            assertThat(paramEpochs).containsExactly(2); // the epoch of slot 220
        }
    }

    @Test
    void aForkAfterTheAcquiredTipIsNotInItsEras() {
        try (LedgerSnapshot before = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            eraStarts.put(Era.Dijkstra, 300L); // the tip is at slot 220
            // the start is recorded before the boundary runs, so a state acquired meanwhile is still Conway's
            try (LedgerSnapshot during = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
                for (LedgerSnapshot snapshot : List.of(before, during)) {
                    assertThat(snapshot.currentEra())
                            .isEqualTo(com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era.Conway);
                    assertThat(snapshot.interpreter()).hasSize(Era.Conway.ordinal() + 1);
                }
            }
        }
    }

    @Test
    void erasAreCapturedAtAcquire() {
        eraStarts.put(Era.Dijkstra, 210L);
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            eraStarts.remove(Era.Dijkstra); // a rollback past the fork
            assertThat(snapshot.currentEra())
                    .isEqualTo(com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era.Dijkstra);
            assertThat(snapshot.interpreter()).hasSize(Era.Dijkstra.ordinal() + 1);
        }
    }

    @Test
    void protocolParametersAreCapturedAtAcquire() {
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            tracked.clear();
            assertThat(snapshot.currentPParams().getMinFeeA()).isEqualTo(44);
            tracked.put(2, params(99));
            assertThat(snapshot.currentPParams().getMinFeeA()).isEqualTo(44);
        }
    }

    @Test
    void protocolParametersAreTheTipSlotsEpochsNotTheNextOnes() {
        // a producer between its boundary section and the block crossing it: the ledger is in epoch 3, the tip in 2
        gate.configureLedgerEpochReader(() -> 3);
        gate.refreshTip();
        assertThat(gate.tip().tipSlotEpoch()).isEqualTo(2);
        assertThat(gate.tip().ledgerEpoch()).isEqualTo(3);
        tracked.put(3, params(99));
        try (LedgerSnapshot snapshot = acquired(provider.acquire(new AcquireTarget.VolatileTip()))) {
            assertThat(snapshot.currentPParams().getMinFeeA()).isEqualTo(44);
        }
    }

    @Test
    void unresolvedProtocolParametersFailTheAcquire() {
        tracked.clear();
        assertThat(provider.acquire(new AcquireTarget.VolatileTip()))
                .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void localQuerySessionsHaveTheirOwnBoundOutsideTheShadowCap() {
        List<LedgerSnapshot> held = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                held.add(acquired(provider.acquire(new AcquireTarget.VolatileTip())));
            }
            assertThat(gate.maxLiveSnapshots()).isLessThan(5);
            CanonicalSnapshot shadow = gate.acquireSnapshot(SnapshotPurpose.SHADOW).require("shadow snapshot");
            shadow.release();
            assertThat(gate.admitShadow()).isTrue();

            while (held.size() < YanoLocalStateProvider.MAX_SESSIONS) {
                held.add(acquired(provider.acquire(new AcquireTarget.VolatileTip())));
            }
            assertThat(provider.acquire(new AcquireTarget.VolatileTip()))
                    .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
            assertThat(gate.liveSnapshotCount()).isEqualTo(YanoLocalStateProvider.MAX_SESSIONS);

            held.removeLast().close();
            held.add(acquired(provider.acquire(new AcquireTarget.VolatileTip())));
        } finally {
            held.forEach(LedgerSnapshot::close);
        }
        assertThat(gate.liveSnapshotCount()).isZero();
    }

    @Test
    void aFailureAfterTheSnapshotIsTakenReleasesItOnce() {
        InMemoryChainState failing = new InMemoryChainState() {
            @Override
            public boolean hasPoint(Point point) {
                throw new IllegalStateException("chain store closed");
            }
        };
        failing.storeBlock(hash(1), 1L, 210L, new byte[]{1});
        failing.storeBlock(hash(2), 2L, 220L, new byte[]{2});
        YanoLocalStateProvider failingProvider = new YanoLocalStateProvider(() -> gate, failing, sources);

        assertThatThrownBy(() -> failingProvider.acquire(new AcquireTarget.SpecificPoint(
                new Point(210, HexUtil.encodeHexString(hash(1))))))
                .hasMessage("chain store closed");
        assertThat(gate.liveSnapshotCount()).isZero();

        // a second release would also have given back a second session place
        List<LedgerSnapshot> held = new ArrayList<>();
        try {
            for (int i = 0; i < YanoLocalStateProvider.MAX_SESSIONS; i++) {
                held.add(acquired(failingProvider.acquire(new AcquireTarget.VolatileTip())));
            }
            assertThat(failingProvider.acquire(new AcquireTarget.VolatileTip()))
                    .isEqualTo(new AcquireResult.Failure(MsgFailure.Reason.ACQUIRE_FAILURE_POINT_TOO_OLD));
        } finally {
            held.forEach(LedgerSnapshot::close);
        }
    }

    @Test
    void aFailureTakingTheSnapshotGivesBackTheSessionPlace() {
        AtomicInteger failures = new AtomicInteger(20);
        YanoLocalStateProvider flaky = new YanoLocalStateProvider(() -> {
            if (failures.getAndDecrement() > 0) {
                throw new IllegalStateException("gate not ready");
            }
            return gate;
        }, chain, sources);

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> flaky.acquire(new AcquireTarget.VolatileTip())).hasMessage("gate not ready");
        }
        try (LedgerSnapshot snapshot = acquired(flaky.acquire(new AcquireTarget.VolatileTip()))) {
            assertThat(snapshot.blockNo()).isEqualTo(OptionalLong.of(2));
        }
    }

    private static ProtocolParamUpdate params(int minFeeA) {
        return ProtocolParamUpdate.builder().minFeeA(minFeeA).build();
    }

    private static LedgerSnapshot acquired(AcquireResult result) {
        assertThat(result).isInstanceOf(AcquireResult.Acquired.class);
        return ((AcquireResult.Acquired) result).snapshot();
    }

    private static byte[] hash(int n) {
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) n);
        return hash;
    }
}
