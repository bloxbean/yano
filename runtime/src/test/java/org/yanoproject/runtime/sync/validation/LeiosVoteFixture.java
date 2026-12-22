package org.yanoproject.runtime.sync.validation;

import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.model.ProtocolParamUpdate;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.LeiosFetchStateBase;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlock;
import com.bloxbean.cardano.yaci.core.protocol.leiosfetch.messages.MsgLeiosBlockTxs;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.ledgerstate.AccountStateCborCodec.PoolRegistrationData;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot;
import org.yanoproject.ledgerstate.LeiosStakeSnapshot.Candidate;
import org.yanoproject.runtime.genesis.DijkstraGenesis;
import supranational.blst.P1;
import supranational.blst.P2;
import supranational.blst.SecretKey;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static java.math.BigInteger.*;
import static org.assertj.core.api.Assertions.assertThat;

public final class LeiosVoteFixture {
    private LeiosVoteFixture() {}

    public static RawBlock read(int n) throws IOException {
        return RawBlock.of(bytes(n));
    }

    public static byte[] bytes(int n) throws IOException {
        try (var stream = LeiosVoteFixture.class.getResourceAsStream("/dijkstra/musashi-w49/block-" + n + ".cbor")) {
            return stream.readAllBytes();
        }
    }

    public static byte[] references31396() throws IOException {
        try (var in = LeiosVoteFixture.class.getResourceAsStream("/dijkstra/musashi-w49/msg-leios-block-d0a14566.cbor")) {
            return ((MsgLeiosBlock) LeiosFetchStateBase.deserialize(in.readAllBytes())).getEndorserBlock().getCbor();
        }
    }

    public static List<byte[]> transactions31396() throws IOException {
        try (var in = LeiosVoteFixture.class.getResourceAsStream("/dijkstra/musashi-w49/msg-leios-block-txs-d0a14566.cbor")) {
            return ((MsgLeiosBlockTxs) LeiosFetchStateBase.deserialize(in.readAllBytes())).getTransactions();
        }
    }

    public record Pool(String poolId, BigInteger stake, String key, Integer registered, String proof) {
        public Candidate candidate() {
            // Only key material and its registration epoch participate in voting.
            return new Candidate(poolId, stake, new PoolRegistrationData(ZERO, ZERO, ONE, ZERO, ZERO, "",
                    Set.of(), null, key, proof, registered));
        }
    }

    public static List<Candidate> selected(List<Candidate> candidates, int size) {
        return LeiosCommittee.select(candidates, size).toList();
    }

    public static ProtocolParamUpdate enactedParameters() throws Exception {
        // The CLI returned byte-identical parameters in epochs 14 and 30.
        return enactedParameters(parametersPath());
    }

    public static ProtocolParamUpdate enactedParameters(Path snapshot) throws IOException {
        // CLI snapshots nest the V4 model under costModels. Only the genesis file uses the flat key.
        var mapper = new ObjectMapper();
        var params = mapper.readValue(snapshot.toFile(), ObjectNode.class);
        params.set("plutusV4CostModel", params.required("costModels").required("PlutusV4"));
        Path file = Files.createTempFile("musashi-enacted-", ".json");
        try {
            mapper.writeValue(file.toFile(), params);
            return DijkstraGenesis.load(file.toString());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    public static Path parametersPath() throws Exception {
        return checked("parameters-14.json", "beaba8502b35adc9431e7181f8c3ac2883aea33a5543818256096a33403093c2");
    }

    public static LeiosStakeSnapshot epoch14Snapshot() throws Exception {
        return snapshot(14, enactedParameters().getLeiosCommitteeSize(),
                "83838253b17ec56584343f495a53c2698332a2f86b9ee9fb40bda46c692ebcad");
    }

    public static int musashiEpoch(long slot) {
        return Math.toIntExact(slot / 21_600);
    }

    public static LeiosStakeSnapshot epoch30Snapshot() throws Exception {
        return snapshot(30, enactedParameters().getLeiosCommitteeSize(),
                "6b674e88d5153d2f5300af4d6501b97d11f11233bae14995ffc8c1032dedf6e4");
    }

    private static LeiosStakeSnapshot snapshot(int epoch, int size, String digest) throws Exception {
        var path = checked("committee-" + epoch + ".json", digest);
        var pools = new ObjectMapper().readValue(path.toFile(), Pool[].class);
        // Musashi Shelley genesis gives ceil(62 KES evolutions * 129600 slots / 21600) + 2.
        return new LeiosStakeSnapshot(epoch, 374, size, Arrays.stream(pools).map(Pool::candidate).toList());
    }

    static RawBlock checkedBlock(int number, String digest) throws Exception {
        return RawBlock.of(Files.readAllBytes(checked("block-" + number + ".cbor", digest)));
    }

    public static Path checked(String name, String digest) throws Exception {
        var file = Path.of(LeiosVoteFixture.class.getResource("/dijkstra/musashi-w49/" + name).toURI());
        assertThat(HexUtil.encodeHexString(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
                .isEqualTo(digest);
        return file;
    }

    public static SecretKey secret(int id) {
        var key = new SecretKey();
        byte[] seed = new byte[32];
        seed[0] = (byte) id;
        key.keygen(seed);
        return key;
    }

    public static P1 sign(byte[] message, SecretKey key) {
        return new P1().hash_to(message, "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(key);
    }

    public static Candidate candidate(String id, SecretKey key, SecretKey prover) {
        var vk = key == null ? null : new P2(key);
        var proof = vk == null ? null : new P1().hash_to(vk.compress(),
                "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_").sign_with(prover);
        return new Candidate(id.repeat(28), ONE, new PoolRegistrationData(ZERO, ZERO, ONE, ZERO, ZERO, "",
                Set.of(), null, vk == null ? null : HexUtil.encodeHexString(vk.serialize()),
                proof == null ? null : HexUtil.encodeHexString(proof.serialize()), 5));
    }
}
