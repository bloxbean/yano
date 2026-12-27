package org.yanoproject.testkit.external;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Live reference producer for ADR-066. The forced epoch transition leaves the enacted PV at 10. */
class DijkstraDevnetTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int EPOCH_LENGTH = 60;
    private static final int K = 4;
    private static final String SCRIPT_ADDRESS = "70d441227553a0f1a965fee7d60a0f724b368dd1bddbc208730fccebcf";
    private static final String INPUT = "5bcc3b8aeeadc34dd88de8f11af926c63f970d72da194ea9e66a5a8da43f4ab0#0";
    private static final String TX_ID = "c302d1c921362818bdf846f6faea6ed55a54188836d0f696b12c210b6b08b8e1";
    private static final String REVISION = "3d11801b2dbec354dfcd66943981f553a6b0093b";

    @TempDir Path work;

    @Test
    void conwayControl() throws Exception {
        run(false);
    }

    @Test
    void forkAtEpochOne() throws Exception {
        run(true);
    }

    private void run(boolean fork) throws Exception {
        Path evidence = Path.of(System.getProperty("devnet.evidence"), fork ? "fork" : "conway");
        Files.createDirectories(evidence);
        Path cache = Path.of(System.getenv().getOrDefault("CARDANO_NODE_CACHE",
                HaskellCardanoNodeProcess.defaultCacheRoot().toString()));
        var node = new HaskellCardanoNodeProcess(work, HaskellCardanoNodeProcess.DEFAULT_VERSION, cache);
        Path binary = node.ensureBinary();
        Path cli = binary.resolveSibling("cardano-cli");
        Path version = evidence.resolve("version.txt");
        execute(version, new ProcessBuilder(binary.toString(), "--version"));
        assertTrue(Files.readString(version).contains(REVISION), "Expected node revision " + REVISION);

        Instant start = prepare(node, evidence, fork);
        Path source = Path.of(System.getProperty("devnet.pv10"));
        Path log = evidence.resolve("node.log");
        Process producer = new ProcessBuilder(binary.toString(), "run", "--config", "config.json",
                "--topology", "topology.json", "--database-path", "db", "--socket-path", "n.sock",
                "--host-addr", "127.0.0.1", "--port", "0", "--shelley-kes-key", source.resolve("kes.skey").toString(),
                "--shelley-vrf-key", "vrf.skey", "--shelley-operational-certificate", source.resolve("opcert.cert").toString())
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            for (int epoch = 0; epoch <= 1; epoch++) {
                int target = epoch == 0 ? 2 : EPOCH_LENGTH + K + 2;
                JsonNode tip;
                do {
                    assertTrue(producer.isAlive(), "Node exited, see " + log);
                    assertTrue(Instant.now().isBefore(start.plusSeconds(75)), "Tip timeout, see " + log);
                    Thread.sleep(400);
                    tip = Files.exists(work.resolve("n.sock"))
                            ? query(cli, evidence.resolve("tip-" + epoch + ".json"), "tip") : null;
                } while (tip == null || tip.path("slot").asInt(-1) < target);
                assertEquals(epoch, tip.required("epoch").asInt());
                assertEquals(epoch == 1 && fork ? "Dijkstra" : "Conway", tip.required("era").asText());
                var params = query(cli, evidence.resolve("params-" + epoch + ".json"), "protocol-parameters");
                assertEquals(10, params.required("protocolVersion").required("major").asInt());
                assertEquals(epoch == 1 && fork, params.has("leiosCommitteeSize"));
                assertEquals(epoch == 1 && fork, params.has("minPoolMargin"));
                if (epoch == 1 && fork) {
                    assertEquals(369, params.at("/costModels/PlutusV4").size());
                    assertTrue(params.required("minPoolMargin").isNumber());
                    assertEquals(0, params.required("minPoolMargin").decimalValue().signum());
                }
                query(cli, evidence.resolve("utxo-" + epoch + ".json"), "utxo", "--whole-utxo");
            }
            if (fork) spendAndReplay(cli, evidence);
        } finally {
            producer.destroy();
            if (!producer.waitFor(10, TimeUnit.SECONDS)) producer.destroyForcibly().waitFor();
        }
        checkChain(evidence, fork);
        assertEquals(JSON.readTree(evidence.resolve("utxo-0.json").toFile()),
                JSON.readTree(evidence.resolve("utxo-1.json").toFile()), "Empty blocks must preserve UTxOs");
    }

    private void spendAndReplay(Path cli, Path evidence) throws Exception {
        // A native all-of [] script on a private devnet, with no key material.
        try (var stream = getClass().getResourceAsStream("/dijkstra/spend.json")) {
            assertNotNull(stream);
            Files.copy(stream, work.resolve("spend.json"));
        }
        assertEquals("874d8a57036d4a8581818b3b39365b7dce77a9a1493605b9bcfd3025e9f1624b",
                sha256(evidence.resolve("params-1.json")));
        assertEquals("cf0aa2c6447ec9d703a56a5d30989614229f6d90fa7e175d2b89e51878fdeda6",
                sha256(evidence.resolve("utxo-1.json")));
        var expected = (ObjectNode) JSON.readTree(evidence.resolve("utxo-1.json").toFile());
        var output = (ObjectNode) expected.required(INPUT);
        assertEquals(10_000_000L, output.at("/value/lovelace").longValue());
        expected.remove(INPUT);
        ((ObjectNode) output.get("value")).put("lovelace", 9_000_000);
        expected.set(TX_ID + "#0", output);
        var submit = new ProcessBuilder(cli.toString(), "dijkstra", "transaction", "submit",
                "--tx-file", "spend.json", "--testnet-magic", "42", "--socket-path", "n.sock");
        execute(evidence.resolve("submit.txt"), submit);
        Instant deadline = Instant.now().plusSeconds(15);
        Path after = evidence.resolve("utxo-spent.json");
        while (!expected.equals(query(cli, after, "utxo", "--whole-utxo"))) {
            assertTrue(Instant.now().isBefore(deadline), "Expected one spend and 1 ADA fee, see " + after);
            Thread.sleep(200);
        }
        assertEquals("e1223072cb93892b4989a6f9b857401b67efa36c0c4711b34d923b1ac130e703", sha256(after));
        Path rejected = evidence.resolve("replay.txt");
        int exit = runCommand(rejected, submit.redirectErrorStream(true));
        assertTrue(exit != 0 && Files.readString(rejected).contains("DijkstraApplyTxError (AllInputsAreSpent"),
                "Unexpected replay verdict, see " + rejected);
        long confirmed = query(cli, evidence.resolve("confirmed.json"), "tip").required("block").asLong();
        while (query(cli, evidence.resolve("immutable.json"), "tip").required("block").asLong() <= confirmed + K) {
            assertTrue(Instant.now().isBefore(deadline), "Spend did not become immutable");
            Thread.sleep(300);
        }
        assertEquals(expected, query(cli, evidence.resolve("utxo-replayed.json"), "utxo", "--whole-utxo"));
    }

    private Instant prepare(HaskellCardanoNodeProcess node, Path evidence, boolean fork) throws Exception {
        Path source = Path.of(System.getProperty("devnet.pv10"));
        Path genesis = node.genesisDir();
        YanoGenesisFiles.copyRequiredGenesis(source, genesis);
        node.ensureDijkstraGenesisIfNeeded();
        assertEquals("3e8c733b3a17acaceab0359fa656c8a2892b692b5cb20c44084edd428f80ba55",
                sha256(genesis.resolve(YanoGenesisFiles.DIJKSTRA_GENESIS_FILE)));
        Path vrf = Files.copy(source.resolve("vrf.skey"), work.resolve("vrf.skey"));
        Files.setPosixFilePermissions(vrf, PosixFilePermissions.fromString("rw-------"));
        var config = (ObjectNode) JSON.readTree(node.buildConfigurationJson());
        if (fork) config.put("TestDijkstraHardForkAtEpoch", 1);
        JSON.writeValue(work.resolve("config.json").toFile(), config);
        Files.writeString(work.resolve("topology.json"), """
                {"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}
                """);
        Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 4);
        Path shelleyFile = genesis.resolve("shelley-genesis.json");
        var shelley = (ObjectNode) JSON.readTree(shelleyFile.toFile());
        shelley.put("systemStart", start.toString()).put("epochLength", EPOCH_LENGTH).put("securityParam", K);
        if (fork) ((ObjectNode) shelley.required("initialFunds")).put(SCRIPT_ADDRESS, 10_000_000L);
        JSON.writeValue(shelleyFile.toFile(), shelley);
        Path byronFile = genesis.resolve("byron-genesis.json");
        var byron = (ObjectNode) JSON.readTree(byronFile.toFile());
        byron.put("startTime", start.getEpochSecond());
        ((ObjectNode) byron.get("protocolConsts")).put("k", K);
        JSON.writeValue(byronFile.toFile(), byron);
        var hashes = JSON.createObjectNode();
        try (var files = Files.list(genesis)) {
            for (Path file : files.sorted().toList()) {
                hashes.put(file.getFileName().toString(), sha256(file));
            }
        }
        JSON.writeValue(evidence.resolve("genesis-sha256.json").toFile(), hashes);
        return start;
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private void checkChain(Path evidence, boolean fork) throws Exception {
        byte[] previous = null;
        boolean crossed = false;
        int spends = 0;
        try (var files = Files.list(work.resolve("db/immutable"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".chunk")).sorted().toList()) {
                byte[] chunk = Files.readAllBytes(file);
                for (int offset = 0; offset < chunk.length; ) {
                    CborSpan item = CborSpan.at(chunk, offset);
                    offset += item.length();
                    RawBlock block = RawBlock.of(item.bytes());
                    var header = block.rawHeader();
                    if (previous != null) assertArrayEquals(previous, header.prevHash().orElseThrow());
                    assertEquals(fork && header.slot() >= EPOCH_LENGTH ? 8 : 7, item.get(0).asLong());
                    // The node advertises its supported version before and after enactment.
                    assertEquals(12, header.protocolMajor());
                    assertEquals(786704, header.protocolMinor());
                    assertArrayEquals(header.bodyHash(), block.bodyHash());
                    if (block.txCount() != 0) {
                        assertTrue(fork && crossed);
                        assertEquals(1, block.txCount());
                        assertEquals(TX_ID, HexFormat.of().formatHex(block.tx(0).txId()));
                        assertEquals(0, block.invalidTxIndexes().length);
                        Files.write(evidence.resolve("spend.cbor"), item.bytes());
                        spends++;
                    }
                    assertTrue(block.leiosCertificate().isEmpty());
                    if (!crossed) {
                        if (header.slot() >= EPOCH_LENGTH) {
                            assertNotNull(previous);
                            crossed = true;
                        }
                        Files.write(evidence.resolve(crossed ? "after.cbor" : "before.cbor"), item.bytes());
                    }
                    previous = header.hash();
                }
            }
        }
        assertEquals(fork ? 1 : 0, spends);
        assertTrue(crossed, "Missing immutable boundary blocks");
    }

    private JsonNode query(Path cli, Path output, String query, String... options) throws Exception {
        var process = new ProcessBuilder(cli.toString(), "latest", "query", query,
                "--testnet-magic", "42", "--socket-path", "n.sock");
        process.command().addAll(List.of(options));
        execute(output, process);
        return JSON.readTree(output.toFile());
    }

    private void execute(Path output, ProcessBuilder builder) throws IOException, InterruptedException {
        assertEquals(0, runCommand(output, builder), builder.command().toString());
    }

    private int runCommand(Path output, ProcessBuilder builder) throws IOException, InterruptedException {
        Process child = builder.directory(work.toFile()).redirectOutput(output.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "Timed out " + builder.command());
            return child.exitValue();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
