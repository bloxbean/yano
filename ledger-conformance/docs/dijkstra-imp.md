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

## Release comparison with cardano-node 12.0.1

[Ledger 89d02d31](https://github.com/IntersectMBO/cardano-ledger/tree/89d02d31f78cb8116866d10683f08e78c8d40e59)
registers 15 Dijkstra and 27 inherited Imp suites. The implementation runner
adds seven suites. Dijkstra UTXOS has moved into conformance, Conway CERTS
has left the PV12 runner, and EbBuilder is in the implementation group.
The W49 capture hooks target the old module layout. Its archived signals keep
their original revision, failure strings and script traces.

The current replay records seven release differences under ledger #6362.
`Imp-ConwayCERTS/1/19` now reaches JuLC and applies. W49 stopped before
phase two so no reference trace exists for this execution. Six positive
mismatches must fail with the renamed predicate and the exact same credential,
withdrawal and balance. These are checked separately from matching verdicts.
`LeiosStakeSnapshotTest` also exercises the reward-account update at the mark.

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

### Upstream review on 18 December 2026

[Ledger c465cc3](https://github.com/IntersectMBO/cardano-ledger/tree/c465cc308510efb1fd301e1dd455e0e72783177e)
registers 14 Dijkstra and 27 inherited conformance suites, plus eight implementation suites.
The PV12 runner no longer includes Conway CERTS. Keep W49 `Imp-ConwayCERTS/1/19`
as a historical rejection of zero against a 123-lovelace balance.

[Upstream #6362](https://github.com/IntersectMBO/cardano-ledger/pull/6362) changes legacy withdrawals.
Its [zero after a child withdrawal](https://github.com/IntersectMBO/cardano-ledger/blob/df89a0763fc3ff1de878565270b2ea2b8e1b4b17/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs#L167-L178)
and [pending zero after a deposit](https://github.com/IntersectMBO/cardano-ledger/blob/df89a0763fc3ff1de878565270b2ea2b8e1b4b17/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/EntitiesSpec.hs#L619-L630)
examples use `disableInConformanceIt`. Yano tests the [released rule](../../ledger-rules/README.md#haskell-ledger-revisions)
directly in `JavaEngineFactoriesTest.legacyWithdrawalAllowsZeroOrDrainsTheBalanceLeftByTheChildren`
with a funded account, a child deposit and a child withdrawal. `DijkstraAccountsTest` checks the
balances and rollback in both account stores. Recheck both upstream examples when regenerating the corpus.

### Upstream review on 17 December 2026

[Ledger b6c4842](https://github.com/IntersectMBO/cardano-ledger/compare/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f...b6c4842dfca8dd6c95662dc4660a7aa8e1d544be)
still registers 42 conformance suites. The implementation inventory has eight.
These are source comparisons. They do not change the W49 corpus or its counts.

| New or changed case | Yano evidence and remaining checks |
| --- | --- |
| BBODY certificate flag and short circuit | DijkstraBlockTest mutates both directions on real wire envelopes. Validation rejects the flag mismatch before transaction evaluation. Keep the unsigned W49 direct fixtures on their original flag convention. |
| EB reference integrity | EndorserStoreTest changes one transaction without changing its size, then independently shortens it and removes it. All three fail against the authentic announcement. |
| EbBuilder | EndorserCandidateTest compares ordered bytes and checks transaction, reference and execution limits. The assessed W49 follower replay also checks the cumulative reference-script limit. The new incremental builder’s empty finalization, validation cache across major versions, spent inputs and reference-script selection still need producer qualification. |
| Forecast | DijkstraWitnessNeedsTest covers the last admitted slot and the horizon on a child and a parent guard. The 11.3 ledger [UTXO](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs#L787-L816) and [SUBUTXO](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L54-L88) report the corresponding forecast predicate before translation failure for an executing member. W49 retains only the translation failure. |
| Required parent guard | JulcBatchPhaseTest runs the only purpose on the parent using the child's required datum. Its constant-unit budget is a source port. The newer purpose-sensitive estimate and resubmission still need an upstream export. |
| POOL and EPOCH | Preserve W49 pending-key and retirement cases. Compare the new active-parameter retirement, registration and reuse cases when updating the pin. |
| Vesting | Export the new time, withdrawal, balance interval, authorization, delegation and unregistration scenarios at the next pin. Existing component checks do not establish this script’s lifecycle. |

The [Amaru transaction schema](https://github.com/pragma-org/amaru/blob/bfefd548217fd2402220f3c109f48dde8fa881c1/crates/amaru-ledger/tests/data/transaction/schema.json)
and [PRAGMA ledger fixtures](https://github.com/pragma-org/node-diversity-conformance/blob/3b43c2a9da842b44c60ba6981c621cabb06a0286/scenarios/ledger-rules/fixtures/schema.json)
end at Conway. Dijkstra CBOR reports do not provide ledger-rule scenarios.
Repeat both checks on pin changes and before release.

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

[Regeneration and format](../../qa/haskell/README.md) · [Manifest](../src/test/resources/dijkstra/w49-imp/manifest.json) · [Results by suite](dijkstra-imp-results.md)

Two runs with seed 490012 produced identical suite digests. All 970 examples in
42 registered suites and 70 examples across seven additional implementation
suites and the Dijkstra-only POOL registration passed. Both maxPool properties
passed 100 generated checks each in Haskell. The [reward test](../../ledger-state/src/test/java/org/yanoproject/ledgerstate/DijkstraPoolRewardsTest.java)
matches all 200 [exported maxima](../../qa/haskell/README.md#w49-maxpool-properties)
separately from the LEDGER and NEWEPOCH counts.

| Source | LEDGER | NEWEPOCH | Total |
| --- | ---: | ---: | ---: |
| Formal hooks | 9730 | 859 | 10589 |
| Implementation only | 705 | 87 | 792 |
| Total | 10435 | 946 | 11381 |

The upstream formal hook reported 9,956 normalized states, 521 joint rejections
and 112 differences under an expected-exception flag. Those differences remain
visible independently of Java outcomes. The exact original 273 SUBLEDGER,
SUBUTXO and SUBUTXOW steps remain in the new corpus, including their CBOR.

Every step starts from its captured pre-state. The trace includes setup.
The two ConwayLEDGERS examples alone contribute 3,546 setup transitions.
The [results](dijkstra-imp-results.md) list all 30 examples without a hook,
including protocol-conditional cases and direct assertions. A passing setup
does not establish that Yano ran a block, certificate, mempool, snapshot,
ratification or reward assertion. Direct rule signals require separate fixtures.

## Offline replay

The [test](../src/test/java/org/yanoproject/ledger/conformance/blueprint/DijkstraImpTest.java)
uses Java 25 and the [11.3 dependency pins](../../qa/dijkstra.md#node-1130).
The same native and Plutus checks run in the standard build.

```sh
./gradlew --offline :ledger-conformance:test --tests '*DijkstraImpTest'
```

The gate checks the patch, manifest and all suite digests. It compares ordered
rule names and constructors for all 560 rejected transactions with local builds.
Every observed constructor with a payload has a field comparison. These include
account addresses and coin lists, input references, separate datum sets,
redeemer purposes, collection reasons, voting credentials, malformed parameter
keys, validity bounds, output sizes, budget limits and the conservation coin delta.
For the 12 small-output, oversized-output and multi-asset collateral failures,
check each output’s payment credential and network where present. Compare
oversized values and collateral by lovelace, policy, asset name and quantity.
Keep the tokens associated with each oversized output, including child failures.
For POOL and SUBPOOL, compare the pool ID, 192-byte public key and 96-byte
proof of possession in all 7 invalid-proof and 26 duplicate-key failures.
These occur in 31 transactions, including two that report both failures.
Read the serialized points from the Haskell failure CBOR because the text
representation contains internal point coordinates. Check wrapper tags, field
lengths and failure order. BLST still makes the possession check.

Read typed credentials from Haskell CBOR for both missing-guard failures and
all six malformed-datum failures, including the three in SUBUTXOW. A malformed
guard failure covers all offending credentials in one body. A key and a script
can have identical hash bytes and must still appear separately. The W49
predicate reports credentials, without the offending datum bytes.

All 17 integrity mismatches carry a declared hash, computed hash and optional
preimage. Decode the Haskell failure wrappers for eight UTXOW and nine SUBUTXOW
cases. Compare the exact concatenated redeemers, datums and language views in
16 cases and the absent preimage in the remaining child. Yano hashes the same
bytes it reports. An equivalent CBOR value with different bytes fails this check.

Unknown constructors fail the gate. A match covers those fields only.
The separate [Plutus export](../../qa/haskell/README.md#w49-plutus-executions)
checks 370 calls in 334 transactions on the local profile. At the JuLC machine
boundary, compare script hash, execution order, encoded arguments, declared
limits, ordered logs and verdict. Compare exact consumed memory and CPU on all
296 successes. Haskell supplies no consumed units for the 74 failures, of
which 62 have non-empty logs. The language counts are 33 V1, 38 V2, 210 V3
and 89 V4. The traces include two UTXO transactions whose catalog replay
stops earlier at a missing native evaluator.

The W49 collector reverses the scripts needed by each member, then concatenates
the parent and its children in order. This ordering applies to execution.
Certificate effects still process children first. Pointer addresses in V1–V3
use the normalized staking pointer. Comparing raw contexts exposed 19 wrong
arguments even though the original verdicts matched. [JuLC #400](https://github.com/bloxbean/julc/pull/400)
corrects them and reports a V4 pointer as a collection error.

Successful transactions use the [blueprint projection](../src/test/java/org/yanoproject/ledger/conformance/blueprint/FinalStateCheck.java)
plus fee, donation and deposit deltas. This includes UTxO, accounts, active
and pending pool keys and terms, DRep summaries, committee members and proposals.
For each W49 UTxO entry, compare the decoded output and original inline datum
bytes. The Haskell fixture decoder reads the embedded CBOR from the tag 24
wrapper. Yano carries the bytes from the submitted output, including child
outputs and collateral returns. The regression encodes 23 as both `1817` and
`17`. The decoded outputs compare equal while the Dijkstra check rejects the
changed encoding.

For each successful LEDGER step, update the captured instant stake by subtracting
spent outputs and adding produced outputs by typed delegation credential. Include
collateral consumption and return on invalid transactions. Compare the full
resulting map and check that neither LEDGER nor NEWEPOCH mutates the last EB
announcement. BBODY is responsible for replacing it.

Read the delegator sets that W49 stores under each active pool and registered
DRep independently of the stake accounts. Reject duplicate membership within
each kind. Check both indexes against the accounts after applying Yano's
effects, including credentials found only in the indexes. Virtual DReps have
no registered credential. Their forward account assignments are still checked.
Compare the exact governance action CBOR from each W49 state with the applied
proposal along with its return address, parameter keys and metadata anchor.
Read the URL and hash directly from the Haskell proposal procedure and optional
DRep state. Compare these values with the effects from the submitted CCL
proposal or certificate. Expiry refreshes preserve a DRep anchor. A DRep
update can replace it or clear it. The Dijkstra decoder
uses the fixture era even in cases that deliberately vary the protocol version.
Check pledge, fixed cost, margin, reward account, owners, relays and metadata for
both registrations and re-registrations. Follow the pending terms through
promotion in the 946 boundary projections. The active state retains the BLS
key without the registration proof.
For each application the replay also checks every choice by action, voter role
and credential. Apply replacement votes and clear a retiring DRep’s choices.
ConwayGOV/15/6 and SUBGOV/45/8 exercise deregistration in a parent and a child.
The full results remain available in CBOR. The checks do not establish equality of every predicate field, block limit or
ledger-state field. See the separate Plutus measurements above.

| Build | Applied | Single failure | Multiple failures | Epoch projections | Boundaries | Unexpected differences |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Local CCL and JuLC | 9859 | 474 | 79 | 946 | 23 | 0 |

The ConwayDELEG hard-fork example includes 13 PV10 and two PV13 steps.
They must return `PV12 required`. ShelleyUTXOW constructs oversized metadata
in memory. The encoded transaction must fail Yano's 64-byte wire limit.
These 16 checks and the seven release differences are excluded from LEDGER matches. The 424 former missing-evaluator exceptions
are no longer permitted.

Each NEWEPOCH check compares the signal, epoch and slot, block counts, unchanged
UTxO, cleared donations, fee and reserve changes against the completed reward
update, pending pool key promotion, deposits and retirements. For all 946 boundaries,
reconstruct rewards by credential, treasury and deposits from the completed reward
update, withdrawals and refunds. Include unclaimed amounts and retiring pools with
pending parameters. Check the resulting committee, constitution, parameters and
proposal roots against the prior ratification result. Rebuild mark stake from
instant stake and balances. Check pool membership, epoch, KES lifetime, committee
size, fees and byte-for-byte rotation of stake into set and go.

These are projections. The test consumes Haskell's reward and ratification results
and uses the set of removed proposals for refunds. It does not recompute those
decisions, run the full node boundary processor or compare the serialized seats.

### Node boundary replay

[DijkstraSnapTest](../../ledger-state/src/test/java/org/yanoproject/ledgerstate/DijkstraSnapTest.java)
uses the same 946 signals. [DijkstraRewardUpdate](../../ledger-state/src/test/java/org/yanoproject/ledgerstate/DijkstraRewardUpdate.java)
runs the production reward orchestrator from the previous protocol parameters,
GO stake, fees, pots and blocks made. Compare treasury and reserve changes,
fees consumed and every payout by pool, role and credential. Of 946 updates,
17 have block production and 12 have nonempty payouts, including cost, margin
and pledge leverage changes. The GO projection supplies the frozen pool data.
This check does not reconstruct the pool history from raw blocks.

Each node case starts with fresh RocksDB state. Apply the recomputed rewards
to registered accounts, then resume
at POOLREAP, take the delegation and Leios snapshots, commit governance
changes and credit spendable rewards. Compare nonzero stake by credential and
pool, mark epoch, committee size, maximum key
age, surviving proposal IDs and anchors, and all account reward balances.
For the current Leios mark derive eligible pools from the W49 account
delegations. Exclude undelegated zero totals under ledger #6381. Check zero
stake explicitly when a registered pool still has a delegator.
The 946 inputs contain 998 proposal occurrences with 191 distinct anchors.
All 742 survivors must match the Haskell post-state by ID, URL and hash.
All 591 registered DRep occurrences at these boundaries have absent anchors.
The exporter checks that the boundary preserves them. Separate tests cover
present anchors, updates, clearing and shadow replay. Require that no
spendable credits remain. These checks add no new transitions to the totals.

W49 includes governance refunds and treasury withdrawals in mark. For example,
Imp-ConwayDELEG/5/37 gives a pool three lovelace from a proposal refund.
The Dijkstra snapshot now previews those credits with the same removal plan as
enactment. The actual account write stays in post-epoch processing. The replay
also covers combined pool refunds, proposal deposits and treasury withdrawals.

For each boundary compare the W49 voting distributions from the completed DRep
pulser. Check the persisted credential totals at ratification and recalculate
after crediting, including virtual abstain and no-confidence votes. Check SPO
voting stake independently of mark. Of 946 boundaries, 532 have DRep entries,
63 have virtual entries and 494 have nonzero pool votes. In 57 cases active
proposal deposits raise SPO voting power above leader-election stake. For
example, Imp-ConwayDELEG/5/6 has three lovelace of voting power and zero mark
stake. After expiry the same amount becomes ordinary stake in /5/37.
The SPO lookup reads the frozen delegation at the boundary and the proposals
remaining after enactment. It does not change the mark used by Leios.

Repeat all 30 Implementation-SNAP transitions with an interruption immediately
after the persisted snapshot step. Run the node recovery method and compare the
same outcomes. A recovered DRep calculation needs raw UTxO stake, since mark
already contains rewards and governance credits and only covers pool delegates.
In Implementation-SNAP/4/10, using mark added a one-million-lovelace refund
twice, yielding 502 million instead of 501 million. The regression exercises
the scan path with a simulated interruption in the same process.

Compare the ordered decisions of the next pulser with the node's pending
enactments and drops. The 946 transitions include 151 ratifications at 143
boundaries and 48 expiries at 40 boundaries. The replay also checks final
treasury and reserves after unclaimed pool deposits, enactment and donations.
The prior pulser supplies the actions due for enactment, never the expected
decisions of the next round.

The initial comparison found 15 differences. In Imp-ConwayENACT/8/77 the
withdrawals share a single budget. In /13/24 each accepted action advances the
parameter root, while /14/20 has competing siblings. Imp-ConwayRATIFY/31/20
raises the minimum committee size before the withdrawal vote. W49 treats an
empty electorate as a zero ratio and uses the new epoch for DRep expiry.
Implementation-SNAP/6/16 needs the donation received at the boundary.
Keep these rules scoped to PV12. Persist ratification order for enactment
and for snapshot readers. Older presence markers retain their key order.

W49 gives proposal sequence order without individual submission slots. Put
the sequence into one synthetic slot in the node replay to exercise the
tie-breaker. Separate block tests use transactions in descending hash order
and read their effect indices back from RocksDB.

The fixture supplies instantaneous UTxO stake, registered pools and accounts,
pending decisions, parameters, votes, committee and proposal data. It uses
a synthetic block number with archives disabled. Full pool registrations,
serialized seats and whole-state equality remain separate work.

Regenerate from the vendored suites using zstd and cbor2 5.8.0. The exporter
checks the manifest and every uncompressed suite digest. Review changes to the
payload digest pinned in the test.

```sh
python3 qa/tools/export_dijkstra_snap.py
./gradlew :ledger-state:test --tests '*DijkstraSnapTest'
```

### Upstream review

On 17 December 2026 the drift check found changes at
[cardano-ledger b6e86de](https://github.com/IntersectMBO/cardano-ledger/commit/b6e86de5a7867fac3c99c867551f1409dec0358a)
including the Dijkstra Imp registration path and BBODY tests. Keep W49 pinned.
The transaction schemas at [Amaru 27a0f80](https://github.com/pragma-org/amaru/blob/27a0f805051e06a3460f9d9746abf09c718fc1b6/crates/amaru-ledger/tests/data/transaction/schema.json)
and [node-diversity 3b43c2a](https://github.com/pragma-org/node-diversity-conformance/blob/3b43c2a9da842b44c60ba6981c621cabb06a0286/scenarios/ledger-rules/fixtures/schema.json)
still end at Conway. Recheck both at each pin review.

### Direct W49 checks

[DijkstraDirectTest](../../runtime/src/test/java/org/yanoproject/runtime/sync/validation/DijkstraDirectTest.java)
runs 53 ranking and 31 endorser signals across all 40 BBODY, EB, LEDGERS
and LEIOSCERT examples. Compare 52 successful announcement transitions and
32 rejection outcomes, including the ordered reference failures in EB/10.
Also compare the three genesis seat weights in each of SNAP/3 and ShelleyEPOCH/4.
These counts are separate from LEDGER and NEWEPOCH. Repeated signals and setup
blocks are included.

The runtime checks the body envelope, transaction sizes, reference scripts,
execution units, key proofs, round timing, quorum and aggregate signatures.
The test supplies W49 limits and models the prior announcement and applied flag.
Haskell TestBlockHeader has no signed wire encoding. It can leave the certificate
flag false even when the body carries a certificate. The wire reader still
requires both directions of the flag check. These are component comparisons,
not a consensus replay, a second application of LEDGER or a live admission gate.

The CI report directory contains `dijkstra-imp.md` and `dijkstra-imp.tsv`.
The trace identifies the suite and one-based example and step ordinals.
To update the checked-in summary use the local flags above with
`:ledger-conformance:conformanceReport --tests '*DijkstraImpTest'` and
`-PamaruScenariosDir=<amaru checkout>`.

## Audit of the 30 examples without a transition

The [report](dijkstra-imp-results.md) preserves each path. Of the 30 examples,
21 are conditional on an earlier era or protocol. These are the Conway
GOVCERT (2), MEMPOOL (1), RATIFY (2) and UTXOW (4) cases, the eight Alonzo
UTXOW cases and four Alonzo bootstrap-address UTXOS cases. Keep them for
review when the pin changes. The other nine exercise direct checks.

| Upstream example | Independent coverage and limits |
| --- | --- |
| AlonzoUTXOS/1 | [JuLC #399](https://github.com/bloxbean/julc/pull/399) checks the open PV12 TTL-only upper bound and exact POSIX milliseconds at the unsigned slot maximum. |
| MEMPOOL/3 | The direct port below rejects an empty parent before LEDGER. |
| Implementation BBODY/3–5 and /9 | [DijkstraBlockTest](../../runtime/src/test/java/org/yanoproject/runtime/sync/validation/DijkstraBlockTest.java) checks two successive announcements, an inline block without one, refusal to certify it and the missing-announcement check with a matching parent hash. Yano reads the direct parent header. The direct suite also compares Haskell’s resulting announcement after each successful signal. |
| Implementation SNAP/1 | [LeiosStakeSnapshotTest](../../ledger-state/src/test/java/org/yanoproject/ledgerstate/LeiosStakeSnapshotTest.java) checks the 21-epoch mainnet key lifetime including activation delay. |
| ShelleyEPOCH/4 and implementation SNAP/3 | [Genesis bootstrap tests](../../ledger-state/src/test/java/org/yanoproject/ledgerstate/DefaultAccountStateStoreGenesisBootstrapTest.java) check the initial Dijkstra mark, set and go, keyless candidates for epochs zero and one, replay and restart. Conway still seeds only mark. These are node-side ports using a single funded pool and an empty stake distribution. |

## Direct MEMPOOL checks

The nine [W49 MempoolSpec scenarios](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/MempoolSpec.hs)
submit through a separate entry point. The 20 exported LEDGER steps cover setup.
[JavaEngineFactoriesTest](../../ledger-rules/src/test/java/org/yanoproject/ledger/rules/conway/JavaEngineFactoriesTest.java)
ports the admission decisions using deterministic inputs. Empty or fully spent
parent inputs return `MEMPOOL.AllInputsAreSpent` before child checks. A remaining
parent input continues to LEDGER, including ordered missing input and child
network failures. The overlay test checks application, resubmission and rollback.
The public engine continues to reject PV12 admission pending activation.
The inherited Conway duplicate example is conditioned on PV11 or earlier.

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
