package org.yanoproject.runtime.blockproducer;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawBlockBody;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import org.junit.jupiter.api.Test;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.era.EraBoundary;
import org.yanoproject.runtime.sync.validation.DijkstraBody;
import org.yanoproject.runtime.sync.validation.LeiosVoteFixture;

import java.io.IOException;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class EndorserCandidateTest {
    @Test
    void commitToBlockOrderPreservingOriginalTransactionComponents() {
        var hex = HexFormat.of();
        var block = hex.parseHex("84bfffbffff6f5");
        for (var tx : List.of("83bfffbffff6", "84bfffbffff5f6", "84bfffbffff6f5"))
            assertThat(EndorserCandidate.blockTransaction(hex.parseHex(tx))).isEqualTo(block);
        assertThat(EndorserCandidate.blockTransaction(hex.parseHex("84a0a0f4d90103a0")))
                .isEqualTo(hex.parseHex("84a0a0d90103a0f4"));
    }

    @Test
    void reproduceAnnouncementInExecutionOrder() throws Exception {
        var expected = (MsgLeiosBlock) LeiosFetchStateBase.deserialize(read("musashi-w49/msg-leios-block-d0a14566"));
        var txs = LeiosVoteFixture.transactions31396();
        // The enacted epoch 30 byte limit differs from the original genesis limit.
        var release = W49Release.genesis();
        assertThat(release.getMaxEndorserBlockTxsSize()).isEqualTo(260_000);
        assertThat(txs.stream().mapToLong(tx -> tx.length).sum()).isEqualTo(307_036);
        assertThatThrownBy(() -> EndorserCandidate.references(txs, release)).hasMessageContaining("transaction byte");
        var params = limits(8734, 307036, 2_160_000_000L, 600_000_000_000L);
        var refs = EndorserCandidate.references(txs, LeiosVoteFixture.enactedParameters());
        assertThat(EndorserCandidate.references(txs, params).span().bytes()).isEqualTo(refs.span().bytes());
        assertThat(refs.span().bytes()).isEqualTo(expected.getEndorserBlock().getCbor());
        assertThat(refs.hash()).isEqualTo(RawBlock.of(read("musashi-w49/block-31395")).rawHeader()
                .ebReferencesAnnouncement().orElseThrow().hash());
        var shortRefs = limits(8733, 307036, 2_160_000_000L, 600_000_000_000L);
        assertThatThrownBy(() -> EndorserCandidate.references(txs, shortRefs)).hasMessageContaining("reference byte");
        var shortTxs = limits(8734, 307035, 2_160_000_000L, 600_000_000_000L);
        assertThatThrownBy(() -> EndorserCandidate.references(txs, shortTxs)).hasMessageContaining("transaction byte");
        assertThatThrownBy(() -> EndorserCandidate.references(List.of(txs.getFirst(), txs.getFirst()), params))
                .hasMessageContaining("Duplicate");
    }

    private static ProtocolParamUpdate limits(long refs, long txs, long memory, long steps) {
        return ProtocolParamUpdate.builder().maxEndorserBlockReferencesSize(refs).maxEndorserBlockTxsSize(txs)
                .maxEndorserBlockExMem(BigInteger.valueOf(memory)).maxEndorserBlockExSteps(BigInteger.valueOf(steps))
                .build();
    }

    @Test
    void checksTheWholeEndorserExecutionBudgetBeforeCommittingReferences() {
        var witness = "a105a18206008207820305";
        var hex = HexFormat.of();
        var parent = "83a4008001800200178183a200800180" + witness + "f6" + witness + "f6";
        var second = "83a3008001800201" + witness + "f6";
        var batch = List.of(hex.parseHex(parent), hex.parseHex(second));
        assertThatThrownBy(() -> EndorserCandidate.references(List.of(), limits(500, 500, 9, 15)))
                .hasMessageContaining("Empty endorser references");
        assertThat(EndorserCandidate.references(batch, limits(500, 500, 9, 15)).entries()).hasSize(2);
        for (var limit : List.of(limits(500, 500, 8, 15), limits(500, 500, 9, 14))) {
            assertThatThrownBy(() -> EndorserCandidate.references(batch, limit)).hasMessageContaining("execution unit");
        }
        assertThatThrownBy(() -> EndorserCandidate.references(batch, ProtocolParamUpdate.builder().build()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unsupportedProductionCannotSelectOrStoreHeaders() throws IOException {
        var builder = new DevnetBlockBuilder(12, 0);
        assertThatThrownBy(() -> builder.fitTransactions(1, List.of())).isInstanceOf(EraBoundary.UnsupportedEra.class);
        var state = new InMemoryChainState();
        byte[] raw = read("devnet-11.2.0/spend");
        var header = RawBlock.of(raw).rawHeader();
        var result = new DevnetBlockBuilder.BlockBuildResult(raw, new byte[0], header.hash(), 1, 1);
        assertThatThrownBy(() -> BlockProducerHelper.storeProducedBlock(state, builder, result))
                .hasMessageContaining("Unsupported produced block");
        assertThat(state.getHeaderTip()).isNull();
        assertThat(state.getTip()).isNull();
    }

    @Test
    void cclMustReproduceAcceptedHaskellSpendBeforeEnablingProduction() throws IOException {
        var raw = read("devnet-11.2.0/spend");
        var block = RawBlock.of(raw);
        var body = RawBlockBody.of(Era.Dijkstra, List.of(block.transaction(0).bytes()));
        assertThat(body.size()).isEqualTo(block.rawHeader().bodySize());
        assertThat(body.hash()).isEqualTo(block.bodyHash());
        assertThat(body.block(block.header().bytes())).isEqualTo(raw);
    }

    private static DevnetBlockBuilder isolatedWriter(BlockProductionLimits limits) {
        return new DevnetBlockBuilder() {
            @Override
            protected ProtocolVersion resolveProtocolVersion(long slot) {
                return new ProtocolVersion(12, 9);
            }

            @Override
            protected BlockProductionLimits resolveBlockProductionLimits(long slot) {
                return limits;
            }
        };
    }

    @Test
    void ordinaryWriterFitsUnifiedBytesAndWrapsTheExactHeader() throws IOException {
        var captured = RawBlock.of(read("devnet-11.2.0/spend"));
        var tx = captured.transaction(0).bytes();
        long size = captured.rawHeader().bodySize();
        var writer = isolatedWriter(new BlockProductionLimits(size, null, null));
        var selected = writer.fitTransactions(1, List.of(tx, tx));
        assertThat(selected).containsExactly(tx);
        var result = writer.buildBlock(1, 1, new byte[32], selected);
        var block = DijkstraBody.verify(result.blockCbor(), HexFormat.of().formatHex(result.blockHash()));
        assertThat(block.era()).isEqualTo(Era.Dijkstra);
        assertThat(block.transaction(0).bytes()).isEqualTo(tx);
        assertThat(block.rawHeader().bodySize()).isEqualTo(size);
        assertThat(block.rawHeader().bodyHash()).isEqualTo(captured.bodyHash());
        assertThat(block.rawHeader().hash()).isEqualTo(result.blockHash());
        var wrapper = (Array) CborSerializationUtil.deserializeOne(result.wrappedHeaderCbor());
        assertThat(((UnsignedInteger) wrapper.getDataItems().get(0)).getValue()).isEqualTo(BigInteger.valueOf(7));
        var header = (ByteString) wrapper.getDataItems().get(1);
        assertThat(header.getTag().getValue()).isEqualTo(24);
        assertThat(header.getBytes()).isEqualTo(block.header().bytes());
        var small = isolatedWriter(new BlockProductionLimits(size - 1, null, null));
        assertThatThrownBy(() -> small.fitTransactions(1, selected)).isInstanceOf(UnfitBlockTransactionException.class);
        assertThatThrownBy(() -> small.buildBlock(1, 1, null, selected)).hasMessageContaining("maxBlockSize");
    }

    @Test
    void executionBudgetSpansParentAndChildrenAtSelectionAndAssembly() {
        String witness = "a105a18206008207820305";
        var bytes = HexFormat.of().parseHex("83a4008001800200178183a200800180" + witness + "f6" + witness + "f6");
        var txs = List.of(bytes);
        var exact = isolatedWriter(new BlockProductionLimits(1024, BigInteger.valueOf(6), BigInteger.TEN));
        assertThat(exact.fitTransactions(1, txs)).containsExactly(bytes);
        assertThat(RawBlock.of(exact.buildBlock(1, 1, null, txs).blockCbor()).txCount()).isOne();
        for (var limits : List.of(new BlockProductionLimits(1024, BigInteger.valueOf(5), null),
                new BlockProductionLimits(1024, null, BigInteger.valueOf(9)))) {
            var small = isolatedWriter(limits);
            assertThatThrownBy(() -> small.fitTransactions(1, txs)).isInstanceOf(UnfitBlockTransactionException.class);
            assertThatThrownBy(() -> small.buildBlock(1, 1, null, txs)).hasMessageContaining("Block execution");
        }
    }

    private byte[] read(String name) throws IOException {
        try (var in = getClass().getResourceAsStream("/dijkstra/" + name + ".cbor")) {
            return in.readAllBytes();
        }
    }
}
