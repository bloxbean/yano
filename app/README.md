# Yano App

Quarkus-based wrapper for Yano with two built-in profiles:

- **Relay mode** (default) — connects to preprod and serves chain data on port 13337
- **Devnet mode** — standalone block producer with genesis funds and configurable protocol parameters

## Prerequisites

- Java 25 (Temurin for JVM builds or Oracle GraalVM 25.3 for native image builds)

## Build

```bash
./gradlew :app:quarkusBuild -x test
```

### Dijkstra dependency checks (ADR-066 M0.2)

Run these from the repository root. The first command compares catalog coordinates and writes
`app/build/reports/adr066/dependencies.tsv` with SHA-256 for Yaci core, CCL ledger-cbor and
transaction-spec, JuLC VM and both Scalus libraries. The downstream check compares these exact
JARs with the staged consumer. Use a fresh staging directory. Run the native check against the
`lib` directory produced by the current Quarkus native build before cleaning the build tree.

```bash
./gradlew :app:verifyDijkstraDependencies verifyCardanoClientLibAlignment
./gradlew :app:appCoreConsumerCheck "-PstagingRepository=file://$(mktemp -d)"
# After building :app:yanoNativeDistZip with native packaging enabled
./gradlew :app:verifyDijkstraDependencies -PnativeInputLib=app/build/yano-native-image-source-jar/lib
```

The native check fails on absent, duplicate or different inputs. The consumer uses its configured
resolution rules. [#274](https://github.com/bloxbean/yano/pull/274) covers unforced CCL alignment.
The [reference evidence](../ledger-conformance/src/test/resources/dijkstra/README.md) records the
development snapshots. Repeat these checks when snapshots move.

| Dependency | Demonstrated by the wire cases | Still required before enabling the role |
|---|---|---|
| CCL | Raw block, header and ordered EB references | Strict PV12 validation in each context and unified writing |
| Yaci | Client decoding and mapping fetched EB transactions | Ordered delivery through Yano's peer client and server codecs |
| JuLC | JVM dependency resolution | PV12 profiles, V4 execution and estimation tracked by ADR-066 J1–J5 |
| Scalus | JVM dependency resolution | Separate Dijkstra verdict and execution parity before selecting it |

## Quick Start — Devnet Mode

`./yano.sh start:devnet` runs Conway. For an experimental single-node PV12
chain, run `./yano.sh start:devnet-dijkstra`. See the [separate data
directories and verification steps](../qa/dijkstra.md#standalone-dijkstra-devnet).


Runs a local block producer (protocol magic 42) with pre-funded genesis addresses:

```bash
cd app
./start-devnet.sh
```

Verify the node is running and producing blocks:

```bash
# Chain tip
curl http://localhost:7070/api/v1/node/tip

# Latest block
curl http://localhost:7070/api/v1/blocks/latest

# Protocol parameters
curl http://localhost:7070/api/v1/epochs/latest/parameters
```

Submit a transaction (hex-encoded CBOR):

```bash
curl -X POST http://localhost:7070/api/v1/tx/submit \
  -H "Content-Type: text/plain" \
  -d '<hex-encoded-tx-cbor>'
```

Submit a transaction (raw CBOR bytes):

```bash
curl -X POST http://localhost:7070/api/v1/tx/submit \
  -H "Content-Type: application/cbor" \
  --data-binary @tx.cbor
```

Query UTXOs for an address:

```bash
curl http://localhost:7070/api/v1/addresses/<address>/utxos
```

Query transaction inputs/outputs:

```bash
curl http://localhost:7070/api/v1/txs/<txHash>/utxos
```

## Quick Start — Relay Mode

Connects to the Cardano preprod network (protocol magic 1) and syncs blocks:

```bash
cd app
./start.sh
```

Verify:

```bash
curl http://localhost:7070/api/v1/node/tip
```

## Native Image

Build and run with GraalVM native image:

```bash
./gradlew :app:build -Dquarkus.profile=native

cd app
./start.sh --native
./start-devnet.sh --native
```

## Configuration

### Profiles

| Profile | Mode | Client | Server | Block Producer | Remote |
|---------|------|--------|--------|----------------|--------|
| *default* | Relay | enabled | enabled (13337) | disabled | preprod (magic 1) |
| `devnet` | Block Producer | disabled | enabled (13337) | enabled | magic 42 |

Activate the devnet profile:

```bash
java -Dquarkus.profile=devnet -jar build/yano.jar
```

### Key Properties

| Property | Default | Description |
|----------|---------|-------------|
| `quarkus.http.port` | 7070 | REST API port |
| `yano.server.port` | 13337 | N2N server port |
| `yano.remote.host` | preprod-node.world.dev.cardano.org | Upstream relay host |
| `yano.remote.port` | 30000 | Upstream relay port |
| `yano.remote.protocol-magic` | 1 | Network protocol magic |
| `yano.storage.path` | ./chainstate | RocksDB storage directory |
| `yano.block-producer.block-time-millis` | 0 | Block production interval in ms; `0` means derive from genesis (`shelley-genesis.slotLength`). |
| `yano.block-producer.script-evaluator` | `scalus` | Plutus script evaluator (`scalus`, or `aiken` on the JVM) |

### Script Evaluator

The node supports two Plutus script evaluators for the `/utils/txs/evaluate` endpoint:

| Evaluator | Default in | Description |
|-----------|-----------|-------------|
| `aiken` | JVM (jar) only | Uses Aiken's UPLC evaluator via JNA. Does not work with native image. |
| `scalus` | JVM and native image | Pure JVM evaluator and the packaged default. |

When using `bin/yano.sh`, native launches explicitly select `scalus`; JVM
launches use the packaged `scalus` default unless configuration overrides it.

To override, set the property in `config/application.yml`:

```yaml
yano:
  block-producer:
    script-evaluator: scalus   # or aiken
```

Or pass it as a system property:

```bash
-Dyano.block-producer.script-evaluator=scalus
```

### Config Files

| File | Purpose |
|------|---------|
| `config/shelley-genesis.json` | Shelley genesis (networkMagic, epochLength, initialFunds) |
| `config/byron-genesis.json` | Byron genesis (optional, nonAvvmBalances) |
| `config/protocol-param.json` | Protocol parameters (includes PlutusV1/V2/V3 cost models) |

## Testing

The app has three test tiers: unit, integration, and end-to-end (e2e).

### Unit Tests

```bash
./gradlew :app:test
```

Runs standard unit tests. The `integration` and `e2e` tags are automatically excluded.

### Integration Tests

```bash
./gradlew :app:integrationTest
```

Runs tests tagged with `@Tag("integration")`. These require a running devnet instance (`cd app && ./start-devnet.sh`).

### E2E Tests

End-to-end tests exercise the full app (transaction submission, script evaluation, REST APIs, devnet features). The tests auto-start a devnet instance via `@QuarkusTest` — no manual setup needed.

**Run (auto-start devnet):**

```bash
./gradlew :app:e2eTest
```

**Run against an external instance:**

```bash
./gradlew :app:e2eTest -Dyano.e2e.baseUrl=http://localhost:7070/api/v1/
```

**Test coverage (35 tests across 7 classes):**

| Class | Coverage |
|-------|----------|
| `SimplePaymentE2ETest` | ADA transfers, multi-output transactions, CIP-20 metadata |
| `AlwaysTrueScriptE2ETest` | PlutusV2 always-true script lock and unlock |
| `ReferenceScriptV2E2ETest` | PlutusV2 reference script attach and spend |
| `ReferenceScriptV3E2ETest` | PlutusV3 reference script attach and spend |
| `NativeScriptMintE2ETest` | Native script token minting, transfer, and burn |
| `ApiEndpointsE2ETest` | REST API validation (blocks, UTXOs, transactions, epochs, protocol params) |
| `DevnetApiE2ETest` | Devnet APIs (fund, snapshot/restore, time advance, rollback, genesis download) |

**Adding new e2e tests:**

1. Extend `BaseE2ETest`
2. Annotate the class with `@Tag("e2e")`
3. Implement `getAccountBaseIndex()` returning a unique range (check existing classes to avoid collisions)
4. Use `fundAddress()` and `waitForTransaction()` helpers from `BaseE2ETest`

## REST API Endpoints

All endpoints are under `/api/v1`. Responses match [yaci-store](https://github.com/bloxbean/yaci-store) JSON format where applicable.

### Node Management

| Method | Path | Description |
|--------|------|-------------|
| GET | `/node/status` | Node running status |
| POST | `/node/start` | Start the node |
| POST | `/node/stop` | Stop the node |
| GET | `/node/tip` | Current chain tip |
| GET | `/node/config` | Node configuration |
| GET | `/node/protocol-params` | Current protocol parameters |
| POST | `/node/recover` | Recover chain state |

### Blocks

| Method | Path | Description |
|--------|------|-------------|
| GET | `/blocks/latest` | Latest block (height, slot, epoch, txCount, fees, output) |

### Transactions

| Method | Path | Description |
|--------|------|-------------|
| POST | `/tx/submit` | Submit transaction (`application/cbor` or `text/plain` hex) |
| GET | `/txs/{txHash}/utxos` | Transaction inputs and outputs |

### UTXOs

| Method | Path | Description |
|--------|------|-------------|
| GET | `/addresses/{address}/utxos` | UTXOs by address |
| GET | `/utxos/{txHash}/{index}` | Specific UTXO by outpoint |
| GET | `/credentials/{paymentCredential}/utxos` | UTXOs by payment credential |

### Epochs

| Method | Path | Description |
|--------|------|-------------|
| GET | `/epochs/latest` | Current epoch info |
| GET | `/epochs/latest/parameters` | Current protocol parameters |
| GET | `/epochs/{number}/parameters` | Protocol parameters by epoch |

### Devnet

| Method | Path | Description |
|--------|------|-------------|
| POST | `/devnet/rollback` | Trigger a controlled rollback (devnet mode only) |

**Rollback request** — exactly one of `slot`, `blockNumber`, or `count` must be provided:

```bash
# Rollback to a specific slot
curl -X POST http://localhost:7070/api/v1/devnet/rollback \
  -H "Content-Type: application/json" \
  -d '{"slot": 1234}'

# Rollback to a specific block number
curl -X POST http://localhost:7070/api/v1/devnet/rollback \
  -H "Content-Type: application/json" \
  -d '{"blockNumber": 10}'

# Rollback N blocks behind current tip
curl -X POST http://localhost:7070/api/v1/devnet/rollback \
  -H "Content-Type: application/json" \
  -d '{"count": 3}'
```

The rollback goes through the full standard rollback flow: ChainState rollback, RollbackEvent (UTXO delta unwind), and `Rollbackward` notification to connected n2n clients (e.g. yaci-store).

### Other

| Method | Path | Description |
|--------|------|-------------|
| GET | `/status` | Sync status |
| GET | `/q/health/ready` | Health check |
| GET | `/q/swagger-ui` | Swagger UI (interactive API explorer) |

## Swagger UI

An interactive API explorer is available at `/q/swagger-ui` when the node is running. The complete OpenAPI spec is at `/q/openapi`.

The endpoints are published in groups (ADR-040). Swagger UI shows a **Select a definition** drop-down in the top bar; **Core API** is selected by default. Each group is also available as its own OpenAPI document:

| Group | OpenAPI document | Contents |
|-------|------------------|----------|
| Core API (default) | `/q/openapi-core` | Blocks, transactions (`/tx/submit`, `/txs`), UTXOs, accounts, epochs, genesis, governance, network, scripts, `/status`, `/utils/txs/evaluate`, read-only `/node/{status,tip,protocol-params}` |
| Devnet API | `/q/openapi-devnet` | `/devnet/...` (rollback, snapshots, faucet, time travel) |
| Admin API | `/q/openapi-admin` | Node lifecycle (`/node/start`, `/node/stop`, `/node/recover`, `/node/config`, ...), `/plugin-operations`, `/api/debug/...` |
| All APIs | `/q/openapi` | Everything (unchanged) |

Grouping only affects documentation — every route keeps its existing path. A new resource class is assigned to a group with `@Extension(name = ApiGroup.<GROUP>, value = "")` (see `app-core/src/main/java/.../app/api/ApiGroup.java`); the `ApiGroupOpenApiTest` fails if an endpoint belongs to no group.

To disable Swagger UI in production, set the environment variable:

```bash
YANO_SWAGGER_UI_ENABLED=false
```

Or pass the system property:

```bash
-Dquarkus.swagger-ui.always-include=false
```

## Integration with yaci-store

To use this node with [yaci-store](https://github.com/bloxbean/yaci-store):

1. Start the devnet node: `./start-devnet.sh`
2. Point yaci-store at `localhost:13337` with protocol magic `42`
3. The following endpoints are compatible with yaci-store's `BFBackendService`:
   - `GET /api/v1/blocks/latest`
   - `GET /api/v1/txs/{txHash}/utxos`
   - `GET /api/v1/addresses/{address}/utxos`
   - `GET /api/v1/epochs/latest/parameters`
   - `POST /api/v1/tx/submit`
