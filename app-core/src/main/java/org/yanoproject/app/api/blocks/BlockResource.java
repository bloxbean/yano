package org.yanoproject.app.api.blocks;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.extensions.Extension;
import org.yanoproject.api.ChainQuery;
import org.yanoproject.api.LedgerQuery;
import org.yanoproject.api.NodeLifecycle;
import org.yanoproject.api.chain.BlockTransactions;
import org.yanoproject.api.util.StoredBlockUtil;
import org.yanoproject.app.api.ApiGroup;
import org.yanoproject.app.api.EpochUtil;
import org.yanoproject.app.api.blocks.dto.BlockDto;
import org.yanoproject.app.api.tx.TransactionAmounts;
import org.yanoproject.app.spi.RequiresCardano;

import java.math.BigInteger;
import java.util.Map;

@Extension(name = ApiGroup.CORE, value = "")
@Path("blocks")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RequiresCardano
public class BlockResource {

    @Inject
    ChainQuery chainQuery;

    @Inject
    LedgerQuery ledgerQuery;

    @Inject
    NodeLifecycle nodeLifecycle;

    @GET
    @Path("/{hashOrNumber}")
    public Response getBlock(@PathParam("hashOrNumber") String hashOrNumber) {
        if (chainQuery == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Chain state not available"))
                    .build();
        }

        byte[] blockCbor = null;
        try {
            // Detect if parameter is a block number (all digits) or a hash (hex)
            if (hashOrNumber.matches("\\d+")) {
                long blockNumber = Long.parseLong(hashOrNumber);
                blockCbor = chainQuery.getBlockByNumber(blockNumber);
            } else {
                blockCbor = chainQuery.getBlock(HexUtil.decodeHexString(hashOrNumber));
            }
        } catch (Exception e) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Block not found"))
                    .build();
        }

        if (blockCbor == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Block not found",
                            "status_code", 404,
                            "message", "The requested component has not been found."))
                    .build();
        }

        try {
            Block block = StoredBlockUtil.decodeCompleteBlock(blockCbor, chainQuery::readCertifiedBlock);
            ChainTip tip = chainQuery.getLocalTip();
            int confirmations = 0;
            if (tip != null) {
                confirmations = (int) (tip.getBlockNumber() - block.getHeader().getHeaderBody().getBlockNumber());
            }
            BlockDto dto = toBlockDto(block, confirmations);
            return Response.ok(dto).build();
        } catch (Exception e) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Failed to deserialize block: " + e.getMessage()))
                    .build();
        }
    }

    @GET
    @Path("/latest")
    public Response getLatestBlock() {
        if (chainQuery == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Chain state not available"))
                    .build();
        }

        ChainTip tip = chainQuery.getLocalTip();
        if (tip == null || tip.getBlockHash() == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "No blocks found"))
                    .build();
        }

        byte[] blockCbor = chainQuery.getBlock(tip.getBlockHash());
        if (blockCbor == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .entity(Map.of("error", "Block body not found"))
                    .build();
        }

        try {
            Block block = StoredBlockUtil.decodeCompleteBlock(blockCbor, chainQuery::readCertifiedBlock);
            BlockDto dto = toBlockDto(block, 0);
            return Response.ok(dto).build();
        } catch (Exception e) {
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", "Failed to deserialize block: " + e.getMessage()))
                    .build();
        }
    }

    private BlockDto toBlockDto(Block block, int confirmations) {
        HeaderBody hb = block.getHeader().getHeaderBody();
        long slot = hb.getSlot();
        int epoch = EpochUtil.slotToEpoch(slot, nodeLifecycle.getConfig());
        int epochSlot = EpochUtil.slotToEpochSlot(slot, nodeLifecycle.getConfig());

        var effects = BlockTransactions.effects(block, block.getEra());
        int txCount = effects.size();
        BigInteger totalFees = BigInteger.ZERO;
        BigInteger totalOutput = BigInteger.ZERO;
        for (var effect : effects) {
            var amounts = TransactionAmounts.of(block.getEra(), effect);
            totalFees = totalFees.add(amounts.fee());
            totalOutput = totalOutput.add(amounts.outputLovelace());
        }

        int eraNum = block.getEra() != null ? block.getEra().getValue() : 0;

        return new BlockDto(
                ledgerQuery.slotToUnixTime(slot),
                hb.getBlockNumber(),
                hb.getBlockNumber(),
                hb.getBlockHash(),
                slot,
                epoch,
                epochSlot,
                hb.getIssuerVkey(),
                hb.getBlockBodySize(),
                txCount,
                totalOutput.toString(),
                totalFees.toString(),
                hb.getPrevHash(),
                null, // nextBlock
                confirmations,
                eraNum
        );
    }
}
