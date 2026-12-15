package org.yanoproject.runtime.chain;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.storage.ChainState;

import java.util.Arrays;
import java.util.List;

/** Chain storage only. The validation and era gate still owns live application. */
interface EndorserStore extends ChainState {
    void storeCertifiedBlock(byte[] child, byte[] references, List<byte[]> transactions);
    byte[] companion(byte[] hash);

    default Block readCertifiedBlock(byte[] hash) {
        var bytes = getBlock(hash);
        if (bytes == null || !Arrays.equals(RawBlock.of(bytes).rawHeader().hash(), hash))
            throw new IllegalStateException("Missing or inconsistent certifying block");
        return EndorserData.assemble(bytes, companion(hash));
    }
}
