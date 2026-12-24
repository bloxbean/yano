---
name: test-leios-partition
description: Exercise a live private Leios partition with two Yano and two cardano-node 11.3.0 instances. Use for competing payments, healing during voting, certified block rollback and recovery after restart.
---

# Leios partition and recovery

From the repository root check `qa/README.md` for build prerequisites and
`qa/dijkstra.md` for the private 11.3.0 fixture and dependency pins.
Use a prepared `HASKELL_NODE_DIR` or install it with
`HASKELL_NODE_VERSION=11.3.0 bash scripts/haskell-compatibility/setup-haskell-test-node.sh`.
For native set `QA_GRAALVM_HOME` to the matching native toolchain.
Run one command at a time because the jobs share ports and cached builds.

```bash
qa/release-qa.sh --only haskell-dijkstra-partition-jvm
qa/release-qa.sh --only haskell-dijkstra-partition-native
```

Use the private magic-42 harness. It generates temporary keys and redirects
only its own loopback peers. Leave unrelated processes alone on port conflicts.
Wait for the verdict. Keep the run ID and inspect `qa/results/<id>/report.md`,
the job log and its `runs/<job>/` directory. For failures, preserve the
first divergent point and logs. Do not report a timeout or blocked job as a pass.

Verify the following evidence before reporting success.

1. Both branches share a prefix. A Haskell issuer spends the same input as
   a certified payment on the Yano branch. The reference receiver adopts
   the exact certificate before the link switches.
2. The Yano voter signs a second announcement. The partition heals before
   another certificate. Check the surviving voter's `REAL_REORG` and the
   Haskell receiver's `SwitchedToAFork`.
3. Both Yano databases show the replacement hash at the old height. The
   losing payment and its pending child are absent. Both Haskell UTxO
   queries agree and the epoch comparison passes.

Report the old and new hashes, voting slot, epoch, runtime, elapsed time
and log paths. Distinguish this controlled switch to a longer branch
from arbitrary peer discovery or sustained network isolation.
