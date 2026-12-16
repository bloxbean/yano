package org.yanoproject.app.api.tx;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionInput;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.api.ChainQuery;
import org.yanoproject.api.LedgerQuery;
import org.yanoproject.api.TxGateway;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.app.api.ApiGroup;
import org.yanoproject.app.spi.RequiresCardano;
import org.yanoproject.app.api.tx.dto.TxAmountDto;
import org.yanoproject.app.api.tx.dto.TxDto;
import org.yanoproject.app.api.tx.dto.TxInputsOutputsDto;
import org.yanoproject.app.api.tx.dto.TxStatusDto;
import org.yanoproject.app.api.tx.dto.TxUtxoDto;
import org.yanoproject.app.archive.HistoryArchiveService;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.extensions.Extension;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Extension(name = ApiGroup.CORE, value = "")
@Path("txs")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RequiresCardano
public class TransactionResource {
    private static final Logger log = LoggerFactory.getLogger(TransactionResource.class);

    @Inject
    ChainQuery chainQuery;

    @Inject
    LedgerQuery ledgerQuery;

    @Inject
    TxGateway txGateway;

    @Inject
    HistoryArchiveService historyArchive;

    /**
     * Wallet-facing status: {@code in_block} (with confirmations), {@code pending}
     * (in this node's mempool), or {@code unknown}. Always 200 for a well-formed
     * hash so clients poll a single endpoint instead of interpreting 404s.
     */
    @GET
    @Path("/{txHash}/status")
    public Response getTxStatus(@PathParam("txHash") String txHash) {
        if (txHash == null || !txHash.matches("[0-9a-fA-F]{64}")) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Invalid transaction hash"))
                    .build();
        }
        String normalized = txHash.toLowerCase();

        // Pending transactions are the dominant polling case and cannot exist in
        // the immutable archive yet. Avoid an expensive cold locator fallback on
        // every poll while the transaction is waiting in this node's mempool.
        if (txGateway.isTransactionInMemPool(normalized)) {
            return Response.ok(TxStatusDto.pending(normalized)).build();
        }

        if (historyArchive.enabled()) {
            HistoryArchiveService.TransactionLookup lookup = historyArchive.findTransaction(
                    HexUtil.decodeHexString(normalized));
            if (lookup.state() == HistoryArchiveService.TransactionLookup.State.FOUND) {
                var row = lookup.row();
                long blockNumber = ((Number) row.value("block_number")).longValue();
                long slot = ((Number) row.value("slot")).longValue();
                long blockTime = ((Number) row.value("block_time")).longValue();
                String blockHash = HexUtil.encodeHexString((byte[]) row.value("block_hash"));
                var tip = chainQuery != null ? chainQuery.getLocalTip() : null;
                long confirmations = tip == null ? 0 : Math.max(0, tip.getBlockNumber() - blockNumber);
                return Response.ok(TxStatusDto.inBlock(normalized, blockNumber, blockHash,
                        slot, blockTime, confirmations)).build();
            }
            if (lookup.state() == HistoryArchiveService.TransactionLookup.State.UNAVAILABLE) {
                return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                        .entity(Map.of("tx_hash", normalized, "status", "incomplete",
                                "detail", lookup.detail()))
                        .build();
            }
            return Response.ok(TxStatusDto.unknown(normalized)).build();
        }

        UtxoState utxoState = ledgerQuery.getUtxoState();
        if (utxoState != null && utxoState.isEnabled()) {
            List<Utxo> outputs = utxoState.getOutputsByTxHash(normalized);
            if (!outputs.isEmpty()) {
                try {
                    long blockNumber = outputs.get(0).blockNumber();
                    var tip = chainQuery != null ? chainQuery.getLocalTip() : null;
                    // Depth-style, consistent with BlockResource: tip block = 0.
                    long confirmations = tip != null ? Math.max(0, tip.getBlockNumber() - blockNumber) : 0;
                    BlockHeaderRef header = resolveBlockHeader(blockNumber);
                    return Response.ok(TxStatusDto.inBlock(normalized, blockNumber, header.blockHash(),
                            header.slot(), ledgerQuery.slotToUnixTime(header.slot()), confirmations)).build();
                } catch (Exception e) {
                    log.warn("Failed to resolve block for tx status {}: {}", normalized, e.getMessage());
                    return Response.ok(TxStatusDto.inBlock(normalized, outputs.get(0).blockNumber(),
                            null, 0, 0, 0)).build();
                }
            }
        }
        return Response.ok(TxStatusDto.unknown(normalized)).build();
    }

    /** Loads a block header's slot and hash from local chain storage. */
    private BlockHeaderRef resolveBlockHeader(long blockNumber) {
        long slot = 0;
        String blockHash = null;
        byte[] blockCbor = chainQuery != null ? chainQuery.getBlockByNumber(blockNumber) : null;
        if (blockCbor != null) {
            Block block = BlockSerializer.INSTANCE.deserialize(blockCbor);
            if (block != null && block.getHeader() != null && block.getHeader().getHeaderBody() != null) {
                slot = block.getHeader().getHeaderBody().getSlot();
                blockHash = block.getHeader().getHeaderBody().getBlockHash();
            }
        }
        return new BlockHeaderRef(slot, blockHash);
    }

    private record BlockHeaderRef(long slot, String blockHash) {
    }

    @GET
    @Path("/{txHash}")
    public Response getTxInfo(@PathParam("txHash") String txHash) {
        UtxoState utxoState = ledgerQuery.getUtxoState();
        if (utxoState == null || !utxoState.isEnabled()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "UTXO state disabled"))
                    .build();
        }

        List<Utxo> outputs = utxoState.getOutputsByTxHash(txHash);
        if (outputs.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Transaction not found",
                            "status_code", 404,
                            "message", "The requested component has not been found."))
                    .build();
            }

            try {
                long blockNumber = outputs.get(0).blockNumber();
                byte[] blockCbor = chainQuery != null ? chainQuery.getBlockByNumber(blockNumber) : null;
                if (blockCbor == null) {
                    return Response.status(Response.Status.NOT_FOUND)
                            .entity(Map.of("error", "Block not found for transaction"))
                            .build();
                }

            Block block = StoredBlockUtil.decodeCompleteBlock(blockCbor, chainQuery::readCertifiedBlock);
            if (block == null || block.getTransactionBodies() == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "Block deserialization failed"))
                        .build();
            }

            // Find the tx in the block
            TransactionBody targetTx = null;
            int txIndex = 0;
            for (int i = 0; i < block.getTransactionBodies().size(); i++) {
                TransactionBody txBody = block.getTransactionBodies().get(i);
                if (txHash.equals(txBody.getTxHash())) {
                    targetTx = txBody;
                    txIndex = i;
                    break;
                }
            }

            if (targetTx == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "Transaction not found in block"))
                        .build();
            }

            // Compute output amounts
            List<TxAmountDto> outputAmounts = new ArrayList<>();
            java.math.BigInteger totalLovelace = java.math.BigInteger.ZERO;
            if (targetTx.getOutputs() != null) {
                for (var out : targetTx.getOutputs()) {
                    if (out.getAmounts() != null) {
                        for (var amt : out.getAmounts()) {
                            if ("lovelace".equals(amt.getUnit()) && amt.getQuantity() != null) {
                                totalLovelace = totalLovelace.add(amt.getQuantity());
                            }
                        }
                    }
                }
            }
            outputAmounts.add(new TxAmountDto("lovelace", totalLovelace.toString()));

            // Compute block time from genesis
            long slot = block.getHeader().getHeaderBody().getSlot();
            String blockHash = block.getHeader().getHeaderBody().getBlockHash();

            // Fee
            String fees = targetTx.getFee() != null ? targetTx.getFee().toString() : "0";

            // Validity interval
            String invalidBefore = targetTx.getValidityIntervalStart() > 0
                    ? String.valueOf(targetTx.getValidityIntervalStart()) : null;
            String invalidHereafter = targetTx.getTtl() > 0
                    ? String.valueOf(targetTx.getTtl()) : null;

            // UTXO count: inputs + outputs
            int inputCount = targetTx.getInputs() != null ? targetTx.getInputs().size() : 0;
            int outputCount = targetTx.getOutputs() != null ? targetTx.getOutputs().size() : 0;

            TxDto dto = new TxDto(
                    txHash,
                    blockHash,
                    blockNumber,
                    ledgerQuery.slotToUnixTime(slot),
                    slot,
                    txIndex,
                    outputAmounts,
                    fees,
                    0, // size — not tracked in deserialized block
                    invalidBefore,
                    invalidHereafter,
                    inputCount + outputCount,
                    true // valid_contract — if it's in a block, it passed validation
            );
            return Response.ok(dto).build();
        } catch (Exception e) {
            log.warn("Failed to build tx info for {}: {}", txHash, e.getMessage());
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Failed to retrieve transaction info"))
                    .build();
        }
    }

    @GET
    @Path("/{txHash}/utxos")
    public Response getTxUtxos(@PathParam("txHash") String txHash) {
        UtxoState utxoState = ledgerQuery.getUtxoState();
        if (utxoState == null || !utxoState.isEnabled()) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity(Map.of("error", "UTXO state disabled"))
                    .build();
        }

        // Get all outputs for this tx (both spent and unspent)
        List<Utxo> outputs = utxoState.getOutputsByTxHash(txHash);
        if (outputs.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Transaction not found"))
                    .build();
        }

        List<TxUtxoDto> outputDtos = outputs.stream().map(this::toTxUtxoDto).toList();

        // Resolve inputs: get blockNumber from first output, load block, find tx, extract inputs
        try {
            var inputDtos = resolveInputs(txHash, outputs.get(0).blockNumber(), utxoState);
            return Response.ok(new TxInputsOutputsDto(txHash, inputDtos, outputDtos)).build();
        } catch (StoredBlockUtil.IncompleteBlockException failure) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Incomplete certified block")).build();
        }
    }

    private List<TxUtxoDto> resolveInputs(String txHash, long blockNumber, UtxoState utxoState) {
        List<TxUtxoDto> inputDtos = new ArrayList<>();
        try {
            if (chainQuery == null) return inputDtos;

            byte[] blockCbor = chainQuery.getBlockByNumber(blockNumber);
            if (blockCbor == null) return inputDtos;

            Block block = StoredBlockUtil.decodeCompleteBlock(blockCbor, chainQuery::readCertifiedBlock);
            if (block == null || block.getTransactionBodies() == null) return inputDtos;

            // Find the transaction in the block
            TransactionBody targetTx = null;
            for (TransactionBody txBody : block.getTransactionBodies()) {
                if (txHash.equals(txBody.getTxHash())) {
                    targetTx = txBody;
                    break;
                }
            }
            if (targetTx == null || targetTx.getInputs() == null) return inputDtos;

            // Look up each input UTXO
            for (TransactionInput input : targetTx.getInputs()) {
                Outpoint outpoint = new Outpoint(input.getTransactionId(), input.getIndex());
                utxoState.getUtxoSpentOrUnspent(outpoint)
                        .ifPresent(utxo -> inputDtos.add(toTxUtxoDto(utxo)));
            }
        } catch (StoredBlockUtil.IncompleteBlockException failure) {
            throw failure;
        } catch (Exception e) {
            log.warn("Failed to resolve inputs for tx {}: {}", txHash, e.getMessage());
        }
        return inputDtos;
    }

    private TxUtxoDto toTxUtxoDto(Utxo utxo) {
        List<TxAmountDto> amounts = new ArrayList<>();
        amounts.add(new TxAmountDto("lovelace", utxo.lovelace().toString()));
        if (utxo.assets() != null) {
            for (AssetAmount a : utxo.assets()) {
                String unit = a.policyId() + a.assetName();
                amounts.add(new TxAmountDto(unit, a.quantity().toString()));
            }
        }
        String inlineHex = utxo.inlineDatum() != null ? HexUtil.encodeHexString(utxo.inlineDatum()) : null;
        return new TxUtxoDto(
                utxo.outpoint().txHash(),
                utxo.outpoint().index(),
                utxo.address(),
                amounts,
                utxo.datumHash(),
                inlineHex,
                utxo.referenceScriptHash()
        );
    }
}
