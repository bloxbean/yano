package org.yanoproject.app.api.tx;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.api.ChainQuery;
import org.yanoproject.api.LedgerQuery;
import org.yanoproject.api.TxGateway;
import org.yanoproject.api.chain.BlockTransactions;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.app.api.tx.dto.TxDto;
import org.yanoproject.app.api.tx.dto.TxStatusDto;
import org.yanoproject.app.archive.HistoryArchiveService;
import org.yanoproject.archive.api.ArchiveRecord;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TransactionResourceTest {
    @Test
    void dijkstraLookupWithoutLiveOutputsChecksTheArchiveAgainstTheSelectedBlock() throws Exception {
        byte[] bytes;
        try (var stream = getClass().getResourceAsStream("/dijkstra/devnet-11.2.0/spend.cbor")) {
            bytes = stream.readAllBytes();
        }
        var header = BlockSerializer.INSTANCE.deserialize(bytes).getHeader().getHeaderBody();
        String hash = "c302d1c921362818bdf846f6faea6ed55a54188836d0f696b12c210b6b08b8e1";
        var resource = new TransactionResource();
        resource.ledgerQuery = mock(LedgerQuery.class);
        resource.historyArchive = mock(HistoryArchiveService.class);
        resource.chainQuery = mock(ChainQuery.class);
        var state = mock(UtxoState.class);
        when(resource.ledgerQuery.getUtxoState()).thenReturn(state);
        when(state.isEnabled()).thenReturn(true);
        when(state.getOutputsByTxHash(hash)).thenReturn(List.of());
        when(resource.chainQuery.getBlockByNumber(header.getBlockNumber())).thenReturn(bytes);
        when(resource.chainQuery.getLocalTip()).thenReturn(
                new ChainTip(header.getSlot(), HexUtil.decodeHexString(header.getBlockHash()), header.getBlockNumber()));
        when(resource.chainQuery.getBlockEra(header.getBlockNumber())).thenReturn(Era.Conway);
        assertThat(resource.getTxInfo(hash).getStatus()).isEqualTo(404);
        verifyNoInteractions(resource.historyArchive);
        when(resource.chainQuery.getBlockEra(header.getBlockNumber())).thenReturn(Era.Dijkstra);
        when(resource.historyArchive.enabled()).thenReturn(true);
        for (String blockHash : List.of(header.getBlockHash(), "ff".repeat(32))) {
            var row = new ArchiveRecord("transactions", Map.of("block_number", header.getBlockNumber(),
                    "block_hash", HexUtil.decodeHexString(blockHash)));
            when(resource.historyArchive.findTransaction(HexUtil.decodeHexString(hash)))
                    .thenReturn(HistoryArchiveService.TransactionLookup.found(row));
            var response = resource.getTxInfo(hash);
            if (blockHash.equals(header.getBlockHash())) {
                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(((TxDto) response.getEntity()).hash()).isEqualTo(hash);
            } else {
                assertThat(response.getStatus()).isEqualTo(503);
            }
        }
    }

    @Test
    void reportsChildCoordinatesAndKeepsConwayResponseShape() {
        var resource = new TransactionResource();
        resource.ledgerQuery = mock(LedgerQuery.class);
        var child = TransactionBody.builder().txHash("01".repeat(32)).build();
        var parent = TransactionBody.builder().txHash("02".repeat(32)).fee(BigInteger.TEN)
                .subTransactions(List.of(SubTransaction.builder().body(child).build())).build();
        var header = BlockHeader.builder().headerBody(HeaderBody.builder().slot(10).blockNumber(5).build()).build();
        var block = Block.builder().header(header).era(Era.Dijkstra).transactionBodies(List.of(parent)).build();
        var effect = BlockTransactions.find(block, child.getTxHash()).orElseThrow();
        var dto = resource.toTxDto(child.getTxHash(), 5, block, effect);
        assertThat(dto.index()).isZero();
        assertThat(dto.dijkstra().parentIndex()).isZero();
        assertThat(dto.dijkstra().parentHash()).isEqualTo(parent.getTxHash());
        assertThat(dto.dijkstra().subIndex()).isZero();
        assertThat(dto.dijkstra().source()).isEqualTo("RB");
        assertThat(dto.fees()).isEqualTo("0");
        var conway = Block.builder().header(header).era(Era.Conway).transactionBodies(List.of(child)).build();
        var legacy = resource.toTxDto(child.getTxHash(), 5, conway,
                BlockTransactions.find(conway, child.getTxHash()).orElseThrow());
        assertThat(new ObjectMapper().valueToTree(legacy).has("dijkstra")).isFalse();
    }

    @Test
    void pendingStatusDoesNotQueryColdArchive() {
        String hash = "ab".repeat(32);
        TxGateway gateway = mock(TxGateway.class);
        HistoryArchiveService history = mock(HistoryArchiveService.class);
        when(gateway.isTransactionInMemPool(hash)).thenReturn(true);

        var resource = new TransactionResource();
        resource.txGateway = gateway;
        resource.historyArchive = history;

        var response = resource.getTxStatus(hash);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getEntity()).isInstanceOf(TxStatusDto.class);
        assertThat(((TxStatusDto) response.getEntity()).status()).isEqualTo("pending");
        verifyNoInteractions(history);
    }
}
