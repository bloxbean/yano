# Yano Testkit

`testkit` provides JVM integration-test helpers for running Yano devnets from
JUnit and plain Java tests. It builds on `devnet-toolkit` and keeps tests on the
same public role APIs used by embedders.

## What It Provides

- `YanoDevnetTestKit`: managed in-process devnet fixture.
- `YanoDevnetExtension`: JUnit 5 extension with parameter injection.
- `YanoDevnetTestConfig`: test-focused configuration builder.
- Helper facades for common workflows:
  - `YanoQueries`
  - `YanoAwait`
  - `YanoWallets`
  - `YanoFaucet`
  - `YanoSnapshots`
  - `YanoTime`
  - `YanoTransactions`
  - `YanoAssertions`
  - `YanoWalletAssertions`
- External-process helpers for heavier compatibility tests:
  - `YanoAppProcess`
  - `HaskellCardanoNodeProcess`
  - `YanoGenesisFiles`
  - `YanoExternalSyncAssertions`
  - `YanoAdaPotComparator`

## Storage And Lifecycle

The default test configuration uses real RocksDB-backed chain storage in a
test-owned temporary directory. The directory is removed when the fixture closes.
This keeps test behavior close to production storage while still making each
test isolated.

Supported storage modes:

- `temporaryRocksDbStorage()`: default, real RocksDB, test-owned cleanup.
- `persistentRocksDbStorage(path)`: real RocksDB at a caller-owned path.

Testkit devnet intentionally does not expose the runtime's in-memory storage
mode. RocksDB is required for the same ledger-state, epoch-parameter tracking,
snapshot, and restore behavior used by the regular devnet profile.

Always close `YanoDevnetTestKit` directly or let `YanoDevnetExtension` do it for
the test.

## JUnit Usage

```java
import org.yanoproject.testkit.devnet.YanoDevnetExtension;
import org.yanoproject.testkit.devnet.YanoDevnetTestKit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class MyDevnetTest {
    @RegisterExtension
    static YanoDevnetExtension yano = YanoDevnetExtension.devnet()
            .startNode()
            .blockTimeMillis(200)
            .epochLength(120);

    @Test
    void fundsWallet(YanoDevnetTestKit kit) {
        var wallet = kit.wallets().newWallet();

        kit.faucet().fund(wallet.address(), 10_000_000L);
        kit.time().advanceSlots(1);

        kit.assertions().nodeIsRunning()
                .wallet(wallet)
                .hasAtLeast(10_000_000L);
    }
}
```

## Plain Java Usage

```java
import org.yanoproject.testkit.devnet.YanoDevnetTestConfig;
import org.yanoproject.testkit.devnet.YanoDevnetTestKit;

try (YanoDevnetTestConfig config = YanoDevnetTestConfig.builder()
             .temporaryRocksDbStorage()
             .blockTimeMillis(200)
             .build();
     YanoDevnetTestKit kit = YanoDevnetTestKit.devnet(config)) {

    kit.start();
    var snapshot = kit.snapshots().create("initial");
    kit.time().advanceSlots(10);
    kit.snapshots().restore(snapshot.name());
}
```

## Dijkstra client tests

The default fixture starts in Conway. To run a JVM client test directly in
Dijkstra, use the packaged PV12 devnet with temporary storage and the Java/JuLC
validator. No external node or CLI is required.

```java
@RegisterExtension
final YanoDevnetExtension yano = YanoDevnetExtension.devnet().dijkstra().startNode();

@Test
void dijkstra(YanoDevnetTestKit kit) {
    kit.await().untilBlockAtLeast(1);
    assertEquals(12, kit.queries().protocolParameters(0).orElseThrow().protocolMajorVer());
}
```

Plain Java callers can use `YanoDevnetTestConfig.builder().dijkstra().build()`.
Use a separate data directory if you select persistent storage.
[The signed batch test](src/test/java/org/yanoproject/testkit/devnet/YanoDijkstraTest.java)
funds two wallets and submits a CCL transaction with an independently signed
child. The fixture exercises ordinary PV12 blocks. Use the
[private fork scenarios](../qa/dijkstra.md#issuer-activation-after-a-governance-fork)
for governance transitions and multi-node Leios voting.

## External Process Helpers

The `external` package is for slower compatibility tests that need process
boundaries:

- `YanoAppProcess` starts the Quarkus app jar and talks to its HTTP API.
- `HaskellCardanoNodeProcess` starts a Haskell `cardano-node` against a Yano
  devnet n2n port.
- `YanoGenesisFiles` copies or adapts genesis files for app/Haskell process
  tests.

These helpers are opt-in. Normal JUnit integration tests should prefer the
in-process `YanoDevnetTestKit`.

## Boundaries

The testkit does not expose `RuntimeNode`, raw `ChainState`, RocksDB handles, or
maintenance gates. Tests interact through the public `Yano` role interfaces and
focused helper facades.

Use `testkit-ccl` when a test needs a Cardano Client Lib `BackendService`.

## Conway and Dijkstra reference producer (ADR-066 M0.1)

Run `./gradlew :testkit:dijkstraDevnetTest` on a POSIX host. The existing testkit downloader
uses `~/.yaci/test` by default. For a preinstalled release, set `CARDANO_NODE_CACHE` to the
parent of `cardano-node-12.0.1/bin` containing the matching node and CLI. Verify the archive
against the [release checksums](https://github.com/IntersectMBO/cardano-node/releases/tag/12.0.1).
On macOS use locally runnable, signed binaries. The task checks the node revision and fails
if either executable, either era or the immutable boundary pair is unavailable.

Two isolated single-pool runs reuse the PV10 devnet credentials, 0.2-second slots, 60 slots
per epoch and k=4. The first stays in Conway. The second sets `TestDijkstraHardForkAtEpoch=1`.
Each run starts with a fresh system time. Inspect `testkit/build/dijkstra/{conway,fork}/`
after a successful run for per-run genesis SHA-256, tips, parameters, UTxOs, original block
envelopes and the producer log. The boundary blocks have no transactions or EBs. Compare the
last Conway block to the first Dijkstra block by parent hash, allowing empty slots.
The forced fork retains enacted PV10 while the producer advertises 12. This exercises
the era transition and body layout only. PV12 enactment needs a separate ledger reference.

After the boundary check the fork run spends a 10 ADA genesis output locked by a native
`all []` script. The submitted envelope in `src/test/resources/dijkstra/spend.json` pays
9 ADA back to that script with a 1 ADA fee. The CLI must report the new output and remove
only the original input. The harness submits the same transaction again, requires
`DijkstraApplyTxError (AllInputsAreSpent ...)`, waits for the first spend to become
immutable and checks the full UTxO set again. The test pins SHA-256 over the CLI's exact
JSON stdout for both UTxO sets and the epoch-one parameters. Changing CLI formatting
requires deliberate review. These hashes describe UTxO state, not every ledger substate.

The [12.0.1 template](https://github.com/IntersectMBO/cardano-node/blob/3d11801b2dbec354dfcd66943981f553a6b0093b/configuration/cardano/testnet-template-dijkstra.json)
is packaged from `app/config/network/devnet-dijkstra` for private devnets.
Keep supplied network files, including their limits and timings. The 12.0.1
template uses 369 V4 coefficients and `refInputsCostPerMultiAssetByte`.
Compared with 12.0.0, the only change in the epoch-one CLI output is
`minPoolMargin` moving from 0.015 to 0. The test pins the new parameter
digest and retains the spend and UTxO digests. See the
[11.2.0 captures](../ledger-conformance/src/test/resources/dijkstra/README.md)
for the original fixtures.

| Component | Version | Revision |
|---|---|---|
| cardano-node | 12.0.1 | `3d11801b2dbec354dfcd66943981f553a6b0093b` |
| cardano-ledger-dijkstra | 0.6.0.1 | `89d02d31f78cb8116866d10683f08e78c8d40e59` |
| ouroboros-consensus | 6.1.0.0 | `ea09ca5b783e3a71c3d71a131235d0fa053ab900` |
| ouroboros-network | 3.0.0.0 | `e1d9cb90f7fbc6bdf9043dc4e9bcb6d1d00d496d` |
| plutus-ledger-api | 1.73.0.0 | `889179340895f53f3fbf00502d220fedfbb5b737` |

The ledger's `eras/dijkstra/impl/cddl/data/dijkstra.cddl` SHA-256 is
`bad5deb7da2d0ac188f9672d0ebc12af3bc4b902bfc0c1666d1c7a8de9edf5de`.
BLS keys and proofs are 192 and 96 bytes respectively.
