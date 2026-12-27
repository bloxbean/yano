package org.yanoproject.ledger.rules.conway.ruleset;

import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;

/**
 * A {@link PredicateCheck} whose failure carries the constructor's fields typed ({@link PredicatePayload}), for the
 * constructors a local client decodes. The detail is the payload's rendering.
 *
 * @param <S> the subject
 */
public abstract class PayloadCheck<S> extends PredicateCheck<S> {

    protected PayloadCheck(ConwayPredicate predicate) {
        super(predicate);
    }

    /**
     * The check.
     *
     * @return the failure's fields when the check fails, or null when it holds
     */
    protected abstract PredicatePayload payload(S subject);

    @Override
    protected final String detail(S subject) {
        PredicatePayload payload = payload(subject);
        return payload == null ? null : payload.detail();
    }

    @Override
    final LedgerFailure failure(S subject) {
        PredicatePayload payload = payload(subject);
        return payload == null ? null : predicate().failure(payload);
    }
}
