package org.yanoproject.api.model;

/**
 * Computed execution units for a transaction redeemer. Batch results carry the signed body ID and a zero-based
 * child index, or a null index for the parent.
 */
public record TxEvaluationResult(String tag, int index, long memory, long steps,
                          String bodyId, Integer subTransactionIndex) {
    public TxEvaluationResult(String tag, int index, long memory, long steps) {
        this(tag, index, memory, steps, null, null);
    }

    public TxEvaluationResult {
        if (subTransactionIndex != null && (subTransactionIndex < 0 || bodyId == null)) {
            throw new IllegalArgumentException("Child estimates require a body ID and a nonnegative index");
        }
    }
}
