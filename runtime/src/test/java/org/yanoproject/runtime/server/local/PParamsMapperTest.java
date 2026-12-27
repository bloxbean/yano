package org.yanoproject.runtime.server.local;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.Special;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.model.serializers.DijkstraPParams;
import com.bloxbean.cardano.yaci.core.protocol.localstate.api.Era;
import com.bloxbean.cardano.yaci.core.protocol.localstate.queries.CurrentProtocolParamsQuery;
import com.bloxbean.cardano.yaci.core.protocol.localstate.server.ConwayPParamsEncoder;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PParamsMapperTest {
    /** As the epoch parameter tracker persists and reloads its parameters. */
    private static final ObjectMapper TRACKER_JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /**
     * cardano-node 11.0.1's GetCurrentPParams answer on preview, {@code [4, [pparams]]} (golden transcript conn 7,
     * local state query, the MsgResult).
     */
    private static byte[] nodeAnswer() throws IOException {
        return nodeAnswer("preview-current-pparams.hex");
    }

    private static byte[] nodeAnswer(String resource) throws IOException {
        try (InputStream in = PParamsMapperTest.class.getResourceAsStream("/n2c/" + resource)) {
            return HexUtil.decodeHexString(new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim());
        }
    }

    private static byte[] nodePParams(byte[] answer) {
        return Arrays.copyOfRange(answer, 3, answer.length);
    }

    private static ProtocolParamUpdate decoded(byte[] answer) {
        return new CurrentProtocolParamsQuery(Era.Conway)
                .deserializeResult(CborSerializationUtil.deserialize(answer)).getProtocolParams();
    }

    @Test
    void allFieldsMapped() throws Exception {
        byte[] answer = nodeAnswer();
        // The tracker holds what it persisted: a JSON round trip of the parameters, here with on-chain cost models.
        ProtocolParamUpdate tracked = TRACKER_JSON.readValue(TRACKER_JSON.writeValueAsBytes(decoded(answer)),
                ProtocolParamUpdate.class);

        assertThat(HexUtil.encodeHexString(ConwayPParamsEncoder.encode(PParamsMapper.toLedger(tracked))))
                .isEqualTo(HexUtil.encodeHexString(nodePParams(answer)));
    }

    @Test
    void genesisSeededCostModelsEncodeAsTheOnChainOnes() throws Exception {
        byte[] answer = nodeAnswer();
        ObjectNode json = TRACKER_JSON.valueToTree(decoded(answer));
        ObjectNode costModels = (ObjectNode) json.get("costModels");
        assertThat(costModels.size()).isEqualTo(3);
        for (Iterator<Map.Entry<String, JsonNode>> it = costModels.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> model = it.next();
            String onChainHex = model.getValue().asText();
            assertThat(onChainHex).doesNotStartWith("[");
            // the tracker's genesis form: a JSON array of the costs
            model.setValue(TRACKER_JSON.getNodeFactory().textNode(costsJson(onChainHex)));
        }
        ProtocolParamUpdate genesisSeeded = TRACKER_JSON.treeToValue(json, ProtocolParamUpdate.class);
        assertThat(genesisSeeded.getCostModels().get(2)).startsWith("[");

        ProtocolParamUpdate mapped = PParamsMapper.toLedger(genesisSeeded);
        ProtocolParamUpdate onChain = PParamsMapper.toLedger(decoded(answer));
        assertThat(mapped.getCostModels()).isEqualTo(onChain.getCostModels());
        assertThat(HexUtil.encodeHexString(ConwayPParamsEncoder.encode(mapped)))
                .isEqualTo(HexUtil.encodeHexString(nodePParams(answer)));
    }

    /** Preview's genesis has tau as 0.20, which the tracker holds as 2/10; the node answers 1/5. */
    @Test
    void rationalsAreSentInLowestTerms() throws Exception {
        byte[] answer = nodeAnswer();
        ObjectNode json = TRACKER_JSON.valueToTree(decoded(answer));
        int rationals = 0;
        for (JsonNode numerator : json.findParents("numerator")) {
            ObjectNode rational = (ObjectNode) numerator;
            rational.put("numerator", rational.get("numerator").bigIntegerValue().multiply(BigInteger.TWO));
            rational.put("denominator", rational.get("denominator").bigIntegerValue().multiply(BigInteger.TWO));
            rationals++;
        }
        assertThat(rationals).isEqualTo(21); // a0, rho, tau, 2 prices, 5 pool and 10 DRep thresholds, ref script fee

        ProtocolParamUpdate tracked = TRACKER_JSON.treeToValue(json, ProtocolParamUpdate.class);
        assertThat(HexUtil.encodeHexString(ConwayPParamsEncoder.encode(PParamsMapper.toLedger(tracked))))
                .isEqualTo(HexUtil.encodeHexString(nodePParams(answer)));
    }

    /**
     * cardano-node 11.3.0's answers in Dijkstra, with every rational doubled as a genesis can seed it: the 23 fields
     * after the Conway ones reach the client, in lowest terms.
     */
    @Test
    void dijkstraFieldsMapped() throws Exception {
        assertDijkstraFieldsMapped("dijkstra-current-pparams.hex");
    }

    /** The same with a pledge leverage set and no Peras bootstrap round: the optional fields the other way around. */
    @Test
    void dijkstraOptionalFieldsMapped() throws Exception {
        assertDijkstraFieldsMapped("dijkstra-current-pparams-leverage.hex");
    }

    private static void assertDijkstraFieldsMapped(String resource) throws Exception {
        byte[] answer = nodeAnswer(resource);
        ObjectNode json = TRACKER_JSON.valueToTree(new CurrentProtocolParamsQuery(Era.Dijkstra)
                .deserializeResult(CborSerializationUtil.deserialize(answer)).getProtocolParams());
        for (JsonNode numerator : json.findParents("numerator")) {
            ObjectNode rational = (ObjectNode) numerator;
            rational.put("numerator", rational.get("numerator").bigIntegerValue().multiply(BigInteger.TWO));
            rational.put("denominator", rational.get("denominator").bigIntegerValue().multiply(BigInteger.TWO));
        }

        ProtocolParamUpdate mapped = PParamsMapper.toLedger(
                TRACKER_JSON.treeToValue(json, ProtocolParamUpdate.class));

        Array fields = (Array) CborSerializationUtil.deserializeOne(ConwayPParamsEncoder.encode(mapped));
        DijkstraPParams.appendTo(fields, mapped);
        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(fields, false)))
                .isEqualTo(HexUtil.encodeHexString(nodePParams(answer)));
    }

    @Test
    void costModelFormsGiveOneEncoding() {
        String definite = "8301" + "20" + "1a000f4240";        // [1, -1, 1000000]
        String indefinite = "9f01" + "20" + "1a000f4240" + "ff";
        String json = "[1, -1, 1000000]";

        assertThat(PParamsMapper.costModelHex(0, json)).isEqualTo(definite);
        assertThat(PParamsMapper.costModelHex(0, indefinite)).isEqualTo(definite);
        assertThat(PParamsMapper.costModelHex(0, definite)).isEqualTo(definite);
    }

    private static String costsJson(String hex) {
        StringBuilder out = new StringBuilder("[");
        for (DataItem cost : ((Array) CborSerializationUtil.deserializeOne(HexUtil.decodeHexString(hex))).getDataItems()) {
            if (!Special.BREAK.equals(cost)) {
                out.append(out.length() > 1 ? "," : "").append(((co.nstant.in.cbor.model.Number) cost).getValue());
            }
        }
        return out.append(']').toString();
    }
}
