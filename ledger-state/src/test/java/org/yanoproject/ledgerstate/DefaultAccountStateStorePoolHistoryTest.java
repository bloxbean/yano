package org.yanoproject.ledgerstate;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlsKey;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.PoolParams;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.certs.Certificate;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRegistration;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRetirement;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import org.yanoproject.api.CanonicalBlockReference;
import org.yanoproject.api.ChainBlockReader;
import org.yanoproject.api.era.EraProvider;
import org.yanoproject.api.util.EpochSlotCalc;
import org.yanoproject.api.events.BlockAppliedEvent;
import org.yanoproject.api.util.DijkstraProfile;
import org.yanoproject.ledgerstate.test.TestRocksDBHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DefaultAccountStateStorePoolHistoryTest {

    private static final String POOL_HASH = "deadbeef00000000000000000000000000000000000000000000cafe";
    private static final String FIRST_VRF = "11".repeat(32);
    private static final String SECOND_VRF = "22".repeat(32);
    private static final long EPOCH_LENGTH = 432000L;

    @TempDir
    Path tempDir;

    private static String legacyCertificate(String vrf) {
        return "8a03581c" + POOL_HASH + "5820" + vrf + "0000d81e820001581de0" + "00".repeat(28) + "8080f6";
    }

    @Test
    void aBabbageRegistrationIsPreservedEvenWithoutDijkstraGenesis() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
            String original = legacyCertificate(FIRST_VRF);
            var tx = TransactionBody.builder().certificates(Arrays.asList(registration(POOL_HASH, FIRST_VRF, null)))
                    .cbor("a10481" + original).build();
            var block = Block.builder().era(Era.Babbage).transactionBodies(Arrays.asList(tx)).build();
            store.applyBlock(new BlockAppliedEvent(Era.Babbage, epochStartSlot(10), 1, "hash1", block));

            assertThat(store.getPoolRegistrationData(POOL_HASH).orElseThrow().certificateCbor()).isEqualTo(original);
            assertThat(store.getPoolRegistrationDataAtEpoch(POOL_HASH, 12).orElseThrow().certificateCbor()).isEqualTo(original);
        }
    }

    @Test
    void restoresActiveAndPendingCertificatesWithoutReadingPastMissingOrInvalidUpdates() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var log = LoggerFactory.getLogger(getClass());
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), log, true);
            applyBlockWithCerts(store, 1, epochStartSlot(10), registration(POOL_HASH, FIRST_VRF, null));
            applyBlockWithCerts(store, 2, epochStartSlot(11), registration(POOL_HASH, SECOND_VRF, null));
            String first = legacyCertificate(FIRST_VRF);
            String second = legacyCertificate(SECOND_VRF);
            var chain = new ChainBlockReader() {
                boolean pruned = true;
                int reads;

                public ChainTip getLocalTip() { return new ChainTip(epochStartSlot(11) + 1, new byte[32], 3); }
                public Era getBlockEra(long height) { return Era.Babbage; }
                public Optional<CanonicalBlockReference> getCanonicalBlockReference(long height) {
                    long slot = height == 1 ? epochStartSlot(10) : epochStartSlot(11) + height - 2;
                    return Optional.of(new CanonicalBlockReference(height, slot, new byte[32]));
                }
                public byte[] getBlockByNumber(long height) {
                    reads++;
                    if (height == 3 && pruned) return null;
                    // Two registrations in one valid transaction followed by an invalid update.
                    String last = height == 1 ? first : second;
                    return HexFormat.of().parseHex("8206858082a10482" + first + last + "a10481" + first
                            + "82a0a0a08101");
                }
            };
            var epochs = new EpochSlotCalc(EPOCH_LENGTH, 21600, 0);
            PoolCertificateBackfill.restore(rocks.db(), rocks.cfState(), chain, chain.getLocalTip(), epochs, log);
            assertThat(store.getPoolRegistrationDataAtEpoch(POOL_HASH, 13).orElseThrow().certificateCbor()).isEqualTo(first);
            assertThat(store.getPoolRegistrationData(POOL_HASH).orElseThrow().certificateCbor()).isNull();
            chain.pruned = false;
            PoolCertificateBackfill.restore(rocks.db(), rocks.cfState(), chain, chain.getLocalTip(), epochs, log);
            assertThat(store.getPoolRegistrationData(POOL_HASH).orElseThrow().certificateCbor()).isEqualTo(second);
            assertThat(store.getPoolRegistrationDataAtEpoch(POOL_HASH, 14).orElseThrow().certificateCbor()).isEqualTo(second);
            chain.reads = 0;
            PoolCertificateBackfill.restore(rocks.db(), rocks.cfState(), chain, chain.getLocalTip(), epochs, log);
            assertThat(chain.reads).isZero();
        }
    }

    @Test
    void dijkstraRegistrationMovesIntoTheMarkBeforeOrAfterSnapAccordingToTheGenesis() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
            store.setEraProvider(new EraProvider() {
                @Override public Integer resolveFirstEpochOrNull(int era) {
                    return era == Era.Dijkstra.getValue() ? 15 : null;
                }
            });
            applyDijkstra(store, 1, 15, registration(POOL_HASH, FIRST_VRF, null));
            applyDijkstra(store, 2, 47, registration(POOL_HASH, SECOND_VRF, null));
            assertThat(store.getPoolParams(POOL_HASH, 49).orElseThrow().vrfKeyHash()).isEqualTo(FIRST_VRF);
            assertThat(store.getPoolParams(POOL_HASH, 50).orElseThrow().vrfKeyHash()).isEqualTo(SECOND_VRF);

            store.setDijkstraProfile(DijkstraProfile.DIJKSTRA_11_2);
            assertThat(store.getPoolParams(POOL_HASH, 48).orElseThrow().vrfKeyHash()).isEqualTo(FIRST_VRF);
            assertThat(store.getPoolParams(POOL_HASH, 49).orElseThrow().vrfKeyHash()).isEqualTo(SECOND_VRF);
            // The pending pair still reserves its key and cannot release the active pair mid-epoch.
            assertThatThrownBy(() -> applyDijkstra(store, 3, 47, registration("33".repeat(28), FIRST_VRF, null)))
                    .hasRootCauseMessage("Pool key already registered by another pool");
            applyDijkstra(store, 4, 48, registration("33".repeat(28), FIRST_VRF, null));
        }
    }

    @Test
    void votingKeysKeepTheirRegistrationEpochThroughReregistrationAndHistory() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(),
                    LoggerFactory.getLogger(DefaultAccountStateStorePoolHistoryTest.class), true);
            for (int epoch = 10; epoch <= 12; epoch++) {
                var key = bls(epoch < 12 ? 1 : 2);
                var registration = PoolRegistration.builder().poolParams(PoolParams.builder()
                        .operator(POOL_HASH).vrfKeyHash(FIRST_VRF).blsKey(key).build()).build();
                var tx = TransactionBody.builder().certificates(new ArrayList<>(Arrays.asList(registration))).build();
                var block = Block.builder().era(Era.Dijkstra).transactionBodies(Arrays.asList(tx)).build();
                store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, epochStartSlot(epoch), epoch - 9,
                        "hash" + epoch, block));
                var stored = store.getPoolRegistrationData(POOL_HASH).orElseThrow();
                assertThat(stored.blsRegisteredIn()).isEqualTo(epoch < 12 ? 10 : 14);
                assertThat(stored.blsPublicKey()).isEqualTo(key.getPublicKey());
                assertThat(stored.blsProof()).isEqualTo(key.getProofOfPossession());
            }
            assertThat(store.getPoolRegistrationDataAtEpoch(POOL_HASH, 14).orElseThrow().blsPublicKey())
                    .isEqualTo(bls(1).getPublicKey());
            assertThat(store.getPoolRegistrationDataAtEpoch(POOL_HASH, 15).orElseThrow().blsPublicKey())
                    .isEqualTo(bls(2).getPublicKey());
        }
    }

    @Test
    void activeAndPendingKeysSurviveRestartAndRollbackWithoutDuplicateOwnership() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
            String other = "33".repeat(28);
            var first = registration(POOL_HASH, FIRST_VRF, bls(1));
            var pending = registration(POOL_HASH, SECOND_VRF, bls(2));
            var conflict = registration(other, "33".repeat(32), bls(1));
            var duplicateVrf = registration(other, FIRST_VRF, null);
            applyDijkstra(store, 1, 10, first);
            applyDijkstra(store, 2, 11, pending);
            var reopened = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
            for (var duplicate : new PoolRegistration[]{conflict, duplicateVrf,
                    registration(other, SECOND_VRF, null), registration(other, "33".repeat(32), bls(2))}) {
                assertThatThrownBy(() -> applyDijkstra(reopened, 3, 11, duplicate))
                        .hasRootCauseMessage("Pool key already registered by another pool");
                assertThat(reopened.getPoolRegistrationData(other)).isEmpty();
            }

            // Returning to the active key releases the pending pair within this very block.
            var released = registration(other, SECOND_VRF, bls(2));
            applyDijkstra(reopened, 3, 11, first, released);
            assertThat(reopened.getPoolRegistrationData(POOL_HASH).orElseThrow().blsRegisteredIn()).isEqualTo(10);
            reopened.rollbackToSlot(epochStartSlot(11) + 2);
            assertThat(reopened.getPoolRegistrationData(other)).isEmpty();
            assertThatThrownBy(() -> applyDijkstra(reopened, 3, 11, released))
                    .hasRootCauseMessage("Pool key already registered by another pool");
            // At the next boundary the pending key is active and the former pair can be reused.
            applyDijkstra(reopened, 4, 12, registration(other, FIRST_VRF, bls(1)));
        }
    }

    @Test
    void wrongProofAndDuplicateInOneBlockCannotCommitEarlierRegistrations() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(rocks.db(), rocks.cfSupplier(), LoggerFactory.getLogger(getClass()), true);
            var first = registration(POOL_HASH, FIRST_VRF, bls(1));
            var invalid = new BlsKey(bls(2).getPublicKey(), bls(1).getProofOfPossession());
            assertThatThrownBy(() -> applyDijkstra(store, 1, 10, first, registration("44".repeat(28), SECOND_VRF, invalid)))
                    .hasRootCauseMessage("Invalid BLS proof of possession");
            assertThatThrownBy(() -> applyDijkstra(store, 1, 10, first, registration("44".repeat(28), SECOND_VRF, bls(1))))
                    .hasRootCauseMessage("Pool key already registered by another pool");
            assertThat(store.getPoolRegistrationData(POOL_HASH)).isEmpty();
        }
    }

    private static BlsKey bls(int id) {
        byte[] seed = new byte[32];
        seed[0] = (byte) id;
        var secret = new SecretKey();
        secret.keygen(seed);
        var key = new P2(secret);
        var proof = new P1().hash_to(key.compress(), "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(secret);
        return new BlsKey(HexFormat.of().formatHex(key.serialize()), HexFormat.of().formatHex(proof.serialize()));
    }

    private static PoolRegistration registration(String id, String vrf, BlsKey key) {
        return PoolRegistration.builder().poolParams(PoolParams.builder()
                .operator(id).vrfKeyHash(vrf).blsKey(key).build()).build();
    }

    private static void applyDijkstra(DefaultAccountStateStore store, int number, int epoch, Certificate... certs) {
        var tx = TransactionBody.builder().certificates(Arrays.asList(certs)).build();
        var block = Block.builder().era(Era.Dijkstra).transactionBodies(Arrays.asList(tx)).build();
        store.applyBlock(new BlockAppliedEvent(Era.Dijkstra, epochStartSlot(epoch) + number, number, "hash" + number, block));
    }

    @Test
    void poolReregistrationAfterRetirement_usesFreshLifecycleActivationEpoch() throws Exception {
        try (var rocks = TestRocksDBHelper.create(tempDir)) {
            var store = new DefaultAccountStateStore(
                    rocks.db(), rocks.cfSupplier(),
                    LoggerFactory.getLogger(DefaultAccountStateStorePoolHistoryTest.class),
                    true);

            applyBlockWithCerts(store, 1, epochStartSlot(10),
                    poolRegistration(BigInteger.valueOf(9_000_000_000L),
                            "e06714df177fec0312ca31c8b9aba46ddcf16961d61034ac207e7492e4",
                            FIRST_VRF,
                            Set.of(
                                    "3f8c946834753e4f20b32394e7eea558ade14b1e5a30c4565b5ce896",
                                    "6714df177fec0312ca31c8b9aba46ddcf16961d61034ac207e7492e4")));

            applyBlockWithCerts(store, 2, epochStartSlot(11),
                    PoolRetirement.builder().poolKeyHash(POOL_HASH).epoch(12).build());

            applyBlockWithCerts(store, 3, epochStartSlot(12),
                    poolRegistration(BigInteger.valueOf(5_000_000_000L),
                            "e06026674ced6bc94ff10deaffc3470d906a43d2522e6f25be796b8fbe",
                            SECOND_VRF,
                            Set.of("6026674ced6bc94ff10deaffc3470d906a43d2522e6f25be796b8fbe")));

            var epoch13 = store.getPoolParams(POOL_HASH, 13).orElseThrow();
            var epoch14 = store.getPoolParams(POOL_HASH, 14).orElseThrow();

            assertThat(epoch13.pledge()).isEqualTo(BigInteger.valueOf(9_000_000_000L));
            assertThat(epoch13.rewardAccount()).isEqualTo("e06714df177fec0312ca31c8b9aba46ddcf16961d61034ac207e7492e4");
            assertThat(epoch13.vrfKeyHash()).isEqualTo(FIRST_VRF);
            assertThat(epoch13.owners()).containsExactlyInAnyOrder(
                    "3f8c946834753e4f20b32394e7eea558ade14b1e5a30c4565b5ce896",
                    "6714df177fec0312ca31c8b9aba46ddcf16961d61034ac207e7492e4");

            assertThat(epoch14.pledge()).isEqualTo(BigInteger.valueOf(5_000_000_000L));
            assertThat(epoch14.rewardAccount()).isEqualTo("e06026674ced6bc94ff10deaffc3470d906a43d2522e6f25be796b8fbe");
            assertThat(epoch14.vrfKeyHash()).isEqualTo(SECOND_VRF);
            assertThat(epoch14.owners()).containsExactly("6026674ced6bc94ff10deaffc3470d906a43d2522e6f25be796b8fbe");
        }
    }

    private static PoolRegistration poolRegistration(BigInteger pledge, String rewardAccount, String vrfKeyHash,
                                                     Set<String> owners) {
        return PoolRegistration.builder()
                .poolParams(PoolParams.builder()
                        .operator(POOL_HASH)
                        .vrfKeyHash(vrfKeyHash)
                        .pledge(pledge)
                        .cost(BigInteger.valueOf(340_000_000L))
                        .rewardAccount(rewardAccount)
                        .poolOwners(owners)
                        .build())
                .build();
    }

    private static void applyBlockWithCerts(DefaultAccountStateStore store, long blockNo, long slot,
                                            Certificate... certs) {
        var txs = new ArrayList<TransactionBody>();
        var tx = TransactionBody.builder()
                .certificates(new ArrayList<>(Arrays.asList(certs)))
                .build();
        txs.add(tx);

        Block block = Block.builder()
                .transactionBodies(txs)
                .build();

        store.applyBlock(new BlockAppliedEvent(Era.Conway, slot, blockNo, "hash" + blockNo, block));
    }

    private static long epochStartSlot(int epoch) {
        return epoch * EPOCH_LENGTH;
    }
}
