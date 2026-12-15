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
    private static final String REVISION = "dac0d7ab2dfdee1f9eda901589e3c6ac8eaa1899";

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
        var node = new HaskellCardanoNodeProcess(work, "11.2.0", cache);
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
                if (epoch == 1 && fork) assertEquals(251, params.at("/costModels/PlutusV4").size());
                query(cli, evidence.resolve("utxo-" + epoch + ".json"), "utxo", "--whole-utxo");
            }
        } finally {
            producer.destroy();
            if (!producer.waitFor(10, TimeUnit.SECONDS)) producer.destroyForcibly().waitFor();
        }
        checkChain(evidence, fork);
        assertEquals(JSON.readTree(evidence.resolve("utxo-0.json").toFile()),
                JSON.readTree(evidence.resolve("utxo-1.json").toFile()), "Empty blocks must preserve UTxOs");
    }

    private Instant prepare(HaskellCardanoNodeProcess node, Path evidence, boolean fork) throws Exception {
        Path source = Path.of(System.getProperty("devnet.pv10"));
        Path genesis = node.genesisDir();
        YanoGenesisFiles.copyRequiredGenesis(source, genesis);
        try (var stream = getClass().getResourceAsStream("/dijkstra/genesis-11.2.0.json")) {
            assertNotNull(stream);
            Files.copy(stream, genesis.resolve(YanoGenesisFiles.DIJKSTRA_GENESIS_FILE));
        }
        assertEquals("c7f7760ba5491cb31bff548f880410e0bf288e016e2b1646bd978d9d490a9bb7",
                sha256(genesis.resolve(YanoGenesisFiles.DIJKSTRA_GENESIS_FILE)));
        Path vrf = Files.copy(source.resolve("vrf.skey"), work.resolve("vrf.skey"));
        Files.setPosixFilePermissions(vrf, PosixFilePermissions.fromString("rw-------"));
        var config = (ObjectNode) JSON.readTree(node.buildConfigurationJson());
        config.put("UseTraceDispatcher", true);
        config.putObject("TraceOptions").putObject("").put("severity", "Info").put("detail", "DNormal")
                .putArray("backends").add("Stdout MachineFormat");
        if (fork) config.put("TestDijkstraHardForkAtEpoch", 1);
        JSON.writeValue(work.resolve("config.json").toFile(), config);
        Files.writeString(work.resolve("topology.json"), """
                {"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}
                """);
        Instant start = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 4);
        Path shelleyFile = genesis.resolve("shelley-genesis.json");
        var shelley = (ObjectNode) JSON.readTree(shelleyFile.toFile());
        shelley.put("systemStart", start.toString()).put("epochLength", EPOCH_LENGTH).put("securityParam", K);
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
                    assertArrayEquals(header.bodyHash(), block.bodyHash());
                    assertEquals(0, block.txCount());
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
        Process child = builder.directory(work.toFile()).redirectOutput(output.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "Timed out " + builder.command());
            assertEquals(0, child.exitValue(), builder.command().toString());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
