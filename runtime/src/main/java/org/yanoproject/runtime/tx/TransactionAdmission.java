package org.yanoproject.runtime.tx;

/**
 * Admits transactions into the runtime mempool after validation and policy checks.
 */
public interface TransactionAdmission {
    String admitTransaction(byte[] txCbor, String origin);

    /**
     * As {@link #admitTransaction}, for a node-to-client submission: a transaction the mempool already holds is
     * refused ({@code MempoolAdmissionException}, {@code DUPLICATE}) rather than answered with its hash, as
     * cardano-node's local tx submission rejects it. An implementation that reports no duplicates admits as
     * {@link #admitTransaction} does.
     */
    default String admitLocalTransaction(byte[] txCbor, String origin) {
        return admitTransaction(txCbor, origin);
    }

    int mempoolSize();

    /**
     * @return false while admission would be refused with a retryable status (ADR-056 §6: the ledger-state mempool
     *         is catching up), so peer transactions are not requested
     */
    default boolean admitting() {
        return true;
    }
}
