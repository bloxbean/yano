# Dijkstra ledger conformance

Track the work in [#239](https://github.com/bloxbean/yano/issues/239) and
[ADR-066 M4.4A](../../adr/066-dijkstra-and-linear-leios.md#m44a--haskell-ledger-conformance).
Keep the W49 reference reproducible while upstream evolves. The source inventory counts
directly registered Haskell modules. Hspec generates examples at runtime and a single
example can submit many transactions.

## Review procedure

At each ledger pin change, during Dijkstra rule work and before release qualification,
compare a fresh upstream commit with the pin. Use a checkout that has both commits.

```sh
ledger=../cardano-ledger
git -C "$ledger" fetch https://github.com/IntersectMBO/cardano-ledger.git master
python3 qa/tools/dijkstra_imp.py "$ledger" --compare FETCH_HEAD
```

Omit `--compare` to list only the pin. Exit 0 means no changes in the inspected paths,
1 requests review, and 2 indicates an inventory error. Inspect the diff for changed inputs,
expected failures, fixtures, hooks and skip conditions. The script covers directly invoked Imp
sources, Dijkstra implementation tests, shared conformance sources and the project pin.
It does not resolve transitive Haskell imports. Review helper changes separately.
Record the reviewed SHA, affected examples, Yano test or outstanding gap and any excluded
cases in #239. Keep removed cases as historical regressions when applicable. Update the
pin and regenerate vectors together after review.

## W49 inventory

The [PV12 runner](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-ledger-conformance/test/Test/Cardano/Ledger/Conformance/Imp/Dijkstra.hs)
registers 42 Imp suites. The [implementation runner](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp.hs)
includes seven further Dijkstra suites. The project pins the formal specification at
`9d5f053871ff431c0fc8f552ff67767747c346d1`.

| Source | Scope | First comparison |
| --- | --- | --- |
| Dijkstra Imp (3) | SubLedger, SubUtxo, SubUtxow | Treasury, batch inputs, validity, conservation and witnesses |
| Dijkstra Imp (5) | Ledger, Utxo, Utxow, Entities, Mempool | Top-level verdict, effects, script purposes and submission policy |
| Dijkstra Imp (6) | Cert, Pool, SubDeleg, SubPool, SubGov, SubGovCert | Accounts, deposits, pool keys, proposals and votes |
| Inherited Imp (28) | Shelley 6, Allegra 1, Mary 1, Alonzo 3, Babbage 3, Conway 14 | Run with the Dijkstra environment and preserve era-specific expectations |
| Implementation only (7) | Bbody, Eb, Epoch, Ledgers, LeiosCert, Snap, Utxos | Obtain block, epoch and script fixtures separately |
| Separate formal properties | Spec/Dijkstra/Rewards.hs | Compare maxPool with and without pledge leverage |

**First drift review.** [Upstream b6e86de](https://github.com/IntersectMBO/cardano-ledger/compare/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f...b6e86de5a7867fac3c99c867551f1409dec0358a)
retains the 42 registrations. Queue the new EbBuilder suite, certificate flag mismatches,
EB reference integrity, pool re-registration and SubOutsideForecast examples for a later
pin. The conformance runner also moved to Dijkstra/Imp.hs. Do not apply these changes
silently to W49.

## Export and replay contract

1. Run the pinned Hspec suites with a fixed seed and record the complete example path,
   revision, protocol version, seed and step ordinal. Include setup transactions and epoch
   boundaries. Preserve expected conformance failures and skips with reasons.
2. Capture the [post-submit hook](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/ImpTest.hs#L1455-L1488)
   after transaction fixup and before committing state. Chain the existing formal check.
   Export globals, LEDGER environment, pre-state, final transaction CBOR including validity,
   and either resulting state or ordered Haskell failure constructors and payloads. Hash the
   artifacts. Capture NEWEPOCH separately with its own environment, state and signal.
3. Keep the Haskell outcome distinct from the formal verdict. The W49 formal comparison
   permits both implementations to reject without matching failure details. The formal
   LEDGER path also trusts the phase-2 tag. Exercise JuLC independently.
4. Decode PV12 explicitly in the existing conformance harness. Preserve original bytes,
   use the Dijkstra rules and compare the first failure, remaining failures and projected
   state independently. Compare UTxO, fees, donations, accounts and governance as available.
   Report unavailable state fields, unsupported rules and incomplete failure lists as gaps.
   Leave Conway vector interpretation and public-network activation unchanged.
5. Keep source ports, Haskell exports, formal checks, historical blocks and PRAGMA results
   separate in coverage reports. Recheck the [node-diversity corpus pins](../node-diversity/corpora.env)
   independently. When Amaru and the node-diversity suites publish Dijkstra cases, run them
   through their existing runners and cross-reference common rules without counting a case twice.

## Pinned W49 export

[Regeneration and format](../../qa/haskell/README.md) · [Compressed JSON](../src/test/resources/dijkstra/w49-imp.json.gz)

The pinned executable ran twice with seed 490012 and produced identical bytes.
Every example passed its Haskell assertions. Each step starts from its own captured
pre-state. The 172 setup transitions are included below.

| Suite | Examples | LEDGER steps | Applied | Rejected |
| --- | --- | --- | --- | --- |
| SUBLEDGER | 5 | 15 | 12 | 3 |
| SUBUTXO | 30 | 72 | 48 | 24 |
| SUBUTXOW | 66 | 186 | 123 | 63 |
| Total | 101 | 273 | 183 | 90 |

The upstream formal hook matched 183 normalized states and recorded 80 joint
rejections. Ten steps diverged under explicit upstream exceptions. These cover
the V4 integrity hash and malformed witness, and four languages each for malformed
reference scripts and invalid metadata. See formal ledger issues
[#1086](https://github.com/IntersectMBO/formal-ledger-specifications/issues/1086)
and [#1287](https://github.com/IntersectMBO/formal-ledger-specifications/issues/1287).
The other 12 steps with that flag were setup steps that agreed. No example was skipped.
These suites did not cross an epoch boundary.

## Offline replay

Run the [test](../src/test/java/org/yanoproject/ledger/conformance/blueprint/DijkstraImpTest.java)
with Java 25 and cached dependencies. The [step report](dijkstra-imp-results.md)
was generated with the local CCL and JuLC builds from the
[combined qualification](../../qa/dijkstra.md#combined-w49-qualification).

```sh
./gradlew --offline :ledger-conformance:test --tests '*DijkstraImpTest'

./gradlew --offline -PuseMavenLocal=true \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4c223e5f-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-f0ddc7e-SNAPSHOT -Dyano.qualifyJulcDijkstra=true \
  :ledger-conformance:test --tests '*DijkstraImpTest'
```

The test checks the JSON and blob digests, decodes the step's own PV12 environment
and state, and calls the same Dijkstra assessment as ledger replay. It compares each
rejection's ordered rule names, constructors and script collection reasons. For
successes it applies the effects to an overlay and compares the
[blueprint projection](../src/test/java/org/yanoproject/ledger/conformance/blueprint/FinalStateCheck.java)
plus fee and donation deltas. This includes UTxO, accounts, pool and DRep summaries,
committee members and proposal summaries. The original state and rejection CBOR
remain available for closer comparisons. Vote contents, full certificate and
proposal data, aggregate deposits, stake snapshots, block limits, script argument
bytes, costs and exact failure payloads are outside this comparison.

| Build | Applied | Single failure | Multiple failures | Unsupported | Unexpected differences |
| --- | --- | --- | --- | --- | --- |
| Local CCL and JuLC | 183 | 58 | 32 | 0 | 0 |
| Catalog | 179 | 52 | 32 | 10 | 0 |

The catalog lacks eight native-script evaluations and two JuLC evaluations for
the invalid V3 parent and V4 guard. The test requires the exact step positions and
engine explanations for each absent capability. A changed or resolved gap fails
the gate for review. The ten formal discrepancies are a separate upstream result.

The ledger-conformance workflow runs the catalog gate and uploads
`ledger-conformance/build/conformance/dijkstra-imp.md`. Use the local builds
for the full comparison before release. Regenerate the checked-in report with
`:ledger-conformance:conformanceReport --tests '*DijkstraImpTest'` and the same
local flags plus `-PamaruScenariosDir=<amaru checkout>`. The Haskell suite is
only required to refresh the corpus.

## SUBLEDGER pilot

[SubLedgerSpec.hs](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubLedgerSpec.hs)
has five examples. The [source ports](../src/test/resources/dijkstra/subledger-source.json)
use deterministic key inputs in Yano's PV12 mutation world. The generator verifies the
source digest and uses its example names. The transactions and expectations are hand
translated. Keep this pilot separate from the exported transitions.

| Example | Yano assertion | Remaining comparison |
| --- | --- | --- |
| Declaration exceeds treasury by one | SUBLEDGER phase-1 mismatch with supplied and actual amounts | Haskell payload |
| Two declarations exceed treasury by one and two | Both mismatches in order, including amounts. A separate Yano control makes only the second wrong | Serialized failure payloads |
| Exact declaration | Accept, spend both inputs and preserve treasury | Full post-state |
| Earlier child donates 1,000 lovelace | Later child still sees the starting treasury. Check total donation, fee and rollback | Full post-state |
| Parent marked invalid | Check treasury before phase two even with a false validity flag | Haskell adds a failing V3 script. This port only tests the flag and phase-1 ordering |

The [JUnit test](../src/test/java/org/yanoproject/ledger/conformance/gate/DijkstraSubLedgerTest.java)
runs as part of the existing ledger-conformance workflow. Run just this pilot offline
with cached dependencies. Only regeneration needs a local W49 checkout, Python with
`cbor2` and `cryptography>=40`.

```sh
./gradlew --offline :ledger-conformance:test --tests '*DijkstraSubLedgerTest'
python3 -B qa/tools/dijkstra_subledger.py "$ledger" | cmp - ledger-conformance/src/test/resources/dijkstra/subledger-source.json
```

## SUBUTXO input checks

The [W49 input scenarios](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L89-L164)
exercise two views. SUBUTXO checks spending against the state left by earlier children.
UTXO checks every input, including references, against the original state. A valid child
may produce an output visible to a later child, but the original-state check still rejects
its use in the batch. The [invalid-parent examples](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L326-L355)
keep the child state unchanged. JavaEngineFactoriesTest covers absent inputs, repeated
spends, both producer orders, an out-of-range index and invalid-tag ordering.
When both checks fail, the assessment reports each child failure before the original-state
failure. These controls cover phase one and leave collateral and post-state to replay.
