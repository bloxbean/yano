# Regenerate the W49 Dijkstra Imp corpus

Run the exporter from the Yano root. Normal Java tests need only the vendored corpus.
For regeneration use a disposable checkout, Python 3, zstd, GHC 9.6.7 and Cabal 3.12.1.0.
Allow at least 12 GiB for the largest suite in addition to the build tree.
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
python3 -B qa/tools/export_dijkstra_imp.py "$ledger" "$work/w49-imp"
cmp ledger-conformance/src/test/resources/dijkstra/w49-imp/manifest.json "$work/w49-imp/manifest.json"
```

The [manifest](../../ledger-conformance/src/test/resources/dijkstra/w49-imp/manifest.json)
pins 50 groups, 1,040 Hspec examples and 11,381 transitions. Two independent runs
produced the same uncompressed suite digests. Review changed paths, steps,
outcomes and statuses before updating the corpus, digest in DijkstraImpTest,
engine exceptions and report together. Run the
[review procedure](../../ledger-conformance/docs/dijkstra-imp.md#review-procedure)
before changing the revision.

## Capture

The patch labels each inherited suite and wraps the existing LEDGER and NEWEPOCH
hooks. All 42 formal suites retain their original checks. The implementation
group runs the seven additional Dijkstra suites and the Dijkstra-only POOL
examples without assigning a formal verdict. The driver also runs both maxPool
properties separately. Each process uses one worker and seed 490012.

The test streams one zstd file per suite. The manifest hashes the uncompressed
stream, so compressor versions can differ. Each record starts with a four-byte
big-endian JSON length followed by that many UTF-8 bytes. An example header
contains the path, status and step count. Each step header includes the rule,
globals, formal outcome, exception flag, ordered failure strings and a map
of CBOR field lengths. The raw fields follow in sorted key order. A missing
step, failed suite or unexpected formal outcome stops export. A pending
example or digest change fails replay. Examples without a hook stay visible.

| Field | Encoding |
| --- | --- |
| `env`, `context` | Rule environment and the upstream formal translation context |
| `signal` | The upstream signal encoder, including the original fixed-up transaction and validity tag for LEDGER |
| `before` | Original encoded rule state |
| `after` or `failures` | Original resulting state on success or ordered predicate failures on rejection |
| `utxo-before`, `utxo-after` | The LEDGER or NEWEPOCH UTxO as ordinary CBOR alongside the MemPack form inside the state. Only successful steps have an after state |

W49's own `LedgerStateWithLimits` encoder projects the ledger state without the
block limits. The formal comparison checks normalized success states and accepts
both sides rejecting. It does not establish predicate payload equality or run
a separate phase-2 interpreter. The Java replay uses Haskell's outcome as its
reference and runs scripts through JuLC.

## W49 Plutus executions

Start from the checkout with only the Imp patch. The additional hook observes the
ledger's collected scripts and repeats each evaluation in verbose mode with the
original execution limit. It leaves the original Haskell result intact. The driver
walks all suites and selects successful LEDGER transitions and validity-tag
mismatches with a collected context. Phase-one failures never count as executions.

```sh
git -C "$ledger" apply "$PWD/qa/haskell/w49-plutus.patch"
python3 -B qa/tools/export_dijkstra_plutus.py "$ledger" "$work/w49-plutus.json.gz"
cmp ledger-conformance/src/test/resources/dijkstra/w49-plutus.json.gz "$work/w49-plutus.json.gz"
git -C "$ledger" apply -R "$PWD/qa/haskell/w49-plutus.patch"
```

Each step includes a SHA-256 of the transaction signal and its ordered runs. The
first raw CBOR tuple carries the script hash, zero-based language and arguments.
V1/V2 wrap the arguments in an array. V3/V4 carry one context. The second tuple
contains the limit, ordered trace text and optional actual ExUnits. Haskell
returns an error in place of consumed units on failure. The Java test pins the
uncompressed payload and the instrumentation patch.

## Direct blocks and genesis

Use the same checkout with only the Imp patch applied. Install `cbor2==5.8.0`
in the Python environment for this export. The Java tests run offline.

```sh
git -C "$ledger" apply "$PWD/qa/haskell/w49-direct.patch"
python3 -B qa/tools/export_dijkstra_direct.py "$ledger" "$work/w49-direct.json.gz"
cmp runtime/src/test/resources/dijkstra/w49-direct.json.gz "$work/w49-direct.json.gz"
git -C "$ledger" apply -R "$PWD/qa/haskell/w49-direct.patch"
bash gradlew :runtime:test --tests '*DijkstraDirectTest'
```

The patch observes the BBODY and EB endpoints and the genesis assertions.
For the two exceptions in the no-validation API it records the expected
failures only after Hspec has compared the thrown values. The exporter reads
the original CBOR transaction sequences, reference maps and ranking bodies.
It projects the unsigned test header, parameters, prior announcement and
resulting announcement. Registration proofs come from setup transactions.
The decompressed digest and patch digest are checked by DijkstraDirectTest.
Two independent exports gave identical bytes on the reference toolchain.

## W49 maxPool properties

After finishing the Imp export above, apply the separate reward instrumentation
to the same disposable checkout. It records the original generated arguments
and the implementation result while retaining the Agda assertion. Undo this
second patch before running the Imp exporter again.

```sh
git -C "$ledger" apply "$PWD/qa/haskell/w49-rewards.patch"
(
  cd "$ledger" || exit 1
  set -e
  set -- cardano-ledger-conformance:test:tests --disable-optimization --disable-benchmarks --ghc-options=-Wwarn
  cabal build "$@"
  binary=$(cabal list-bin "$@")
  export YANO_MAXPOOL="$work/w49-max-pool.txt"
  : > "$YANO_MAXPOOL"
  "$binary" --ignore-dot-hspec --jobs=1 --seed 490012 --match /Conformance/Dijkstra/Spec/ --no-color
)
cmp "$work/w49-max-pool.txt" ledger-state/src/test/resources/dijkstra/w49-max-pool.txt
git -C "$ledger" apply -R "$PWD/qa/haskell/w49-rewards.patch"
./gradlew --offline :ledger-state:test --tests '*DijkstraPoolRewardsTest'
```

Each row gives the optimal pool count, pledge influence numerator and denominator,
leverage numerator and denominator (both zero for absent), reward pot, supply,
stake, pledge and maximum reward in lovelace. Supply is the least common multiple
of the denominators of relative stake and pledge. This preserves both ratios
exactly. The Java test pins the digest and exercises 100 cases per property.
