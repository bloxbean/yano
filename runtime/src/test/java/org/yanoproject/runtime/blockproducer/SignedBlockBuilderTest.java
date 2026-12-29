package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.BlockProducerKeys;
import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.crypto.config.CryptoExtConfiguration;
import com.bloxbean.cardano.client.crypto.kes.KesVerifier;
import com.bloxbean.cardano.client.crypto.kes.Sum6KesSigner;
import com.bloxbean.cardano.client.crypto.vrf.VrfResult;
import com.bloxbean.cardano.client.crypto.vrf.VrfVerifier;
import com.bloxbean.cardano.client.crypto.vrf.cardano.CardanoVrfInput;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;
import org.yanoproject.runtime.sync.validation.ShelleyHeaderView;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for SignedBlockBuilder: produces blocks with real VRF proofs, KES signatures,
 * and operational certificates, then verifies the crypto is valid.
 */
class SignedBlockBuilderTest {

    private static final long EPOCH_LENGTH = 600;
    private static final long SECURITY_PARAM = 100;
    private static final double ACTIVE_SLOTS_COEFF = 1.0;
    private static final long SLOTS_PER_KES_PERIOD = 129600;
    private static final long MAX_KES_EVOLUTIONS = 60;

    private static BlockProducerKeys keys;
    private static SignedBlockBuilder builder;
    private static EpochNonceState nonceState;
    private static byte[] genesisEpochNonce; // initial epoch nonce from genesis (before any blocks)

    @BeforeAll
    static void setUp() throws Exception {
        Path base = Paths.get("src/test/resources/devnet");
        keys = BlockProducerKeys.load(
                base.resolve("vrf.skey"),
                base.resolve("kes.skey"),
                base.resolve("opcert.cert")
        );

        nonceState = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
        nonceState.initFromGenesis(genesisBytes);
        genesisEpochNonce = nonceState.getEpochNonce();

        builder = new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS,
                nonceState, null);
    }

    /**
     * Create a fresh SignedBlockBuilder with a clean EpochNonceState initialized from genesis.
     * Each call returns an independent builder whose nonce state has not been evolved.
     */
    private static SignedBlockBuilder createFreshBuilder() {
        return createFreshBuilder(null);
    }

    /**
     * Create a fresh SignedBlockBuilder with a clean EpochNonceState and optional NonceStateStore.
     */
    private static SignedBlockBuilder createFreshBuilder(NonceStateStore store) {
        return createFreshBuilder(store, ProtocolVersionSupplier.fixed(10, 2));
    }

    private static SignedBlockBuilder createFreshBuilder(NonceStateStore store,
                                                        ProtocolVersionSupplier protocolVersionSupplier) {
        EpochNonceState freshNonce = freshNonce();
        return new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS,
                freshNonce, store, protocolVersionSupplier);
    }

    private static EpochNonceState freshNonce() {
        EpochNonceState freshNonce = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        try {
            Path base = Paths.get("src/test/resources/devnet");
            byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
            freshNonce.initFromGenesis(genesisBytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return freshNonce;
    }

    private static SignedBlockBuilder isolatedDijkstraBuilder() {
        var nonce = freshNonce();
        return new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS, nonce, null) {
            @Override
            protected ProtocolVersion resolveProtocolVersion(long slot) {
                return new ProtocolVersion(12, 9);
            }
        };
    }

    @Test
    void rejectsVrfCredentialsBelongingToAnotherPool() {
        var writer = isolatedDijkstraBuilder();
        byte[] publicKey = Arrays.copyOfRange(keys.getVrfSkey(), 32, 64);
        writer.requireRegisteredVrf(HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(publicKey)));
        publicKey[0] ^= 1;
        String otherPoolKey = HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(publicKey));
        assertThrows(IllegalStateException.class, () -> writer.requireRegisteredVrf(otherPoolKey));
    }

    @Test
    void praosTiebreakerAppliesOnBothSidesOfTheFork() {
        checkPraosSiblings(createFreshBuilder(), SignedBlockBuilderTest::createFreshBuilder);
        checkPraosSiblings(isolatedDijkstraBuilder(), SignedBlockBuilderTest::isolatedDijkstraBuilder);
        checkPraosSiblings(createFreshBuilder(), SignedBlockBuilderTest::isolatedDijkstraBuilder);
    }

    private void checkPraosSiblings(SignedBlockBuilder local, Supplier<SignedBlockBuilder> writer) {
        var first = RawBlock.of(local.buildBlock(1, 10, new byte[32], List.of()).blockCbor());
        var other = RawBlock.of(writer.get().buildBlock(1, 15, new byte[32], List.of()).blockCbor());
        var late = RawBlock.of(writer.get().buildBlock(1, 16, new byte[32], List.of()).blockCbor());
        var a = first.header().bytes();
        var b = other.header().bytes();
        var c = late.header().bytes();
        int order = Arrays.compareUnsigned(first.rawHeader().vrfResult().orElseThrow().output(),
                other.rawHeader().vrfResult().orElseThrow().output());
        assertThat(order).isNotZero();
        assertThat(ShelleyHeaderView.preferPraosSibling(a, b)).isEqualTo(order > 0);
        assertThat(ShelleyHeaderView.preferPraosSibling(b, a)).isEqualTo(order < 0);
        assertThat(ShelleyHeaderView.preferPraosSibling(a, a)).isFalse();
        assertThat(ShelleyHeaderView.preferPraosSibling(a, c)).isFalse();
        assertThat(ShelleyHeaderView.preferPraosSibling(c, a)).isFalse();
    }

    @Test
    void certifierIsEmptyAndVerifiesWithTheSameCommitteeAndHeaderReader(@TempDir Path dir) throws Exception {
        var parent = LeiosVoteFixture.read(31395);
        var key = LeiosVoteFixture.secret(1);
        var pool = LeiosVoteFixture.candidate("11", key, key);
        var committee = new LeiosCommittee(new LeiosStakeSnapshot(6, 2, 1, List.of(pool)));
        var params = LeiosVoteFixture.enactedParameters();
        LeiosCommittee.Vote vote;
        try (var signer = LeiosVoteSigner.initialize(dir.resolve("votes"), new byte[32], () -> Instant.EPOCH)) {
            var window = new LeiosVoteSigner.Window(Instant.EPOCH, Instant.EPOCH.plusSeconds(1));
            vote = signer.vote(pool.poolId(), key, committee, slot -> 6, window, parent,
                    LeiosVoteFixture.transactions31396(), params);
        }
        var writer = isolatedDijkstraBuilder();
        assertThrows(IllegalArgumentException.class, () -> writer.buildCertifyingBlock(
                parent, 655206, committee, List.of(vote), params, 1000, slot -> 6));
        var result = writer.buildCertifyingBlock(parent, 655229, committee, List.of(vote), params, 1000, slot -> 6);
        var block = DijkstraBody.verify(result.blockCbor(), HexUtil.encodeHexString(result.blockHash()));
        assertThat(block.txCount()).isZero();
        assertThat(block.rawHeader().leiosCertInBody()).contains(true);
        assertThat(block.rawHeader().ebReferencesAnnouncement()).isEmpty();
        assertThat(block.rawHeader().blockNumber()).isEqualTo(31396);
        committee.verify(parent, block, params, 1000, slot -> 6);
        var header = block.rawHeader();
        var vk = new Sum6KesSigner().deriveVerificationKey(keys.getKesSkey());
        int period = (int) (header.slot() / SLOTS_PER_KES_PERIOD - keys.getOpCert().getKesPeriod());
        assertTrue(CryptoExtConfiguration.INSTANCE.getKesVerifier()
                .verify(header.bodySignature(), header.bodySpan().bytes(), vk, period));
        writer.rollbackPendingNonceState();
    }

    @Test
    void restartAndClockCorrectionCannotSignACompetingAnnouncement(@TempDir Path dir) throws Exception {
        var key = LeiosVoteFixture.secret(1);
        var pool = LeiosVoteFixture.candidate("11", key, key);
        var committee = new LeiosCommittee(new LeiosStakeSnapshot(6, 2, 1, List.of(pool)));
        var params = LeiosVoteFixture.enactedParameters();
        var txs = LeiosVoteFixture.transactions31396();
        var original = RawBlock.of(isolatedDijkstraBuilder().buildAnnouncingBlock(1, 1, new byte[32],
                EndorserCandidate.references(txs, params), null).blockCbor());
        var competing = RawBlock.of(isolatedDijkstraBuilder().buildAnnouncingBlock(1, 1, new byte[32],
                EndorserCandidate.references(txs.reversed(), params), null).blockCbor());
        assertThat(original.rawHeader().hash()).isNotEqualTo(competing.rawHeader().hash());
        var window = LeiosVoteSigner.Window.at(Instant.EPOCH, params);
        var clock = new AtomicReference<>(window.opens().minusNanos(1));
        var path = dir.resolve("votes");
        try (var signer = LeiosVoteSigner.initialize(path, new byte[32], clock::get)) {
            assertThrows(IllegalStateException.class, () -> signer.vote(pool.poolId(), key, committee,
                    slot -> 6, window, original, txs, params));
            clock.set(window.closes().minusNanos(1));
            signer.vote(pool.poolId(), key, committee, slot -> 6, window, original, txs, params);
        }
        clock.set(window.opens());
        try (var signer = LeiosVoteSigner.reopen(path, new byte[32], clock::get)) {
            var error = assertThrows(IllegalStateException.class, () -> signer.vote(pool.poolId(), key, committee,
                    slot -> 6, window, competing, txs.reversed(), params));
            assertThat(error).hasMessageContaining("already reserved");
        }
    }

    @Test
    void signedAnnouncementCommitsToOrderedReferencesWithoutExecutingTheTransactions() throws Exception {
        var writer = isolatedDijkstraBuilder();
        var refs = EndorserCandidate.references(LeiosVoteFixture.transactions31396(), LeiosVoteFixture.enactedParameters());
        var result = writer.buildAnnouncingBlock(1, 1, new byte[32], refs, null);
        var raw = DijkstraBody.verify(result.blockCbor(), HexUtil.encodeHexString(result.blockHash()));
        var header = raw.rawHeader();
        assertThat(raw.txCount()).isZero();
        assertThat(header.leiosCertInBody()).contains(false);
        var commitment = header.ebReferencesAnnouncement().orElseThrow();
        assertThat(commitment.hash()).isEqualTo(refs.hash());
        assertThat(commitment.size()).isEqualTo(refs.span().length());
        var key = new Sum6KesSigner().deriveVerificationKey(keys.getKesSkey());
        var message = header.bodySpan().bytes();
        var verifier = CryptoExtConfiguration.INSTANCE.getKesVerifier();
        assertTrue(verifier.verify(header.bodySignature(), message, key, 0));
        message[message.length - 1] ^= 1;
        assertFalse(verifier.verify(header.bodySignature(), message, key, 0));
        writer.rollbackPendingNonceState();
    }

    @Test
    void isolatedDijkstraSignatureCoversTheFullHeaderAndRejectedStoreRollsBackNonce() {
        var signed = isolatedDijkstraBuilder();
        var result = signed.buildBlock(0, 0, null, List.of());
        var block = RawBlock.of(result.blockCbor(), Era.Dijkstra);
        var header = block.rawHeader();
        assertThat(header.highestSupportedMajorVersion()).hasValue(12);
        assertThat(header.selfReportedSoftwareTag()).hasValue(0);
        assertThat(header.leiosCertInBody()).contains(false);
        assertThat(header.ebReferencesAnnouncement()).isEmpty();
        assertThat(header.bodyHash()).isEqualTo(block.bodyHash());
        var verifier = CryptoExtConfiguration.INSTANCE.getKesVerifier();
        var key = new Sum6KesSigner().deriveVerificationKey(keys.getKesSkey());
        var message = header.bodySpan().bytes();
        assertTrue(verifier.verify(header.bodySignature(), message, key, 0));
        message[message.length - 2] ^= 1;
        assertFalse(verifier.verify(header.bodySignature(), message, key, 0));

        var state = new InMemoryChainState();
        assertThrows(IllegalArgumentException.class, () -> BlockProducerHelper.storeProducedBlock(state, signed, result));
        assertThat(state.getHeaderTip()).isNull();
        assertThat(state.getTip()).isNull();
        assertThat(signed.buildBlock(0, 0, null, List.of()).blockHash()).isEqualTo(result.blockHash());
        signed.rollbackPendingNonceState();
    }

    @Test
    void buildBlock_producesParseableBlock() {
        var result = builder.buildBlock(0, 0, null, List.of());
        builder.commitPendingNonceState();

        assertThat(result).isNotNull();
        assertThat(result.blockCbor()).isNotNull();
        assertThat(result.wrappedHeaderCbor()).isNotNull();
        assertThat(result.blockHash()).hasSize(32);
        assertEquals(0, result.blockNumber());
        assertEquals(0, result.slot());

        // Verify the block can be deserialized
        com.bloxbean.cardano.yaci.core.model.Block block =
                com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer.INSTANCE.deserialize(result.blockCbor());
        assertThat(block).isNotNull();
        assertThat(block.getTransactionBodies()).isEmpty();
    }

    @Test
    void buildBlock_carriesEveryTransactionAsSubmitted() {
        SignedBlockBuilder freshBuilder = createFreshBuilder();
        List<byte[]> txs = BlockTestUtil.transactionsInNonCanonicalEncodings();

        var result = freshBuilder.buildBlock(1, 10, new byte[32], txs);
        freshBuilder.commitPendingNonceState();

        BlockTestUtil.assertCarriesTransactionsAsSubmitted(result.blockCbor(), txs);
    }

    @Test
    void unsupportedProtocolStopsBeforeSigningOrNonceStaging() {
        var builder = createFreshBuilder(null, ProtocolVersionSupplier.fixed(12, 0));
        assertThrows(EraBoundary.UnsupportedEra.class, () -> builder.buildBlock(1, 77, new byte[32], List.of()));
        assertThrows(EraBoundary.UnsupportedEra.class, () -> builder.buildBlock(1, 77, new byte[32], List.of(), null));
    }

    @Test
    void upgradedProducerSignalsPv12WithoutChangingTheConwayEnvelope() {
        var producer = createFreshBuilder(null, ProtocolVersionSupplier.fixed(11, 2));
        producer.enableDijkstra();
        var result = producer.buildBlock(1, 77, new byte[32], List.of());
        var header = RawBlock.of(result.blockCbor(), Era.Conway).rawHeader();
        assertThat(header.protocolMajor()).isEqualTo(12);
        assertThat(header.protocolMinor()).isZero();
        assertThat(header.leiosCertInBody()).isEmpty();
        producer.rollbackPendingNonceState();
    }

    @Test
    void buildBlock_usesProtocolVersionSupplierForHeader() {
        AtomicLong requestedSlot = new AtomicLong(-1);
        SignedBlockBuilder freshBuilder = createFreshBuilder(null, slot -> {
            requestedSlot.set(slot);
            return new ProtocolVersion(11, 0);
        });

        var result = freshBuilder.buildBlock(1, 77, new byte[32], List.of());
        freshBuilder.commitPendingNonceState();

        assertThat(requestedSlot).hasValue(77);
        assertThat(BlockTestUtil.protocolVersionFromBlockCbor(result.blockCbor()))
                .isEqualTo(new ProtocolVersion(11, 0));
    }

    @Test
    void buildBlock_vrfProofIsValid() {
        byte[] epochNonce = nonceState.getEpochNonce();
        long slot = 42;

        var result = builder.buildBlock(1, slot, new byte[32], List.of());
        builder.commitPendingNonceState();

        // Parse the header to extract VRF proof — unwrap tag-24
        DataItem blockDI = CborSerializationUtil.deserializeOne(result.blockCbor());
        Array blockArray = (Array) blockDI;
        Array blockContent = BlockTestUtil.unwrapTag24BlockContent(blockArray);
        Array header = (Array) blockContent.getDataItems().get(0);
        Array headerBody = (Array) header.getDataItems().get(0);

        // Field 4: vrfVkey (32 bytes)
        byte[] vrfVkey = ((ByteString) headerBody.getDataItems().get(4)).getBytes();
        assertThat(vrfVkey).hasSize(32);

        // Field 5: vrfResult [output(64), proof(80)]
        Array vrfResult = (Array) headerBody.getDataItems().get(5);
        byte[] vrfOutput = ((ByteString) vrfResult.getDataItems().get(0)).getBytes();
        byte[] vrfProof = ((ByteString) vrfResult.getDataItems().get(1)).getBytes();
        assertThat(vrfOutput).hasSize(64);
        assertThat(vrfProof).hasSize(80);

        // Verify the VRF proof
        // Note: epochNonce was captured BEFORE buildBlock evolved it, and buildBlock uses it for VRF
        byte[] alpha = CardanoVrfInput.mkInputVrf(slot, epochNonce);
        VrfVerifier verifier = CryptoExtConfiguration.INSTANCE.getVrfVerifier();
        VrfResult verified = verifier.verify(vrfVkey, vrfProof, alpha);
        assertTrue(verified.isValid(), "VRF proof should verify");
        assertArrayEquals(vrfOutput, verified.getOutput(), "VRF output should match");
    }

    @Test
    void buildBlock_kesSignatureIsValid() {
        SignedBlockBuilder freshBuilder = createFreshBuilder();

        var result = freshBuilder.buildBlock(0, 0, null, List.of());
        freshBuilder.commitPendingNonceState();

        // Parse block to extract header — unwrap tag-24
        DataItem blockDI = CborSerializationUtil.deserializeOne(result.blockCbor());
        Array blockArray = (Array) blockDI;
        Array blockContent = BlockTestUtil.unwrapTag24BlockContent(blockArray);
        Array header = (Array) blockContent.getDataItems().get(0);

        // Header = [headerBody, kesSig]
        Array headerBody = (Array) header.getDataItems().get(0);
        byte[] kesSig = ((ByteString) header.getDataItems().get(1)).getBytes();
        assertThat(kesSig).hasSize(448);

        // KES signs raw CBOR of the header body
        byte[] headerBodyCbor = CborSerializationUtil.serialize(headerBody);

        // Get KES root vk from the KES skey
        Sum6KesSigner signer = new Sum6KesSigner();
        byte[] kesRootVk = signer.deriveVerificationKey(keys.getKesSkey());

        // Verify KES signature
        KesVerifier verifier = CryptoExtConfiguration.INSTANCE.getKesVerifier();
        int kesPeriod = 0; // slot 0 / slotsPerKESPeriod(129600) = 0, relative = 0 - opcert.kesPeriod
        int opcertKesPeriod = (int) keys.getOpCert().getKesPeriod();
        int relativePeriod = kesPeriod - opcertKesPeriod;

        boolean valid = verifier.verify(kesSig, headerBodyCbor, kesRootVk, relativePeriod);
        assertTrue(valid, "KES signature should verify");
    }

    @Test
    void buildBlock_opCertFieldsAreCorrect() {
        SignedBlockBuilder freshBuilder = createFreshBuilder();

        var result = freshBuilder.buildBlock(0, 0, null, List.of());
        freshBuilder.commitPendingNonceState();

        // Parse header body — unwrap tag-24
        DataItem blockDI = CborSerializationUtil.deserializeOne(result.blockCbor());
        Array blockArray = (Array) blockDI;
        Array blockContent = BlockTestUtil.unwrapTag24BlockContent(blockArray);
        Array header = (Array) blockContent.getDataItems().get(0);
        Array headerBody = (Array) header.getDataItems().get(0);

        // Field 3: issuerVkey = cold vkey from opcert
        byte[] issuerVkey = ((ByteString) headerBody.getDataItems().get(3)).getBytes();
        assertArrayEquals(keys.getOpCert().getColdVkey(), issuerVkey);

        // Field 8: operationalCert [kesVkey, counter, kesPeriod, coldSig]
        Array opCert = (Array) headerBody.getDataItems().get(8);
        byte[] kesVkey = ((ByteString) opCert.getDataItems().get(0)).getBytes();
        assertArrayEquals(keys.getOpCert().getKesVkey(), kesVkey);

        byte[] coldSig = ((ByteString) opCert.getDataItems().get(3)).getBytes();
        assertArrayEquals(keys.getOpCert().getColdSignature(), coldSig);
    }

    @Test
    void buildBlock_multipleBlocksEvolveNonce() {
        SignedBlockBuilder freshBuilder = createFreshBuilder();

        // Build genesis block
        var genesis = freshBuilder.buildBlock(0, 0, null, List.of());
        freshBuilder.commitPendingNonceState();
        assertThat(genesis.blockHash()).hasSize(32);

        // Build several more blocks
        byte[] prevHash = genesis.blockHash();
        for (int i = 1; i <= 5; i++) {
            var block = freshBuilder.buildBlock(i, i * 2L, prevHash, List.of());
            freshBuilder.commitPendingNonceState();
            assertThat(block.blockHash()).hasSize(32);
            assertThat(block.blockHash()).isNotEqualTo(prevHash);
            prevHash = block.blockHash();
        }
    }

    /**
     * Comprehensive end-to-end block verification test that simulates exactly what the
     * Haskell cardano-node does when validating a received block. Checks performed:
     *
     * 1. Build a signed block
     * 2. Re-serialize header body and verify bytes match (getSignableRepresentation)
     * 3. Verify KES signature against re-serialized header body bytes
     * 4. Verify VRF proof (reconstruct input, verify proof, check output)
     * 5. Verify OpCert cold key signature over KES hot vkey
     * 6. Verify two-level body hash
     * 7. Verify block hash = blake2b_256(serialized header array)
     */
    @Test
    void buildBlock_fullHaskellValidation() {
        // --- Setup: fresh builder with clean nonce state ---
        SignedBlockBuilder freshBuilder = createFreshBuilder();

        // Capture epoch nonce BEFORE buildBlock (buildBlock evolves it).
        // Use the genesis-derived nonce captured during setUp, since createFreshBuilder
        // produces a builder with the same initial nonce.
        byte[] epochNonce = genesisEpochNonce;

        long slot = 10;
        long blockNumber = 1;
        byte[] prevHash = new byte[32]; // zero-filled for first block after genesis

        // =====================================================================
        // STEP 1: Build a signed block
        // =====================================================================
        var result = freshBuilder.buildBlock(blockNumber, slot, prevHash, List.of());
        freshBuilder.commitPendingNonceState();
        assertNotNull(result, "Block build result should not be null");
        assertNotNull(result.blockCbor(), "Block CBOR should not be null");
        System.out.println("STEP 1 PASSED: Block built successfully");
        System.out.println("  blockNumber=" + result.blockNumber() + ", slot=" + result.slot());
        System.out.println("  blockHash=" + HexUtil.encodeHexString(result.blockHash()));
        System.out.println("  blockCbor length=" + result.blockCbor().length);

        // =====================================================================
        // STEP 2: Re-serialize header body (simulate Haskell getSignableRepresentation)
        // =====================================================================
        // Parse the block CBOR: [era, 24(h'[header, txBodies, txWitnesses, auxData, invalidTxs]')]
        DataItem blockDI = CborSerializationUtil.deserializeOne(result.blockCbor());
        Array blockArray = (Array) blockDI;
        Array blockContent = BlockTestUtil.unwrapTag24BlockContent(blockArray);
        // header = [headerBody, kesSig]
        Array header = (Array) blockContent.getDataItems().get(0);
        Array headerBody = (Array) header.getDataItems().get(0);
        byte[] kesSigFromBlock = ((ByteString) header.getDataItems().get(1)).getBytes();

        // Re-serialize the headerBody from the parsed CBOR object model
        byte[] reserializedHeaderBodyBytes = CborSerializationUtil.serialize(headerBody);

        // Now get the ORIGINAL header body bytes: serialize the header array, then extract
        // headerBody bytes from it. But since both come from the same CBOR object model after
        // parsing, the key test is whether CborSerializationUtil.serialize is deterministic.
        // The Haskell node does: parse block -> extract headerBody -> serialize headerBody -> verify KES.
        // If serialize(headerBody) != original bytes that were KES-signed, KES verification fails.
        // We test this by verifying KES against the re-serialized bytes in step 3.

        System.out.println("STEP 2: Re-serialized header body");
        System.out.println("  headerBody fields count=" + headerBody.getDataItems().size());
        System.out.println("  re-serialized headerBody length=" + reserializedHeaderBodyBytes.length);
        System.out.println("  re-serialized headerBody hash=" +
                HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(reserializedHeaderBodyBytes)));

        // Verify the header body has the expected 10 fields
        assertEquals(10, headerBody.getDataItems().size(),
                "Header body should have exactly 10 fields");
        System.out.println("STEP 2 PASSED: Header body has 10 fields, re-serialization successful");

        // =====================================================================
        // STEP 3: Verify KES signature against RE-SERIALIZED header body bytes
        //         (This is exactly what the Haskell node does)
        // =====================================================================
        // Get KES root verification key from the KES secret key
        Sum6KesSigner signer = new Sum6KesSigner();
        byte[] kesRootVk = signer.deriveVerificationKey(keys.getKesSkey());
        System.out.println("STEP 3: KES verification");
        System.out.println("  KES root vk=" + HexUtil.encodeHexString(kesRootVk));
        System.out.println("  KES sig length=" + kesSigFromBlock.length);

        // Compute the KES period (same logic as SignedBlockBuilder)
        int kesPeriod = (int) (slot / SLOTS_PER_KES_PERIOD);
        int opcertKesPeriod = (int) keys.getOpCert().getKesPeriod();
        int relativePeriod = kesPeriod - opcertKesPeriod;
        System.out.println("  kesPeriod=" + kesPeriod + ", opcertKesPeriod=" + opcertKesPeriod +
                ", relativePeriod=" + relativePeriod);

        // Verify KES signature using RE-SERIALIZED bytes (not original)
        // This is the critical test: if re-serialization produces different bytes,
        // this verification will FAIL just like on the Haskell node
        KesVerifier kesVerifier = CryptoExtConfiguration.INSTANCE.getKesVerifier();
        boolean kesValid = kesVerifier.verify(kesSigFromBlock, reserializedHeaderBodyBytes,
                kesRootVk, relativePeriod);

        if (!kesValid) {
            System.err.println("STEP 3 FAILED: KES signature verification failed!");
            System.err.println("  This means re-serialized header body bytes differ from original.");
            System.err.println("  re-serialized bytes hex=" +
                    HexUtil.encodeHexString(reserializedHeaderBodyBytes));
        }
        assertTrue(kesValid, "KES signature must verify against re-serialized header body bytes " +
                "(simulates Haskell getSignableRepresentation)");
        System.out.println("STEP 3 PASSED: KES signature verified against re-serialized header body");

        // =====================================================================
        // STEP 4: Verify VRF proof
        // =====================================================================
        System.out.println("STEP 4: VRF proof verification");

        // Extract vrfVkey from header body field 4
        byte[] vrfVkeyFromBlock = ((ByteString) headerBody.getDataItems().get(4)).getBytes();
        assertThat(vrfVkeyFromBlock).hasSize(32);
        System.out.println("  vrfVkey=" + HexUtil.encodeHexString(vrfVkeyFromBlock));

        // Extract vrfResult from header body field 5: [output(64), proof(80)]
        Array vrfResultArray = (Array) headerBody.getDataItems().get(5);
        byte[] vrfOutputFromBlock = ((ByteString) vrfResultArray.getDataItems().get(0)).getBytes();
        byte[] vrfProofFromBlock = ((ByteString) vrfResultArray.getDataItems().get(1)).getBytes();
        assertThat(vrfOutputFromBlock).hasSize(64);
        assertThat(vrfProofFromBlock).hasSize(80);
        System.out.println("  vrfOutput length=" + vrfOutputFromBlock.length);
        System.out.println("  vrfProof length=" + vrfProofFromBlock.length);

        // Reconstruct the VRF input: blake2b_256(slot_8bytes_BE || epochNonce)
        byte[] vrfAlpha = CardanoVrfInput.mkInputVrf(slot, epochNonce);
        System.out.println("  epochNonce=" + HexUtil.encodeHexString(epochNonce));
        System.out.println("  vrfAlpha (reconstructed)=" + HexUtil.encodeHexString(vrfAlpha));

        // Verify the VRF proof against the reconstructed input
        VrfVerifier vrfVerifier = CryptoExtConfiguration.INSTANCE.getVrfVerifier();
        VrfResult vrfVerified = vrfVerifier.verify(vrfVkeyFromBlock, vrfProofFromBlock, vrfAlpha);

        if (!vrfVerified.isValid()) {
            System.err.println("STEP 4 FAILED: VRF proof verification failed!");
            System.err.println("  vrfVkey=" + HexUtil.encodeHexString(vrfVkeyFromBlock));
            System.err.println("  vrfProof=" + HexUtil.encodeHexString(vrfProofFromBlock));
            System.err.println("  vrfAlpha=" + HexUtil.encodeHexString(vrfAlpha));
        }
        assertTrue(vrfVerified.isValid(), "VRF proof must verify against reconstructed input");

        // Check the VRF output matches
        if (!Arrays.equals(vrfOutputFromBlock, vrfVerified.getOutput())) {
            System.err.println("STEP 4 FAILED: VRF output mismatch!");
            System.err.println("  expected=" + HexUtil.encodeHexString(vrfOutputFromBlock));
            System.err.println("  actual=  " + HexUtil.encodeHexString(vrfVerified.getOutput()));
        }
        assertArrayEquals(vrfOutputFromBlock, vrfVerified.getOutput(),
                "VRF output from block must match verified output");
        System.out.println("STEP 4 PASSED: VRF proof verified, output matches");

        // =====================================================================
        // STEP 5: Verify OpCert cold key signature
        // =====================================================================
        System.out.println("STEP 5: OpCert cold key signature verification");

        // Extract OpCert from header body field 8: [kesVkey, counter, kesPeriod, coldSig]
        Array opCertArray = (Array) headerBody.getDataItems().get(8);
        byte[] opcertKesVkey = ((ByteString) opCertArray.getDataItems().get(0)).getBytes();
        long opcertCounter = ((UnsignedInteger) opCertArray.getDataItems().get(1)).getValue().longValueExact();
        long opcertPeriod = ((UnsignedInteger) opCertArray.getDataItems().get(2)).getValue().longValueExact();
        byte[] opcertColdSig = ((ByteString) opCertArray.getDataItems().get(3)).getBytes();

        // The issuer vkey (cold vkey) is field 3 of the header body
        byte[] issuerVkeyFromBlock = ((ByteString) headerBody.getDataItems().get(3)).getBytes();

        System.out.println("  opcertKesVkey=" + HexUtil.encodeHexString(opcertKesVkey));
        System.out.println("  opcertCounter=" + opcertCounter);
        System.out.println("  opcertPeriod=" + opcertPeriod);
        System.out.println("  coldVkey (issuer)=" + HexUtil.encodeHexString(issuerVkeyFromBlock));
        System.out.println("  coldSig length=" + opcertColdSig.length);

        // In Cardano, the cold key signs: kesVkey(32) || counter(8, big-endian) || kesPeriod(8, big-endian)
        byte[] signedData = new byte[32 + 8 + 8];
        System.arraycopy(opcertKesVkey, 0, signedData, 0, 32);
        for (int i = 7; i >= 0; i--) {
            signedData[32 + (7 - i)] = (byte) (opcertCounter >>> (i * 8));
        }
        for (int i = 7; i >= 0; i--) {
            signedData[40 + (7 - i)] = (byte) (opcertPeriod >>> (i * 8));
        }

        SigningProvider ed25519 = CryptoConfiguration.INSTANCE.getSigningProvider();
        boolean opCertValid = ed25519.verify(opcertColdSig, signedData, issuerVkeyFromBlock);

        if (!opCertValid) {
            System.err.println("STEP 5 FAILED: OpCert cold key signature verification failed!");
            System.err.println("  signedData=" + HexUtil.encodeHexString(signedData));
        }
        assertTrue(opCertValid, "OpCert cold key signature must verify over " +
                "kesVkey || counter || kesPeriod");

        // Also verify that the opcert KES vkey matches the KES root vk derived from skey
        assertArrayEquals(kesRootVk, opcertKesVkey,
                "OpCert KES vkey must match root vk derived from KES skey");
        System.out.println("STEP 5 PASSED: OpCert cold key signature verified, KES vkey matches");

        // =====================================================================
        // STEP 6: Verify body hash (two-level Alonzo/Conway segregated witness)
        // =====================================================================
        System.out.println("STEP 6: Body hash verification (two-level)");

        // Extract body components from the block as encoded, as Haskell hashes them
        RawBlock rawBlock = RawBlock.of(result.blockCbor());
        byte[] txBodiesBytes = rawBlock.transactionBodies().bytes();
        byte[] txWitnessesBytes = rawBlock.transactionWitnessSets().bytes();
        byte[] auxDataBytes = rawBlock.auxiliaryDataSet().bytes();
        byte[] invalidTxsBytes = rawBlock.invalidTransactions().orElseThrow().bytes();

        // Compute two-level hash:
        // 1. Hash each component individually
        byte[] h1 = Blake2bUtil.blake2bHash256(txBodiesBytes);
        byte[] h2 = Blake2bUtil.blake2bHash256(txWitnessesBytes);
        byte[] h3 = Blake2bUtil.blake2bHash256(auxDataBytes);
        byte[] h4 = Blake2bUtil.blake2bHash256(invalidTxsBytes);

        // 2. Concatenate the four 32-byte hashes
        byte[] combined = new byte[128];
        System.arraycopy(h1, 0, combined, 0, 32);
        System.arraycopy(h2, 0, combined, 32, 32);
        System.arraycopy(h3, 0, combined, 64, 32);
        System.arraycopy(h4, 0, combined, 96, 32);

        // 3. Hash the 128-byte concatenation
        byte[] computedBodyHash = Blake2bUtil.blake2bHash256(combined);

        // Extract declared body hash from header body field 7
        byte[] declaredBodyHash = ((ByteString) headerBody.getDataItems().get(7)).getBytes();

        System.out.println("  h1(txBodies)   =" + HexUtil.encodeHexString(h1));
        System.out.println("  h2(txWitnesses)=" + HexUtil.encodeHexString(h2));
        System.out.println("  h3(auxData)    =" + HexUtil.encodeHexString(h3));
        System.out.println("  h4(invalidTxs) =" + HexUtil.encodeHexString(h4));
        System.out.println("  computed bodyHash=" + HexUtil.encodeHexString(computedBodyHash));
        System.out.println("  declared bodyHash=" + HexUtil.encodeHexString(declaredBodyHash));

        if (!Arrays.equals(computedBodyHash, declaredBodyHash)) {
            System.err.println("STEP 6 FAILED: Body hash mismatch!");
            System.err.println("  computed=" + HexUtil.encodeHexString(computedBodyHash));
            System.err.println("  declared=" + HexUtil.encodeHexString(declaredBodyHash));
        }
        assertArrayEquals(computedBodyHash, declaredBodyHash,
                "Computed two-level body hash must match header's declared body hash");
        System.out.println("STEP 6 PASSED: Body hash verified (two-level)");

        // =====================================================================
        // STEP 7: Verify block hash = blake2b_256(serialized header array)
        // =====================================================================
        System.out.println("STEP 7: Block hash verification");

        // Serialize the header array: [headerBody, kesSig]
        byte[] headerArrayBytes = CborSerializationUtil.serialize(header);
        byte[] computedBlockHash = Blake2bUtil.blake2bHash256(headerArrayBytes);

        System.out.println("  serialized header array length=" + headerArrayBytes.length);
        System.out.println("  computed blockHash=" + HexUtil.encodeHexString(computedBlockHash));
        System.out.println("  declared blockHash=" + HexUtil.encodeHexString(result.blockHash()));

        if (!Arrays.equals(computedBlockHash, result.blockHash())) {
            System.err.println("STEP 7 FAILED: Block hash mismatch!");
            System.err.println("  computed=" + HexUtil.encodeHexString(computedBlockHash));
            System.err.println("  declared=" + HexUtil.encodeHexString(result.blockHash()));
        }
        assertArrayEquals(computedBlockHash, result.blockHash(),
                "Computed blake2b_256(header array) must match declared block hash");
        System.out.println("STEP 7 PASSED: Block hash verified");

        System.out.println("\n=== ALL 7 HASKELL VALIDATION STEPS PASSED ===");
    }

    @Test
    void buildBlock_nonceStatePersistence() {
        // Use an in-memory store
        byte[][] storeHolder = {null};
        NonceStateStore store = new NonceStateStore() {
            @Override
            public void storeEpochNonceState(byte[] serialized) {
                storeHolder[0] = serialized;
            }

            @Override
            public byte[] getEpochNonceState() {
                return storeHolder[0];
            }
        };

        SignedBlockBuilder freshBuilder = createFreshBuilder(store);

        // Build a block — should persist nonce state
        var result = freshBuilder.buildBlock(0, 0, null, List.of());
        freshBuilder.commitPendingNonceState();
        assertThat(storeHolder[0]).isNotNull();

        // Restore into new state and verify
        NonceStateSnapshot snapshot = NonceStateSnapshot.deserialize(storeHolder[0]);
        assertEquals(0, snapshot.blockNumber());
        assertEquals(0, snapshot.slot());
        assertArrayEquals(result.blockHash(), snapshot.blockHash());

        EpochNonceState restored = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        restored.restore(snapshot.nonceState());

        // After one block at slot 0, the nonce state should have evolved;
        // verify the restored state matches by comparing epoch and nonce
        assertEquals(0, restored.getCurrentEpoch());
        assertThat(restored.getEpochNonce()).isNotNull();
    }

    @Test
    void buildBlock_persistsEpochNonceCheckpointAtBoundary() {
        byte[][] latestHolder = {null};
        NonceStateSnapshot[] checkpointHolder = {null};
        int[] checkpointEpoch = {-1};
        NonceStateStore store = new NonceStateStore() {
            @Override
            public void storeEpochNonceState(byte[] serialized) {
                latestHolder[0] = serialized;
            }

            @Override
            public byte[] getEpochNonceState() {
                return latestHolder[0];
            }

            @Override
            public void storeEpochNonceCheckpoint(int epoch, NonceStateSnapshot snapshot) {
                checkpointEpoch[0] = epoch;
                checkpointHolder[0] = snapshot;
            }
        };

        SignedBlockBuilder freshBuilder = createFreshBuilder(store);
        var result = freshBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of());
        freshBuilder.commitPendingNonceState();

        assertEquals(1, checkpointEpoch[0]);
        assertThat(checkpointHolder[0]).isNotNull();
        assertEquals(1, checkpointHolder[0].blockNumber());
        assertEquals(EPOCH_LENGTH, checkpointHolder[0].slot());
        assertArrayEquals(result.blockHash(), checkpointHolder[0].blockHash());
    }

    @Test
    void buildBlock_withPrecomputedVrfPersistsPendingEpochNonceCheckpoint() {
        byte[][] latestHolder = {null};
        NonceStateSnapshot[] checkpointHolder = {null};
        int[] checkpointEpoch = {-1};
        NonceStateStore store = new NonceStateStore() {
            @Override
            public void storeEpochNonceState(byte[] serialized) {
                latestHolder[0] = serialized;
            }

            @Override
            public byte[] getEpochNonceState() {
                return latestHolder[0];
            }

            @Override
            public void storeEpochNonceCheckpoint(int epoch, NonceStateSnapshot snapshot) {
                checkpointEpoch[0] = epoch;
                checkpointHolder[0] = snapshot;
            }
        };

        EpochNonceState freshNonce = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        try {
            Path base = Paths.get("src/test/resources/devnet");
            byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
            freshNonce.initFromGenesis(genesisBytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        long slot = EPOCH_LENGTH + 5;
        freshNonce.advanceEpochIfNeeded(EPOCH_LENGTH);
        var vrfResult = new BlockSigner().computeVrf(keys.getVrfSkey(), slot, freshNonce.getEpochNonce());
        SignedBlockBuilder freshBuilder = new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS,
                freshNonce, store);

        var result = freshBuilder.buildBlock(1, slot, null, List.of(), vrfResult);
        freshBuilder.commitPendingNonceState();

        assertEquals(1, checkpointEpoch[0]);
        assertThat(checkpointHolder[0]).isNotNull();
        assertEquals(1, checkpointHolder[0].blockNumber());
        assertEquals(slot, checkpointHolder[0].slot());
        assertArrayEquals(result.blockHash(), checkpointHolder[0].blockHash());
    }

    @Test
    void buildBlock_boundaryCheckpointIsNotOverwrittenByNextSameEpochBlock() {
        byte[][] latestHolder = {null};
        NonceStateSnapshot[] checkpointHolder = {null};
        int[] checkpointWrites = {0};
        NonceStateStore store = new NonceStateStore() {
            @Override
            public void storeEpochNonceState(byte[] serialized) {
                latestHolder[0] = serialized;
            }

            @Override
            public byte[] getEpochNonceState() {
                return latestHolder[0];
            }

            @Override
            public void storeEpochNonceCheckpoint(int epoch, NonceStateSnapshot snapshot) {
                checkpointWrites[0]++;
                checkpointHolder[0] = snapshot;
            }
        };

        SignedBlockBuilder freshBuilder = createFreshBuilder(store);
        var boundary = freshBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of());
        freshBuilder.commitPendingNonceState();
        var next = freshBuilder.buildBlock(2, EPOCH_LENGTH + 1, boundary.blockHash(), List.of());
        freshBuilder.commitPendingNonceState();

        assertThat(next).isNotNull();
        assertEquals(1, checkpointWrites[0]);
        assertThat(checkpointHolder[0]).isNotNull();
        assertEquals(1, checkpointHolder[0].blockNumber());
        assertEquals(EPOCH_LENGTH, checkpointHolder[0].slot());
        assertArrayEquals(boundary.blockHash(), checkpointHolder[0].blockHash());
    }

    @Test
    void buildBlock_failureBeforePersistenceDoesNotAdvanceNonceState() {
        EpochNonceState freshNonce = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        try {
            Path base = Paths.get("src/test/resources/devnet");
            byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
            freshNonce.initFromGenesis(genesisBytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        byte[] before = freshNonce.serialize();
        SignedBlockBuilder badBuilder = new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, 0,
                freshNonce, null);

        assertThrows(IllegalStateException.class,
                () -> badBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of()));

        assertThat(freshNonce.serialize()).isEqualTo(before);
    }

    @Test
    void buildBlock_withPrecomputedVrfFailureDoesNotAdvanceNonceState() {
        EpochNonceState freshNonce = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        try {
            Path base = Paths.get("src/test/resources/devnet");
            byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
            freshNonce.initFromGenesis(genesisBytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        byte[] before = freshNonce.serialize();
        byte[] preview = freshNonce.previewEpochNonceForSlot(EPOCH_LENGTH);
        var vrfResult = new BlockSigner().computeVrf(keys.getVrfSkey(), EPOCH_LENGTH, preview);
        SignedBlockBuilder badBuilder = new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, 0,
                freshNonce, null);

        assertThrows(IllegalStateException.class,
                () -> badBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of(), vrfResult));

        assertThat(freshNonce.serialize()).isEqualTo(before);
    }

    @Test
    void buildBlockRejectsSecondBuildWhenPendingNonceCommitIsUnresolved() {
        SignedBlockBuilder freshBuilder = createFreshBuilder();

        var first = freshBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> freshBuilder.buildBlock(2, EPOCH_LENGTH + 1, first.blockHash(), List.of()));

        assertThat(error).hasMessage("Previous produced block nonce state has not been committed or rolled back");

        freshBuilder.rollbackPendingNonceState();
        var second = freshBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of());
        freshBuilder.commitPendingNonceState();

        assertThat(second).isNotNull();
    }

    @Test
    void commitPendingNonceState_usesTheBuiltValuesWhenTheCallerReusesItsBuffers() {
        byte[][] stored = new byte[2][];
        SignedBlockBuilder reusing = createFreshBuilder(snapshotStore(stored, 0));
        SignedBlockBuilder untouched = createFreshBuilder(snapshotStore(stored, 1));
        byte[] prevHash = new byte[32];
        Arrays.fill(prevHash, (byte) 7);

        untouched.buildBlock(1, 1, prevHash.clone(), List.of());
        untouched.commitPendingNonceState();

        byte[] buffer = prevHash.clone();
        var result = reusing.buildBlock(1, 1, buffer, List.of());
        Arrays.fill(buffer, (byte) 0);
        Arrays.fill(result.blockHash(), (byte) 0);
        reusing.commitPendingNonceState();

        assertThat(stored[0]).isNotNull().isEqualTo(stored[1]);
    }

    /** A store keeping the latest serialized nonce snapshot in {@code holder[index]}. */
    private static NonceStateStore snapshotStore(byte[][] holder, int index) {
        return new NonceStateStore() {
            @Override
            public void storeEpochNonceState(byte[] serialized) {
                holder[index] = serialized;
            }

            @Override
            public byte[] getEpochNonceState() {
                return holder[index];
            }
        };
    }

    @Test
    void storeProducedBlockStorageFailureRollsBackStagedNonceState() {
        EpochNonceState freshNonce = new EpochNonceState(EPOCH_LENGTH, SECURITY_PARAM, ACTIVE_SLOTS_COEFF);
        try {
            Path base = Paths.get("src/test/resources/devnet");
            byte[] genesisBytes = java.nio.file.Files.readAllBytes(base.resolve("shelley-genesis.json"));
            freshNonce.initFromGenesis(genesisBytes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        byte[] before = freshNonce.serialize();
        SignedBlockBuilder freshBuilder = new SignedBlockBuilder(keys, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS,
                freshNonce, null);
        var result = freshBuilder.buildBlock(1, EPOCH_LENGTH, null, List.of());

        assertThrows(IllegalStateException.class,
                () -> BlockProducerHelper.storeProducedBlock(new InMemoryChainState() {
                    @Override
                    public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {
                        throw new IllegalStateException("block store failed");
                    }
                }, freshBuilder, result));

        assertThat(freshNonce.serialize()).isEqualTo(before);
    }

}
