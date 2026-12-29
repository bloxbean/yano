# Pinned versions

Every SDK here is pinned **independently of Yano's own `gradle/libs.versions.toml`**.
That is deliberate: the suite exists to answer "does the version an external
integrator resolves still work against Yano?". Pinning to Yano's catalog would make
a Yano dependency bump silently redefine what "compatible" means, and would test a
snapshot no dApp author has.

| Stack | Artifact | Version | Where pinned |
| --- | --- | --- | --- |
| CCL | `com.bloxbean.cardano:cardano-client-lib` | `0.8.0-pre9` | `ccl/build.gradle` (`cclVersion`) |
| CCL | `com.bloxbean.cardano:cardano-client-backend-blockfrost` | `0.8.0-pre9` | same |
| MeshJS | `@meshsdk/core`, `@meshsdk/core-csl` | `1.9.1` | `mesh/package.json` + lockfile |
| Evolution | `@evolution-sdk/lucid` | `2.0.1` | `evolution/package.json` + lockfile |
| BLS contract | `org.julclang:julc-*` | `0.1.0-pre24` | `contracts/bls/build.gradle` |

Notes:

- CCL and JuLC use the same published versions as the node in this run. Their
  independent pins let the suite continue to test released artifacts during development.
- Both npm lockfiles are committed. Without them "SDK compatibility" would mean
  something different on every run as transitive dependencies drift.
- The CCL probes and the BLS validator build use Java 25.

## Bumping a version

Bump one stack at a time and re-run the full suite, so a new failure is attributable.
If the bump fixes a row in `KNOWN-FAILS.md`, the runner reports `UNEXPECTED-PASS` —
delete the row in the same commit as the bump.
