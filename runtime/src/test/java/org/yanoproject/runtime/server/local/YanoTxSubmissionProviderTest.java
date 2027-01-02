package org.yanoproject.runtime.server.local;

import com.bloxbean.cardano.yaci.core.protocol.localtx.server.LocalTxSubmissionProvider.SubmitResult;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.events.api.VetoableEvent;
import org.junit.jupiter.api.Test;
import org.yanoproject.ledger.rules.LedgerFailure;
import org.yanoproject.ledger.rules.conway.failure.ConwayPredicate;
import org.yanoproject.ledger.rules.conway.failure.PredicatePayload;
import org.yanoproject.ledger.rules.conway.mempool.MempoolRule;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;
import org.yanoproject.runtime.blockproducer.TransactionValidationException;
import org.yanoproject.runtime.chain.MempoolAdmissionException;
import org.yanoproject.runtime.chain.MempoolAdmissionResult;
import org.yanoproject.runtime.tx.TransactionAdmission;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class YanoTxSubmissionProviderTest {
    private static final byte[] TX = {(byte) 0x84, 0x01, 0x02, 0x03};
    private static final String TX_HASH = "ab".repeat(32);

    private final List<String> origins = new ArrayList<>();
    private final List<String> forwarded = new ArrayList<>();

    @Test
    void acceptedIsAcceptedAndForwarded() {
        YanoTxSubmissionProvider provider = provider(tx -> TX_HASH);

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Accepted());
        assertThat(origins).containsExactly(YanoTxSubmissionProvider.ORIGIN);
        assertThat(forwarded).containsExactly(TX_HASH);
    }

    @Test
    void validationFailureIsTheConwayApplyTxError() {
        LedgerFailure badInputs = ConwayPredicate.BAD_INPUTS.failure(new PredicatePayload.BadInputs(
                new TreeSet<>(List.of(new TxInRef("aa".repeat(32), 0)))));
        LedgerFailure unmapped = ConwayPredicate.EX_UNITS_TOO_BIG.failure("too big");
        List<LedgerFailure> failures = List.of(badInputs, unmapped);
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw new TransactionValidationException(failures.stream()
                    .map(f -> new VetoableEvent.Rejection(f.constructor(), f.qualifiedName())).toList(), failures);
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.encode(failures)));
        assertThat(forwarded).isEmpty();
    }

    /** A listener's rejection without a typed engine failure (a plugin, the legacy validator) goes out as text. */
    @Test
    void untypedValidationFailureIsMempoolFailureText() {
        TransactionValidationException rejection = new TransactionValidationException(
                List.of(new VetoableEvent.Rejection("plugin", "not on the allow list")));
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw rejection;
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.mempoolFailure(rejection.getMessage())));
    }

    @Test
    void mempoolRejectionIsMempoolFailureText() {
        MempoolAdmissionException conflict = new MempoolAdmissionException(new MempoolAdmissionResult(
                MempoolAdmissionResult.Status.CONFLICT, TX_HASH, null, List.of(), "input already spent in mempool"));
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw conflict;
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.mempoolFailure(conflict.getMessage())));
        assertThat(forwarded).isEmpty();
    }

    /**
     * Conway's MEMPOOL rule (Conway/Rules/Mempool.hs:110-120): a transaction the mempool already holds has no
     * spending input left, so the answer is ConwayMempoolFailure alone, byte for byte cardano-node's (golden conn 14),
     * and it is not forwarded again.
     */
    @Test
    void aDuplicateIsAllInputsSpentAndNotForwarded() {
        MempoolAdmissionException duplicate = new MempoolAdmissionException(new MempoolAdmissionResult(
                MempoolAdmissionResult.Status.DUPLICATE, TX_HASH, null, List.of(), "already present",
                List.of(ConwayPredicate.CONWAY_MEMPOOL_FAILURE.failure(
                        new PredicatePayload.MempoolFailure(MempoolRule.ALL_INPUTS_SPENT)))));
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw duplicate;
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6, HexUtil.decodeHexString(
                "8182077844416c6c20696e7075747320617265207370656e742e205472616e73616374696f6e206861732070726f6261626c7920"
                        + "616c7265616479206265656e20696e636c75646564")));
        assertThat(forwarded).isEmpty();
    }

    /** A conflict on some inputs carries the engine's typed verdict (BadInputsUTxO for those inputs). */
    @Test
    void aPartialConflictIsTheTypedVerdict() {
        List<LedgerFailure> failures = List.of(ConwayPredicate.BAD_INPUTS.failure(new PredicatePayload.BadInputs(
                new TreeSet<>(List.of(new TxInRef("aa".repeat(32), 0))))));
        MempoolAdmissionException conflict = new MempoolAdmissionException(new MempoolAdmissionResult(
                MempoolAdmissionResult.Status.CONFLICT, TX_HASH, null, List.of(), "input already spent in mempool",
                failures));
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw conflict;
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.encode(failures)));
        assertThat(forwarded).isEmpty();
    }

    /** Building the typed answer can fail (here a malformed input id): the client still gets the text answer. */
    @Test
    void aFailureToEncodeIsMempoolFailureText() {
        List<LedgerFailure> failures = List.of(ConwayPredicate.BAD_INPUTS.failure(new PredicatePayload.BadInputs(
                new TreeSet<>(List.of(new TxInRef("not hex", 0))))));
        TransactionValidationException rejection = new TransactionValidationException(
                List.of(new VetoableEvent.Rejection("BadInputsUTxO", "UTXO.BadInputsUTxO")), failures);
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw rejection;
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.mempoolFailure(rejection.getMessage())));
    }

    /** After the fork a client tags its transactions with Dijkstra's index; the ledger's version decides the rules. */
    @Test
    void aDijkstraTransactionIsAdmittedAndForwarded() {
        YanoTxSubmissionProvider provider = provider(tx -> TX_HASH);

        assertThat(provider.submit(7, TX)).isEqualTo(new SubmitResult.Accepted());
        assertThat(forwarded).containsExactly(TX_HASH);
    }

    @Test
    void anotherEraIsRejectedWithoutAdmission() {
        YanoTxSubmissionProvider provider = provider(tx -> TX_HASH);

        assertThat(provider.submit(5, TX)).isEqualTo(new SubmitResult.Rejected(6, ApplyTxErrorEncoder.mempoolFailure(
                "the node accepts Conway and Dijkstra transactions only (era index 6 or 7), not era index 5")));
        assertThat(origins).isEmpty();
    }

    @Test
    void anUnexpectedAdmissionErrorIsMempoolFailureText() {
        YanoTxSubmissionProvider provider = provider(tx -> {
            throw new IllegalStateException("transaction admission is stopped");
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Rejected(6,
                ApplyTxErrorEncoder.mempoolFailure("transaction admission is stopped")));
    }

    @Test
    void aForwardingFailureKeepsTheAcceptance() {
        YanoTxSubmissionProvider provider = new YanoTxSubmissionProvider(admission(tx -> TX_HASH), (hash, cbor) -> {
            throw new IllegalStateException("no upstream");
        });

        assertThat(provider.submit(6, TX)).isEqualTo(new SubmitResult.Accepted());
    }

    private YanoTxSubmissionProvider provider(Admit admit) {
        return new YanoTxSubmissionProvider(admission(admit), (hash, cbor) -> {
            assertThat(cbor).isEqualTo(TX);
            forwarded.add(hash);
        });
    }

    private TransactionAdmission admission(Admit admit) {
        return new TransactionAdmission() {
            @Override
            public String admitTransaction(byte[] txCbor, String origin) {
                throw new AssertionError("a local submission is admitted through admitLocalTransaction");
            }

            @Override
            public String admitLocalTransaction(byte[] txCbor, String origin) {
                origins.add(origin);
                return admit.admit(txCbor);
            }

            @Override
            public int mempoolSize() {
                return 0;
            }
        };
    }

    private interface Admit {
        String admit(byte[] txCbor);
    }
}
