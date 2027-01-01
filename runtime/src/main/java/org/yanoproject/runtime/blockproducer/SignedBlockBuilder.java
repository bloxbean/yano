package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.*;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.BlockProducerKeys;
import com.bloxbean.cardano.client.crypto.kes.OpCert;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawBlockBody;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import org.yanoproject.runtime.sync.validation.LeiosCommittee;
import org.yanoproject.runtime.era.EraBoundary;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongToIntFunction;

/**
 * Block builder that produces signed blocks
 * with real VRF proofs, KES signatures, and operational certificates.
 * <p>
 * Extends {@link DevnetBlockBuilder} to reuse its block body (each transaction as submitted) and block assembly.
 * When key files are not configured, the system falls back to the parent class
 * which uses dummy zero-filled crypto material.
 */
@Slf4j
public class SignedBlockBuilder extends DevnetBlockBuilder {

    private final BlockProducerKeys keys;
    private final BlockSigner blockSigner;
    private final EpochNonceState epochNonceState;
    private final NonceStateStore nonceStore; // nullable

    private final long slotsPerKESPeriod;
    private final long maxKESEvolutions;
    private PendingNonceCommit pendingNonceCommit;
    private boolean dijkstraEnabled;

    void enableDijkstra() {
        dijkstraEnabled = true;
    }

    @Override
    protected ProtocolVersion resolveProtocolVersion(long slot) {
        if (!dijkstraEnabled) return super.resolveProtocolVersion(slot);
        var version = protocolVersionSupplier.getProtocolVersion(slot);
        if (version.major() != 12) EraBoundary.requireSupportedProtocol(version.major());
        return version;
    }

    // Derived from keys
    private final byte[] issuerVkey;   // 32 bytes — cold verification key from opcert
    private final byte[] vrfVkey;      // 32 bytes — last 32 bytes of VRF skey

    /**
     * @param keys               loaded VRF, KES, and OpCert keys
     * @param slotsPerKESPeriod  from shelley-genesis.json
     * @param maxKESEvolutions   from shelley-genesis.json
     * @param epochNonceState    initialized nonce state
     * @param nonceStore         optional persistence (null for in-memory only)
     */
    public SignedBlockBuilder(BlockProducerKeys keys, long slotsPerKESPeriod, long maxKESEvolutions,
                              EpochNonceState epochNonceState, NonceStateStore nonceStore) {
        this(keys, slotsPerKESPeriod, maxKESEvolutions, epochNonceState, nonceStore,
                ProtocolVersionSupplier.fixed(10, 2));
    }

    public SignedBlockBuilder(BlockProducerKeys keys, long slotsPerKESPeriod, long maxKESEvolutions,
                              EpochNonceState epochNonceState, NonceStateStore nonceStore,
                              long protocolMajor, long protocolMinor) {
        this(keys, slotsPerKESPeriod, maxKESEvolutions, epochNonceState, nonceStore,
                ProtocolVersionSupplier.fixed(protocolMajor, protocolMinor));
    }

    public SignedBlockBuilder(BlockProducerKeys keys, long slotsPerKESPeriod, long maxKESEvolutions,
                              EpochNonceState epochNonceState, NonceStateStore nonceStore,
                              ProtocolVersionSupplier protocolVersionSupplier) {
        this(keys, slotsPerKESPeriod, maxKESEvolutions, epochNonceState, nonceStore,
                protocolVersionSupplier, BlockBodySizeLimitSupplier.unbounded());
    }

    public SignedBlockBuilder(BlockProducerKeys keys, long slotsPerKESPeriod, long maxKESEvolutions,
                              EpochNonceState epochNonceState, NonceStateStore nonceStore,
                              ProtocolVersionSupplier protocolVersionSupplier,
                              BlockBodySizeLimitSupplier blockBodySizeLimitSupplier) {
        super(protocolVersionSupplier, blockBodySizeLimitSupplier);
        this.keys = keys;
        this.blockSigner = new BlockSigner();
        this.epochNonceState = epochNonceState;
        this.nonceStore = nonceStore;
        this.slotsPerKESPeriod = slotsPerKESPeriod;
        this.maxKESEvolutions = maxKESEvolutions;

        // Derive keys
        this.issuerVkey = keys.getOpCert().getColdVkey();
        this.vrfVkey = Arrays.copyOfRange(keys.getVrfSkey(), 32, 64);

        log.info("SignedBlockBuilder initialized: issuerVkey={}, vrfVkey={}, slotsPerKESPeriod={}, maxKESEvolutions={}",
                HexUtil.encodeHexString(issuerVkey), HexUtil.encodeHexString(vrfVkey),
                slotsPerKESPeriod, maxKESEvolutions);
    }

    @Override
    public BlockBuildResult buildBlock(long blockNumber, long slot, byte[] prevHash,
                                       List<byte[]> transactions) {
        ensureNoPendingNonceCommit();
        var version = resolveProtocolVersion(slot);
        return buildBlockInternal(blockNumber, slot, prevHash, transactions, previewVrf(slot), version);
    }

    BlockSigner.VrfSignResult electedVrf(long slot, BigDecimal coefficient, BigDecimal stake) {
        if (stake.signum() <= 0) return null;
        var nonce = epochNonceState.previewEpochNonceForSlot(slot);
        if (nonce == null) throw new IllegalStateException("Epoch nonce not available for slot " + slot);
        return new SlotLeaderCheck(keys.getVrfSkey(), coefficient, blockSigner).checkAndProve(slot, nonce, stake);
    }

    private BlockSigner.VrfSignResult previewVrf(long slot) {
        byte[] epochNonce = epochNonceState.previewEpochNonceForSlot(slot);
        if (epochNonce == null) {
            throw new IllegalStateException("Epoch nonce not available for slot " + slot);
        }
        return blockSigner.computeVrf(keys.getVrfSkey(), slot, epochNonce);
    }

    /**
     * Build a block using a pre-computed VRF result (from SlotLeaderCheck).
     * Avoids redundant VRF computation when the leader check already proved the slot.
     *
     * @param blockNumber     the block number
     * @param slot            the slot number
     * @param prevHash        previous block hash (null for genesis)
     * @param transactions    list of complete transaction CBOR bytes
     * @param precomputedVrf  VRF result from SlotLeaderCheck.checkAndProve()
     * @return BlockBuildResult
     */
    public BlockBuildResult buildBlock(long blockNumber, long slot, byte[] prevHash,
                                       List<byte[]> transactions,
                                       BlockSigner.VrfSignResult precomputedVrf) {
        ensureNoPendingNonceCommit();
        return buildBlockInternal(blockNumber, slot, prevHash, transactions, precomputedVrf, resolveProtocolVersion(slot));
    }

    private BlockBuildResult buildBlockInternal(long blockNumber, long slot, byte[] prevHash,
                                                 List<byte[]> transactions,
                                                 BlockSigner.VrfSignResult vrfResult, ProtocolVersion protocolVersion) {
        // 1. Compute block body
        RawBlockBody body = computeBlockBody(protocolVersion, transactions);
        if (body.era() == Era.Dijkstra) {
            enforceBlockLimits(slot, body, transactions);
        } else {
            enforceBlockBodySize(slot, body.size());
        }

        return signBlock(blockNumber, slot, prevHash, body, transactions == null ? 0 : transactions.size(),
                false, null, vrfResult, protocolVersion);
    }

    /** Commit to ordered endorser references in the KES-signed header. The EB executes only on certification. */
    BlockBuildResult buildAnnouncingBlock(long number, long slot, byte[] parent, RawEbReferences references,
                                          BlockSigner.VrfSignResult proof) {
        ensureNoPendingNonceCommit();
        var version = resolveProtocolVersion(slot);
        if (version.major() != 12 || parent == null || number <= 0 || references == null)
            throw new IllegalArgumentException("Expected Dijkstra successor and endorser references");
        var body = computeBlockBody(version, List.of());
        enforceBlockLimits(slot, body, List.of());
        return signBlock(number, slot, parent, body, 0, false, references, proof != null ? proof : previewVrf(slot), version);
    }

    /** Dijkstra certifiers carry the aggregate alone. The parent determines the point, height and vote message. */
    public BlockBuildResult buildCertifyingBlock(RawBlock parent, long slot, LeiosCommittee committee,
                                                  List<LeiosCommittee.Vote> votes, ProtocolParamUpdate params,
                                                  long slotMs, LongToIntFunction epochAt) {
        return buildCertifyingBlock(parent, slot, committee, votes, params, slotMs, epochAt, null);
    }

    BlockBuildResult buildCertifyingBlock(RawBlock parent, long slot, LeiosCommittee committee,
                                           List<LeiosCommittee.Vote> votes, ProtocolParamUpdate params,
                                           long slotMs, LongToIntFunction epochAt, BlockSigner.VrfSignResult proof) {
        ensureNoPendingNonceCommit();
        var version = resolveProtocolVersion(slot);
        if (version.major() != 12) throw new IllegalStateException("A certifier requires Dijkstra");
        var certificate = committee.certify(parent, slot, votes, params, slotMs, epochAt);
        var body = RawBlockBody.dijkstra(List.of(), certificate, null);
        enforceBlockBodySize(slot, body.size());
        var header = parent.rawHeader();
        return signBlock(Math.addExact(header.blockNumber(), 1), slot, header.hash(), body, 0,
                true, null, proof != null ? proof : previewVrf(slot), version);
    }

    private BlockBuildResult signBlock(long blockNumber, long slot, byte[] prevHash, RawBlockBody body,
                                        int txCount, boolean certifies, RawEbReferences announcement,
                                        BlockSigner.VrfSignResult vrfResult,
                                        ProtocolVersion protocolVersion) {
        // 2. Build header body CBOR array
        Array headerBody = buildSignedHeaderBody(blockNumber, slot, prevHash,
                body.size(), body.hash(), vrfResult, protocolVersion, certifies, announcement);

        // 3. Serialize header body for KES signing
        byte[] headerBodyCborBytes = CborSerializationUtil.serialize(headerBody);

        // 4. Compute KES period and sign
        int kesPeriod = (int) (slot / slotsPerKESPeriod);
        int opcertKesPeriod = (int) keys.getOpCert().getKesPeriod();
        int relativePeriod = kesPeriod - opcertKesPeriod;
        if (relativePeriod < 0 || relativePeriod >= maxKESEvolutions) {
            throw new IllegalStateException(
                    "KES period out of range: current=" + kesPeriod + ", opcert=" + opcertKesPeriod
                            + ", relative=" + relativePeriod + ", max=" + maxKESEvolutions);
        }

        byte[] kesSig = blockSigner.signHeaderBody(keys.getKesSkey(), headerBodyCborBytes,
                kesPeriod, opcertKesPeriod);

        // 5. Assemble header: [headerBody, kesSig]
        Array headerArray = new Array();
        headerArray.add(headerBody);
        headerArray.add(new ByteString(kesSig));

        // 6. Compute block hash, assemble full block and wrapped header
        BlockBuildResult result = assembleBlock(headerArray, body, blockNumber, slot, txCount);

        // 7. Stage the nonce evolution. The producer commits it after the block is stored, inside the write section
        // that orders it with synced blocks and rollbacks; a block discarded before that leaves the state untouched.
        pendingNonceCommit = new PendingNonceCommit(slot, blockNumber, result.blockHash(), prevHash,
                vrfResult.output());

        return result;
    }

    /**
     * Evolve the nonce state with the most recent successful build. This must be called only after the produced
     * block has been durably stored in ChainState, in the same canonical write section.
     * <p>
     * Not retryable: the state evolves before the durable writes, so after a failed write the pending record stays,
     * every later build refuses, and a restart repairs the nonce state from the stored chain. Calling it again would
     * evolve the state twice.
     */
    public void commitPendingNonceState() {
        PendingNonceCommit pending = pendingNonceCommit;
        if (pending == null) {
            return;
        }
        int epochBefore = epochNonceState.getCurrentEpoch();
        epochNonceState.advanceEpochIfNeeded(pending.slot());
        boolean epochTransition = epochNonceState.getCurrentEpoch() > epochBefore;
        epochNonceState.onBlockProduced(pending.slot(), pending.prevHash(), pending.vrfOutput());
        boolean pendingBoundary = epochNonceState.consumeEpochTransitionPending();

        // The rollback checkpoint of a forged block, as NonceEvolutionListener saves one for a synced block: a
        // rollback to this block restores the state after it.
        byte[] serialized = epochNonceState.serialize();
        epochNonceState.saveCheckpoint(pending.slot(), serialized);
        if (nonceStore != null) {
            NonceStateSnapshot snapshot = new NonceStateSnapshot(
                    pending.slot(), pending.blockNumber(), pending.blockHash(), serialized);
            nonceStore.storeLatestNonceSnapshot(snapshot);
            nonceStore.storeEpochNonce(epochNonceState.getCurrentEpoch(), epochNonceState.getEpochNonce());
            if (epochTransition || pendingBoundary) {
                nonceStore.storeEpochNonceCheckpoint(epochNonceState.getCurrentEpoch(), snapshot);
            }
        }
        pendingNonceCommit = null;
    }

    /**
     * Forget the nonce evolution staged by the most recent successful build. Producers call this when the block is
     * discarded or ChainState storage fails.
     */
    public void rollbackPendingNonceState() {
        pendingNonceCommit = null;
    }

    private void ensureNoPendingNonceCommit() {
        if (pendingNonceCommit != null) {
            throw new IllegalStateException("Previous produced block nonce state has not been committed or rolled back");
        }
    }

    private record PendingNonceCommit(long slot, long blockNumber, byte[] blockHash, byte[] prevHash,
                                      byte[] vrfOutput) {
        // Copies: a caller may reuse its buffers before the commit, which must use the values the block was built with
        PendingNonceCommit {
            blockHash = blockHash.clone();
            prevHash = prevHash != null ? prevHash.clone() : null;
            vrfOutput = vrfOutput.clone();
        }
    }

    /**
     * Get the hex-encoded issuer verification key (cold vkey from opcert).
     */
    public String getIssuerVkeyHex() {
        return HexUtil.encodeHexString(issuerVkey);
    }

    /**
     * Get the pool id/hash derived from the issuer cold verification key.
     */
    public String getIssuerPoolHashHex() {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(issuerVkey));
    }

    boolean isIssuer(byte[] vkey) {
        return Arrays.equals(issuerVkey, vkey);
    }

    void requireRegisteredVrf(String expectedHash) {
        if (!HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(vrfVkey)).equalsIgnoreCase(expectedHash)) {
            throw new IllegalStateException("VRF key does not match the registration for pool " + getIssuerPoolHashHex());
        }
    }

    /**
     * Get the shared BlockSigner instance (for reuse in SlotLeaderCheck).
     */
    public BlockSigner getBlockSigner() {
        return blockSigner;
    }

    /**
     * Build the signed header body in the selected era.
     */
    private Array buildSignedHeaderBody(long blockNumber, long slot, byte[] prevHash,
                                         long bodySize, byte[] bodyHash,
                                         BlockSigner.VrfSignResult vrfResult, ProtocolVersion protocolVersion,
                                         boolean certifies, RawEbReferences announcement) {
        OpCert opCert = keys.getOpCert();
        Array headerBody = new Array();

        // 0: blockNumber
        headerBody.add(new UnsignedInteger(blockNumber));
        // 1: slot
        headerBody.add(new UnsignedInteger(slot));
        // 2: prevHash
        if (prevHash == null) {
            headerBody.add(SimpleValue.NULL);
        } else {
            headerBody.add(new ByteString(prevHash));
        }
        // 3: issuerVkey (32 bytes)
        headerBody.add(new ByteString(issuerVkey));
        // 4: vrfVkey (32 bytes)
        headerBody.add(new ByteString(vrfVkey));
        // 5: vrfResult [output(64), proof(80)]
        Array vrfArray = new Array();
        vrfArray.add(new ByteString(vrfResult.output())); // 64 bytes
        vrfArray.add(new ByteString(vrfResult.proof()));   // 80 bytes
        headerBody.add(vrfArray);
        // 6: bodySize
        headerBody.add(new UnsignedInteger(bodySize));
        // 7: bodyHash
        headerBody.add(new ByteString(bodyHash));
        // 8: operationalCert [kesVkey(32), counter, kesPeriod, coldSignature(64)]
        Array opCertArray = new Array();
        opCertArray.add(new ByteString(opCert.getKesVkey()));
        opCertArray.add(new UnsignedInteger(opCert.getCounter()));
        opCertArray.add(new UnsignedInteger(opCert.getKesPeriod()));
        opCertArray.add(new ByteString(opCert.getColdSignature()));
        headerBody.add(opCertArray);
        appendHeaderTail(headerBody, protocolVersion, certifies, announcement, dijkstraEnabled);
        return headerBody;
    }
}
