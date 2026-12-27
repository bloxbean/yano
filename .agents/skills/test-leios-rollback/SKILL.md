---
name: test-leios-rollback
description: Run deterministic Yano Leios rollback and replay regressions for pending votes, abandoned certified blocks, durable reservations and Dijkstra era boundaries. Use after changes to chain storage, election state, ledger rollback or restart.
---

# Leios rollback regressions

Run from the repository root with the build dependencies in `qa/dijkstra.md`.
The focused tests use local fixtures and temporary stores. No network keys are needed.

```bash
./gradlew --no-watch-fs :runtime:test --rerun \
  --tests '*EndorserStoreTest' --tests '*LeiosVoteSignerTest' \
  --tests '*LeiosPeerVotesTest' --tests '*DirectDijkstraTest' \
  --tests '*DijkstraForkRecoveryTest' --tests '*SignedBlockBuilderTest' \
  --tests '*ChronologyServiceTest' --tests '*SlotTimeCalculatorTest'
```

Inspect `runtime/build/test-results/test/` for executed, failed and skipped cases.
Check that rollback removes the orphaned companion and a replayed announcer
cannot restore a withdrawn vote. A previously reserved slot must still be
unavailable after reopen or key rotation. Check the first Dijkstra block
and rollback to origin, including nonce recovery. Report skips separately.

For a live change to peer recovery or the application pipeline also run
`qa/release-qa.sh --only haskell-dijkstra-partition-jvm`. Use
`test-leios-partition` for the fixture and the expected evidence.
For BLS rotation and quorum loss run
`qa/release-qa.sh --only haskell-dijkstra-multi-jvm`.
Preserve the failing run, the first mismatched height or slot and the
test report. Never reset an operator's chain or voting journal.
For Dijkstra enrollment verify the cutoff survives a clock correction and
rollback. Run `qa/release-qa.sh --only haskell-dijkstra-fork-enroll-jvm`
for a producer that first enables BLS on an existing PV12 chain.
