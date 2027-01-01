# Yano Ledger Conformance

The ledger-rules conformance harness ([ADR-056](../adr/056-conway-java-ledger-rules-with-state-overlays.md)
§8). It runs the transaction-validation engines (the Java rules and Scalus) side by side over the Amaru
scenarios, the cardano-blueprint vectors and a mutation matrix, gates the Java engine, and generates the
conformance reports, including the Cardano node-diversity reports
([ADR-060](../adr/060-node-diversity-conformance-reports.md)). It is a separate module because it needs
every engine, and `scalus-bridge` itself depends on `ledger-rules`.

For PV12, see the [Dijkstra Haskell export and review procedure](docs/dijkstra-imp.md)
and [per-step W49 replay](docs/dijkstra-imp-results.md).

## Current corpus pins

The internal ledger checks and the published Node Diversity ledger report use the same
[pinned Amaru checkout](node-diversity/corpora.env).
[Amaru v10.11.20261224](https://github.com/pragma-org/amaru/releases/tag/v10.11.20261224)
has 419 transactions. CI checks 19 at PV9, 394 at PV10, 5 at PV11 and 1 at PV12.
The Java engines send PV12 transactions to the Dijkstra follower. Case `00424` checks
withdrawal without DRep delegation. Keep running the Dijkstra Imp tests for broader coverage.

The [PRAGMA scorer](https://github.com/pragma-org/node-diversity-conformance/tree/03e2ce3a189f702796518987c33a61c91f1c03f5/scenarios/ledger-rules)
currently scores 408 IDs from the 419 reported results. It checks freshness separately
against the last Amaru commit that changed the scenarios. When updating `AMARU_REVISION`,
use the lookup in `corpora.env` to set `NDC_LEDGER_RULES_DATASET_COMMIT` for that revision.
Refresh the scenario count and protocol tallies, then regenerate and score the reports.

The CBOR report covers the 50,644 Conway samples
at [a5ce5c28](https://github.com/r2rationality/cardano-cbor-dataset/tree/a5ce5c28c8933ba85233d4989c0e3fe51a1d9d17/dataset/conway).
It does not score Dijkstra CBOR. The [rejection baseline](src/test/resources/org/yanoproject/ledger/conformance/diversity/cbor/decoding-baseline.txt)
lists the 65 known valid-sample differences. All invalid samples must be rejected.

For Dijkstra headers the [PV12 reference in the dataset](https://github.com/r2rationality/cardano-cbor-dataset/blob/a5ce5c28c8933ba85233d4989c0e3fe51a1d9d17/dataset/reports/dijkstra/haskell-latest.json)
uses ledger `6176e413`. Its valid examples include chunked byte strings. Node 12.0.1
uses [definite byte strings for fixed-size fields](https://github.com/IntersectMBO/cardano-ledger/blob/1f5b5e7bf9a4400a09c4db1885978da2ae9688db/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs#L354-L362).
It accepts either array encoding for the [VRF pair](https://github.com/IntersectMBO/cardano-ledger/blob/1f5b5e7bf9a4400a09c4db1885978da2ae9688db/libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs#L628-L653)
and requires a 64-byte VRF output. Recheck the reference revision before using the
Dijkstra corpus as a release gate.

When updating the pins, fetch into a fresh directory and run both suites. Compare the
per-version counts and the report with the previous results before changing the baseline.

## Artifact

Not published: test sources only. The build removes its publication, and it is excluded from the Central
deployment scope.

## Key contents

Test packages under `org.yanoproject.ledger.conformance`:

| Package | What it holds |
|---|---|
| `runner` | `ConformanceRunner`, `ConformanceEngine`, `ScenarioCases`: loads cases and runs engines over them. |
| `engines` | Engine adapters (`JavaViewEngine`, `ScalusViewEngine`, legacy variants, `EngineLatencyBenchmarkTest`). |
| `gate` | Java-engine gates (`JavaEnginePhase3/4/5GateTest`, `BlueprintVectorGateTest`, ...). |
| `coverage`, `mutation`, `blueprint` | Coverage matrix of `@Covers` tests, mutation matrix, cardano-blueprint vector runner. |
| `report`, `diversity` | Baseline report and the node-diversity report generators. |

Data and scripts:

- [Dijkstra wire references](src/test/resources/dijkstra/README.md) for ADR-066 M0, including the Conway control and Musashi LeiosFetch replies.
- `vectors/cardano-blueprint/` - vendored, pinned blueprint vectors ([README](vectors/cardano-blueprint/README.md)).
- `node-diversity/` - `corpora.env` (pinned corpora), `fetch-corpora.sh`, `score-reports.sh`.
- `docs/` - generated reports (`baseline-2026-09.md`, `blueprint-vectors-2026-09.md`); `conformanceReport`
  also regenerates [`ledger-rules/docs/conway-rule-coverage.md`](../ledger-rules/docs/conway-rule-coverage.md).

## Dependencies and boundaries

- Test dependencies on [`ledger-rules`](../ledger-rules/README.md) (and its test fixtures),
  [`scalus-bridge`](../scalus-bridge/README.md), [`script-evaluators`](../script-evaluators/README.md),
  [`runtime`](../runtime/README.md) and `julc-vm-java`.
- No module depends on it.

## Build and test

```bash
# runner, coverage, mutation and blueprint gates; the scenario parts skip without the Amaru corpus
./gradlew :ledger-conformance:test
./gradlew :ledger-conformance:test -PamaruScenariosDir=<amaru clone or its crates/amaru-ledger/tests/data/transaction>
./gradlew :ledger-conformance:conformanceReport -PamaruScenariosDir=<dir>
ledger-conformance/node-diversity/fetch-corpora.sh <dir>
./gradlew :ledger-conformance:nodeDiversityReports -PnodeDiversityCorpora=<dir>
ledger-conformance/node-diversity/score-reports.sh ledger-conformance/build/node-diversity <dir>/node-diversity-conformance
```

Other switches (`-Pconformance.strict=false`, `-PblueprintVectors=<dir>`, `-PengineBenchmark=true`) are
described at the top of [`build.gradle`](build.gradle).

## Notes

- Strict by default: an in-scope Conway constructor without a `@Covers` test fails the build.
- Test tasks always rerun (no caching), because results depend on external corpora and other modules'
  engines.
