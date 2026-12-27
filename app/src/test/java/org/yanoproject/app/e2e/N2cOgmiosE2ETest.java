package org.yanoproject.app.e2e;

import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.yanoproject.api.config.YanoPropertyKeys;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A real Ogmios v7.0.0 on a devnet's local node-to-client socket ({@code yano.n2c.socket-path}): network and ledger
 * state queries, a transaction submitted twice (the second time must be the structured rejection cardano-node gives,
 * Ogmios error 3997), the mempool monitor and chain sync. Each call must get a result, never an Ogmios error from a
 * reply it could not decode, and Ogmios must stay connected throughout.
 * <p>
 * Linux only: a Unix socket cannot cross Docker Desktop's VM on macOS. Opt in with {@code -Dn2c.ogmios.e2e=true}:
 * {@code ./gradlew :app:e2eTest --tests '*N2cOgmiosE2ETest' -Dn2c.ogmios.e2e=true}. Two modes:
 * <ul>
 *   <li>Testcontainers (default): runs Ogmios with the socket's directory bind-mounted and a node config holding the
 *   devnet's Byron and Shelley genesis, the only files Ogmios v7 reads from it.</li>
 *   <li>External: with {@code -Dn2c.ogmios.url=ws://host:port} and {@code -Dn2c.ogmios.socket=<path>} no container is
 *   started; the devnet listens on the socket Ogmios was started with (its node config must carry this devnet's
 *   genesis, magic 42) and the test talks to that Ogmios. Setting only one of the two fails the test at once.</li>
 * </ul>
 */
@QuarkusTest
@TestProfile(N2cOgmiosTestProfile.class)
@EnabledOnOs(OS.LINUX)
@EnabledIfSystemProperty(named = "n2c.ogmios.e2e", matches = "true")
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class N2cOgmiosE2ETest extends BaseE2ETest {

    /** The Ogmios release the node-to-client server was checked against. */
    static final String OGMIOS_IMAGE =
            "cardanosolutions/ogmios:v7.0.0@sha256:8892ef5f77b94f1c95427cf9f2b40e6235a32b27a8b1e378db02289f3991617f";
    private static final int OGMIOS_PORT = 1337;
    /** Ogmios's answer when the node's MEMPOOL rule finds every input already spent, as on cardano-node. */
    private static final int ALL_INPUTS_SPENT = 3997;
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http = HttpClient.newHttpClient();
    private GenericContainer<?> ogmios;

    @Override
    protected int getAccountBaseIndex() {
        return 40;
    }

    @AfterAll
    void stopOgmios() {
        if (ogmios != null) {
            ogmios.stop();
        }
    }

    @Test
    void ogmiosRunsOnTheLocalSocket() throws Exception {
        Path socket = Path.of(ConfigProvider.getConfig().getValue(YanoPropertyKeys.N2c.SOCKET_PATH, String.class));
        // Ogmios may run as another user: connecting needs write permission on the socket
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rwxrwxrwx"));
        String wsBase = externalOgmios(System.getProperty("n2c.ogmios.url"), System.getProperty("n2c.ogmios.socket"))
                ? stripTrailingSlashes(System.getProperty("n2c.ogmios.url"))
                : startOgmios(socket);
        String httpBase = wsBase.replaceFirst("^ws", "http");
        awaitConnected(httpBase, Duration.ofSeconds(90));

        Account sender = getAccount(0);
        Account receiver = getAccount(1);
        fundAddress(sender.enterpriseAddress(), 1000);

        JsonNode tip;
        try (Rpc rpc = Rpc.open(http, wsBase)) {
            tip = result(rpc, "queryNetwork/tip", null);
            assertThat(tip.path("slot").asLong()).isPositive();
            assertThat(result(rpc, "queryLedgerState/eraSummaries", null).size()).isPositive();
            assertThat(result(rpc, "queryLedgerState/protocolParameters", null).has("minFeeCoefficient")).isTrue();

            ObjectNode byAddress = JSON.createObjectNode();
            byAddress.putArray("addresses").add(sender.enterpriseAddress());
            JsonNode utxos = result(rpc, "queryLedgerState/utxo", byAddress);
            assertThat(utxos.size()).isPositive();

            ObjectNode byReference = JSON.createObjectNode();
            ObjectNode reference = byReference.putArray("outputReferences").addObject();
            reference.set("transaction", utxos.get(0).path("transaction"));
            reference.put("index", utxos.get(0).path("index").asInt());
            assertThat(result(rpc, "queryLedgerState/utxo", byReference)).hasSize(1);
        }
        assertStillConnected(httpBase, "state queries");

        Transaction tx = quickTxBuilder.compose(new Tx()
                        .payToAddress(receiver.enterpriseAddress(), Amount.ada(5))
                        .from(sender.enterpriseAddress()))
                .withSigner(SignerProviders.signerFrom(sender))
                .buildAndSign();
        String txId = TransactionUtil.getTxHash(tx);
        ObjectNode submit = JSON.createObjectNode();
        submit.putObject("transaction").put("cbor", tx.serializeToHex());
        try (Rpc rpc = Rpc.open(http, wsBase)) {
            assertThat(result(rpc, "submitTransaction", submit).path("transaction").path("id").asText()).isEqualTo(txId);
            JsonNode again = rpc.call("submitTransaction", submit);
            print("submitTransaction (again)", again);
            assertThat(again.path("error").path("code").asInt()).as(again.toString()).isEqualTo(ALL_INPUTS_SPENT);
            assertThat(again.path("error").path("data").path("error").asText()).startsWith("All inputs are spent");
        }
        assertStillConnected(httpBase, "submission");

        try (Rpc rpc = Rpc.open(http, wsBase)) {
            assertThat(result(rpc, "acquireMempool", null).path("slot").asLong()).isPositive();
            ObjectNode hasTx = JSON.createObjectNode().put("id", txId);
            assertThat(result(rpc, "hasTransaction", hasTx).isBoolean()).isTrue();
            assertThat(result(rpc, "nextTransaction", JSON.createObjectNode().put("fields", "all")).has("transaction"))
                    .isTrue();
            assertThat(result(rpc, "sizeOfMempool", null).has("transactions")).isTrue();
            assertThat(result(rpc, "releaseMempool", null).path("released").asText()).isEqualTo("mempool");
        }
        assertStillConnected(httpBase, "mempool");

        try (Rpc rpc = Rpc.open(http, wsBase)) {
            ObjectNode fromTip = JSON.createObjectNode();
            fromTip.putArray("points").addObject().put("slot", tip.path("slot").asLong()).put("id", tip.path("id").asText());
            assertThat(result(rpc, "findIntersection", fromTip).path("intersection").path("id").asText())
                    .isEqualTo(tip.path("id").asText());

            ObjectNode fromOrigin = JSON.createObjectNode();
            fromOrigin.putArray("points").add("origin");
            assertThat(result(rpc, "findIntersection", fromOrigin).path("intersection").asText()).isEqualTo("origin");
            assertThat(result(rpc, "nextBlock", null).path("direction").asText()).isEqualTo("backward");
            for (int i = 0; i < 2; i++) {
                JsonNode next = result(rpc, "nextBlock", null);
                assertThat(next.path("direction").asText()).isEqualTo("forward");
                assertThat(next.path("block").path("id").asText()).isNotEmpty();
            }
        }
        assertStillConnected(httpBase, "chain sync");
    }

    /**
     * Whether to use an Ogmios that is already running: both {@code n2c.ogmios.url} and {@code n2c.ogmios.socket} are
     * set. Only one of them set is a mistake, reported at once rather than quietly running a container instead.
     */
    static boolean externalOgmios(String url, String socket) {
        if (notBlank(url) != notBlank(socket)) {
            throw new IllegalArgumentException("An external Ogmios needs both -Dn2c.ogmios.url and -Dn2c.ogmios.socket; "
                    + "only " + (notBlank(url) ? "n2c.ogmios.url" : "n2c.ogmios.socket") + " is set.");
        }
        return notBlank(url);
    }

    /** Starts Ogmios on the socket's directory with a node config of the devnet's genesis; returns its WebSocket URL. */
    private String startOgmios(Path socket) throws IOException {
        Path ipc = socket.getParent();
        Path config = Files.createDirectories(ipc.resolve("config"));
        Files.copy(genesisFile("byron-genesis-file"), config.resolve("byron-genesis.json"));
        Files.copy(genesisFile("shelley-genesis-file"), config.resolve("shelley-genesis.json"));
        Files.writeString(config.resolve("config.json"), """
                {
                  "ByronGenesisFile": "byron-genesis.json",
                  "ShelleyGenesisFile": "shelley-genesis.json",
                  "RequiresNetworkMagic": "RequiresMagic"
                }
                """);
        for (Path p : List.of(ipc.getParent(), ipc, config)) {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        ogmios = new GenericContainer<>(DockerImageName.parse(OGMIOS_IMAGE))
                .withFileSystemBind(ipc.toString(), "/ipc", BindMode.READ_WRITE)
                .withCommand("--node-socket", "/ipc/" + socket.getFileName(), "--node-config", "/ipc/config/config.json",
                        "--host", "0.0.0.0", "--port", String.valueOf(OGMIOS_PORT))
                .withExposedPorts(OGMIOS_PORT)
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(2)));
        ogmios.start();
        return "ws://" + ogmios.getHost() + ":" + ogmios.getMappedPort(OGMIOS_PORT);
    }

    private static Path genesisFile(String key) {
        return Path.of(ConfigProvider.getConfig().getValue("yano.genesis." + key, String.class));
    }

    /** The call's result, after checking Ogmios answered with one and not with an error. */
    private static JsonNode result(Rpc rpc, String method, JsonNode params) throws Exception {
        JsonNode answer = rpc.call(method, params);
        print(method, answer);
        assertThat(answer.has("error")).as(method + " answered " + answer).isFalse();
        assertThat(answer.has("result")).as(method + " answered " + answer).isTrue();
        return answer.get("result");
    }

    private static void print(String method, JsonNode answer) {
        String text = answer.toString();
        System.out.println("[ogmios-e2e] " + method + ": " + (text.length() > 400 ? text.substring(0, 400) + "..." : text));
    }

    private JsonNode health(String httpBase) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(httpBase + "/health"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return JSON.readTree(r.body());
    }

    private void assertStillConnected(String httpBase, String after) throws IOException, InterruptedException {
        assertThat(health(httpBase).path("connectionStatus").asText())
                .as("Ogmios still connected after " + after).isEqualTo("connected");
    }

    private void awaitConnected(String httpBase, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        String last = "no answer";
        while (System.nanoTime() < deadline) {
            try {
                JsonNode h = health(httpBase);
                last = h.toString();
                if ("connected".equals(h.path("connectionStatus").asText())) {
                    return;
                }
            } catch (IOException e) {
                last = e.toString();
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("Ogmios did not report connectionStatus connected within " + timeout + ": " + last);
    }

    private static String stripTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** One Ogmios WebSocket; requests are sent one at a time, each answer read whole before the next request. */
    private static final class Rpc implements AutoCloseable, WebSocket.Listener {
        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        private StringBuilder partial = new StringBuilder();
        private WebSocket ws;

        static Rpc open(HttpClient http, String url) throws Exception {
            Rpc rpc = new Rpc();
            rpc.ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(30))
                    .buildAsync(URI.create(url), rpc).get(30, TimeUnit.SECONDS);
            return rpc;
        }

        JsonNode call(String method, JsonNode params) throws Exception {
            ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("method", method);
            if (params != null) {
                request.set("params", params);
            }
            request.put("id", method);
            ws.sendText(JSON.writeValueAsString(request), true).get(30, TimeUnit.SECONDS);
            Object got = inbox.poll(CALL_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            if (got == null) {
                throw new AssertionError("no answer to " + method + " in " + CALL_TIMEOUT);
            }
            if (got instanceof Throwable t) {
                throw new AssertionError("WebSocket failed during " + method, t);
            }
            return JSON.readTree((String) got);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                inbox.add(partial.toString());
                partial = new StringBuilder();
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            inbox.add(new IllegalStateException("Ogmios closed the WebSocket: " + statusCode + " " + reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            inbox.add(error);
        }

        @Override
        public void close() {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                ws.abort();
            }
        }
    }
}
