package org.yanoproject.ledger.rules.conway.certs;

import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.ledger.rules.ValidationEnv;
import org.yanoproject.ledger.rules.effects.IntraTxFold;
import org.yanoproject.ledger.rules.view.LedgerView;

/** The state that DELEG, POOL and GOVCERT share across transaction formats. */
public interface CertificateContext {
    LedgerView preState();
    ValidationEnv env();
    ProtocolParams params();
    IntraTxFold certState();
    void certState(IntraTxFold advanced);
}
