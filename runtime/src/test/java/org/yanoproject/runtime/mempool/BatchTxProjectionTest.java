package org.yanoproject.runtime.mempool;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.model.MemPoolTransaction;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.LedgerRuleName;
import org.yanoproject.ledger.rules.LedgerValidationEngine;
import org.yanoproject.ledger.rules.TxIdentity;
import org.yanoproject.ledger.rules.TxValidationOutcome;
import org.yanoproject.ledger.rules.TxValidationRequest;
import org.yanoproject.ledger.rules.TxValidationRequest.Origin;
import org.yanoproject.ledger.rules.ValidatedTx;
import org.yanoproject.ledger.rules.dijkstra.DijkstraChecks;
import org.yanoproject.ledger.rules.dijkstra.ExecutionUnitTotal;
import org.yanoproject.ledger.rules.effects.TxEffects;
import org.yanoproject.ledger.rules.fixtures.tx.MutationWorld;
import org.yanoproject.ledger.rules.view.InMemoryLedgerView;
import org.yanoproject.ledger.rules.view.model.UtxoEntry;
import org.yanoproject.runtime.chain.DefaultMemPool;
import org.yanoproject.runtime.chain.MempoolAdmissionException;
import org.yanoproject.runtime.chain.MempoolAdmissionResult;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BatchTxProjectionTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String PARENT = "aa".repeat(32);
    private static final String SPEND = "bb".repeat(32);
    private static final String READ = "cc".repeat(32);
    private static final String DATUM = "a202030104";
    private static final String OUTPUT = "a400581d60" + "33".repeat(28)
            + "011a000f4240028201d81845" + DATUM + "03d8184482044101";
    private static final String CHILD = "a30081825820" + SPEND + "000181" + OUTPUT + "1281825820" + READ + "00";
    private static final String ID = HEX.formatHex(Blake2bUtil.blake2bHash256(HEX.parseHex(CHILD)));
    private static final Outpoint CREATED = new Outpoint(ID, 0);

    private static byte[] batch(String input) {
        return HEX.parseHex("83a40081825820" + input + "0001800200178183" + CHILD + "a0f6a0f6");
    }

    private static MempoolEntry entry(String input) throws Exception {
        byte[] bytes = batch(input);
        var projection = TxProjection.of(bytes);
        byte[] id = HEX.parseHex(projection.txHash());
        return new MempoolEntry(new MemPoolTransaction(1, id, bytes, TxBodyType.DIJKSTRA), projection,
                new ValidatedTx(bytes, id, 12, 0, new byte[32], true, Origin.LOCAL), Origin.LOCAL, Set.of());
    }

    @Test
    void childSpendsReferencesOutputsAndDependentsBelongToTheParent() throws Exception {
        var batch = entry(PARENT);
        var p = batch.projection();
        assertThat(p.requiresDijkstra()).isTrue();
        byte[] bytes = batch.txBytes();
        byte[] body = Arrays.copyOfRange(bytes, 1, bytes.length - 2);
        assertThat(p.txHash()).isEqualTo(HEX.formatHex(Blake2bUtil.blake2bHash256(body)));
        assertThat(p.regularInputs()).containsExactlyInAnyOrder(new Outpoint(SPEND, 0), new Outpoint(PARENT, 0));
        assertThat(p.allInputs()).contains(new Outpoint(READ, 0));
        var output = p.outputs().get(CREATED);
        assertThat(output.inlineDatum()).containsExactly(HEX.parseHex(DATUM));
        assertThat(output.scriptRef()).isEqualTo("82044101");
        var indexes = MempoolIndexes.EMPTY.add(batch);
        assertThat(indexes.spentBy().get(new Outpoint(SPEND, 0))).isEqualTo(p.txHash());
        assertThat(indexes.producedBy().get(CREATED).owner()).isEqualTo(p.txHash());
        var dependent = TxProjection.of(HEX.parseHex("84a30081825820" + ID + "0001800200a0f5f6"));
        assertThat(indexes.parentsOf(dependent)).containsExactly(p.txHash());
        assertThat(indexes.refScripts().get(output.referenceScriptHash()).references()).isOne();
        assertThatThrownBy(() -> indexes.add(entry(READ))).hasMessageContaining("already owned");
        var removed = indexes.remove(batch);
        assertThat(removed.parentsOf(dependent)).isEmpty();
        assertThat(removed.entryCount()).isZero();
        assertThat(removed.byteSize()).isZero();
    }

    private static TxValidationOutcome.Valid accepted(TxValidationRequest request, int major, TxEffects effects,
                                                       long referenceBytes) {
        var validated = new ValidatedTx(request.txCbor(), HEX.parseHex(effects.txId()), major, 0, new byte[32],
                true, request.origin());
        var applied = major == 12 && request.origin() == Origin.BLOCK_BUILD
                ? new DijkstraChecks.Applied(effects, BigInteger.ZERO, BigInteger.ZERO, referenceBytes,
                        ExecutionUnitTotal.ZERO, false) : null;
        return new TxValidationOutcome.Valid(effects, validated, false, applied);
    }

    private static LedgerValidationEngine acceptingEngine() {
        return new LedgerValidationEngine() {
            @Override public String name() { return "accepted-batch"; }

            @Override
            public TxValidationOutcome validate(TxValidationRequest request) {
                var bytes = request.txCbor();
                var id = TxIdentity.txId(bytes);
                var effects = TxEffects.ofChanges(HEX.formatHex(id), List.of());
                return accepted(request, request.env().protocolMajor(), effects, 0);
            }
        };
    }

    @Test
    void unsupportedProtocolIsRejectedBeforeProjectionEvenWithAPermissiveEngine() {
        var params = MutationWorld.protocolParams();
        params.setProtocolMajorVer(13);
        var chain = new MempoolTestWorld.Chain(InMemoryLedgerView.builder().protocolParams(params).build());
        try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            var payment = publication();
            var result = MempoolTestWorld.admit(pool, payment);
            assertThat(result.status()).isEqualTo(MempoolAdmissionResult.Status.LEDGER_REJECTED);
            assertThat(result.rejections()).extracting(r -> r.source())
                    .containsExactly(LedgerFailure.ERA_NOT_SUPPORTED);
            assertThat(pool.isEmpty()).isTrue();
        }
    }

    @Test
    void unsupportedForecastCannotSelectConwayTransactions() {
        var params = MutationWorld.protocolParams();
        params.setProtocolMajorVer(11);
        var chain = new MempoolTestWorld.Chain(InMemoryLedgerView.builder().protocolParams(params).build());
        try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            var payment = HEX.parseHex("84a30081825820" + PARENT + "0001800200a0f5f6");
            assertThat(MempoolTestWorld.admit(pool, payment).accepted()).isTrue();
            var future = MutationWorld.protocolParams();
            future.setProtocolMajorVer(13);
            chain.blockBuildWorld = InMemoryLedgerView.builder().protocolParams(future).build();
            assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).isEmpty();
            chain.blockBuildWorld = null;
            assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).containsExactly(payment);
        }
    }

    @Test
    void standaloneV4OutputUsesTheAdmissionEraEvenWithoutDijkstraEnvelopeFields() {
        var payment = publication();
        for (int major : List.of(9, 10, 11, 12)) {
            var chain = new MempoolTestWorld.Chain(world(major));
            try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                    new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
                pool.start();
                var result = MempoolTestWorld.admit(pool, payment);
                if (major < 12) {
                    assertThat(result.status()).isEqualTo(MempoolAdmissionResult.Status.MALFORMED);
                    assertThat(pool.isEmpty()).isTrue();
                    continue;
                }
                assertThat(result.status()).as(result.detail()).isEqualTo(MempoolAdmissionResult.Status.ACCEPTED);
                assertThat(result.transaction().txBodyType()).isEqualTo(TxBodyType.DIJKSTRA);
                var point = new Outpoint(TxIdentity.txIdHex(payment), 0);
                var created = pool.resolveUtxos(List.of(point), null).get(point);
                assertThat(created.referenceScriptHash()).isEqualTo(HEX.formatHex(Blake2bUtil.blake2bHash224(
                        HEX.parseHex("0401"))));
                assertThat(created.inlineDatum()).containsExactly(HEX.parseHex(DATUM));
                assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).containsExactly(payment);
            }
        }
    }

    private static byte[] publication() {
        return HEX.parseHex("83a30081825820" + PARENT + "000181" + OUTPUT + "0200a0f6");
    }

    private static byte[] v4CollateralReturn(String input) {
        return HEX.parseHex("83a40081825820" + input + "000180020010" + OUTPUT + "a0f6");
    }

    private static InMemoryLedgerView world(int major) {
        var params = MutationWorld.protocolParams();
        params.setProtocolMajorVer(major);
        return InMemoryLedgerView.builder().protocolParams(params).maxRefScriptSizePerBlock(6).build();
    }

    @Test
    void conwayAdmissionGuardsDijkstraOnlyBytesEvenWithAPermissiveEngine() {
        var chain = new MempoolTestWorld.Chain(world(11));
        var deposit = HEX.parseHex("83a40081825820" + PARENT + "00018002001819a1581de0" + "11".repeat(28) + "01a0f6");
        try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            for (var tx : List.of(batch(PARENT), deposit, v4CollateralReturn(PARENT))) {
                var result = MempoolTestWorld.admit(pool, tx);
                assertThat(result.status()).as(result.detail())
                        .isEqualTo(MempoolAdmissionResult.Status.LEDGER_REJECTED);
                assertThat(pool.isEmpty()).isTrue();
            }
        }
    }

    @Test
    void missingEraMakesV4PublicationRetryable() {
        var chain = new MempoolTestWorld.Chain(InMemoryLedgerView.builder().build());
        try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            var retry = MempoolTestWorld.admit(pool, publication());
            assertThat(retry.status()).isEqualTo(MempoolAdmissionResult.Status.CATCHING_UP);
            assertThat(pool.isEmpty()).isTrue();
            chain.publish(world(12));
            assertThat(pool.rebuildNow()).isTrue();
            assertThat(MempoolTestWorld.admit(pool, publication()).accepted()).isTrue();
        }
    }

    @Test
    void rollbackDropsV4OutputsAndCollateralButKeepsOrdinaryPaymentsAcrossTheFork() {
        var chain = new MempoolTestWorld.Chain(world(12));
        var ordinary = payment(READ);
        var collateral = v4CollateralReturn(SPEND);
        try (var pool = new LedgerMempool(acceptingEngine(), MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            for (var tx : List.of(publication(), collateral, ordinary)) {
                var result = MempoolTestWorld.admit(pool, tx);
                assertThat(result.status()).as(result.detail()).isEqualTo(MempoolAdmissionResult.Status.ACCEPTED);
            }
            chain.publish(world(11));
            assertThat(pool.rebuildNow()).isTrue();
            assertThat(pool.size()).isOne();
            assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).containsExactly(ordinary);

            chain.publish(world(12));
            assertThat(pool.rebuildNow()).isTrue();
            assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).containsExactly(ordinary);
        }
    }

    @Test
    void selectionDefersAnOversizedBatchAndItsDependentButStillIncludesIndependentPayments() throws Exception {
        var candidate = entry(PARENT);
        var dependent = payment(ID);
        var independent = payment("dd".repeat(32));
        var params = MutationWorld.protocolParams();
        params.setProtocolMajorVer(12);
        // Only the engine supplies the measured sizes. Selection must not try to resolve the V4 reference again.
        var base = InMemoryLedgerView.builder().protocolParams(params);
        var chain = new MempoolTestWorld.Chain(base.maxRefScriptSizePerBlock(6).build());
        var engine = new LedgerValidationEngine() {
            @Override public String name() { return "accepted-batch"; }

            @Override
            public TxValidationOutcome validate(TxValidationRequest request) {
                var bytes = request.txCbor();
                var id = TxIdentity.txId(bytes);
                boolean parent = Arrays.equals(bytes, candidate.txBytes());
                boolean spendsChild = Arrays.equals(bytes, dependent);
                if (spendsChild && request.view().utxo(CREATED).isAbsent()) {
                    return TxValidationOutcome.Invalid.of(new LedgerFailure(LedgerRuleName.UTXO, "BadInputsUTxO",
                            LedgerFailure.Phase.PHASE_1, "Missing child output"));
                }
                var produced = parent ? List.of(new UtxoEntry(CREATED, new TransactionOutput())) : List.<UtxoEntry>of();
                var effects = new TxEffects(HEX.formatHex(id), true, List.of(), produced, List.of());
                return accepted(request, 12, effects, parent ? 6 : spendsChild ? 1 : 0);
            }
        };
        try (var pool = new LedgerMempool(engine, MempoolTestWorld.envFactory(), chain,
                new MempoolTestWorld.HeldExecutor(), null, LedgerMempool.Settings.defaults())) {
            pool.start();
            for (var tx : List.of(candidate.txBytes(), dependent, independent)) {
                var admitted = MempoolTestWorld.admit(pool, tx);
                assertThat(admitted.status()).as(admitted.detail()).isEqualTo(MempoolAdmissionResult.Status.ACCEPTED);
            }

            chain.blockBuildWorld = InMemoryLedgerView.builder().protocolParams(params).build();
            assertThat(pool.selectForBlock(MempoolTestWorld.SLOT).transactions()).isEmpty();

            chain.blockBuildWorld = base.maxRefScriptSizePerBlock(5).build();
            var over = pool.selectForBlock(MempoolTestWorld.SLOT + 1);
            assertThat(over.transactions()).containsExactly(independent);
            assertThat(over.skipped()).containsExactly(candidate.txHash(), HEX.formatHex(TxIdentity.txId(dependent)));
            assertThat(over.rejected()).isEmpty();
            assertThat(over.transientFailures()).isEmpty();

            // Both fit individually but not together. Stop the prefix before the dependent.
            chain.blockBuildWorld = base.maxRefScriptSizePerBlock(6).build();
            var prefix = pool.selectForBlock(MempoolTestWorld.SLOT + 2);
            assertThat(prefix.transactions()).containsExactly(candidate.txBytes());
            assertThat(prefix.rejected()).isEmpty();

            chain.blockBuildWorld = base.maxRefScriptSizePerBlock(7).build();
            var exact = pool.selectForBlock(MempoolTestWorld.SLOT + 3);
            assertThat(exact.transactions()).containsExactly(candidate.txBytes(), dependent, independent);
        }
    }

    private static byte[] payment(String input) {
        return HEX.parseHex("83a30081825820" + input + "0001800200a0f6");
    }

    @Test
    void rejectsSelfDependenciesAndDoubleSpends() {
        assertThatThrownBy(() -> TxProjection.of(batch(SPEND))).hasMessageContaining("Duplicate spend");
        assertThatThrownBy(() -> TxProjection.of(batch(ID))).hasMessageContaining("own outputs");
    }

    @Test
    void cannotEnterOrRebuildUnderConway() throws Exception {
        var batch = entry(PARENT);
        var conway = new ValidatedTx(batch.txBytes(), HEX.parseHex(batch.txHash()), 11, 0,
                new byte[32], true, Origin.LOCAL);
        assertThatThrownBy(() -> batch.revalidated(conway, Set.of())).hasMessageContaining("PV12");
        var legacy = new DefaultMemPool();
        assertThatThrownBy(() -> legacy.addTransaction(batch.txBytes())).isInstanceOf(MempoolAdmissionException.class);
        assertThat(legacy.isEmpty()).isTrue();
    }
}
