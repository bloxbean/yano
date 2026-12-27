package org.yanoproject.runtime.blockproducer;

import com.bloxbean.cardano.yaci.events.api.VetoableEvent;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.ValidationError;
import org.yanoproject.ledger.rules.ValidationResult;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Thrown when a submitted transaction fails validation.
 * Carries structured error details that can be consumed without CCL dependencies.
 */
public class TransactionValidationException extends RuntimeException {

    /**
     * Simple error record that carries validation error details without CCL type dependencies.
     */
    public record Error(String rule, String message, String phase) {}

    private final List<Error> errors;
    private final List<LedgerFailure> ledgerFailures;

    public TransactionValidationException(ValidationResult validationResult) {
        super(buildMessage(validationResult));
        this.errors = validationResult.errors() != null
                ? validationResult.errors().stream()
                    .map(e -> new Error(
                            e.rule(),
                            e.message(),
                            e.phase() != null ? e.phase().name() : null))
                    .collect(Collectors.toList())
                : List.of();
        this.ledgerFailures = List.of();
    }

    /**
     * Construct from VetoableEvent rejections (event-driven validation path).
     */
    public TransactionValidationException(List<VetoableEvent.Rejection> rejections) {
        this(rejections, List.of());
    }

    /**
     * Construct from VetoableEvent rejections and the admission engine's typed failures behind them.
     *
     * @param ledgerFailures the engine's failures, in the order the rules reported them; empty when no engine judged
     *                       the transaction invalid
     */
    public TransactionValidationException(List<VetoableEvent.Rejection> rejections,
                                          List<LedgerFailure> ledgerFailures) {
        super("Transaction validation failed: " + rejections.stream()
                .map(VetoableEvent.Rejection::reason)
                .collect(Collectors.joining("; ")));
        this.errors = rejections.stream()
                .map(r -> new Error(r.source(), r.reason(), null))
                .collect(Collectors.toList());
        this.ledgerFailures = List.copyOf(ledgerFailures);
    }

    public List<Error> getErrors() {
        return errors;
    }

    /** @return the admission engine's typed failures, empty when the rejection has none */
    public List<LedgerFailure> getLedgerFailures() {
        return ledgerFailures;
    }

    private static String buildMessage(ValidationResult result) {
        return "Transaction validation failed: " + result.firstErrorMessage("unknown error");
    }
}
