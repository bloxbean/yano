package org.yanoproject.app.api.utils;

import org.yanoproject.api.TxEvaluationGateway;
import org.yanoproject.api.model.TxEvaluationResult;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EvaluationResourceTest {

    @Test
    void cborPayloadKeepsRawBytes() {
        byte[] rawCbor = new byte[]{(byte) 0x84, 0x01, 0x02};

        assertArrayEquals(rawCbor, EvaluationResource.normalizeCborPayload(rawCbor));
    }

    @Test
    void cborPayloadAcceptsAsciiHexForCompatibility() {
        assertArrayEquals(new byte[]{(byte) 0x84, 0x01, 0x02},
                EvaluationResource.normalizeCborPayload(" 840102\n".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void evaluateReturnsEvaluatorExUnitsWithoutMutation() {
        Map<?, ?> result = result(List.of(new TxEvaluationResult("spend", 0, 100, 200)));
        Map<?, ?> evaluation = (Map<?, ?>) result.get("EvaluationResult");
        Map<?, ?> exUnits = (Map<?, ?>) evaluation.get("spend:0");
        assertEquals(100L, exUnits.get("memory"));
        assertEquals(200L, exUnits.get("steps"));
    }

    @Test
    void childPointersAreDistinctAndAnExactDuplicateFails() {
        var first = new TxEvaluationResult("guarding", 0, 10, 20, "aa".repeat(32), 0);
        var second = new TxEvaluationResult("guarding", 0, 30, 40, "bb".repeat(32), 1);
        var parent = new TxEvaluationResult("guarding", 0, 50, 60, "cc".repeat(32), null);
        var result = result(List.of(first, second, parent));
        assertEquals(Map.of("child:0:guarding:0", Map.of("memory", 10L, "steps", 20L),
                "child:1:guarding:0", Map.of("memory", 30L, "steps", 40L),
                "guarding:0", Map.of("memory", 50L, "steps", 60L)), result.get("EvaluationResult"));
        var failure = result(List.of(first, first));
        assertEquals("Duplicate evaluation pointer child:0:guarding:0",
                ((Map<?, ?>) failure.get("EvaluationFailure")).get("message"));
    }

    private static Map<?, ?> result(List<TxEvaluationResult> estimates) {
        EvaluationResource resource = new EvaluationResource();
        resource.txEvaluationGateway = new TxEvaluationGateway() {
            @Override
            public boolean isTransactionEvaluationAvailable() {
                return true;
            }

            @Override
            public List<TxEvaluationResult> evaluateTransaction(byte[] txCbor) {
                return estimates;
            }
        };

        Response response = resource.evaluateCbor(new byte[]{(byte) 0x84});

        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        return (Map<?, ?>) body.get("result");
    }

    @Test
    void failureMessageKeepsPublicMessageStable() {
        IllegalStateException error = new IllegalStateException("Failed to resolve current slot from runtime",
                new IllegalStateException("current slot supplier returned -1"));

        assertEquals("Failed to resolve current slot from runtime",
                EvaluationResource.failureMessage(error));
    }

    @Test
    void failureMessageUnwrapsRuntimeSlotFailureFromEvaluatorWrapper() {
        RuntimeException error = new RuntimeException("Error evaluating transaction",
                new IllegalStateException("Failed to resolve current slot from runtime",
                        new IllegalStateException("current slot supplier returned -1")));

        assertEquals("Failed to resolve current slot from runtime",
                EvaluationResource.failureMessage(error));
    }
}
