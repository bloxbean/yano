---
name: test-haskell-dijkstra-sync
description: Run the private cardano-node 12.0.1 Conway PV11 to Dijkstra PV12 governance fork through a Yano JVM or native relay. Use for Dijkstra sync, hard-fork regression checks and standalone PV12 devnet production.
---

# Conway to Dijkstra through Yano

Run from the Yano repository. Use the JDK and QA dependencies in `qa/README.md` and
the current dependency pins in `qa/dijkstra.md`. Native runs also need
`QA_GRAALVM_HOME`. Check for an existing release QA run and wait for it to finish.
The jobs share the harness ports and cached builds.

Prepare the Haskell fixture with the 12.0.1 binary and genesis. The installer
may reuse a newer local binary. If the revision differs, use a separate
worktree containing 12.0.1 or set `HASKELL_NODE_DIR` to a prepared 12.0.1 fixture.
Verify the node and CLI revision `3d11801b2dbec354dfcd66943981f553a6b0093b`.
Use fresh private databases. Version 12.0.1 reads the Dijkstra genesis on every network
and offers N2N V16 and N2C V24 without experimental flags. The node reports
software tag `786704` separately from the enacted protocol version. Confirm
the ledger is still at PV11 before enactment. Check that Yano omits
`min_pool_margin` at PV11 and reports zero on entry to PV12, matching the
12.0.1 genesis and the bundled cardano-cli 12.0.0.0. For the multi-pool scenario,
check each committee pool ID and BLS key against the corresponding registration.
Keep ordinary Conway-only coverage in `test-haskell-sync`.

```bash
HASKELL_NODE_VERSION=12.0.1 bash scripts/haskell-compatibility/setup-haskell-test-node.sh
qa/release-qa.sh --only haskell-dijkstra-sync-jvm,haskell-dijkstra-sync-native
```

The governance scenario runs a Haskell producer, a Yano relay and a Haskell
receiver. For a single Yano producer starting directly at PV12 use the
following command. Haskell only observes the locally produced blocks.

```bash
qa/release-qa.sh --only haskell-dijkstra-devnet-jvm,haskell-dijkstra-devnet-native
```

Report epochs 0, 1 and 2 from `runs/haskell-dijkstra-devnet-*/`, including
the payment, rejected replay and post-restart output. Both scenarios use
the [12.0.1 template](https://github.com/IntersectMBO/cardano-node/blob/3d11801b2dbec354dfcd66943981f553a6b0093b/configuration/cardano/testnet-template-dijkstra.json).

For JVM Leios production select the exact roles being tested.

```bash
qa/release-qa.sh --only haskell-dijkstra-leios-jvm,haskell-dijkstra-multi-jvm,haskell-dijkstra-mixed-jvm
qa/release-qa.sh --only haskell-dijkstra-live-jvm,haskell-dijkstra-dual-jvm,haskell-dijkstra-cross-jvm
qa/release-qa.sh --only haskell-dijkstra-fork-issuer-jvm
qa/release-qa.sh --only haskell-dijkstra-fork-batch-jvm,haskell-dijkstra-fork-batch-native
```

For fork-issuer, fork-batch and fork-leios, check the same Yano producer behind the Haskell relay.
Require exact Yano block hashes in the relay's selected chain in both
Conway and Dijkstra, and propagation upstream after the fork. For fork-batch require two independently signed children per
batch, rejection of both replays and matching outputs by child ID on 12.0.1.
Check the proposal and ratification, the deposit refund, all reward balances
and the two parent fees at epoch three. Keep SDK compatibility on Conway.
Use `./gradlew :testkit:test :testkit-ccl:test` for embedded PV12 client checks.

For direct PV12 runs report the role
matrix in `qa/dijkstra.md`. Require an EB transaction on both
Yano nodes and the same certified hash on the 12.0.1 chain. Check the replay,
epoch checkpoints through epoch five and post-restart UTxO. For multi,
check through epoch nine. Require certification before and after BLS
rotation, ordinary inclusion during the outage, and the same pool and
voting history after the second voter comes back. For dual and
cross runs verify each independent issuer produced blocks. Keep any
ordinary preemptions separate from the certificate proof. Retain failures
and report incomplete qualification. These fixtures use private keys only.

For native coverage select any of the six direct PV12 jobs with the
`-native` suffix. Multi must refuse startup with a missing vote journal and
recover with the original journal. Require HTTP 503 and Yano status DOWN
in `missing-journal-health.json` during the outage. Diagnostics stay
available. For certification after enactment use

```bash
qa/release-qa.sh --only haskell-dijkstra-fork-leios-jvm,haskell-dijkstra-fork-leios-native
```

For fork-leios, check magic 4242, validation starting in Conway, Yano
production on both sides, no premature voting, and no Yano restart.
Verify that the independent receiver adopted the certifying hash and
the epoch-six UTxO agrees. Use `test-leios-partition` to switch branches during
voting and `test-leios-rollback` for deterministic replay and restart tests.

For first-time BLS activation after the fork, run
`qa/release-qa.sh --only haskell-dijkstra-fork-enroll-jvm,haskell-dijkstra-fork-enroll-native`.
Require the same chain database across the epoch-three restart, a new
journal only after the key is configured, and a payment certified by
both pools. Check the receiver hash and epoch-six UTxO as above.

For one runtime select its ID. For the companion forced-fork control and
offline ledger tests use `qa/release-qa.sh --categories dijkstra`. The forced
control retains PV10. Only the governance run proves enactment of PV12.

Wait for completion. If preflight exits 3, report the missing tool or busy port.
Keep all voting thresholds and generated funding keys confined to the private
fixture. Use the harness to stop its own processes.

For the governance scenario read the selected results and `runs/haskell-dijkstra-sync-*/` under the run
directory. Report the pinned revision, both Conway checkpoints, the Dijkstra
transition and subsequent boundary, transaction and replay verdicts, and
paths to the HTML and Markdown reports. For failures inspect the producer,
Yano and receiver logs in order. Record the first divergent epoch, block
and field. The sync job uses ordinary blocks. Record private
certification and public Musashi evidence separately.
