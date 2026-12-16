# Regenerate the W49 Dijkstra Imp corpus

Run the exporter from the Yano root. Normal Java tests need only the vendored corpus.
For regeneration use a disposable checkout, Python 3, GHC 9.6.7 and Cabal 3.12.1.0.
The [upstream build](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/.github/workflows/haskell.yml)
uses the Cardano native dependencies. Ensure `pkg-config` can locate libsodium,
libsecp256k1 and libblst 0.3.14. The first build also fetches the pinned formal
specification, cardano-base, constrained-generators, cardano-cls and the package indices.

```sh
work=$(mktemp -d)
ledger="$work/cardano-ledger"
git init -q "$ledger"
git -C "$ledger" fetch --depth=1 https://github.com/IntersectMBO/cardano-ledger.git 7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f
git -C "$ledger" checkout --detach FETCH_HEAD
git -C "$ledger" apply "$PWD/qa/haskell/w49-imp.patch"
# Match upstream CI with standard libsodium and the bundled VRF implementation.
printf 'package cardano-crypto-praos\n  flags: -external-libsodium-vrf\n' > "$ledger/cabal.project.local"
(cd "$ledger" && cabal update)
python3 -B qa/tools/export_dijkstra_imp.py "$ledger" "$work/w49-imp.json.gz"
gzip -dc "$work/w49-imp.json.gz" | shasum -a 256
```

The pinned [corpus](../../ledger-conformance/src/test/resources/dijkstra/w49-imp.json.gz)
contains 101 Hspec examples and 273 LEDGER steps. The decompressed JSON has SHA-256
`212e6cd18d9af8b200db8483a49760f4bb75e192c76f5ab143c839c98f7b254b`.
Gzip headers can
vary across platforms. Investigate changes to paths, statuses, steps and results
before refreshing the resource in `ledger-conformance/src/test/resources/dijkstra`.
Run the [review procedure](../../ledger-conformance/docs/dijkstra-imp.md#review-procedure)
before changing the revision. An exporter update must keep the upstream tests
and formal checks enabled.

## Capture

The patch adds an Hspec wrapper for example paths and records transitions after
the existing LEDGER and NEWEPOCH conformance hooks return. The driver selects
one suite per process, runs a single worker and fixes the Hspec seed to 490012.
Each example has an ordered list of steps including any setup work.
Pending examples and cases with no captured transitions remain visible. A failed
suite stops the export.

Each transition records the rule, globals for inspection, the formal result, the
expected exception flag, a list of Haskell failures in order, and SHA-256 references into
the corpus's shared map of hex CBOR blobs. The hash covers the bytes, excluding
hex encoding. The blobs contain the following fields.

| Field | Encoding |
| --- | --- |
| `env`, `context` | Rule environment and the upstream formal translation context |
| `signal` | The upstream signal encoder, including the original fixed-up transaction and validity tag for LEDGER |
| `before` | Original encoded rule state |
| `after` or `failures` | Original resulting state on success or ordered predicate failures on rejection |
| `utxo-before`, `utxo-after` | The LEDGER UTxO as ordinary CBOR alongside the MemPack form inside the state. Only successful steps have an after state |

W49's own `LedgerStateWithLimits` encoder projects the ledger state without the
block limits. The formal comparison checks normalized success states and accepts
both sides rejecting. It does not establish predicate payload equality or run
a separate phase-2 interpreter. The Java replay uses Haskell's outcome as its
reference and runs scripts through JuLC.
