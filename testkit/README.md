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
parent of `cardano-node-11.2.0/bin` containing the matching node and CLI. Verify the archive
against the [release checksums](https://github.com/IntersectMBO/cardano-node/releases/tag/11.2.0).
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

The [11.2.0 genesis template](https://github.com/IntersectMBO/cardano-node/blob/dac0d7ab2dfdee1f9eda901589e3c6ac8eaa1899/configuration/cardano/testnet-template-dijkstra.json)
is vendored unchanged under `src/test/resources/dijkstra`. The release binary identifies
the following library versions. Revisions come from the matching
[Cardano Haskell Packages sources](https://github.com/IntersectMBO/cardano-haskell-packages/tree/e248b28ddbf79a277fd31b4ac6903720be087d54/_sources).

| Component | Version | Revision |
|---|---|---|
| cardano-node | 11.2.0 | `dac0d7ab2dfdee1f9eda901589e3c6ac8eaa1899` |
| cardano-ledger-dijkstra | 0.4.0.0 | `54e24ba4858b5f5cb4c5f6f0adfa3d7cae669b7a` |
| ouroboros-consensus | 5.2.0.0 | `952b7020172dd7ab135b66e736da070309b47909` |
| ouroboros-network | 2.0.0.0 | `4646039f05eb809bd5252af17121644ec1dc0c2c` |
| plutus-ledger-api | 1.71.0.0 | `261766ad1d582bce8c86bad1af7a3b0e5355b21c` |

The ledger's `eras/dijkstra/impl/cddl/data/dijkstra.cddl` SHA-256 is
`a34ac77a567eb41054e8ca756a66449e95919e4dbf339b5750b0d8a87807b3d1`.
Its BLS key/proof sizes are 96/48 bytes and the genesis carries 251 V4 parameters.
Keep the [active Leios capture](../ledger-conformance/src/test/resources/dijkstra/README.md)
separate. Musashi w49 uses 192/96 and 369 respectively.
The w49 x86_64 Linux release archive (SHA-256
`4848c5a900ab9fad426d3530c44914a99aeaa2cf217f0cb00d5c59cf22296186`)
identifies plutus-ledger-api 1.73.0.0 in its node binary, corresponding to Plutus
`889179340895f53f3fbf00502d220fedfbb5b737` in the same package index.
