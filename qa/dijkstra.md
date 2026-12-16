# Dijkstra and Linear Leios qualification

Track [issue 239](https://github.com/bloxbean/yano/issues/239) and
[ADR-066](../adr/066-dijkstra-and-linear-leios.md). No network is approved for
Dijkstra operation. Retain the existing Byron through Conway release checks.

## Reproduce the evidence

Use the repository's pinned Yaci `0.5.0-pre18-c6c1f43-SNAPSHOT` and CCL
`0.8.0-pre9-SNAPSHOT`. Record resolved artifact hashes with each release. A snapshot
coordinate alone does not identify its contents. Requalify after any dependency,
wire format, genesis, crypto library or protocol parameter change.

```sh
qa/release-qa.sh --only epoch-crossing-jvm,dijkstra-reference-jvm
./gradlew :ledger-conformance:test --tests '*DijkstraReferenceBlockTest' verifyCardanoClientLibAlignment
```

Use `CARDANO_NODE_CACHE` as described in [testkit](../testkit/README.md).
The opt-in job saves JUnit evidence, node versions, genesis digests, original blocks
and the duplicate submission verdict under the run's `runs/dijkstra-reference-jvm`.
Do not publish node working directories or signing keys. The Haskell node produces
both live chains. Yano's checks against the [pinned captures](../ledger-conformance/src/test/resources/dijkstra/README.md)
are offline.

| Reference | What a passing run establishes | What still needs evidence |
|---|---|---|
| Yano JVM Conway devnet | The existing producer crosses two short epochs | Native, Docker, consumer and public network regressions |
| Haskell 11.2.0 local devnet | Conway control, forced transition at epoch 1, spend and replay rejection | Enacted PV12 and identical Yano state |
| DijkstraNet, magic 6 | Ten-field header and unified body verification | Live independent validation |
| Musashi w49, magic 164 | Twelve-field headers, 31,395 announcement, 31,396 companion, 236 ordered IDs and exact replies | The predecessor's own EB, historical committee, continuous failover and ledger replay |

### Run evidence

On 2026-12-15, release QA run `20261215-193204` passed both selected JVM
jobs. The reference job ran 34 cases including both Haskell devnets using
cardano-node 11.2.0 at `dac0d7ab2dfdee1f9eda901589e3c6ac8eaa1899`.
The negative submission received `DijkstraApplyTxError (AllInputsAreSpent ...)`.
The node version in the general QA report refers to the separate harness node.
Use the copied fork and control version files for this job.

The following SHA-256 values fingerprint the relevant classes in this run's
JVM jar. Compare the resolved jar as well as the snapshot version when
investigating a discrepancy.

| Class in the JVM distribution | SHA-256 |
|---|---|
| CCL RawBlockBody | `980d9fd0656d2985837f74904a74953e5c72ea32d93978066094d8d3cf5e435e` |
| Yaci BlockSerializer | `5c7b02d52477a471c417b849f2d4a5b6037d6c874088a53144f37f231e448717` |

## Role gates

| Role | Available evidence | Release blocker |
|---|---|---|
| Follower | Stop and recovery, ledger component tests, offline rollback and replay, generated BLS tests | Complete M1–M6, including enactment, reward and committee rotation, independent proofs, full ledger predicates, live failover and state comparison |
| Submission | Revalidation preserves signed bytes, child spends evict conflicts | M7 overlays, per-body evaluation and remote acceptance. The catalog engines decline PV12. The local JuLC experiment below exercises the machine separately |
| Relay | V15 ceiling and byte-exact offline subsets | M8 live protocols 18 and 19, V16 submission and handshake interoperability, retention and query compatibility |
| Producer | Ordered 236-entry commitment and independent byte limits | M9 writer, KES and vote safety, isolated multi-epoch reference acceptance and operator review |

The production check is separate because the catalog CCL snapshot writes the wrong
body. It emitted 93 bytes for the reference spend whose header commits to 97.
Run the following before enabling a producer. Require the size, hash and complete
block bytes to match.

```sh
./gradlew -Dyano.qualifyDijkstraWriter=true :runtime:test --tests '*EndorserCandidateTest.cclMust*'
```

## Live Musashi and local dependencies

The opt-in test uses the public relay on magic 164 and a temporary database.
It fetches the announcing parent and verifies the captured 31,396 block and 236
endorsed transactions. The first stored body is the standalone block 31,397.
It then checks a multi-batch EB at 31,399 with 1,518 transactions, reopens the
database, reconnects through 31,401, rolls back to 31,398 and requires identical
companion bytes after replay. It checks data availability and storage only.

[CCL #774](https://github.com/bloxbean/cardano-client-lib/pull/774) at
`2ac804b1` passed the 97-byte writer gate and live test locally. Publish the
snapshot to Maven Local and run the following to use it throughout the app.

```sh
./gradlew -PuseMavenLocal=true -PlocalCclVersion=0.8.0-pre9-dijkstra-writer-SNAPSHOT \
  -Dyano.musashi=true -Dyano.qualifyDijkstraWriter=true verifyCardanoClientLibAlignment \
  :runtime:test --rerun --tests '*MusashiSyncTest' --tests '*Endorser*Test'
```

To exercise the Java machine and the reference-script estimation path together,
publish [CCL #775](https://github.com/bloxbean/cardano-client-lib/pull/775)
at `a4b99499` and [JuLC #395](https://github.com/bloxbean/julc/pull/395) at
`cf05186a`. These include the writer and VM changes. Run each command in its
own checkout. Update the JuLC commit suffix after rebuilding another revision.

```sh
# CCL
./gradlew -PskipSigning -Pversion=0.8.0-pre9-dijkstra-ref-SNAPSHOT publishToMavenLocal

# JuLC
./gradlew -Pversion=0.1.0-pre22-dijkstra-ref-SNAPSHOT \
  -PcardanoClientLibVersion=0.8.0-pre9-dijkstra-ref-SNAPSHOT \
  :julc-core:publishToMavenLocal :julc-vm:publishToMavenLocal :julc-bls:publishToMavenLocal \
  :julc-ledger-api:publishToMavenLocal :julc-compiler:publishToMavenLocal \
  :julc-stdlib:publishToMavenLocal :julc-vm-java:publishToMavenLocal \
  :julc-cardano-client-lib:publishToMavenLocal

# Yano
./gradlew -PuseMavenLocal=true -PlocalCclVersion=0.8.0-pre9-dijkstra-ref-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-cf05186a-SNAPSHOT \
  -Dyano.qualifyJulcDijkstra=true -Dyano.qualifyDijkstraWriter=true -Dyano.musashi=true \
  :runtime:test --tests '*TransactionValidationServiceTest' --tests '*MusashiSyncTest' \
  --tests '*EndorserCandidateTest' --tests '*EndorserStoreTest' \
  :script-evaluators:test :ledger-rules:test verifyCardanoClientLibAlignment
```

The guard has no script witness. The runtime supplies the V4 reference from
the caller's resolved UTxO, then clears the scope. At synthetic unit prices,
the guard consumes five memory units and five steps. This exercises estimation.
Ledger validation requires independent contexts and real network budgets.

The 2026-12-16 run passed 495 tests. Two Amaru loader cases were skipped.
The table identifies the actual local JARs used for the run. Rebuilding a
snapshot can change its digest.

| Local artifact | SHA-256 |
| --- | --- |
| `cardano-client-core-api` | `ec3de3187c4dbc2f1e514250a59109e4ae185b86cc3dbfc24faaf679ae644822` |
| `cardano-client-ledger-cbor` | `eace925f44bf8e59b64536708d04a9f135211d62eaf18502fd177d85725fdf27` |
| `julc-cardano-client-lib` | `b28f68f930815c471d0611627e553170cc65bf3d30e2f811d6c04728b6be09dd` |
| `julc-vm-java` | `83c5b1c489cb61c85d1516150f8fa997f3ad3313e5b7e229615d9bec9b995bca` |

These overrides require the exact artifacts in Maven Local. Leave them unset
for normal builds. The release catalog and the era gates remain unchanged.

### Supervised Musashi peer

Publish [Yaci #285](https://github.com/bloxbean/yaci/pull/285) at `e830c392` with
`./gradlew -PskipSigning publishToMavenLocal`. Use the CCL and JuLC builds above.

```sh
./gradlew -PuseMavenLocal=true -PlocalYaciVersion=0.5.0-pre18-e830c39-SNAPSHOT \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-ref-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-cf05186a-SNAPSHOT \
  -Dyano.musashi=true :runtime:test --rerun --tests '*MusashiSyncTest'
```

The second test uses the raw probe only to bootstrap through 31,397.
A connection-tracked PeerSession then follows at least 35 more bodies, stops,
reopens RocksDB and follows from the durable body cursor. After rewind to
31,398 a fresh peer has to recover the announcing parent by hash for its
first certificate. The test compares the full 31,399 companion and verifies
that each stopped session releases its connection. This tests a bounded
range. Stake signatures, ledger replay and sustained tip following remain open.

## Upgrade and recovery

1. Record the network, genesis hashes, executable and dependency hashes, schema,
   selected header and durable body points, and ledger cursors. Stop writes and
   back up the database, configuration and matching binary together. Rehearse
   restoration on a separate copy before upgrading.
2. At a capability stop, preserve the offending point and reason. Verify the last
   supported body and the parent chain. A selected header can be ahead of the
   durable body. Do not bypass the stop by disabling checks or editing metadata.
3. An absent, pruned, wrong-parent or corrupt companion is a failed complete read.
   Restore a verified pre-fork snapshot or rewind to a known complete point within
   the retained rollback window. Otherwise resync into a fresh store. Keep the
   node offline until every cursor agrees. An incompatible point-hash change
   requires a fresh store.
4. For downgrade, restore the matching pre-upgrade binary and backup together.
   Do not open a store containing Dijkstra state with an older executable.
   Rehearse preview and pre-production before a mainnet rollout.

## Outstanding measurements

Use the same machine, data range, peer set, cache state and JVM flags for both
revisions. Record per-point request, data-ready, apply-start and commit times.
Report p50, p95 and p99 fetch wait and apply latency, bytes buffered and retained,
blocks and transactions per second, memory high-water mark, disk growth and rewind
time. Separate missing data, failed peers, certificate failures, rejected transactions,
unavailable checks and skipped work. Compare ledger and index digests after restart
and rewind. No live latency budget or release threshold follows from offline tests.

## Offline storage sample

After a JVM release QA build, run from the repository root.

```sh
jar=qa/work/bin/yano.jar
classes=qa/work/endorser-replay
javac -proc:none -cp "$jar" -d "$classes" qa/tools/EndorserReplay.java
java -Xms512m -Xmx512m -cp "$classes:$jar" org.yanoproject.runtime.chain.EndorserReplay
```

The sample used the JVM distribution built from the M9 stack at `8f1e44f91`
on Darwin arm64, OpenJDK 25.0.2, a fixed 512 MiB heap, 20 warmups and 100
single-threaded iterations. It repeatedly started from the prepared 31,395
predecessor. The companion occupied 316,672 bytes, including the announcing
header, original references and the 307,036 bytes of transaction payload.
The figures are nearest-rank percentiles from one development machine.

| In-memory operation | p50 ms | p95 ms | p99 ms |
|---|---:|---:|---:|
| Verify and store the companion with its child | 6.484 | 12.546 | 15.470 |
| Read, verify and assemble the complete block | 6.072 | 9.015 | 10.718 |
| Rewind the child and companion | 0.055 | 0.095 | 0.139 |

The sample excludes BLS and script validation, subscriber state, network waits,
disk writes and process restart. Use it to reproduce the workload only.
