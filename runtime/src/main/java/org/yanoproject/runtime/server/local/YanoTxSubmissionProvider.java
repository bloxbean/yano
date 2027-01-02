package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;
import org.yanoproject.runtime.chain.MempoolAdmissionException;
import org.yanoproject.runtime.tx.TransactionAdmission;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Local tx submission (mini-protocol 6) into the node's mempool. An accepted transaction is handed to the forwarder,
 * as a REST submission is, so it reaches the network. A rejection is a Conway {@code ApplyTxError}
 * ({@link ApplyTxErrorEncoder}): the admission engine's typed failures where it has them, otherwise one
 * {@code ConwayMempoolFailure} with the rejection's message. A transaction the mempool already holds, or one whose
 * every input a mempool transaction spends, is cardano-node's MEMPOOL verdict "All inputs are spent"
 * ({@link TransactionAdmission#admitLocalTransaction}), and a duplicate is not forwarded again. A plugin's rejection
 * next to the engine's typed failures is answered with the typed failures only.
 */
public final class YanoTxSubmissionProvider implements LocalTxSubmissionProvider {
    private static final Logger log = LoggerFactory.getLogger(YanoTxSubmissionProvider.class);

    /** The hard-fork-combinator index of Conway; every rejection is encoded in this era. */
    static final int CONWAY_ERA_INDEX = 6;
    /**
     * Dijkstra's index. The client's index only gates the submission: admission validates under the ledger's own
     * protocol version.
     */
    static final int DIJKSTRA_ERA_INDEX = 7;
    /** The admission origin of a local submission (validated as a local, not a peer, transaction). */
    static final String ORIGIN = "local-tx-submission";

    private final TransactionAdmission admission;
    private final BiConsumer<String, byte[]> acceptedForwarder;

    /**
     * @param admission         the mempool admission
     * @param acceptedForwarder takes an accepted transaction's hash and CBOR to the network
     */
    public YanoTxSubmissionProvider(TransactionAdmission admission, BiConsumer<String, byte[]> acceptedForwarder) {
        this.admission = Objects.requireNonNull(admission, "admission");
        this.acceptedForwarder = Objects.requireNonNull(acceptedForwarder, "acceptedForwarder");
    }

    @Override
    public SubmitResult submit(int eraIndex, byte[] txCbor) {
        if (eraIndex != CONWAY_ERA_INDEX && eraIndex != DIJKSTRA_ERA_INDEX) {
            return rejected("the node accepts Conway and Dijkstra transactions only (era index " + CONWAY_ERA_INDEX
                    + " or " + DIJKSTRA_ERA_INDEX + "), not era index " + eraIndex);
        }
        String txHash;
        try {
            txHash = admission.admitLocalTransaction(txCbor, ORIGIN);
        } catch (TransactionValidationException e) {
            return rejected(e, e.getLedgerFailures());
        } catch (MempoolAdmissionException e) {
            return rejected(e, e.result().ledgerFailures());
        } catch (RuntimeException e) {
            log.debug("Local tx submission rejected", e);
            return rejected(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        try {
            acceptedForwarder.accept(txHash, txCbor);
        } catch (RuntimeException e) {
            log.warn("Transaction {} was accepted from the local socket but not forwarded: {}", txHash, e.toString());
        }
        return new SubmitResult.Accepted();
    }

    /** The typed verdict where admission has one; the rejection's message when it has none or cannot be encoded. */
    private static SubmitResult rejected(RuntimeException rejection, List<LedgerFailure> failures) {
        if (failures.isEmpty()) {
            return rejected(rejection.getMessage());
        }
        try {
            return new SubmitResult.Rejected(CONWAY_ERA_INDEX, ApplyTxErrorEncoder.encode(failures));
        } catch (RuntimeException e) {
            log.warn("Typed rejection could not be encoded, answering with its message: {}", e.toString());
            return rejected(rejection.getMessage());
        }
    }

    private static SubmitResult rejected(String message) {
        return new SubmitResult.Rejected(CONWAY_ERA_INDEX, ApplyTxErrorEncoder.mempoolFailure(message));
    }
}
