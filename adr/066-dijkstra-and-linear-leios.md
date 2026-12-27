# ADR-066 — Dijkstra and Linear Leios in Yano

- **Status** — Proposed, umbrella design and implementation tracker
- **Date** — 2026-12-15
- **Risk** — High. A node can follow every header and still omit an entire block of transactions, spend the wrong outputs or restore a different ledger after restart.
- **Tracks** — [Yano #239](https://github.com/bloxbean/yano/issues/239) and the node work following the [cross-repository codec rollout](https://github.com/bloxbean/yano/pull/243).
- **Related** — [Ordered apply](network/005-yaci-yano-data-flow-and-ordered-ledger-apply.md), [chain selection](consensus/002-validation-aware-chain-selection-and-praos-readiness.md), [ledger rules](056-conway-java-ledger-rules-with-state-overlays.md), [conformance](060-node-diversity-conformance-reports.md), [dependency pins](065-consume-yaci-app-message-throughput.md).

## Node 12.0.1 qualification

New work targets [cardano-node 12.0.1](https://github.com/IntersectMBO/cardano-node/releases/tag/12.0.1),
ledger `89d02d31f78cb8116866d10683f08e78c8d40e59` and Plutus 1.73.0.0.
See [current build pins](../qa/dijkstra.md#node-1201). Older qualification
results below describe their respective builds. Use the same binary across
eras. Resolve script eligibility from the ledger environment and transport
capabilities from negotiation. Release with published upstream artifacts
after the testnet and public-network regressions pass.

The [12.0.1 correction](https://github.com/IntersectMBO/cardano-node/compare/12.0.0...12.0.1)
sets the initial `minPoolMargin` to zero in the public Dijkstra genesis
and private template. Pin the new genesis hash with each public profile.
Keep the floor network-specific and read it from the effective epoch
parameters so later governance updates apply. Preserve historical fixtures
and the existing Conway reward rules.

Use [ledger 0.6.0.1](https://github.com/IntersectMBO/cardano-ledger/tree/89d02d31f78cb8116866d10683f08e78c8d40e59)
and consensus 6.1.0.0 for new comparisons. The public profiles pin the
published Dijkstra genesis. The enacted protocol controls the writer era.
An upgraded PV11 producer can advertise support for 12 before enactment
while retaining Conway encoding. Yano uses the unassigned implementation
signal zero under [CIP-0203](https://cips.cardano.org/cip/CIP-0203).

* [Ledger #6381](https://github.com/IntersectMBO/cardano-ledger/pull/6381)
  selects seats from pools with at least one delegator, including a zero
  balance. Freeze this membership at the mark, including initial snapshots.
* [Ledger #6391](https://github.com/IntersectMBO/cardano-ledger/pull/6391)
  removes the compact representation bound from PV12 mint and outputs.
  Enforce the ledger's value and transaction size limits separately.
* Retain the 11.3.0 behavior for the exact Musashi W51 genesis on magic 164.
  Use a fresh database after a respin. Historic 11.3.0 results below are
  separate from the 12.0.1 release checks.

- [x] Compile JuLC batch and CCL native evaluation and block writing into ordinary builds.
- [x] Compare Dijkstra pool refunds and retired voter removal with EpochSpec.
- [x] Enforce the ranking and endorser transaction count bounds.
- [x] Verify genesis decoding and forecast failures.
- [x] Pin the private reference producer and CLI outputs to 11.3.0.
- [x] Compare a strict V16 follower at a common live Musashi tip with 11.3.0, including complete UTxO, and recover from a graceful and abrupt restart.
- [x] Verify a governance-enacted PV11 to PV12 transition through a three-node chain. Run [the private fork suite](../qa/dijkstra.md#governance-fork-on-cardano-node-1130) through epoch 4 for reward split coverage.
- [x] Run a [standalone PV12 producer](../qa/dijkstra.md#standalone-dijkstra-devnet) with a passive 11.3.0 receiver, payment, replay rejection and restart.
- [x] Confirm fresh V16 announcements and matched retrieval, followed by native replay to block 17,850, including upstream recovery and downstream ledger agreement. See [the 22 December checks](../qa/dijkstra.md#release-checks-on-22-december-2026).
- [x] Compare an independently selected [private V16 fork](../qa/dijkstra.md#private-v16-rollback) through rollback with conflicting payments.
- [x] Switch to a longer private branch while voting on a child of a certified payment. Verify [rollback and restart](../qa/dijkstra.md#partition-and-rollback) with independent 11.3.0 fork selection.
- [ ] Repeat the public network and release checks with published artifacts.

Keep `devnet` on Conway until mainnet activates Dijkstra. The opt-in
`devnet-dijkstra` profile is for ordinary signed blocks on a private chain.
It requires direct PV12 genesis and a complete local ledger. A separately
configured BLS key enables Leios production once its registration
reaches the voting snapshot. Live slot leaders can produce in Conway
and follow a governance transition on the same database. When the ledger
enacts PV12, wait for a validated Dijkstra parent from the relay before
issuing the first local PV12 block. The activation epoch has no prior
Dijkstra voting mark. Use ordinary inclusion in that epoch and require
the frozen committee thereafter. Direct PV12 networks use their genesis
committee. Derive slot times from the network boundary, including empty
slots before the first elected block. Select the
header in the same write batch as its validated body and ledger changes.
Only then advance the producer nonce and publish the committed event.
Leave production off by default and let operators opt in regardless of
network magic. Keep signing history across upgrades and rollbacks. Check
the [network genesis and operator prerequisites](../qa/dijkstra.md#upgrading-an-existing-producer-behind-a-haskell-relay)
before the fork. A public rollout still needs network-specific qualification.

## Decision

Keep Yano's selected header chain and ordered apply pipeline. **One ranking block (RB) is one canonical point, one commit and one rollback unit.** If it certifies an endorser block (EB), require the verified EB bytes as part of that commit. Evaluate the EB against the parent state before advancing to the certifying slot. Keep the original RB separately for hashing and BlockFetch. Make live application and offline replay consume the same data.

Adopt Dijkstra in stages. First prove ordinary protocol version 12 (PV12) blocks, including nested ledger effects. Then prove certified EB application. Gate admission, relay service and production separately. Until a path is ready, stop it at its last supported point with an explicit reason. Existing Conway networks keep their behaviour. This ADR changes no runtime defaults or supported networks.

See the [feature inventory](#what-is-planned-and-what-is-pinned), [design](#design-and-code-impact) and [milestone checklist](#implementation-tracker).

### Daemon handoff and recovery

[Daemon qualification](../qa/dijkstra.md#daemon-qualification) extends the earlier isolated availability and ledger runs. A configured Dijkstra genesis selects the capable supervised connection. The negotiated peer determines what can be fetched. The selected parent ledger and its pending enactment determine the era. A version advertisement alone cannot activate PV12.

Every replacement session inherits the checked follower and waits for ChainSync to establish its intersection before requesting bodies against retained headers. The session hands complete ordered deliveries to the ordinary ledger queue. Verify the selected successor, tick under the canonical lock, acquire the resulting parameters and run the configured Java/JuLC engine. Store the ranking body, any companion and both projections together. The assembled block event marks that commit so UTxO acknowledgements and downstream consumers run once. On restart verify the body point and any required companion, then use normal ledger recovery. A completed boundary can precede the body cursor after a crash.

### A concrete failure case

In [Yaci's Musashi w49 capture][fixtures], RB 31,395 at slot 655205 announces EB `d0a14566…`. Its child 31,396 at 655229 has a **73-byte body with zero inline transactions**. The EB reference map is 8,734 bytes and commits to **236 transactions totalling 307,036 bytes**. RB 31,397 has 68 inline transactions. The hashes of both parent links, encoded body hashes and sizes, all 236 full-transaction hashes and lengths, and all 236 body IDs were independently checked from the fixture bytes for this ADR.

A follower storing only the RB can report the right tip while missing all 236 transactions. A follower that merges Yaci objects in memory can look correct until replay. A validator that checks those transactions at 655229 can reach a different validity-interval verdict. These are three separate tests. The capture lacks the EB certified by 31,395, so use that RB as an authenticated predecessor for the pair test or supply the earlier data for full replay.

## What is planned and what is pinned

The [Hard Fork Working Group scope][scope], [two-phase plan][plan] and [ledger readiness tracker][ready] describe intent. The target node's ledger, consensus, network revision, genesis and enacted parameters govern behaviour. No activation date, magic number or testnet default is a consensus rule.

| Feature | Planned activation and Yano impact | Work |
|---|---|---|
| [CIP-0176](https://cips.cardano.org/cip/CIP-0176) unified block body | PV12 replaces parallel transaction segments with complete transactions plus optional Leios and Peras certificates. Preserve the exact encoded body and invalid flags. | M1, M5, M9 |
| [CIP-0167](https://cips.cardano.org/cip/CIP-0167) validity flag | PV12 removes the submitter's choice of validity. Distinguish admission bytes, block bytes and the fee size. Producers supply the block verdict. | M1, M4, M7, M9 |
| [CIP-0118](https://cips.cardano.org/cip/CIP-0118) nested transactions | PV12 allows independently signed sub-transactions inside a batch with top-level fees and collateral. They have their own IDs, witnesses, outputs, certificates and governance effects. | M3, M4, M7 |
| [CIP-0112](https://cips.cardano.org/cip/CIP-0112) guards | PV12 generalizes required signers to ordered credentials. Validate required top-level guards, native guard conditions and the guarding script purpose. | M3, M4 |
| [CIP-0159](https://cips.cardano.org/cip/CIP-0159) phase 1 and [CIP-0181](https://cips.cardano.org/cip/CIP-0181) | PV12 adds direct deposits, balance constraints and partial withdrawals with legacy-script restrictions. Remove Conway's DRep-delegation prerequisite for withdrawals. Later account extensions are outside this decision. | M3, M4 |
| [Plutus V4](https://github.com/IntersectMBO/plutus/issues/7342) | PV12 adds a context for the new ledger structures. Cost-model delivery, language activation and evaluator support are distinct. Preserve a model supplied ahead of the fork without enabling V4 early. | J, M2, M4, M7 |
| Reference scripts and reference inputs | Make existing reference-script limits and price tiers parameter-driven. Carry the new reference-input prices at PV12. The scope tracker targets charging at PV13. Confirm the final rule and units before enabling it. | M2, M4, M7 |
| [CIP-0023](https://cips.cardano.org/cip/CIP-0023) and [CIP-0050](https://cips.cardano.org/cip/CIP-0050) | Model the pool margin floor and pledge leverage limit at PV12. Zero floor and absent leverage are neutral. The planning sources differ on timing of the margin rule. Test both neutral and effective values against the selected ledger. | M2, M3 |
| [CIP-0164](https://cips.cardano.org/cip/CIP-0164) Linear Leios | PV12 brings voting keys, committees, announcements, EBs and certificates. A network can have Dijkstra blocks before any EB is certified. Follow the selected deployment's activation rules and parameter updates. | M2, M5–M9 |
| [CIP-0140](https://cips.cardano.org/cip/CIP-0140) Peras | PV12 carries the fields and parameters. Follow the target's pre-activation certificate rules. Defer boosts, voting, finality and chain-selection changes to a separate decision for the intra-era fork, currently planned for PV13. | M1, M2, M10 |

### Baseline and upstream dependencies

| Evidence reviewed | Already available | Remaining boundary |
|---|---|---|
| [Yano main at a865adec3][base], [catalog](../gradle/libs.versions.toml) | Yaci `0.5.0-pre18-c6c1f43-SNAPSHOT`, CCL `0.8.0-pre9-SNAPSHOT`, julc `0.1.0-pre22`. Testkit can supply a Dijkstra genesis to an external node. | A snapshot coordinate alone cannot identify a reproducible build. Verify the resolved artifacts, including published consumers ([#274](https://github.com/bloxbean/yano/pull/274)). |
| [CCL master at a08ae6c7][ccl], merged [#748](https://github.com/bloxbean/cardano-client-lib/pull/748), [#767](https://github.com/bloxbean/cardano-client-lib/pull/767), [#768](https://github.com/bloxbean/cardano-client-lib/pull/768) | Era-aware raw views and transaction models, w49 hashing, transaction-building changes including deposit-bearing stake certificates. | Use CCL for CBOR and hashes. Confirm strict PV12 decoding and unified block writing separately. The inspected `RawBlockBody.of` still builds parallel segments. Track [CCL #766](https://github.com/bloxbean/cardano-client-lib/issues/766) and [V4 tooling](https://github.com/bloxbean/cardano-client-lib/issues/769). |
| [Yaci next at c6c1f43e][yaci], merged [#276](https://github.com/bloxbean/yaci/pull/276), [#277](https://github.com/bloxbean/yaci/pull/277), [#278](https://github.com/bloxbean/yaci/pull/278) | Dijkstra models, client LeiosNotify/Fetch, verified EB completion on one connection for `BlockSync` and `BlockRangeSync`. [Usage guide][usage] describes callback semantics. | Yano uses `PeerClient`. The completion helpers are internal. The merged `Block` preserves raw RB CBOR and a reference summary, insufficient to replay or serve the EB. Coordinate the missing contract with [Yaci #275][yaci275]. |
| [Yaci w49 integration references][pin], [CDDL][cddl], [Dijkstra rules][rules], [consensus forker][forker] | Development references. Ledger `4c43974d0e`, consensus `9a86feeb`, network `7732e7ec`. | Keep a second target for the actual hard-fork candidate. Test plain Dijkstra and Leios independently. An 11.2 devnet and w49 can differ even where both say PV12 or V16. |

**Use the release lock for the Musashi capture.** The [rc-2026w49 lock][release-lock] selects [node `2d43d1c5`][release-node], which pins ledger `7e72138b`, consensus `d6856cd1` and network `7732e7ec`. Its [CDDL][release-cddl] uses 192-byte pool BLS keys and 96-byte proofs. The [release genesis][release-genesis] has 369 V4 cost parameters. The development CDDL above uses 96/48 bytes. Record both sets separately and check the running node's effective parameters before using a capture for ledger conformance.

**Distinguish genesis limits from enacted parameters.** The [pinned W49 genesis][release-genesis] limits endorser transaction bytes to 260,000. An independent W49a node synchronized from genesis showed a rise to 2,000,000 between epochs 13 and 14 and the same enacted limit in epoch 30. The 236 transactions certified at Musashi height 31,396 occupy 307,036 bytes. Require rejection under genesis limits and exact commitment reproduction under the [epoch 30 parameters](../ledger-conformance/src/test/resources/dijkstra/README.md#historical-musashi-committee-evidence). Never derive limits from sample sizes. Recheck the active parameters and voting set for each new target.

**Known drift already matters.** [Ledger master at eeef6515f][newledger] includes [uncompressed pool BLS keys and proofs](https://github.com/IntersectMBO/cardano-ledger/pull/6290) (192/96 bytes versus 96/48), [a V4 cost-model count change](https://github.com/IntersectMBO/cardano-ledger/pull/6348) (251 to 369), [two-way certificate flag checking](https://github.com/IntersectMBO/cardano-ledger/pull/6336), [POOLUPDATE after SNAP](https://github.com/IntersectMBO/cardano-ledger/pull/6310) and [forecast checks](https://github.com/IntersectMBO/cardano-ledger/pull/6350). Track [HARDFORK](https://github.com/IntersectMBO/cardano-ledger/issues/6343) as well. Pin one coherent rule set per supported release. Never try both decoders until one accepts a block. Keep historical fixtures labelled by revision.

## Design and code impact

### D1. Choose the era once and keep the original bytes

Resolve the expected era from the network transition and ticked ledger view for the slot. Validate the wire discriminator against it. Use stored era metadata for historical replay. For an observer without governance state, require a trusted transition point or explicitly trusted source and report that limitation. Keep chain protocol version, decoder era, header layout and negotiated transport version separate.

| Coordinate | Conway | Dijkstra |
|---|---|---|
| BlockFetch envelope and Yaci model era | 7 | 8 |
| ChainSync hard-fork index, local-state era and `TxBodyType` | 6 | 7 |
| Ledger decoder major | 9 across PV9–11 | 12 for the new era |
| Effective major | From enacted parameters | From enacted parameters, including later intra-era changes |

Use the existing era types and one tested mapping at the boundary. No enum arithmetic. `EraProviderImpl` already discovers starts. Fix the Conway ceiling in `DirectRocksDBChainState.getFirstNonByronEraStartSlot`, development genesis initialization in `RuntimeNode` and transition capture in `EpochParamTracker.CapturedEras`. Distinguish the activation epoch from the slot of its first produced block. Preview, commit, restart and rollback must agree even with empty slots.

- **Header.** Keep `RawHeader.hash()` in `ShelleyHeaderView` and use it in production, recovery and point comparisons. For the w49 12-field body, hash the original header body followed by raw KES signature bytes with Blake2b-256. Earlier layouts including the 10-field development variant retain the whole-header rule. Check the KES signing payload separately against the target. Preserve VRF, opcert, nonce, leader and continuity checks. Replace [`HeaderValidationPipeline`](../runtime/src/main/java/org/yanoproject/runtime/sync/validation/HeaderValidationPipeline.java)'s exact version-pair comparison on the new layout with the ledger's supported-major lower bound. The software tag is informational. On ordinary PV11 and PV12 headers, compare the major and allow a different producer tag. A Conway header can advertise PV12 before enactment. Dijkstra testnet [signed blocks 0 and 64,973](../qa/dijkstra.md#public-testnet-header-checks) exercise both sides of the transition. Neither field updates ledger parameters.
- **RB.** Decode `[8, [header, [transactions, leiosCertOrNil, perasCertOrNil]]]`. Check the encoded inner body's byte length and `RawBlock.bodyHash()`, including the certificates. `SyncBlock.digest` currently skips a missing invalid-index segment and its bare-block dispatch handles four or five fields. Supply an explicit era for bare input. Never skip Dijkstra body verification because invalidity moved.
- **Transaction.** Submit `[body, witnesses, auxOrNil]`. The pinned decoder also admits the legacy form with `true` before auxiliary data. Reject submitted `false`. In a Dijkstra block the boolean comes **last**. Keep `RawBlock.transaction(i)` for exact block bytes and `invalidTxIndexes()` for verdicts. `txBytes(i)` reconstructs submission bytes and loses that flag. The verified fixture and CDDL take precedence over the field order in the fixture README. A ledger ID hashes the original body. An EB entry hashes and sizes the whole block transaction. Keep fee size distinct from both.
- **Strictness.** `HaskellPolicy` and `RawTransaction` on main implement Conway semantics. Reuse CCL strict reads as [CCL #750](https://github.com/bloxbean/cardano-client-lib/pull/750) and [Yano #253](https://github.com/bloxbean/yano/pull/253) land. Require PV12 vectors for each context. A successful lenient model read alone never authorizes admission.

### One binary across networks

Use one distribution and the existing network configuration for public
Conway, Dijkstra and Musashi. Bind the database and genesis files to the
selected network. Verify configured genesis hashes before starting.
Dijkstra genesis supplies translation parameters. Neither its presence,
a Leios field, a network magic, a peer handshake nor the highest version
in a header enacts a fork. Derive the effective era from the ticked ledger
or a configured direct-start test schedule. Check the body envelope against
that era. Restore the same decision on restart and recompute it on rollback.

Pin incompatible development ledger rules to the original genesis identity.
The [11.2 Dijkstra testnet registration](../qa/dijkstra.md#dijkstra-testnet-registration-proofs)
uses compressed BLS keys and a different proof domain. Select it only
for the observed file digest on magic 6. Carry that decision through
transaction checks, shadow replay and active and pending pool indexes.
Keep W49 committee verification separate. Never infer a proof scheme
from the incoming key length or retry a proof using a second scheme.
The same identity selects [pool activation before SNAP](../qa/dijkstra.md#dijkstra-testnet-ledger-replay)
when the mark is taken in Dijkstra. Preserve the underlying history of
active and pending keys. Use the Shelley reward update selected by 11.2,
including the registered pool margin. W49 updates pools after SNAP and
applies floors at reward time. Conway keeps its existing ordering.

In the checked ledger path, preview the pending enactment from the
canonical parent before setting the first Dijkstra slot. Require a
selected direct child and a PV11 to PV12 hard fork. Run the real tick
and require its enacted parameters before committing the body. The
genesis supplies parameters, the governance action chooses the boundary,
and the peer negotiation chooses transport capabilities. Keep the era stop for nodes without a configured upgrade.
A configured daemon runs this sequence on initial sync and on recovery.

Negotiate per connection using the capabilities implemented for that role.
[Supervised fetch](https://github.com/bloxbean/yaci/pull/288) offers V16
and accepts ordinary Dijkstra data over V15. Retry a V16 decode refusal
once with the reduced offer. A certified block needs a V16 source. Stop
the range before that block and resume from the last complete point on
a capable peer. Never downgrade the ledger. Keep transaction submission
and the public responder at their supported versions until their own
release checks pass. See [live network evidence](../qa/dijkstra.md#network-negotiation).

### D2. Complete the selected chain before ordered application

[`PeerSession`](../runtime/src/main/java/org/yanoproject/runtime/peer/PeerSession.java) drives `PeerClient.fetch` through [`BodyFetchManager`](../runtime/src/main/java/org/yanoproject/runtime/BodyFetchManager.java). [`PipelineDataListener`](../runtime/src/main/java/org/yanoproject/runtime/PipelineDataListener.java) submits ordered work to `LedgerApplyProcessor` with generation fences, byte limits, epoch barriers and rollback. Retain this machinery and the independent candidate header path. Do not start a second ChainSync follower.

1. Use [Yaci #285](https://github.com/bloxbean/yaci/pull/285) for supervised V16 fetch. The parent lookup opts in to a single ordered completion callback with the original RB, exact EB references and ordered transaction bytes alongside the mapped block. Connection tracking must forward the negotiated version. Keep wire codecs, bitmap handling and peer retries in Yaci. Yano repeats the commitment checks at storage and replay.
2. Use the selected **immediate parent by hash** for the announcement. An announcement alone creates no ledger effects. A child can certify the parent's EB and announce a different one. A child without a certificate supersedes the previous announcement. Resolve a missing range-start parent internally and verify its linkage without emitting another apply. Fail on an unavailable parent. A Byron epoch boundary block is unrelated.
3. At the w49 pin require matching header flag and body certificate, zero own transactions on a certifier and a matching parent announcement. Use the announcement slot and EB hash as the fetch point. Verify the inner tag-24 payload against the announced hash and size, then the complete ordered set of full-transaction hashes and lengths against the ordered map. Reject omissions, extras, duplicates and reordering. Verify separately from the certificate signature.
4. Bound pending requests, decoded bytes and buffered completions including EB data. Reserve capacity before fetching, release it on every terminal path and keep Netty and the apply worker free of network waits. Hold later bodies and range-end signals behind a pending predecessor. On rollback invalidate abandoned work before delivery, advance the existing generation on recovery and reject stale completions. Check selection again at apply.
5. A timeout, pruned response or bad payload from a peer is a retrieval failure. Retry within the peer budget, then fail over from the durable body cursor. Never enable delivery without EB transactions. Distinguish unavailable local state or unsupported rules from a proven invalid block. Only a deterministic consensus failure can invalidate a candidate. Expose the stalled point, reason and retry count.

Treat protocol 18 availability hints as untrusted. Match block and transaction offers by both slot and EB hash. Bound retained offers and discard them on disconnect. Fetch using protocol 19 on the same V16 session. Check reference length, hash, bitmap position and full transaction bytes before relying on the response. Only the selected ranking chain and ledger can establish certification. A notification never advances the chain cursor.

The first live integration is an isolated availability session. `PeerSession.followLeiosData` starts from a complete Dijkstra body, verifies the selected header and discards speculative headers on restart. It requires a registered completion callback and V16. Bound ranges to 32 RBs, pause at a header lead of 128 and charge raw EB bytes to the ordered queue. The session owns an isolated event bus. It emits no ledger or serving notification and cannot submit transactions. A caller must stop the previous generation before reconnecting. Normal node startup continues to reject this database until the relevant ledger and consensus gates pass. See [the Musashi rehearsal](../qa/dijkstra.md#supervised-musashi-peer).

### D3. Commit, rewind and replay one complete point

Keep `ChainState.getBlock` and `ChainBlockReader.getBlockByNumber` byte-compatible. Add a versioned companion record keyed by **certifying RB hash** for certified EBs only. Store the announcing point, EB hash and size, original ordered references and length-delimited original block transactions. Derive transaction IDs and mapped models on read. Keep a lookup by EB point when serving needs it. A speculative cache entry has no canonical standing.

- In [`DirectRocksDBChainState`](../runtime/src/main/java/org/yanoproject/runtime/chain/DirectRocksDBChainState.java) write the companion and RB in the same body/index/tip `WriteBatch`. Mirror the invariant in `InMemoryChainState`. Reject a certifier through the old raw-only write path. Validate ownership on reads. Use `StartupMigrationRunner` for store version checks. Older Conway rows require no rewrite. An old certifier with missing data needs verified backfill or rewind and resync. A pre-w49 chain with different point hashes needs a fresh database.
- Provide one complete read through the `cardano-api` reader contract for replay, state recovery, history and block queries. Preserve raw access for wire clients. Implement the read under the same canonical snapshot, checking the expected point. Distinguish pruned, unsupported and corrupt from an ordinary block with no EB. Keep the parent announcement available at the retained boundary.
- Run integrity checks before `BodyFetchManager` publishes a complete received block. Keep `CanonicalStateGate` closed to readers through state application. Retain the existing compensation rollback on post-store failure. The chain batch does **not** atomically commit all subscriber stores. Recover from their durable cursors, replay complete points and reconcile before reopening reads. Publish one canonical tip change on success. Never emit a second block or count a second issuer for the EB.
- Roll back companion, lookup, effects, fee facts, projections and era markers with the child. Restore the parent's pending announcement. Prune with the RB after replay, rollback and archive retention requirements are met. Include companions in snapshot export, restore, sparse backfill and time travel. Recheck their digests on import. Coordinate any exported interface changes with compatibility tests.
- Keep `BlockAppliedEvent` as one RB event with Yaci's completed transaction list and EB provenance. Route `DefaultUtxoStore` replay, [`DefaultAccountStateStore`](../ledger-state/src/main/java/org/yanoproject/ledgerstate/DefaultAccountStateStore.java) catch-up, `YaciBlockDecoder`, `YaciUtxoHistoryDecoder`, `YaciBlockArchiveDecoder`, wallet scans and REST reads through the complete path. A plugin reading raw CBOR still sees the RB only. Document both views.

The complete-read API resolves the exact RB hash, checks the canonical point and rejects an overlapping index mutation. The archive decoder accepts a chain reader for this purpose. Raw decoding remains available for header inspection, while both fact projections require completed data. RocksDB checkpoints include the companion. A retained child still replays after pruning its parent because it carries the announcing header. The block pruner deletes a certifier and its companion in one batch. An older database with missing companions requires refetch or a verified checkpoint before replay.

For retained W49 replies, resolve the announcement slot in the selected header index. Only its direct certifying successor can supply the companion. Check the parent link, point, ordered bytes, reply size and canonical mutation sequence before returning data. A pruned announcing body is recoverable while its header and the certifier with its companion remain. A missing certifier, rollback, stale point or corrupt companion ends availability. Unconfirmed announcements need separate retention and cannot be served by this path.

The W49 protocol 18 responder advertises only retained companions.
Keep at most the current pair and the latest waiting point per connection.
A request on a quiet connection waits. Check availability off the event loop
before each half of the offer, including after a rollback. On pipelined Quit,
answer or cancel each outstanding request once before Done. Bound the
window to 1,000 credits and keep at most one tip lookup in flight. Discard late
work. The Fetch and Notify responders share the negotiated V16 gate from [Yaci #286](https://github.com/bloxbean/yaci/pull/286). Register
both on the same listener as TxSubmission2 only for a checked W49
upgrade. Public Conway and historical 11.2 retain the V15 ceiling.
[Two-way tests](../qa/dijkstra.md#v16-transaction-interoperability)
exercise both directions against an isolated W49a reference.

### D4. Apply one ordered batch of effects per top-level transaction

Put the shared traversal of the Yaci block in `cardano-api`, already used by `ledger-state`, `ledger-rules`, `runtime` and archive. Keep the validation fold in `ledger-rules`. Preserve the dependency direction. The traversal identifies RB or EB source, top-level index and ID, optional sub-index and ID, original body and witness slices, and the top-level verdict. Never flatten children into independent mempool entries or renumber top-level invalid indexes.

The ledger mempool reserves every spending input under the parent ID. Index each child output by its original body hash and local output index, with the parent as its owner. A later spend or reference creates a dependency on that owner. Rebuild and eviction therefore remove the whole batch together. Projecting bytes gives no authority to admit them. Dijkstra-only fields require successful PV12 validation even on reapplication. The legacy pool lacks that provenance and rejects such transactions.

| Stage | State transition |
|---|---|
| Begin | Capture the pre-batch UTxO and accounts and open a private overlay. Keep the original view for witness and reference lookups, starting intervals, aggregate withdrawals and input availability. |
| Sub-transactions | Traverse key 23 in order before the top-level body. Check sub-body field exclusions, signatures and script hashes per body. Apply `SUBENTITIES`, `SUBGOV` and `SUBUTXOW` as specified, using the running state for conflicts. Outputs use the sub-body hash and local index. A newly produced output cannot satisfy a lookup required against the original UTxO. |
| Top level | Check the remaining spend set, batch value conservation, fee, collateral, execution units and reference-script limits. Apply legacy-mode checks where required. Use the original pool state and post-sub pool state where the rule distinguishes them. |
| Finish | A valid batch exposes all effects in order. For an allowed phase-2-invalid block transaction, run the applicable phase-1 and verdict checks, then take only the collateral path including return and fee. No regular spends, deposits, certificates, votes or sub-outputs survive. A rejected batch exposes nothing. |

Walk the original [PV12 transaction and sub-transaction schemas][w49-body] before reading typed fields. A child must not carry 2, 13, 16, 17, 23 or 27. Require each spend, reference and collateral input in the starting UTxO. Track consumed spends separately so a later reference still sees the original output. Verify signatures over the enclosing body's own hash. Collect [batch reference scripts][w49-utxo] from spending and reference inputs and newly declared outputs, including the collateral return. Keep guard credentials ordered per body, with the parent satisfying the union of key 24 requirements. These checks are necessary for validation. They cannot authorize application without the remaining state and phase-2 rules.

Resolve spending and collateral payment keys from the original UTxO. Verify each body against its own key witnesses, including Byron bootstrap address roots. A parent signature cannot authorize a child input. Reading a reference input requires no payment signature.

Check withdrawal, voter and certificate author keys on the member that uses them. A direct deposit needs no signature from its recipient. The parent’s phase-two validity flag governs pool owner signatures for the entire batch. Always require the operator. For a valid registration compare against the latest pending parameters, falling back to active state. Ignore the BLS key in that comparison and compare margins as exact ratios. Require owners for a new pool or a change to other parameters. Missing history for a registered pool is unavailable state.

Check script coverage once for the entire batch. Union the required hashes across members. Subtract the references from spending and reference inputs and from created outputs, including the collateral return. The remaining hashes must equal the union of witness script hashes. Reject extra witnesses even when their script is required but already available by reference. Evaluate each needed native script against the using member’s keys, interval and guards.

Require an exact redeemer map per member. Resolve spending inputs, withdrawals, policies and voters in ledger order. Index certificates, proposals and guards in their body order. Count key and native entries before selecting Plutus purposes. Sharing a program does not share redeemers, even within one body. Reject duplicate decoded pointers at [PV12](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs#L588-L600) and retain the earlier Conway last-value rule.

Build each member’s language views from the Plutus scripts that member needs and the batch supplies. Include spending, minting, withdrawals, certificate authors, voters, proposal policies and script guards. Supplying a script for another member adds no language to the provider’s hash. Use the original redeemer and datum bytes and the raw cost model from the active parameters. Check body key 11 independently for every member, including a missing or unexpected commitment. A matching hash alone does not establish script coverage, redeemer coverage or execution.

Check required spending datums against the using member’s witness data. Inline data satisfies the input directly. Allow supplemental data for hashes on the member’s outputs and original reference inputs. A child never borrows its parent’s supplemental scope. The parent may also use child output and reference hashes unless [the parent itself uses Plutus V1–V3](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs#L156-L192). Supplying an unused program or executing a child program cannot set the parent’s legacy flag.

Compute the signed net value of each member in child-first order. Track pool registrations across the batch so that only the first new registration pays its deposit. In a phase-two valid batch require the aggregate net to be zero. If the parent uses V1–V3, additionally require its own net to be zero, using pool state after the children. Check both lovelace and every native asset. A phase-two invalid batch follows collateral rules and skips both balance tests.

For a phase-two-valid batch, keep the original accounts alongside the evolving view. Run children in sequence and the parent last. Check exact balances and half-open intervals against the requested view. Limit withdrawals across members to the original balance. In legacy mode only the children share that cap. For each registered account, the parent may withdraw zero or drain its entire current balance. The [historical profiles](../ledger-rules/README.md#haskell-ledger-revisions) require an exact drain even for zero. Pass the legacy decision from LEDGER to the account stores by parent transaction index. The first child triggers the starting-balance checks for the entire batch, including the parent's starting intervals. Apply withdrawals before certificates and direct deposits after them. Require a registered destination at the point of deposit.

Share the delegation and governance certificate predicates with Conway. Use the Dijkstra pool rules for cost and VRF ownership. This validation overlay is private to the transaction. Verify each W49 BLS proof over the compressed public key with the same BLST verifier used by storage and committee validation. Reject another pool’s active or pending keys, even after the BLS voting term expires. Replacing pending parameters releases only keys no longer held. A view without complete ownership data must decline validation. Durable application and parity at epoch boundaries still require independent evidence.

Check the current treasury on every member, including a phase-two-invalid batch. Only a phase-two-valid batch advances governance. Use the shared governance predicates against each member’s post-certificate view and one proposal set in child-to-parent order. Derive each action ID from its own body. Apply the Dijkstra parameter table and security group to both new and stored proposals. Preserve the distinction between `GOV` and `SUBGOV`.

Use `TxValidationRequest.dijkstraSync` for the follower and differential replay. The Java engine requires a SYNC origin and an explicit PV12 request with matching ticked protocol parameters. Run the complete batch checks on every call, including after rollback. Return the original bytes and parent ID with one atomic batch of effects, net fees, donations and reference-script usage. Child outputs keep their original body IDs and inline datum bytes. A confirmed phase-two failure consumes only parent collateral and creates only the collateral return. The resulting sync verdict has no reusable input digest. Block production remains gated separately.

After the Dijkstra startup checks, enable MEMPOOL only for local or peer requests with matching enacted PV12 parameters. Apply the network's genesis profile and rerun all checks on each rebuild. Preserve the original signed body, witness and auxiliary spans. [W49 MempoolTx](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs) has three fields. Only the producer supplies the fourth, phase-2 validity flag. Reject incoming block envelopes at the mempool boundary. Keep the sync-only receipt out of admission results.

Check each body’s auxiliary hash against the original auxiliary bytes of that same member. A semantically equivalent re-encoding can have a different hash. Keep child signature, key, native script, guard datum and metadata failures under `SUBUTXOW`. Report missing script witnesses at the batch level because the batch shares its script set. Preserve engine capability failures unchanged.

Validate the FLAT program in each newly declared Plutus witness, auxiliary script, output reference script and collateral return using the PV12 decoder. Attribute malformed bytes to the declaring member. The shared script lookup also includes historical inputs, whose scripts are not new declarations. Decoding alone grants no execution capability.

For a phase-2-valid batch, [sum value across bodies](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L100-L155) against the original spending inputs. Include signed mint, withdrawals and explicit deregistration refunds. Charge outputs, donations, direct deposits and registration and proposal deposits, with one fee and at most one deposit per newly registered pool across the batch. Exclude reference and collateral inputs. [Skip this predicate for phase-2-invalid transactions](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs#L360-L388). The legacy-mode parent check needs the pool state after the children. Balance alone does not prove refund entitlement, script success or collateral validity.

[Check collateral once per batch](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs#L259-L279) when any body has redeemers, including zero-budget redeemers. Resolve the parent’s collateral inputs against the original UTxO. The return must preserve every non-ADA asset, and the remaining coin must cover the collateral percentage of the parent fee and match any declared total. This runs for both validity flags. Share the balance calculation with Conway and keep its frozen predicates unchanged.

For PV12 script contexts, compute the forecast horizon from the slot after the ledger tip. Keep it separate from the slot used to check transaction validity. Translate the bounds of each script's own member. A [top-level V4 guard](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L829-L852) also translates every child. Reject an untranslatable bound with `UTXOS.CollectErrors` before execution, including when the batch claims phase-two failure. Use an unbounded horizon only for isolated fixtures. Musashi uses a 6,480-slot stability window and 21,600-slot epochs.

For [W49 minimum fees](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L354-L382), count the original reference-script payload once per distinct spending or reference input within each member. Compare the sum across members against the enacted transaction limit (key 35). Equality passes. A larger total fails with `LEDGER.DijkstraTxRefScriptsSizeTooBig`. Carry the limit, stride and rational multiplier in the same epoch snapshot through canonical reads, boundary preview, overlays and shadow replay. Use that sum when charging tiers. Round the combined reference fee down and the combined execution price up. Use the enacted stride and multiplier. A missing tier for a used reference script is unavailable state. The current CCL decimal fields cannot losslessly express every ledger rational or unsigned stride. Reject an inexact mapping and keep the role closed until snapshot and query paths preserve these values end to end.

The W49 [EBLEDGERS fold](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/EbLedgers.hs#L190-L209)
checks cumulative reference-script bytes after each successful LEDGER step.
Carry the byte count from the same original UTxO resolution used for fees.
Start at zero for each EB and reject the first sum strictly above
`maxRefScriptSizePerEndorserBlock`. An authenticated EB reference map alone
cannot establish this limit. The assessed epoch 30 replay checks it before
advancing its local view. Producer selection and public sync remain gated.

Use a contiguous, zero-based effect index for Dijkstra account history, transaction facts, UTxO and address projections and REST. Count valid children before their parent. A phase-2-invalid parent occupies one position and contributes only the collateral path. Keep the parent index for wire arrays and invalidity, and use each body's own hash and witnesses. Children have no separate fee. REST adds a Dijkstra location with RB or EB source, parent index and, for children, parent hash and sub-index. A transaction with no live output can be located by the history archive when enabled. Verify its block hash against the selected block before answering. Existing archive rows retain the effect index and body hash. Recover the containing batch from the retained complete block.

Extend [`TxEffectsDeriver`](../ledger-rules/src/main/java/org/yanoproject/ledger/rules/effects/TxEffectsDeriver.java), `IntraTxFold` and `OverlayLedgerView` to represent the ordered per-body results as one admission outcome. Share the traversal with `DefaultUtxoProcessor` input prefetch, `DefaultUtxoStore` writes, `TransactionOutputProjector`, account and governance processors, eviction, archive and wallet indexes. Keep the sub-ID for proposals and outpoints, and the enclosing ID for inclusion and rollback. A later top-level transaction can spend an earlier valid sub-output. Preserve original datum and reference-script bytes throughout.

`DefaultAccountStateStore.processWithdrawal` currently sets the balance to zero. For Dijkstra, check exact or lower-inclusive, upper-exclusive intervals against the current account (key 26) and the starting account (27). Check network and registration, enforce aggregate withdrawals against original balances and the profile-specific legacy withdrawal rule. Debit the overlay, apply certificates, then credit direct deposits (25) against post-certificate accounts. Count these deposits as produced value, separate from stake deposits. Cover repeated credentials, invalid parents, simultaneous registration and deposits, and rollback.

[Native guard evaluation][native-check] uses the executing body's verified vkey witnesses, validity interval and key-14 credentials. [RequireGuard][native-guard] matches the credential type and hash. Sharing script bytes across bodies never shares those inputs. A missing evaluator leaves the era unsupported. The [CCL #776](https://github.com/bloxbean/cardano-client-lib/pull/776) qualification build uses the same iterative evaluator as earlier eras.

### D5. Enact parameters and translate state at the boundary

Set `yano.genesis.dijkstra-genesis-hash` to the trusted node configuration's `DijkstraGenesisHash` when supplying `yano.genesis.dijkstra-genesis-file` for a pinned network. Check Blake2b-256 on the same bytes that enter the parser before starting the runtime. A pin without a file or a mismatch aborts startup. Neither property activates the fork. The [published Musashi configuration](https://book.play.dev.cardano.org/environments-pre/leios/config.json) and W49 release have distinct genesis files. Their EB reference-script limits are 4,000,000 and 1,048,576 bytes respectively, despite identical V4 costs. Recover enacted parameters at the target point separately.

Use `NetworkGenesisConfig`, `GenesisFileResolver` and the existing genesis parsers to supply the target Dijkstra upgrade values. Extend the same [`EpochParamTracker`](../ledger-state/src/main/java/org/yanoproject/ledgerstate/EpochParamTracker.java) overlay, preview and persistence paths. Preserve exact rational values, unsigned ranges, update presence and cost models. Keep a complete internal view if a CCL API DTO cannot yet carry all fields.

| Update keys | Preserve and consume |
|---|---|
| 34–37 | Maximum reference-script bytes per RB and transaction, tier stride and multiplier, alongside the existing base price. |
| 38–39 | Maximum pledge leverage and minimum pool margin. Apply in reward calculations and relevant snapshot inputs, including the streaming path. |
| 40–44 | Announcement, vote and diffusion periods in milliseconds, committee size and quorum stake threshold. |
| 45–48 | Separate EB limits for reference bytes, transaction bytes, execution units and reference scripts. |
| 49–54 | Peras candidate age, healing factor, boost, committee size, bootstrap round and safety margin. Preserve while inactive. |
| 55–56 | Reference-input multi-asset overhead **per byte** and datum bytes. Yaci's key 55 accessor still says `Policy`. Check units against the pinned CDDL. |

Keys 38 and 53 have three states in an update — absent keeps the old value, explicit nil clears it, present replaces it. Carry all fields through `ProtocolParamGroupClassifier`, proposal key checks, ratification thresholds, guardrail evaluation, enactment, preview, queries and parameter digests. Save original action CBOR and source era in [`GovernanceCborCodec`](../ledger-state/src/main/java/org/yanoproject/ledgerstate/governance/GovernanceCborCodec.java). Use `GovActionSerializer.deserialize(bytes, era)` with the CCL era. Old untagged records are Conway where provenance proves it. Translate pending proposals at the fork. Stop on missing enactment data instead of swallowing codec exceptions.

Canonical ledger reads and shadow recordings retain the original proposal bytes and submission era across the transition. Decode the action and parameter keys using that era. [Dijkstra GOV][w49-gov] shares the Conway guardrail check. Apply the [PV12 parameter predicates][w49-params] including nonzero optimum pool count and retirement bound. Key 38 must clear the cap or set it to at least one. Among the new parameters, only 38 and 39 are outside the SPO security group.

Translate existing accounts, UTxOs, governance state, snapshots and pool indexes, including rebuilding active and pending VRF/BLS ownership. Reconcile genesis pools. Follow the pinned `EPOCH` order in both `EpochBoundaryPreview` and `EpochBoundaryProcessor`. Test retirement, future pool parameters, snapshot timing, committee delay, reward rounding, fees, refunds and AdaPot conservation across fork, rewind and re-entry.

For a Dijkstra block containing pool registrations, build the active and pending VRF and BLS ownership index once from the selected pool history and update it in transaction order. Keep the index in the block overlay so rollback and restart see the restored registrations. This costs a registry scan on registration blocks and needs a large-pool benchmark before activation. Check proof of possession at registration and again when loading a voting set. The [w49 POOLUPDATE rule][w49-update] dates a rotated key submitted in E to E+2. Keeping the active key preserves its age, including when a pending replacement is cancelled.

W49's DRep pulser adds each active proposal deposit to the voting power of the pool delegated by its return credential. Resolve that delegation from the frozen mark. This also applies to the PV11 hard-fork vote when the W49 Dijkstra upgrade is configured. Keep deposits out of reward and Leios stake. At epoch 8, adding the 100,000 ADA fork deposit raises the voting total to 51,456,966,660,348 lovelace. Ordinary Conway configurations retain the existing calculation.

Use the era running the tick to interpret durable boundary steps, including restart at the fork. On W49a the transition into epoch 9 runs Dijkstra EPOCH. The hard-fork proposal refund of 100,000,000,000 lovelace is already present in that mark. The same credential held 10,100,000,000,000 lovelace in the epoch 8 mark and 10,200,000,000,000 in epoch 9. The W49 Shelley bootstrap seeds mark, set and go from the same initial staking distribution even when Musashi starts in Conway. Only a direct Dijkstra start seeds initial Leios seats.

Conway retains snapshot then retirement. Under the [w49 EPOCH rule][w49-epoch], reap before the delegation scan, then seal the committee size with the enacted parameters and completion marker. Recovery must use the same ordering for both partial pool cleanup and committed refund evidence. Yano currently stages delegation rows for governance before sealing the voting set. Full governance, reward-rest and hard-fork order parity still require reference-state comparisons.

For PV12 reward epochs, share one per-pool calculation between the materialized and streaming paths. Keep epoch pots in cf-rewards. Apply leverage only to sigma-prime in [maxPool'][w49-set], preserving the original pool stake for performance and payouts. Read the registered margin fraction at the stake epoch and compare it to the minimum by cross multiplication. Floor the maximum, earned pool reward and individual payouts separately. Before PV12 use the existing cf-rewards path. The first reward update computed in Dijkstra uses translated previous parameters. They carry the leverage field and still identify PV11. [Shelley/Rewards.hs at 3fba3781](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs#L294-L357) applies minimum cost and margin to both member and operator splits only once those reward parameters identify PV12. A fork enacted in epoch 2 therefore first applies the floors to rewards paid in epoch 4. Activation requires reference epoch totals, including deregistrations, across the transition.

### D6. Separate completeness, validation and participation

- **Validation settings.** Keep `yano.validation.shadow-sync` diagnostic. Its current scope is Conway. Reuse it for Dijkstra diagnostics when the shadow runner can capture the complete point. `yano.validation.engine` selects the admission engine. Neither option authorizes PV12 activation. The validating Dijkstra follower must pass the complete block transition before publishing effects. The standard build includes the evaluator and its qualification tests.
- **Following.** Require a complete point and correct state effects even where existing validation settings trust the upstream. `BodyValidatorFactory` currently supports only `none`. [`ShadowSyncValidator`](../runtime/src/main/java/org/yanoproject/runtime/validation/shadowsync/ShadowSyncValidator.java) counts every non-Conway era as pre-Conway and captures only RB CBOR. Make readiness and diagnostic coverage explicit. A trusted-source follower must say which checks it omits. It cannot claim independent validation, serve as a validating relay or forge.
- **Enforcement.** Reuse the pre-application capture and compensation model in [proposed ADR-061](https://github.com/bloxbean/yano/pull/229). Validate ordinary blocks against the ticked view. For a certifier, first stage the EB on the state left by its parent, at the announcement slot, with its own `EBLEDGERS` limits. Then tick to the child, verify `BBODY` and `LEIOSCERT`, and replace or clear the announcement. Publish the combined effects only on success. Capture both slots in diagnostics. Never run the EB twice through a merged transaction list.
- **Endorser limits.** For construction and verification use the active parameters at the announcement. Count the original ordered references and complete transaction bytes separately. Reject duplicate body IDs and sum declared memory and CPU across every parent and child. Recheck the retained parent and the certificate when verifying a stored companion. This leaves referenced script sizes and transaction validity to the pre-application UTxO view.
- **Committee.** Validate pool BLS proofs of possession, uniqueness, re-registration, retirement and expiry. Derive the [ledger committee][committee] from the appropriate stake snapshot, descending stake with ascending pool ID ties. Preserve keyless seats and active-stake weights. Check committee membership, signer bitmap, key availability, quorum and aggregate signature over the **announcing header hash**. Under the [reference rule][cert], require the same epoch and a minimum slot gap of `ceil((3 × announcementMs + voteMs + diffusionMs) / slotMs)`. Revalidate against each target. Reuse a vetted BLS implementation with Haskell vectors and native packaging tests.
- **Voting epoch.** For a Dijkstra epoch E, Yano keys its delegation snapshot by E. The [w49 SNAP rule][w49-snap] takes the mark on entry to E+1. The [mark becomes the set][w49-set] for E+2. Freeze committee size and the stake of every registered pool, including zero-stake and keyless pools, with the registration active for that set. Do not borrow a pending key if history is missing. Compute the maximum key age in epochs as `ceil(maxKESEvolutions × slotsPerKESPeriod / epochLength) + 2`. Use the existing epoch snapshot generation and rollback range. An incomplete generation cannot supply a voting set.
- **Participation.** Following a certificate needs no local voting key. Serving data, validating transactions, signing votes and issuing blocks each require separate evidence. Keep Praos selection on RBs. An EB cannot compete as a chain tip or confer Peras weight.

The isolated ordinary-block writer uses the selected era for both prefix sizing and final encoding. Charge every child redeemer to the parent batch. In the W49 header, report the supported major and software tag zero, then encode the absent certificate and announcement as `false` and `nil` before signing. The tag is a local qualification choice. Use the reader's header hash for both the result and the staged nonce. The runtime protocol gate, storage and publication stay closed until the ledger and producer exits pass.

For isolated certificate construction, bind each vote to a single eligible pool and the announcing header hash. Verify individual signatures before aggregation. Swapping two valid signatures between pools can preserve the aggregate while misattributing both votes. Construct the bitmap in frozen seat order, then run the follower's quorum and aggregate checks. A certifier uses its parent to derive height and previous hash and carries zero inline transactions. KES covers the certificate flag and the commitment to the unified body. No local vote or production role follows from this writer test.

**Vote safety.** Keep the local voting journal outside chain checkpoints.
Initialize it once with the network genesis hash. Reopen it exclusively and
stop on missing or malformed history. Before signing, match the pool and
key to the frozen committee, reconstruct the ordered EB commitment and
check the supplied voting window. Synchronously persist the highest
announcing slot and header hash for the pool before using the key.
Never lower that slot on rollback, restart, key rotation or a missed
deadline. Check the deadline again after storage and before returning
the signature. A crash can lose a vote. It must never allow a second vote.

First-time BLS enrollment is also allowed on a selected Dijkstra body
with a consistent era start. Before the first vote, persist the highest
of the body slot, selected header slot and network slot at startup
alongside the network identity in one synchronous write. Only later
announcements are eligible. This cutoff applies across pools and key
rotations. Existing genesis-only identities remain valid. The extended
identity fails closed on older readers. Enroll once per chain database.
A missing journal after enrollment still requires recovery of the
original voting history, even after rolling the chain back to origin.

The isolated signer uses generated keys and a supplied window. Enabling
voting still requires verified ledger eligibility, selected chain checks,
network-derived timing, operational key custody and exclusive ownership
across failover hosts. Copying a signing key to a second journal or
restoring an older journal defeats the single-writer guarantee.

### D7. Treat JuLC support as a prerequisite for PV12 script validation

At the initial inspection, JuLC [`0.1.0-pre22` and the inspected `main` branch][julc] resolved to `b782bf4c`. A direct probe of the published `julc-vm` JAR resolved V1, V2 and V3 at PV11. All three threw `UnsupportedLedgerTargetException` at PV12. [`ProtocolFeatureRegistry`][registry] caps the major at 11 and `PlutusLanguage` ends at V3. **A PV12 block containing only existing scripts already needs a JuLC upgrade.** An era-aware CCL reader cannot supply that capability.

There are two callers with different responsibilities.

| Path | Ownership and decision |
|---|---|
| Validation, replay and forging (`java-julc`) | Yano's [`JulcScriptPhaseEvaluator`][phase] constructs Conway arguments via `ConwayTxInfoTranslator`. The PV12 build uses the V1–V4 argument API from [JuLC #396](https://github.com/bloxbean/julc/pull/396) with the context fixes in [JuLC #400](https://github.com/bloxbean/julc/pull/400). [`JulcMachine`][machine] uses JuLC's `JulcScriptAdapter` and `JavaVmProvider` directly, with the redeemer's declared budget. Yano owns witness resolution and verifies every argument's body ID, child index, purpose, pointer and script hash before execution. Require J1–J3 and J5 validation evidence before M4 exits. |
| ExUnits estimation (`julc`) | [JulcTxEvaluator][estimate] delegates to JuLC. The [catalog API][upestimate] lacks body-aware results. The [JuLC #395](https://github.com/bloxbean/julc/pull/395) qualification build estimates each body with its own context. Require J4 before offering this estimator for Dijkstra in M7. An estimate cannot establish block validity. |

This revises the initial plan to build a second PV12 translator in Yano. Sharing the encoder with JuLC estimation avoids two representations drifting apart. The estimator runs with a transaction maximum. Ledger validation runs each program under the exact budget in its original redeemer, requires unit from V3 and V4 and compares the result with the parent validity flag. Translation gaps and missing evaluator capabilities stop validation. Only an actual script failure may confirm a negative flag. An empty script set passes phase two.

Resolve parent and child inputs together at one point. Preserve the body ID, zero-based child index (absent for the parent), purpose and redeemer index through the evaluation gateway. Keep existing REST keys such as `spend:0` for the parent. Yano extends the response with `child:<subIndex>:<purpose>:<index>`, for example `child:1:guarding:0`. Fail the entire request on duplicate pointers or a failing body. A flat evaluator must decline a batch. The testkit CCL adapter cannot represent child estimates and rejects them. The [qualification recipe](../qa/dijkstra.md) selects the typed JuLC API at compile time to avoid linking the catalog build against an unpublished method.

Check engine support **before** well-formedness or evaluation. Today `JulcMachine.isWellFormed` catches runtime failures as malformed scripts. A missing profile must yield an unsupported-engine result, never a ledger rejection or a phase-2 failure that could validate a collateral-only transaction. Do not substitute PV11, map V4 to V3 or retry with another engine. This dependency does not block CBOR ingestion, EB fetching or fixture replay without execution.

The following matrix is from [Plutus `59be1926a`][plutus] as a development reference. M0 must pin the actual node's Plutus revision alongside ledger and consensus. The [version table][versions], language-specific `EvaluationContext` and `ParamName` files and [evaluation rules][eval] determine the profile.

| Ledger language at PV12 | Builtin semantics variant | Ordered cost parameter names | Successful return |
|---|---|---|---|
| V1, V2 | F | 351 each | Any successful result |
| V3, V4 | G | 369 each | Builtin unit |

The counts describe this revision. Validate each named model independently. Apply the pinned ledger rules for missing, shorter or longer vectors. Keep the Plutus language, the program's Plutus Core version and the effective protocol major distinct. In this revision all four languages gain Plutus Core 1.2.0 and batch 7. Full scope checking covers `case` and `constr` from PV12. Matching on `Data` additionally requires program version 1.2.0 or later.

For V4, follow [Dijkstra translation][txinfo] and the [Plutus data encoding][contexts]. Supply one list-encoded context with transaction info, redeemer, script info and executing script hash. A top-level guarding script sees `TopTxInfo` including child transaction information, guard-specific datums by transaction ID, starting balance constraints and the simplified batch view. A sub-transaction guard gets no such enclosing value. Preserve indexed sum constructors and list-encoded records. A fourth field appended to a V3 constructor would produce different data.

**Scope boundary.** JuLC's compiler, optimizer, typed V4 authoring API, blueprint generation and other VM backends can ship separately. Yano can validate externally built scripts with the Java VM. The Plutus BLS builtins do not provide evidence of Leios voting-key or certificate interoperability. M6 requires its own verification vectors.

### D8. Deliver incrementally on `main` and release by capability

**Keep `main` releasable after every merge.** Use short-lived branches for individual tasks or small groups with one testable outcome. Stack a PR on its prerequisite when review can proceed in parallel. Merge the parent first, then retarget the child to `main`, remove any already-merged commits from its diff and rerun checks against that base. A temporary integration branch can exercise several pending changes together. It carries no release or long-term development history. Keep [#239](https://github.com/bloxbean/yano/issues/239) as the durable tracker after the umbrella PR merges.

**Isolate behaviour by era.** Resolve the era and effective parameters once at each entry point as in D1. Dispatch to era-specific rules where semantics diverge. Share unchanged behaviour under the existing regression tests. Keep Conway encodings, ledger results, database reads, network defaults, public APIs and configuration stable. Do not select Dijkstra by network name, software version or a collection of permanent feature switches. Exercise experimental paths with pinned fixtures and isolated devnets. Test the return to Conway on rollback as carefully as entry into Dijkstra.

**Distinguish recognition from readiness.** A build may decode a header before it can apply the body. Check the requested role and its dependencies at startup, at the transition and on resume. If the next point requires unsupported rules or unavailable certified data, preserve the last complete durable point, identify the missing capability and halt the affected path. Never fall back to Conway validation, bypass validation automatically, advertise unsupported protocols or forge across that boundary. Header progress alone cannot establish ledger readiness.

#### Merge evidence

Every implementation PR names its tracker IDs, affected capabilities, Conway impact, tests run and remaining gaps. Include the relevant checks below even for a shared dependency change whose new fields are only used in Dijkstra.

| Change | Evidence before merge |
|---|---|
| Codec, era dispatch or dependency pin | Pre-fork bytes and IDs unchanged, positive and negative target vectors, supported version matrix and consumer alignment |
| Ledger or epoch processing | Conway conformance plus matching preview, commit, rewards, governance and AdaPot across the affected boundary |
| Peer or apply pipeline | Haskell interoperability, mixed versions, disconnect, rollback and recovery without losing or duplicating effects |
| Storage or projection | Open an existing Conway database, restart, replay and rewind. Demonstrate backup and restore before any irreversible migration |
| Validation or production | Reference verdicts, shadow comparisons and JVM/native parity for the claimed role, plus devnet peer acceptance for forging |

#### Release strategy

1. Continue the normal Yano release line. Ship completed, isolated changes progressively while Conway remains supported. Milestones are evidence gates, independent of version numbers. A release can include Dijkstra decoding while listing Dijkstra ledger application as unsupported.
2. Use the catalog's published Yaci and CCL snapshots for development while releases are unavailable. Record resolved builds and checksums with the reference evidence. Recheck alignment, conformance and interoperability when a snapshot changes. Follow [ADR-065](065-consume-yaci-app-message-throughput.md) for replacing development snapshots with qualified releases before a Yano release.
3. After M0, prioritize era handling, state translation, nested effects and EB persistence. Work on committee checks, phase-1 rules, networking and query surfaces as their inputs become available. Schedule JuLC execution and estimation late. Keep M4 and dependent role exits open until their J gates pass. A trusted-source experiment provides no independent-validation evidence.
4. Apply M10 throughout delivery. Run [release QA](../qa/README.md) on each release candidate, retaining the existing Conway gates. Publish the tested network, protocol, engine and role matrix, experimental limitations, last safe downgrade point and recovery instructions. Promote each role only after its own exit criteria and reference-network rehearsal pass. Requalify after incompatible upstream changes.

### Alternatives and costs

Switching the whole follower to `BlockSync` would bypass Yano's header selection, range control and recovery barriers. Persisting only the merged Yaci block would lose the wire commitments. Refetching all EBs on restart would make offline recovery depend on archival peers. The companion record adds storage and read amplification, and waiting for an EB can stall later bodies. Measure retained bytes, queue occupancy and recovery time under realistic loads before setting limits. Sharing a single verified traversal reduces the risk that a faster projection path computes different effects.

## Implementation tracker

Use each ID in the implementing PR. Tick it only with a merged change and linked test evidence. The umbrella PR tracks milestone completion until merge, then #239 carries the checklist. M5 can start with fixtures while M2–M4 proceed. M6 joins those paths. Apply M10 separately to each role.

| Milestone | Prerequisites | Primary implementation areas |
|---|---|---|
| M0 | None | Testkit, conformance, dependency alignment |
| J | M0 | JuLC PV12 Java VM, Yano integration and ExUnits estimator |
| M1 | M0 | Runtime genesis, era history, header and body validation |
| M2 | M1 | Ledger state, epoch processing, governance |
| M3 | M1, M2 | Cardano API, UTxO, accounts, archive |
| M4 | M2, M3, J1–J3 and J5 | Ledger rules, script evaluators, conformance |
| M5 | M1, Yaci completion API for live testing | Peer sessions, ordered apply, chain storage |
| M6 | M4, M5, BLS verification | Consensus, ledger state, sync |
| M7 | M4, J4 for JuLC estimates, M6 for certification | Mempool, transaction services, diffusion |
| M8 | M6, M7, Yaci responders | P2P, server, query and history APIs |
| M9 | M8, unified writer and voting support | Block producer, devnet, consensus |
| M10 | Applicable role milestones | QA, compatibility, deployment, operator documentation |

### Current evidence and remaining work

The [qualification record](../qa/dijkstra.md#combined-w49-qualification) identifies the exact snapshot builds, two genesis files and test selection. A result for one role does not authorize another. The following table describes the implementation stack. The checklist below tracks merged work.

| Work | Demonstrated in isolation | What closes the remaining gap |
|---|---|---|
| M0–M1 | Pinned W49 bytes and W49a genesis, header checks, capability stops, forced transition with a Conway control and independent W49a PV12 parameter captures | Repeat on release dependencies and compare the complete transition state |
| M2–M3 | Upgrade overlays, proposal era persistence, pool keys, rewards, snapshots, child effects, projections and a [genesis-to-59,003 archive replay](../qa/dijkstra.md#frozen-musashi-tip-on-17-december-2026) and a [108-block UTxO and fee comparison](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-the-historical-utxo-comparison) | Match parameter, account, reward, UTxO, governance and committee state after multiple epochs, restart and rollback |
| M4 and J | Account intervals, withdrawals, direct deposits, ordered certificate checks, W49 BLS proofs and pool key ownership, treasury, proposals and voter eligibility, batch and legacy parent balance, fee tiers, collateral and budgets, per-body key witnesses, datum scope, integrity and exact redeemer maps, batch script coverage, guard checks, native evaluation, V4 estimates, local V1–V4 execution with declared budgets, atomic replay effects, independent checks of 32,521 epoch 30 transactions and [21 exact W49a CPU and memory comparisons](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-w49a-script-costs) | Extend the 370 W49 execution comparisons to new upstream cases. Qualify pool lifecycle and complete continuous state transitions. Qualify the remaining public query and construction paths for exact prices |
| M4.4A | [W49 replay](../ledger-conformance/docs/dijkstra-imp.md) covers 1,040 examples, 84 direct signals and 946 post-reward node boundaries including 30 separate recovery runs | Extend exact payload checks and review the upstream pins |
| M5–M6 | Bounded fetch, storage, rewind, index reads and [historical BLST verification](../ledger-conformance/src/test/resources/dijkstra/README.md#historical-musashi-committee-evidence) at 14,499 and 31,396, including a pruned parent, plus 17,841 archive certificates and [249 more from the live relay](../qa/dijkstra.md#epoch-57-relay-extension) with chain-derived pool keys and voting stake. [Checked replay from genesis](../qa/dijkstra.md#checked-history-from-genesis) matched W49a at 59,003 and 59,752 with Praos and transaction validation in one pass. | The [running daemon](../qa/dijkstra.md#daemon-qualification) recovered across two endpoints for one chain. Exercise sustained recovery across independent relays. The [live pool relay test](../qa/dijkstra.md#pool-relay-handover) compares a bounded historical range across three registered endpoints. |
| M7 | Body-aware evaluation, child conflicts and original submission bytes | Repeat eviction across competing forks and long-running multi-peer diffusion |
| M8 | W49 V16 negotiation, retained protocol 18/19 replies and [bidirectional transaction submission](../qa/dijkstra.md#v16-transaction-interoperability) | Complete unconfirmed offers, retention under pruning, sustained relay testing and query compatibility |
| M9 | Private JVM production, live votes, certification and competing issuers | Qualify partitions, election rollback, operator recovery and native parity |
| M10 | JVM transition and regression jobs plus reproducible local integration | Qualify the selected role on release dependencies, native and container builds, consumer paths and sustained performance and recovery workloads |

### M0 — Freeze a reproducible target

- [ ] **0.1** Record node, ledger, consensus, Plutus, network, CDDL, fixture and genesis hashes for a Conway baseline, a Dijkstra transition without EBs and an active Leios case. Compare the selected candidate to the drift list above.
- [ ] **0.2** Verify CCL, Yaci, julc and Scalus resolution in the app, published consumer and native build. Record unsupported operations and coordinate strict decoding, V4 evaluation, EB delivery, server codecs and unified writing with upstream owners.
- [ ] **0.3** Extend `testkit` and `ledger-conformance` with versioned input bytes and independent expected headers, verdicts, failure tags, effects, parameters and state digests. Label missing corpora explicitly.

**Exit** — A clean checkout reproduces the reference cases. A missing target or skipped corpus cannot yield a passing gate.

### J — JuLC execution and estimation

**The Java VM at [JuLC `4380d2ff`](https://github.com/bloxbean/julc/tree/4380d2ff) evaluates Plutus V4 on the explicit PV12 profile.** The Yano catalog still selects `0.1.0-pre22`. Use the [local builds and checks](../qa/dijkstra.md#julc-v4-execution) to exercise the W49 path. Keep public activation gated on the published dependencies and role-specific checks below.

| Scope | Evidence through 18 December 2026 | Remaining release checks |
|---|---|---|
| Java VM | 106 available builtins at PV12. All 91 batch 7 cases per language passed for V1–V4, including 73 numeric budgets per language. [JuLC #401](https://github.com/bloxbean/julc/pull/401) passed 2,101 upstream text and FLAT cases on the V4 target on JVM and a standalone native runner. | Recheck against the release Plutus pin and cost models when they change. |
| Ledger execution | [W49 differential replay](../ledger-conformance/docs/dijkstra-imp.md#offline-replay) matched 370 executions, including 89 V4 calls. All 296 successful calls matched consumed CPU and memory. | Haskell supplies no consumed units for failed calls. The recorded Musashi V3 range cannot establish live V4 usage. Native parity remains open. |
| Estimation | Body-aware estimates cover V4 guards, nested members and reference scripts. Validation checks the declared budget separately. | Compare the estimator independently for each advertised purpose and body before enabling admission. |

JuLC owns J1 and J2. Yano owns J3. J4 and J5 span both repositories. Keep the checkboxes open until each release gate passes. The [JuLC evaluation target](https://github.com/bloxbean/julc/blob/4380d2ff/adr/079-dijkstra-evaluation.md) is separate from V4 compiler output, typed authoring and support in other VM backends.

- [ ] **J1** [JuLC #386](https://github.com/bloxbean/julc/issues/386) — Extend `julc-core` and `julc-vm` with a PV12 profile for V1–V4, language and program gates, F/G semantics and the pinned FLAT limits. Update `JulcScriptAdapter` to enforce the V3/V4 trailing-byte rule. Preserve rejection of unqualified future targets.
- [ ] **J2** [JuLC #387](https://github.com/bloxbean/julc/issues/387) — In `julc-vm-java` implement the selected scope and casing rules, model parsing, provider configuration and metering. Verify experimental `MultiIndexArray` (101) and add `Policies`, `AssetCount`, `KeepPolicies` and `DropPolicies` (102–105 at the reference revision). Test arity, failures and exact CPU/memory per language against Haskell.
- [ ] **J3** Pin the qualified JuLC artifacts together in Yano. Keep `PlutusScriptDecoder` (tags through 105 at PV12), `ScriptCollection`, `JulcMachine` and phase-2 collection with the same target. Add V4 argument construction, strict decoding and unit returns. Carry body identity in Yano’s `ScriptOutcome`. Keep provider caches isolated across language, version, model update and rollback.
- [ ] **J4** [JuLC #388](https://github.com/bloxbean/julc/issues/388) — Extend `julc-cardano-client-lib` estimation for V4 witness and reference scripts, guards and nested bodies. Carry body identity through the CCL result contract and Yano's `EvaluationResult`. Prove two children with identical purpose and index remain distinct. Reuse common context encoding where it satisfies both paths.
- [ ] **J5** [JuLC #389](https://github.com/bloxbean/julc/issues/389) — Extend JuLC differential tests and Yano conformance, shadow replay and native parity. Compare encoded arguments, success or failure stage and exact ExUnits across PV11→12→11, including old scripts, new builtins, scope errors, non-unit returns, budget exhaustion and unavailable profiles.

**Exit** — M4 requires J1–J3 and J5 validation evidence on JVM and native. M7 also requires J4 and estimation parity for the advertised JuLC path. Record the tested artifacts and reference revisions for each.

### M1 — Decode, recognize and safely stop at the fork

- [ ] **1.1** Implement D1 mappings, genesis loading and transition detection for sync, bootstrap, snapshots and devnet. Clear stale era metadata on fork rollback. Reject unknown versions before canonical mutation.
- [ ] **1.2** Update strict header, KES and protocol-view checks, block envelope handling, raw body checks and shadow parsing. Exercise producer version above, equal to and below the effective major and a nonzero software tag.
- [ ] **1.3** Add capability checks before body commit, submission, serving and production. Report unsupported Dijkstra or missing EB data separately from a peer-invalid verdict.

**Exit** — Both layouts match reference points and body digests. Crossing, starting in Dijkstra, reconnecting and rewinding work at the header level. Unsupported bodies leave the durable body tip unchanged.

### M2 — Translate and persist ledger state

- [ ] **2.1** Implement upgrade translation, pool ownership indexes, genesis overlays, epoch preview, all 23 new parameter keys and V4 cost-model key 3. Round-trip absent, nil and value updates, including pending and enacted state.
- [ ] **2.2** Fix governance action storage and reload at the source. Test proposal creation in both eras, ratification across the boundary, mixed parameter groups, guardrail failures, enactment after restart, expiry and rollback.
- [ ] **2.3** Implement the pinned pool transition order, committee snapshots, leverage and margin calculation in both reward paths. Expose new fields through effective parameter suppliers and DTOs.

**Exit** — Compare preview with commit and the Haskell node over the transition and subsequent reward and committee rotations. State after restart and rewind matches uninterrupted replay.

### M3 — Apply nested transactions and account changes

- [ ] **3.1** Implement D4 traversal and batch effects for persistent and in-memory stores. Handle deposits, refunds, mint, pool and DRep certificates, proposals, votes, auxiliary data, collateral return, fees and script references. Enforce deposit-bearing registration tags 7/8 and removed tags 0/1/5/6 by era.
- [ ] **3.2** Implement guarded account updates, partial and legacy withdrawals, balance intervals and direct deposits. Retain Conway's delegation check only where applicable.
- [ ] **3.3** Extend projections, filters, wallet indexes and transaction lookup. Define parent and child IDs, source, ordinal, status and rollback for API consumers. Verify sub-ID spends, same-batch double spending, a sub-DRep registration, duplicate submission and an invalid parent.

**Exit** — Live apply, replay, rebuild and rollback yield identical UTxO, balances, governance, fees and history. No child is charged a second top-level fee.

### M4 — Validate ordinary Dijkstra and execute scripts

- [ ] **4.1** Dispatch `JavaLedgerValidationEngine` by era through existing `TxValidationRequest` and `ValidationEnv`. Extend the ledger rules for sub-ledgers, entities, validity and forecast, witness duplicates, batch limits, minimum UTxO, conservation, reference-script tiers and legacy restrictions. Keep typed predicate failures and exact rule ordering.
- [ ] **4.2** Support ordered key/script guards (14), the union of required top-level guards (24), native `RequireGuard` (6), and `Guarding` redeemers (6) indexed in credential order including keys. Check nil datums for key/native guards and required data for Plutus guards.
- [ ] **4.3** Add V4 script hash prefix 4, witness key 8, auxiliary key 5, reference-script storage, per-body integrity hashes, language views and execution budgets. Extend `ScriptPhaseEvaluator` and Yano’s Dijkstra translator for top/sub contexts. Test V1–V3 restrictions, unsupported sub-script languages and phase-2 verdict mismatch.
- [ ] **4.4** Test `java-julc`, `java-scalus`, `scalus` and evaluation APIs against their actual capabilities. Report unsupported contexts explicitly. Extend `SyncBlockValidator`, dumps and conformance reporting to distinguish rejected, unavailable, skipped and verified cases.

#### M4.4A — Haskell ledger conformance

Keep [the Haskell inventory and replay contract](../ledger-conformance/docs/dijkstra-imp.md)
alongside Amaru and PRAGMA node-diversity. Review upstream during rule work, at each
ledger pin update and before release qualification. Track gaps in #239.

- [x] **A.1** Inventory the pinned Dijkstra and inherited Imp suites, separate implementation tests and formal properties, and compare a newer revision.
- [x] **A.2** Export reproducible W49 LEDGER cases for SUBLEDGER, SUBUTXO and SUBUTXOW. Preserve fixed-up CBOR, pre-state, parameters, results, failures and provenance. Two runs produced identical bytes.
- [x] **A.3** Extend the existing harness with PV12 decoding, state projection and explicit unsupported outcomes. Preserve Conway behavior.
- [x] **A.4** Replay the initial 273 transitions in 101 examples including setup. Compare ordered failure constructors and collection reasons or the projected state, fees and donations.
- [x] **A.5** Publish [suite results and a per-step trace](../ledger-conformance/docs/dijkstra-imp-results.md) separately from manual ports, upstream formal outcomes, node-diversity and historical checks.
- [x] **A.6** Correct the observed child input, output, treasury and script collection discrepancies. The local CCL and JuLC run matches 183 applications and 90 rejections. Keep the ten expected formal divergences visible.
- [x] **A.7** Gate the original three suites offline. Require 263 catalog matches and ten exact unsupported outcomes or all 273 matches with both local engines.
- [x] **A.8a** Export every registered W49 suite and the additional implementation examples twice. Check the 50 group digests, preserve all 1,040 paths and report the 30 examples without a LEDGER or NEWEPOCH hook. Run the two maxPool properties separately.
- [x] **A.8b** Compare the 10,435 LEDGER outcomes. Local [JuLC #399](https://github.com/bloxbean/julc/pull/399) and CCL match 9,859 applications and 560 ordered rejections. Keep 15 protocol exclusions and one wire rejection visible. Remove the 424 historical missing-engine exclusions in the 11.3 build. Compare deposit, fee and donation deltas, active and pending pool keys, collection reasons, treasury and reference limit values and imbalance coin deltas.
- [x] **A.8c** Check all 946 NEWEPOCH projections independently. Verify pool promotions and retirements, epoch, block counts, UTxO, fee and reserve deltas and donation reset.
- [x] **A.8d** [Audit the examples outside the hooks](../ledger-conformance/docs/dijkstra-imp.md#audit-of-the-30-examples-without-a-transition). Port MEMPOOL short-circuit and reapplication checks. Check announcement and certificate boundaries, the mainnet key lifetime and 200 Haskell and Agda maxPool results separately.
- [x] **A.8e.1** Bootstrap mark, set, go and the first two voting epochs from Dijkstra genesis. Verify replay, restart and Conway isolation.
- [x] **A.8e.2** Compare full vote maps for every applied transaction. Remove stale DRep votes on Dijkstra deregistration and verify rollback.
- [x] **A.8e.3** Check 946 boundary projections for distributed rewards, refunds, withdrawals, enactment, mark stake and set/go rotation. The checks consume upstream ratification and reward updates.
- [x] **A.8e.4** [Export and check direct signals](../ledger-conformance/docs/dijkstra-imp.md#direct-w49-checks) for BBODY, EB, LEIOSCERT and LEDGERS. Compare 84 signals in 40 examples separately from setup transactions and check both genesis committees.
- [x] **A.8e.5** Compare selected fields for each payload-bearing constructor in the 560 rejected W49 transactions. Check complete missing-account and datum sets.
- [x] **A.8e.6** [Replay 946 node boundaries](../ledger-conformance/docs/dijkstra-imp.md#node-boundary-replay) from the completed reward update. Compare mark, balances and surviving proposals through POOLREAP, SNAP, governance and spendable credits.
- [x] **A.8e.7** Compare SPO and DRep voting stake, including virtual DReps, over the same 946 boundaries. Keep active deposits in voting power only. This changes SPO totals in 57 cases. Recover all 30 Implementation-SNAP boundaries after the persisted snapshot step without counting governance credits twice.
- [x] **A.8e.8** Recompute all 946 reward updates from GO, including 17 with blocks and 12 with payouts. Apply computed credits to the node boundary replay.
- [x] **A.8e.9** Compare ordered W49 ratification decisions (151 accepted, 48 expired), treasury and reserves at all 946 boundaries. In PV12, evaluate against the post-reward treasury including enactment and donations. Carry the remaining budget, purpose roots and updated thresholds through the round. Persist enactment order and use it in snapshot reads.
- [x] **A.8e.10** Store the Dijkstra block effect index. Use submission order for equal-slot proposals in both the ratification engine and the canonical ledger view. Keep Conway records unchanged.
- [x] **A.8e.11** Compare payment credentials, networks, lovelace and nested assets in the applicable W49 size and collateral failures.
- [x] **A.8e.12** Compare W49 action bytes, return accounts and parameter keys. Compare active and pending pool terms and their promotion at the boundary.
- [x] **A.8e.13** Compare W49 pool and registered DRep delegator sets against the accounts after each applied LEDGER transition. Check stale and missing credentials independently of forward delegations.
- [x] **A.8e.14** Compare Dijkstra proposal and DRep anchor URLs and hashes through ledger effects, shadow reads and the 946 RocksDB epoch transitions. Exercise DRep anchor replacement and removal separately.
- [x] **A.8e.15** Compare the pool, 192-byte BLS key and 96-byte proof in 33 POOL and SUBPOOL failures across 31 rejected transactions. Check the Haskell binary failure wrappers and preserve ordering.
- [x] **A.8e.16** Report all malformed guard credentials for a Dijkstra body. Check complete credential sets and key versus script identity in eight W49 guard failures.
- [x] **A.8e.17** Check the original inline datum CBOR on W49 UTxO entries alongside the decoded outputs. Reject re-encoding of an equivalent value.
- [x] **A.8e.18** Compare all 17 W49 integrity failure payloads including the exact preimage or its absence. Check instant stake after LEDGER and the last EB announcement across LEDGER and NEWEPOCH.
- [x] **A.8e.19** Compare 370 ordered Haskell V1–V4 executions with JuLC across 334 W49 transactions. Check serialized arguments, limits, logs and outcomes, plus exact consumed units on 296 successes. Failed evaluations have no Haskell consumption result.
- [x] **A.8e.20a** Replay the W49a archive from Conway genesis through the epoch 9 fork and epoch 30 volatile tail. Compare UTxO, stake, fee pots, pool fields, issuer counts and committees using the CLI voting stake and parameters.
- [x] **A.8e.20b** Recalculate [four real W49a reward updates](../qa/dijkstra.md#musashi-reward-parity). Compare 884 positive payouts, 53 omitted zero entries, all account balances, fee consumption, treasury and reserves. These windows contain no proposals.
- [x] **A.8e.20c** Match the [frozen epoch 57 point](../qa/dijkstra.md#frozen-musashi-tip-on-17-december-2026) after 16,304,356 transaction bodies. Match UTxO, instant stake, delegates, pool keys, deposits, fees and issuers. Use supplied stake distributions, parameters and validity flags.
- [x] **A.8e.20d** Replace CLI stake and Dijkstra parameter inputs with genesis, chain registrations, rewards, snapshots and parameter changes. Compare all 678 reward balances, treasury, reserves, voting stake and committees. Assume the four observed enactments and transaction validity flags.
- [x] **A.8e.20e** Derive the four Musashi enactments from proposals, votes, committee authorizations and stake with the ratification engine. Check fork and epoch 56 pool voting totals, action IDs, DRep expiry and dormant epochs against W49a.
- [x] **A.8e.20f** Exercise UTxO reconciliation after an unavailable companion at 31,399. Reopen at 31,398, resume to 31,476, repeat and roll back to 31,368. Check both UTxO digests.
- [x] **A.8e.20g.1** [Commit a checked block](../qa/dijkstra.md#checked-block-commit) with its companion, account and UTxO changes, fees, issuer counts, cursor and rollback data in one RocksDB batch. Reject an incomplete epoch, a corrupt EB and a missing spent input. Reopen and rewind the 108-block epoch 30 differential.
- [x] **A.8e.20g.2** Capture and validate against the ticked RocksDB parent inside the write section. Include all eleven fixed references and collateral inputs in the database and the comparisons. Preserve original script bytes during bootstrap and use the Dijkstra decoder for V4 outputs.
- [x] **A.8e.20g.3** [Halt test JVMs at the W49a fork](../qa/dijkstra.md#fork-recovery). Resume a post-reward checkpoint, enact PV12, commit 9,727, reopen, roll back governance, committee, account, UTxO and chain state to 9,726, then reopen and reapply. The fixture starts with a sparse ledger and a pending hard fork.
- [x] **A.8e.20g.4** Halt a third JVM after the chain rewinds but before the account and UTxO stores see the rollback. Recover both stores via reconciliation, restore PV11 and reapply the fork.
- [x] **A.8e.20g.5** [Replay from Musashi genesis](../qa/dijkstra.md#fork-recovery-from-musashi-genesis) with real rewards and governance. Interrupt the synchronous publisher after the UTxO acknowledgement, then interrupt the epoch checkpoint, checked block commit and chain-first rollback. Compare 11,032 UTxOs, 568 parent accounts, both sets of pots and the restored boundary marker. This covers the ledger stores. Keep archive publication and other subscribers in M5.3.
- **Recovery decision.** On a direct Conway start retain committee authorizations and resignations recorded before the genesis committee receives its terms. When starting a Dijkstra boundary, journal the previous completed marker and coordinates in the same write. Undo that phase last. Never manufacture a completion record on an older database that has no journal evidence.
- [x] **A.8e.20h.1** [Check Praos from genesis](../qa/dijkstra.md#praos-from-musashi-genesis) through Musashi block 59,003 using replayed nonces, SET stake, VRF keys and operational certificate counters. Require seven successful stages on every header.
- [x] **A.8e.20h.2** Fetch a retained EB over a V16 loopback TCP session using the live notification client. Interrupt an EB reply from one Musashi address and automatically resume at a distinct relay IP.
- [x] **A.8e.20h.2a** Interrupt three live transaction responses in one range. Drain each failed session and resume from the last durable point. Check all 17 certificates and 10,485 endorsed transactions through 31,432 on two runs. Distinct IPs under one DNS name do not establish operator independence.
- [x] **A.8e.20h.3a** [Extend the compared Musashi checkpoint](../qa/dijkstra.md#epoch-57-relay-extension) from 59,003 to 59,752 using V16. Check Praos, BLST and all 1,143,951 transactions in the range. Match the offline Haskell ledger at the same hash including stake, vote delegation, fees, deposits and every UTxO. Keep the recorded-validity prefix separate from the checked range.
- [x] **A.8e.20h.3b.1** [Validate the prefix before endorsements](../qa/dijkstra.md#fork-recovery-from-musashi-genesis). Require agreement for every Conway transaction and checked Dijkstra commits through block 12,501. Compare all UTxOs, registered rewards and pool delegations, deposit obligations and Ada pots at four independent W49a checkpoints.
- **Direct-start decision.** Resolve the genesis execution prices exactly and inject test genesis cost model overrides after the starting era defaults. Preserve original pool registrations in the Dijkstra profile from the preceding Conway epoch history. Use the latest signed parameters for owner witnesses, including pending updates. Rebuild older experimental projections that lack the certificates.
- [x] **A.8e.20h.3b.2** [Execute the first endorsement epoch](../qa/dijkstra.md#fork-recovery-from-musashi-genesis) after restarting the checked genesis replay. Verify 348 certificates with locally derived committees. Check all 86,669 transactions and match the Haskell ledger at 13,430.
- [x] **A.8e.20h.3b.3** [Check parameter enactment across epochs 13 and 14](../qa/dijkstra.md#fork-recovery-from-musashi-genesis). Compare the pending action and all five limits, validate the 100,000 ADA refund, and match the independent Haskell ledgers at 14,439 and 15,470.
- [x] **A.8e.20h.3b.4** Decode chunked native key hashes at PV12, including the auxiliary data at 18,049. Preserve the encoded script hash and Conway rejection.
- [x] **A.8e.20h.3b.5** [Replay from genesis](../qa/dijkstra.md#checked-history-from-genesis) with Praos, endorsement and transaction validation in the same run. Match both epoch 57 Haskell hashes, pots, outputs and reward accounts. Count all 17,448,278 top-level verdicts and 29 nested bodies separately.
- [x] **A.8e.20h.3b.6** [Fetch 749 blocks across three registered relays](../qa/dijkstra.md#pool-relay-handover). Interrupt three transactions in flight, resume from the durable cursor and match all ranking blocks and 249 companions against the checked cache.
- [x] **A.8e.20h.3b.7** [Compare Musashi through epoch 60](../qa/dijkstra.md#musashi-epoch-60). Derive three successive committees from history and compare the segmented checked ledger through 62,914 with W49a. Re-fetch the public prefix independently and compare every companion. Continuous peer operation remains open.
- [x] **A.8e.20h.3b.8** [Replay ordinary Dijkstra from genesis](../qa/dijkstra.md#dijkstra-testnet-ledger-replay) through 246,136. Require the hard fork preview and post-tick enactment in the checked path on both networks. Pin 11.2 pool snapshot and reward ordering, match the Haskell pots, 528 accounts and 11,129 outputs, and retain the W49 fork recovery and endorsement checks.
- [x] **A.8e.20h.3b.9** [Direct Dijkstra genesis](../qa/dijkstra.md#direct-dijkstra-genesis). Let the configured genesis select an empty epoch-zero ranking block. Keep the existing enactment and checked parent requirements for networks that start in Conway. Replay Musashi W51 with the updated genesis files and preserve W49a fixtures.
- [ ] **A.8e.20h.3b** Sustain a live checked follower across independent peers and repeat the comparison at a shared Haskell point. The full archive and cached relay replay in 3b.5 covers execution, without exercising sustained network handover.
- [ ] **A.9** [17 December upstream review and source ports](../ledger-conformance/docs/dijkstra-imp.md#upstream-review-on-17-december-2026). Recheck the Haskell and node-diversity pins during each review. Run Amaru and PRAGMA Dijkstra cases through their existing runners when available. Remove catalog gaps as the relevant dependencies ship.

**Coverage and release decision.** Count each captured transition once. An upstream Hspec pass, a formal comparison, a Java ledger match and a projection check answer different questions. Require review for new, changed and resolved exclusions. Keep the live PV12 transition closed until the independent application and activation gates pass. The [replay report](../ledger-conformance/docs/dijkstra-imp-results.md) is evidence for M4.4A.

**Exit** — An ordinary PV12 chain crosses from Conway with matching reference verdicts and ledger state. Include negative vectors and at least one V4 guard in a nested batch. Unsupported engines cannot silently approve or fall back.

### M5 — Deliver and persist certified data

- [ ] **5.1** Integrate the D2 Yaci contract into supervised and decorated peers. Test single-connection fetch, V16 negotiation, parent lookup, range boundaries, ordering, cancellation, peer change and bounded retry. Test protocols 18 and 19 with tag-24 replies and V16 MSB-first 64-bit bitmap windows. A V15 fallback must never imply EB availability.
- [x] **5.1a** [Exercise the same build on public Conway, ordinary Dijkstra and Musashi](../qa/dijkstra.md#network-negotiation). Verify V15 fallback, certificate refusal, V16 completion and the real fork envelopes.
- [ ] **5.2** Implement the D3 companion write, complete read and offline assembly in both stores. Include recovery cursors, pruning, archive export, restore, startup migration and sparse replay.
- [ ] **5.3** Inject missing, corrupt, oversized and reordered data, duplicate callbacks, slow peers and disconnects. Crash before and after the chain batch and during each subscriber update. Test two forks at the same slot with different announcements.
- [x] **5.3a** [Interrupt the Dijkstra archive outbox](../qa/dijkstra.md#dijkstra-archive-recovery) during staging and immediately after commit. Check the ledger and projection cursors after restart and verify duplicate delivery and rollback of the 236 endorsed IDs at 31,396.
- [x] **5.3b** [Interrupt DuckLake publication](../qa/dijkstra.md#dijkstra-archive-recovery) while streaming rows and after the receipt commits. Verify atomic visibility and idempotent retry across process restarts with a fixed archive identity.

**Exit** — Replay 31,396 from its prepared parent without a network and recover the exact ordered 236 IDs. Roll back to 31,395 and apply again exactly once. A broken companion never yields an empty successful block.

### M6 — Validate and follow Linear Leios

- [ ] **6.1** Implement D6 committee and certificate verification, including key rotation, missing keys, duplicate ownership, timing edges, wrong signing point and cross-epoch certification. Test quorum boundaries using exact weights.
- [ ] **6.2** Integrate EB-before-child application with preview, canonical commit, rollback, shadow validation and enforcement. Check independent RB/EB limits, invalid flags, certificate presence both ways, new announcement replacement and ordinary children that abandon an EB.
- [ ] **6.3** Compare ordered effects and state against a pinned Leios node. Include an EB transaction valid at the parent but expired at the child, an invalid certificate after successful EB staging and a fork abandoning a pending fetch.

**Exit** — Complete a reference range and live catch-up with zero missed certified transactions or unexplained state differences. Demonstrate bounded backpressure, recovery from an unavailable peer and deterministic rejection of invalid chains before enabling independent validation.

**Historical comparison.** Use independently queried immutable and volatile
tips to isolate a same-epoch difference. Bootstrap only the original
outputs consumed in the range. Require zero unresolved spends, compare
the resulting output identities, values, addresses and datums and match
the fee-pot change. Roll back and compare both ends again. The projection accepts chain verdicts.

**Independent assessment.** In the [combined JVM run](../qa/dijkstra.md#combined-w49-qualification),
also seed the unchanged reference and collateral inputs and registered
script accounts from the immutable ledger. Replay certified transactions
at the announcing slot before inline transactions at the ranking slot.
Advance an isolated view only with effects from successful PV12 assessments.
Require the observed validity flag to agree with execution. Compare surviving
outputs, fees, the selected accounts, stake changes and issuer counts with
the two Haskell snapshots before and after restart and rollback.

**Script costs.** Require exact agreement with the W49a CLI on both memory and CPU for the historical 17-purpose transaction and the four isolated V1–V4 minting examples. The CLI omits redeemer indices, so compare the multiset of script hashes and measured costs. Check pointer identity separately. The mint examples run constant programs and cannot establish argument-byte parity. A negative control flips only the historical block validity flag and must yield `UTXOS.ValidationTagMismatch` after successful execution.

The 108-block historical sample contains 2,053 transactions with 33,091
successful Plutus V3 executions. It contains no invalid transactions,
sub-transactions or epoch transitions. This evidence leaves public admission
and the pre-application stop unchanged. Require negative verdicts, argument
and cost comparisons, and cross-epoch state before activation.

### M7 — Admit, evaluate and diffuse transactions

- [ ] **7.1** Replace `TxBodyType.CONWAY` in `DefaultMemPool`, `LedgerMempool` and `RuntimeNode` forwarding. Select the submission era from the ticked view even for ambiguous legacy bytes. Verify original body ID, fee size and diffusion encoding. Never rewrite signed body fields.
- [ ] **7.2** Extend admission overlays, conflict sets, dependency ordering, eviction and rebuild for sub-inputs, sub-outputs and EB confirmations. Invalidate cached verdicts on era, parameter, point and relevant state changes. Revalidate after fork rollback.
- [ ] **7.3** Update `tx-services`, REST evaluation and submission, SDK and host pricing views. Return per-body purpose/index and errors without collisions. Test V4 scripts, fee tier edges, rejected legacy forms and remote acceptance.

**Exit** — Local and peer admission agree with Haskell for supported cases. A parent remains one mempool item. Certification evicts it and conflicting spends, while announcement alone evicts nothing.

- [x] **7.1a** Verify checked PV12 overlay admission, double-spend rejection and rollback, plus a real [daemon admission over V16](../qa/dijkstra.md#v16-transaction-interoperability).

### M8 — Serve peers and consumers

- [x] **8.1a** Register retained LeiosNotify (18), LeiosFetch (19) and TxSubmission2 with W49 four-field V16. Verify a 1,000-credit notification window, transaction acknowledgements and two-way Haskell interoperability. Keep historical 11.2 on V15.
- [ ] **8.1b** Repeat with simultaneous mixed peers, pruned requests, changing byte limits and app-protocol coexistence.
- [ ] **8.2** Serve exact RB bytes via BlockFetch and verified reference/transaction subsets by EB point and negotiated bitmap. Define retention for recent offers and unconfirmed data separately from canonical storage. Test interoperability in both directions.
- [ ] **8.3** Verify block, transaction, archive, wallet and parameter APIs against the same canonical point. For node-to-client integrations, verify LocalChainSync inlining, era history, parameter and governance query shapes and pool/committee queries against the selected node. Check query IDs 40 and 41 and the full parameter array against the negotiated version before relying on Conway query defaults. Track Yaci codec gaps. A new general local-state server is a separate scope decision.

**Exit** — A reference peer can sync through Yano, recover certified data and submit transactions. No advertised version promises missing responders. Old clients retain their documented Conway behaviour.

### M9 — Produce and vote across the governance fork

[Stacked production PR](https://github.com/bloxbean/yano/pull/454) and
[reproducible scenarios](../qa/dijkstra.md#leios-production-on-a-private-network)

- [x] **9.1** Sign ordinary, announcing and certifying PV12 ranking blocks. Check active VRF credentials, size the unified body, sign the KES payload and commit certified data through the same ledger path as received blocks.
- [x] **9.2a** Register BLS keys, fetch and serve live candidates, validate before voting, persist the vote reservation and collect verified distinct votes over V16.
- [x] **9.3a** Check a two-pool quorum with Yano and Haskell voters, Haskell acceptance of the exact certified hash, replay rejection and restart.
- [x] **9.3b** Exercise independent ranking issuers in two-Yano and mixed private networks. Verify Haskell adoption of ordinary Yano blocks both before and after the governance fork through a separate relay.
- [ ] **9.2b** Qualify operator key provisioning, rotation, expiry and recovery from a lost voting journal. Restore trusted history before resuming votes.
- [x] **9.2c** Exercise loss of quorum, ordinary fallback and a rotated BLS key. Refuse votes without the original journal. Verify competing announcements across restart and a simulated backward clock correction.
- [x] **9.3c** On JVM and native, partition four nodes, roll back a certified spend during a second election and compare the winning ledger. Withdraw the orphaned offer and preserve the durable slot reservation across rewind and replay.
- [x] **9.3d** Add [JVM and native governance-fork checks](../qa/dijkstra.md#issuer-activation-after-a-governance-fork) requiring a certified transaction with Yano and Haskell votes after PV12 enactment.
- [ ] **9.3e** Exercise longer partitions, concurrent announcements on distinct peers, live clock drift and mempool reconciliation under sustained load. Rehearse the intended Preview topology before public production.

**Exit** — Haskell peers accept Yano-produced ordinary and certified blocks and votes across multiple epochs. Track operator and key-management qualification separately from network selection.

### M10 — Qualify each supported role and publish limits

The [17 December public network replay](../qa/dijkstra.md#public-network-replay) checks
Conway indexer compatibility from genesis with the local Dijkstra dependencies.
Keep independent PV12 ledger validation and the role gates above open.

- [ ] **10.1** Extend [release QA](../qa/README.md), `qa/harness/haskell-sync.sh`, `epoch-crossing.sh`, `past-time-travel.sh`, sparse backfill, native parity, Docker and consumer checks. Keep existing Byron–Conway suites and conformance baselines unchanged.
- [ ] **10.2** Measure p50/p95/p99 EB wait and apply latency, range throughput, retained and queued bytes, memory, disk growth and rollback time versus the same hardware and reference ranges. Set budgets from measurements. Expose header/body lag, failed fetches, missing data, certificate failures and validation coverage by era.
- [ ] **10.3** Publish pinned artifacts, evidence and a capability matrix by network, engine and role. Document upgrade, backups, rewind/resync, corrupt-store handling, downgrade boundaries and unsupported later forks. Repeat after each incompatible upstream change.

**Exit** — Record evidence separately for follower (M0–M6), submission (plus M7), relay (plus M8) and production (plus M9). Apply M10 to each release. Rehearse preview and pre-production before mainnet. No missing required vectors, unexplained ledger differences, stale canonical effects or unsupported capability claims.

[scope]: https://github.com/IntersectMBO/cardano-node/issues/6634
[plan]: https://github.com/IntersectMBO/product-website/blob/master/docs/hardfork-planning/dijkstra.md
[ready]: https://github.com/IntersectMBO/cardano-ledger/issues/5604
[base]: https://github.com/bloxbean/yano/tree/a865adec3da0d7c88fcaff6ad8193d1ecbf9339c
[ccl]: https://github.com/bloxbean/cardano-client-lib/tree/a08ae6c7ba4f3a49a4ed137f75bd8b4ef25ff298
[yaci]: https://github.com/bloxbean/yaci/tree/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042
[yaci275]: https://github.com/bloxbean/yaci/issues/275
[usage]: https://github.com/bloxbean/yaci/blob/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042/docs/leios/leios-usage-guide.md
[release-lock]: https://github.com/input-output-hk/ouroboros-leios/blob/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/flake.lock
[release-node]: https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cabal.project
[release-cddl]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/cddl/data/dijkstra.cddl
[release-genesis]: https://github.com/input-output-hk/ouroboros-leios/blob/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/testnet/config/dijkstra-genesis.json
[pin]: https://github.com/bloxbean/yaci/blob/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042/docs/leios/leios-spec-tracking.md
[fixtures]: https://github.com/bloxbean/yaci/tree/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042/core/src/test/resources/leios/w49
[cddl]: https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/cddl/data/dijkstra.cddl
[rules]: https://github.com/IntersectMBO/cardano-ledger/tree/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules
[cert]: https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/LeiosCert.hs
[w49-update]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/PoolUpdate.hs
[w49-body]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs
[w49-utxo]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs
[w49-gov]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Gov.hs
[w49-params]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs
[w49-epoch]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs
[w49-snap]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Snap.hs
[w49-set]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-ledger-core/src/Cardano/Ledger/State/SnapShots.hs
[committee]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-ledger-core/src/Cardano/Ledger/State/Leios.hs
[forker]: https://github.com/IntersectMBO/ouroboros-consensus/blob/9a86feebb6e95625f5f0acf8d60a82a989ead3a4/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Forker.hs#L513-L548
[newledger]: https://github.com/IntersectMBO/cardano-ledger/tree/eeef6515f5d53177205b71ed14751046ab12377c
[julc]: https://github.com/bloxbean/julc/tree/b782bf4c1858a779c4d2e60ae5273c8c888edfc9
[registry]: https://github.com/bloxbean/julc/blob/b782bf4c1858a779c4d2e60ae5273c8c888edfc9/julc-vm/src/main/java/org/julclang/vm/ProtocolFeatureRegistry.java
[upestimate]: https://github.com/bloxbean/julc/blob/b782bf4c1858a779c4d2e60ae5273c8c888edfc9/julc-cardano-client-lib/src/main/java/org/julclang/clientlib/eval/JulcTransactionEvaluator.java
[phase]: ../script-evaluators/src/main/java/org/yanoproject/ledger/scripteval/phase2/JulcScriptPhaseEvaluator.java
[machine]: ../script-evaluators/src/main/java/org/yanoproject/ledger/scripteval/phase2/JulcMachine.java
[estimate]: ../script-evaluators/src/main/java/org/yanoproject/ledger/scripteval/JulcTxEvaluator.java
[plutus]: https://github.com/IntersectMBO/plutus/tree/59be1926a1d216e2e95fb64a74029624ada9d97e/plutus-ledger-api/src/PlutusLedgerApi
[versions]: https://github.com/IntersectMBO/plutus/blob/59be1926a1d216e2e95fb64a74029624ada9d97e/plutus-ledger-api/src/PlutusLedgerApi/Common/Versions.hs
[eval]: https://github.com/IntersectMBO/plutus/blob/59be1926a1d216e2e95fb64a74029624ada9d97e/plutus-ledger-api/src/PlutusLedgerApi/Common/Eval.hs
[contexts]: https://github.com/IntersectMBO/plutus/blob/59be1926a1d216e2e95fb64a74029624ada9d97e/plutus-ledger-api/src/PlutusLedgerApi/V4/Contexts.hs
[txinfo]: https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs
[native-check]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs#L521-L532
[native-guard]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs
