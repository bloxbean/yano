package org.yanoproject.ledger.rules.conway.gov;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.conway.tx.RawGovernance;
import org.yanoproject.ledger.rules.view.LedgerView;

import java.util.Objects;

/**
 * What the {@code GOV} units read ({@code ConwayScopes.GOV}): the transition, the certificate state after
 * {@code CERTS} ({@code certStateAfterCERTS}, Ledger.hs:394-421) and {@code Proposals} as {@code GOV} folds it.
 *
 * @param ctx          the transition
 * @param afterCerts   the state after the transaction's certificates
 * @param proposals    the proposals before the transaction plus this transaction's accepted ones
 * @param proposalTxId the transaction id this transaction's proposals are identified by
 */
public record GovSubject(TransitionContext ctx, LedgerView afterCerts, Proposals proposals, String proposalTxId) {

    /** Only the fields read by the shared Haskell conwayGovTransition in GOV and SUBGOV. */
    public record TransitionContext(ValidationEnv env, ProtocolParams params, int protocolMajor,
                                    LedgerView preState, RawGovernance raw) {}

    public GovSubject {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(afterCerts, "afterCerts");
        Objects.requireNonNull(proposals, "proposals");
        Objects.requireNonNull(proposalTxId, "proposalTxId");
    }
}
