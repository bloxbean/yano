package org.yanoproject.ledger.conformance.gate;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.transaction.raw.RawEbReferences;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.LeiosEndorserBlockRef;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-066 M0 wire references. See /dijkstra/README.md for the capture revisions and limits. */
class DijkstraReferenceBlockTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void conwayKeepsItsParallelArraysAndHeaderHash() throws IOException {
        byte[] bytes = HEX.parseHex(Files.readString(Path.of(System.getProperty("node.diversity.conwayBlock"))).trim());
        assertThat(sha256(bytes)).isEqualTo("0eda3b9634c88a396d06743915a42882ef8100a46c53fc97d6246e5917b80a6e");
        Block block = checkBlock(bytes, Era.Conway, 10, 1183499, 23971491,
                "320ec30a40690a14b8f8eaac3d0b4774e5850b1dfb5bd7ab2477090573769496");
        assertThat(block.getTransactionBodies()).hasSize(1);
        assertThat(block.getTransactionBodies().getFirst().getTxHash())
                .isEqualTo("39c26eee46dd14290c904da0eaa83e82907f9ec65a512269084197fb22c64d69");
        assertThat(block.getTransactionWitness()).hasSize(1);
        assertThat(block.getHeader().getHeaderBody().getEbAnnouncement()).isNull();
        assertThat(block.getLeiosCertificate()).isNull();
    }

    @Test
    void firstDijkstraNetBlockHasNoLeiosFields() throws IOException {
        byte[] bytes = fixture("dijkstranet-11.2.0/block-64739",
                "6ba8d94f7fcd9339acfeab16e08fbffc0f9a2249b8a87885f3c74115482b303f");
        Block block = checkBlock(bytes, Era.Dijkstra, 10, 64739, 1296023,
                "060b416fd53c32e94b6e45a2b03dd01dcdc914702cefe8993d4a205f471a476a");
        var header = block.getHeader().getHeaderBody();
        assertThat(header.getPrevHash()).isEqualTo("f14caba43c84e11a6c79b1063ea4d00bcc02fb766e3212c06ab466e84fd20541");
        assertThat(header.getLeiosCertInBody()).isNull();
        assertThat(header.getEbAnnouncement()).isNull();
        assertThat(block.getLeiosCertificate()).isNull();
        assertThat(block.getTransactionBodies()).isEmpty();
    }

    @Test
    void haskellDevnetChangesLayoutAtEpochOneAndIncludesTheAcceptedSpend() throws IOException {
        Block before = checkBlock(fixture("devnet-11.2.0/before",
                "755469aee0277cb74308a63f35dbb0b7c9194052504d341bb8e91e64fe1f282c"),
                Era.Conway, 10, 59, 59, "f5ac896d98ebcea260056e2e16f74002b80669910d1843464e4f5e441515ef93");
        Block after = checkBlock(fixture("devnet-11.2.0/after",
                "315d955e9accbd4b983bc9ec392e08f68ddc71d5c356f280ba64e76cec7a4a60"),
                Era.Dijkstra, 10, 60, 60, "bb1fd29fd2b0bdeccf517be4957ed4c6152d885aa81d04d577b4a99007fb469c");
        assertThat(after.getHeader().getHeaderBody().getPrevHash())
                .isEqualTo(before.getHeader().getHeaderBody().getBlockHash());
        assertThat(before.getTransactionBodies()).isEmpty();
        assertThat(after.getTransactionBodies()).isEmpty();

        byte[] bytes = fixture("devnet-11.2.0/spend",
                "3d68fae690865f8c8d622e5b3c8a0d3b9429d4a0e2a7893a073702ecd6c4fe5f");
        Block spend = checkBlock(bytes, Era.Dijkstra, 10, 68, 68,
                "d56816ce7adb312b5af7d65e2f519c8448bafc2d4dce4a6f1b4e4d1ed49e37b9");
        assertThat(spend.getTransactionBodies()).hasSize(1);
        assertThat(spend.getTransactionBodies().getFirst().getTxHash())
                .isEqualTo("c302d1c921362818bdf846f6faea6ed55a54188836d0f696b12c210b6b08b8e1");
        RawBlock raw = RawBlock.of(bytes);
        assertThat(raw.invalidTxIndexes()).isEmpty();
        var tx = raw.tx(0);
        assertThat(tx.bodySetItems(0)).hasSize(1);
        assertThat(HEX.formatHex(tx.bodySetItems(0).getFirst().get(0).byteString()))
                .isEqualTo("5bcc3b8aeeadc34dd88de8f11af926c63f970d72da194ea9e66a5a8da43f4ab0");
        assertThat(tx.bodySetItems(0).getFirst().get(1).asLong()).isZero();
        assertThat(tx.outputs()).hasSize(1);
        assertThat(tx.outputs().getFirst().value().asLong()).isEqualTo(9_000_000);
        assertThat(tx.bodyField(2).orElseThrow().asLong()).isEqualTo(1_000_000);
    }

    @Test
    void musashiCanCarryAnInlineTransactionWithoutAnAnnouncementOrCertificate() throws IOException {
        byte[] bytes = fixture("musashi-w49/block-31573",
                "19336b2a3dccb97fcc25306a8b8e2b13b52d34c47f2bf7bbe37ed1c5a73c16e5");
        Block block = checkBlock(bytes, Era.Dijkstra, 12, 31573, 658807,
                "1d0b142821edd80aea671e5da667c9e291b5f97db44ebd3e4896102f79f238ea");
        var header = block.getHeader().getHeaderBody();
        assertThat(header.getLeiosCertInBody()).isFalse();
        assertThat(header.getEbAnnouncement()).isNull();
        assertThat(block.getLeiosCertificate()).isNull();
        assertThat(block.getTransactionBodies()).hasSize(1);
        assertThat(block.getTransactionBodies().getFirst().getTxHash())
                .isEqualTo("5a91ba3032003cb139e397b14f6e817c85171d2b961771412511faf62c404028");
    }

    @Test
    void musashiChildResolvesAllTransactionsFromTheParentAnnouncement() throws IOException {
        Block parent = checkBlock(fixture("musashi-w49/block-31395",
                "1d73a1bfef1098e730613e3bd7c7bf69dac4601b75819dc0a98710f1604c9541"),
                Era.Dijkstra, 12, 31395, 655205, "1f246918d375e967f7a6645e8c7d9905080dfbdb8706803fb26ad1b274c32afb");
        Block child = checkBlock(fixture("musashi-w49/block-31396",
                "87e58b937624d22eaf29d48e316655f4b8ed576d17b6ce3bb7cea1a4911e28e2"),
                Era.Dijkstra, 12, 31396, 655229, "81556ebf6fa867f3aded3544db21b2fe19e41854f31fdf587b8831b6bf4d2266");
        var announcing = parent.getHeader().getHeaderBody();
        var certifying = child.getHeader().getHeaderBody();
        assertThat(certifying.getPrevHash()).isEqualTo(announcing.getBlockHash());
        assertThat(certifying.getBlockBodySize()).isEqualTo(73);
        assertThat(certifying.getLeiosCertInBody()).isTrue();
        assertThat(child.getLeiosCertificate()).isNotNull();
        assertThat(child.getTransactionBodies()).isEmpty();

        var announcement = announcing.getEbAnnouncement();
        assertThat(announcement.getSize()).isEqualTo(8734);
        assertThat(announcement.getHash()).isEqualTo("d0a14566ac4cb78567d19d8cb1615f080dabadd5d151d98c938701ce4927f672");
        var reply = (MsgLeiosBlock) LeiosFetchStateBase.deserialize(fixture("musashi-w49/msg-leios-block-d0a14566",
                "8f8e04a9e14786bd01076e94c4373065396c4616301976833c3e42876311fa38"));
        byte[] bytes = reply.getEndorserBlock().getCbor();
        assertThat(announcement.getSize()).isEqualTo(bytes.length);
        var references = RawEbReferences.of(bytes);
        assertThat(HEX.formatHex(references.hash())).isEqualTo(announcement.getHash());

        var txReply = (MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(fixture("musashi-w49/msg-leios-block-txs-d0a14566",
                "3cc6750d977fa217ddeafad260d14eee032cdf403a58182000f1dfb6757934b7"));
        var transactions = txReply.getTransactions();
        var entries = references.entries();
        assertThat(entries).hasSize(236);
        assertThat(transactions).hasSameSizeAs(entries);
        assertThat(transactions.stream().mapToInt(tx -> tx.length).sum()).isEqualTo(307036);
        for (int i = 0; i < entries.size(); i++) {
            byte[] tx = transactions.get(i);
            assertThat(entries.get(i).size()).as("size at %s", i).isEqualTo(tx.length);
            assertThat(entries.get(i).txHash()).as("full tx at %s", i).isEqualTo(Blake2bUtil.blake2bHash256(tx));
        }

        var ref = new LeiosEndorserBlockRef(announcement.getHash(), announcing.getSlot(), announcement.getSize(), 236);
        Block complete = BlockSerializer.withEndorserBlockTxs(child, ref, transactions);
        assertThat(complete.getLeiosEndorserBlock()).isEqualTo(ref);
        assertThat(complete.getHeader().getHeaderBody().getBlockHash()).isEqualTo(certifying.getBlockHash());
        // The IDs commit to the transaction bodies, unlike the full-transaction hashes above.
        String ids = complete.getTransactionBodies().stream().map(tx -> tx.getTxHash())
                .collect(Collectors.joining("\n", "", "\n"));
        assertThat(sha256(ids.getBytes(StandardCharsets.US_ASCII)))
                .isEqualTo("26cc23b6553f065602a01445e2bf6c3e6122c779be4eb039f74d097c997ae46a");
    }

    private static Block checkBlock(byte[] bytes, Era era, int fields, long number, long slot, String hash) {
        RawBlock raw = RawBlock.of(bytes);
        var header = raw.rawHeader();
        assertThat(header.bodySpan().size()).isEqualTo(fields);
        assertThat(HEX.formatHex(header.hash())).isEqualTo(hash);
        assertThat(raw.bodyHash()).isEqualTo(header.bodyHash());

        Block block = BlockSerializer.INSTANCE.deserialize(bytes);
        assertThat(block.getEra()).isEqualTo(era);
        var mapped = block.getHeader().getHeaderBody();
        assertThat(mapped.getBlockNumber()).isEqualTo(number);
        assertThat(mapped.getSlot()).isEqualTo(slot);
        assertThat(mapped.getBlockHash()).isEqualTo(hash);
        assertThat(mapped.getBlockBodyHash()).isEqualTo(HEX.formatHex(header.bodyHash()));
        return block;
    }

    private static byte[] fixture(String name, String digest) throws IOException {
        try (var input = DijkstraReferenceBlockTest.class.getResourceAsStream("/dijkstra/" + name + ".cbor")) {
            assertThat(input).as(name).isNotNull();
            byte[] bytes = input.readAllBytes();
            assertThat(sha256(bytes)).as(name).isEqualTo(digest);
            return bytes;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
