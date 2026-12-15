package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Single-threaded offline replay of one prepared point. No network, ledger application or disk I/O. */
public final class EndorserReplay {
    private static final int SAMPLES = 100;

    public static void main(String[] args) throws IOException {
        var parent = read("block-31395");
        var child = read("block-31396");
        var header = RawBlock.of(child).rawHeader();
        var hash = header.hash();
        var refs = ((MsgLeiosBlock) LeiosFetchStateBase.deserialize(
                read("msg-leios-block-d0a14566"))).getEndorserBlock().getCbor();
        var transactions = ((MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(
                read("msg-leios-block-txs-d0a14566"))).getTransactions();
        var data = EndorserData.prepare(parent, child, refs, transactions);
        var store = new InMemoryChainState() {
            @Override public byte[] getBlockByNumber(Long number) {
                return number == 31395L ? parent : super.getBlockByNumber(number);
            }
        };
        store.storeBlock(RawBlock.of(parent).rawHeader().hash(), 31395L, 655205L, new byte[]{0});
        long[] write = new long[SAMPLES];
        long[] assemble = new long[SAMPLES];
        long[] rewind = new long[SAMPLES];
        for (int i = -20; i < SAMPLES; i++) {
            long start = System.nanoTime();
            store.storeCertifiedBlock(child, refs, transactions);
            long stored = System.nanoTime();
            var block = store.readCertifiedBlock(hash);
            long complete = System.nanoTime();
            store.rollbackTo(655205L);
            long end = System.nanoTime();
            if (block.getTransactionBodies().size() != 236 || store.companion(hash) != null || store.getBlock(hash) != null)
                throw new IllegalStateException("Incomplete replay or rollback");
            if (i >= 0) {
                write[i] = stored - start;
                assemble[i] = complete - stored;
                rewind[i] = end - complete;
            }
        }
        System.out.printf("samples=%d warmup=20 companion_bytes=%d%n", SAMPLES, data.length);
        print("verify_and_store", write);
        print("read_and_assemble", assemble);
        print("rewind", rewind);
    }

    private static void print(String name, long[] samples) {
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "%s ms p50=%.3f p95=%.3f p99=%.3f%n",
                name, samples[49] / 1e6, samples[94] / 1e6, samples[98] / 1e6);
    }

    private static byte[] read(String name) throws IOException {
        return Files.readAllBytes(Path.of("ledger-conformance/src/test/resources/dijkstra/musashi-w49",
                name + ".cbor"));
    }
}
