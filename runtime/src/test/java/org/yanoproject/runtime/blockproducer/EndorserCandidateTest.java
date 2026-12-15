package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawBlockBody;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.runtime.era.EraBoundary;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class EndorserCandidateTest {
    @Test
    void reproduceAnnouncementInExecutionOrder() throws IOException {
        var expected = (MsgLeiosBlock) LeiosFetchStateBase.deserialize(read("musashi-w49/msg-leios-block-d0a14566"));
        var txs = ((MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(
                read("musashi-w49/msg-leios-block-txs-d0a14566"))).getTransactions();
        var params = ProtocolParamUpdate.builder().maxEndorserBlockReferencesSize(8734L)
                .maxEndorserBlockTxsSize(307036L).build();
        var refs = EndorserCandidate.references(txs, params);
        assertThat(refs.span().bytes()).isEqualTo(expected.getEndorserBlock().getCbor());
        assertThat(refs.hash()).isEqualTo(RawBlock.of(read("musashi-w49/block-31395")).rawHeader()
                .ebReferencesAnnouncement().orElseThrow().hash());
        var shortRefs = ProtocolParamUpdate.builder().maxEndorserBlockReferencesSize(8733L).maxEndorserBlockTxsSize(307036L).build();
        assertThatThrownBy(() -> EndorserCandidate.references(txs, shortRefs)).hasMessageContaining("reference byte");
        var shortTxs = ProtocolParamUpdate.builder().maxEndorserBlockReferencesSize(8734L).maxEndorserBlockTxsSize(307035L).build();
        assertThatThrownBy(() -> EndorserCandidate.references(txs, shortTxs)).hasMessageContaining("transaction byte");
        assertThatThrownBy(() -> EndorserCandidate.references(List.of(txs.getFirst(), txs.getFirst()), params))
                .hasMessageContaining("Duplicate");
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
    @EnabledIfSystemProperty(named = "yano.qualifyDijkstraWriter", matches = "true")
    void cclMustReproduceAcceptedHaskellSpendBeforeEnablingProduction() throws IOException {
        var raw = read("devnet-11.2.0/spend");
        var block = RawBlock.of(raw);
        var body = RawBlockBody.of(Era.Dijkstra, List.of(block.transaction(0).bytes()));
        assertThat(body.size()).isEqualTo(block.rawHeader().bodySize());
        assertThat(body.hash()).isEqualTo(block.bodyHash());
        assertThat(body.block(block.header().bytes())).isEqualTo(raw);
    }

    private byte[] read(String name) throws IOException {
        try (var in = getClass().getResourceAsStream("/dijkstra/" + name + ".cbor")) {
            return in.readAllBytes();
        }
    }
}
