# Dijkstra and Linear Leios qualification

Track [issue 239](https://github.com/bloxbean/yano/issues/239) and
[ADR-066](../adr/066-dijkstra-and-linear-leios.md). Operators choose whether to produce.
Public production qualification is still open. Retain the existing Byron through Conway release checks.

The [frozen Musashi tip](#frozen-musashi-tip-on-17-december-2026) covers the
chain from genesis through epoch 57. The [relay extension](#epoch-57-relay-extension)
continues to a second Haskell checkpoint. The [epoch 60 comparison](#musashi-epoch-60)
adds three more boundaries. See the [reward comparisons](#musashi-reward-parity)
for four real boundaries and the [W49 Imp coverage](../ledger-conformance/docs/dijkstra-imp.md)
for independent rule execution. These are distinct checks.

## Node 12.0.1

Use [12.0.1](https://github.com/IntersectMBO/cardano-node/releases/tag/12.0.1)
and [ledger 89d02d31](https://github.com/IntersectMBO/cardano-ledger/tree/89d02d31f78cb8116866d10683f08e78c8d40e59)
for new testnet checks. Historical runs below retain their original pins.
Use the matching CLI, a fresh database and the release testnet template.
The 12.0.1 node and bundled cardano-cli 12.0.0.0 share revision `3d11801b2dbec354dfcd66943981f553a6b0093b`.
The node advertises major 12 with CIP-0203 tag 786704. Check the enacted
ledger version separately. Its N2N V16 and N2C V24 protocols require no
experimental flags. A 12.0.1 reference node can reject historic Musashi
certificates from 11.3.0 because committee membership changed. Keep the
original matching reference node for historical replays.

The standard build now includes the CCL pre9 native evaluator and unified
writer, JuLC batch evaluation and the full offline W49 script replay.
No evaluator qualification switches are required. Until publication, build
[JuLC #409](https://github.com/bloxbean/julc/pull/409) at `76b2f170` with
`-Pversion=0.1.0-pre23-SNAPSHOT -PcardanoClientLibVersion=0.8.0-pre9`
and [Yaci #293](https://github.com/bloxbean/yaci/pull/293) at `a1148cc`
with their Gradle `publishToMavenLocal` tasks from normal Git clones.
The integration PR builds these exact revisions locally on each CI runner.
To reproduce those builds from Yano with JDK 25, run the following in Bash.

```bash
env_file=$(mktemp)
GITHUB_ENV="$env_file" bash .github/scripts/prepare-dijkstra-snapshots.sh
set -a
source "$env_file"
set +a
rm "$env_file"
```

The environment also applies to the downstream consumer check. For a
single Gradle invocation, use the equivalent explicit properties.

```sh
./gradlew -PuseMavenLocal=true -PlocalJulcVersion=0.1.0-pre23-76b2f17-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-a1148cc-SNAPSHOT :script-evaluators:test \
  :ledger-conformance:test --tests '*DijkstraImpTest' :runtime:test --tests '*MusashiDijkstraTest'
```

### Standalone Dijkstra devnet

Run `./yano.sh start:devnet-dijkstra` in an extracted JVM or native ZIP.
This is a single local Yano producer. It starts at PV12 without an upstream,
using magic 42 and the development signing keys. Haskell is optional and
only used for independent validation. The default `start:devnet` stays
on Conway. Use one at a time on the default ports 7070 and 13337.

The profile has writable Shelley and Byron genesis files and
its own `chainstate-devnet-dijkstra` and `history-devnet-dijkstra`. The
Alonzo and Conway files come from the existing private Haskell fixtures.
The [Dijkstra file](../app/config/network/devnet-dijkstra/dijkstra-genesis.json)
is the unmodified [12.0.1 testnet template](https://github.com/IntersectMBO/cardano-node/blob/3d11801b2dbec354dfcd66943981f553a6b0093b/configuration/cardano/testnet-template-dijkstra.json).
Its SHA-256 is `3e8c733b3a17acaceab0359fa656c8a2892b692b5cb20c44084edd428f80ba55`.
On a fresh automatic start, the profile writes the same origin to Byron
`startTime` and Shelley `systemStart`. Share the finalized files with followers,
including Haskell, and keep both with the database on restart. Use a fresh
extraction for a new chain. Never reuse the Conway database or development
keys on a public network.

```sh
curl -fsS http://127.0.0.1:7070/api/v1/epochs/latest/parameters | jq '.protocol_major_ver, (.cost_models_raw.PlutusV4 | length)'
curl -fsS http://127.0.0.1:7070/api/v1/node/tip
```

Expect 12, 369 and an advancing tip. This profile produces ordinary ranking
blocks by default. The [Leios tests](#leios-production-on-a-private-network)
supply fresh pool keys and registered BLS credentials. Keep time travel
and public forging disabled.

To check interoperability, run the [QA jobs](README.md#dijkstra-reference-checks).
The receiver starts at Dijkstra epoch zero with the producer's finalized
genesis files. A private genesis input funds a signed payment. Check its
output on the receiver, duplicate rejection in Yano and matching block
hashes, nonces, cost models and epoch balances through a producer restart.
The fixture uses 400 slots per epoch and k=40 so the producer can restart
within the 120-slot forecast window. A synthetic local faucet injection
is invisible to independent peers.

### Leios production on a private network

Run these opt-in JVM checks with the pinned 12.0.1 fixture installed.

```sh
qa/release-qa.sh --only haskell-dijkstra-leios-jvm,haskell-dijkstra-multi-jvm,haskell-dijkstra-mixed-jvm
qa/release-qa.sh --only haskell-dijkstra-live-jvm,haskell-dijkstra-dual-jvm,haskell-dijkstra-cross-jvm
```

Use the `-native` suffix for the same six fixtures
on the native binary. Set `QA_GRAALVM_HOME` as described in [release QA](README.md).

Each job creates a new magic-42 network and ephemeral keys. The producer
submits signed pool updates through the mempool. After the committee
snapshot catches up, a payment must appear in a certified endorser block.
Check the transaction's `dijkstra.source` on the issuer and the independent
strict Yano follower, and the exact certifying hash in the Haskell
`AddedToCurrentChain` trace. Checkpoints continue through epoch five,
including a producer restart, a replay rejection and the Haskell UTxO.

| Job suffix | Who votes | Who issues ranking blocks |
| --- | --- | --- |
| `leios-jvm` | One Yano pool | Yano |
| `multi-jvm` | Two Yano pools | First Yano |
| `mixed-jvm` | Yano and cardano-node 12.0.1 | Yano under Praos |
| `live-jvm` | Yano and cardano-node 12.0.1 | Yano following the Haskell node after bootstrap |
| `dual-jvm` | Two Yano pools | Two Yano slot leaders following each other |
| `cross-jvm` | Yano and cardano-node 12.0.1 | Both nodes using staked Praos credentials |

The balanced two-pool fixtures require both voters for the 75% threshold.
In the multi run, verify an EB before rotation. Stop the second voter
and submit its signed BLS key change. Require ordinary inclusion after
quorum loss. The fixture moves the stopped voter's current journal aside
and requires HTTP 503 with the Yano readiness check down, a journal
startup error, no signed vote and no new journal. Diagnostics stay
available while the node is stopped. The fixture restores the exact
journal and restarts that voter with the same pool and chain. Require another EB in epoch seven after the new registration
reaches the committee, then check the issuer restart through epoch nine.
Keep both transaction records, the fallback transaction and both voter logs.
Compare the Haskell committee keys and weights at epochs three and seven.
The 12.0.1 committee query reports actual pool IDs. Match each seat to its
registered key in `query pool-state` and check that only the second pool changed its key.

The mixed and live fixtures give cardano-node an unstaked ranking credential
and the second pool's registered BLS key. This isolates the Haskell vote.
The cross fixture uses unequal stake to leave room for a 14-second election.
It checks that an independently forged Haskell block appears in Yano's chain.
An earlier Haskell block can include the payment as an ordinary transaction.
The test retains that result and spends the new output, up to three attempts.
Only a certified transaction satisfies the EB check. Yano alone has enough
stake for quorum in this case. Check mixed or live for evidence of the
Haskell vote. Both active-issuer fixtures use 100 ms slots, 900 slots per
epoch, `k=9` and `f=0.1`. Their 27-second forecast allows for the vote
window and the wait for another elected leader. A `CandidateTooSparse`
error fails the run.

For a private setup, see [the harness](harness/haskell-dijkstra-devnet.sh)
for the exact CLI commands and startup properties.

* Set `yano.block-producer.bls-skey-file` to a cardano-cli BLS signing-key
  envelope before the first vote. Use distinct development keys per pool.
  Provide matching VRF, KES and operational credentials to the issuer.
  Submit the pool registration with BLS proof and the required witnesses.
  Until the registration reaches the effective voting snapshot the standalone
  producer uses ordinary inclusion.
* Configure trusted V16 voters in `yano.upstream.peers` on the standalone
  issuer. A voting Yano follower requires a serving port, a reachable
  V16 peer and strict `praos-ledger` validation from origin or Conway. A vote requires the selected announcement,
  matching transaction commitments, ledger validation and an open vote window.
* To turn a voting node into a live issuer on this private network, enable
  `yano.block-producer.enabled` and `yano.block-producer.slot-leader-mode`
  with its own pool's credentials. Use the same genesis files, start time and
  initial funds. Give each issuer a separate database. The peer must serve
  the selected chain and V16 availability traffic. Only a caught-up issuer
  with stake and an elected slot should forge.
* Keep the sibling `<storage path>-votes` database with the chain. A synchronous
  write reserves each voting slot by pool before signing. The journal survives
  rollback and key changes. Never clone signing keys into another running
  instance or restore stale voting history. Once enrolled, a chain with missing
  or mismatched history must fail startup. Restart can lose a pending round.
  Check the ordinary fallback and wait for a new announcement.

### Upgrading an existing producer behind a Haskell relay

Production is opt-in on any network. Keep the existing `preview,bp` credentials,
storage path and relay topology. Upgrade the relay to a compatible node and
configure it to dial Yano's serving port. Yano must also dial the relay.
Keep one active producer per pool. The default profiles do not enable signing.

Mainnet, Preprod and Preview ship the original Dijkstra genesis bytes from
the [12.0.1 release](https://github.com/IntersectMBO/cardano-node/releases/tag/12.0.1).
The release targets the Preview hard fork and is a prerelease for mainnet.
Refresh the network profile and its genesis directory together on upgrade.
For Preview replace both `config/application-preview.yml` and
`config/network/preview/dijkstra-genesis.json`, including any mounted
copies or overrides. Update the relay's configuration as well. A Conway
database can continue through on-chain enactment. If a test database
already crossed the fork with the 12.0.0 genesis, restore a pre-fork
snapshot or replay from genesis before comparing ledger state.

Expect `min_pool_margin` to be absent at PV11 and zero on the first PV12
epoch. Later governance updates can change the floor.
The three format 5 configurations pin the same Blake2b-256 digest in
`Configuration.Protocol.DijkstraGenesisHash`, `f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3`.
For a custom network configure `yano.genesis.dijkstra-genesis-file` and
`yano.genesis.dijkstra-genesis-hash` from that network's trusted configuration.
Keep the Shelley hash and Conway validation anchor. Use the full RocksDB ledger with
epoch snapshots, rewards, governance, protocol tracking, pipelined sync and
the Java JuLC engine. Check the reference config against the relay's version.

The private template differs from the public files. Public committee size is
600, the endorser reference script size limit is 4,000,000 bytes and the
Peras bootstrap round is null. The current schema uses 369 V4 costs and
per-byte reference input fees.
Do not substitute another network's file. The governance action supplies
the protocol upgrade, while the file supplies the new parameters. Without
the file Yano cannot follow PV12.

Ordinary ranking blocks need the existing VRF, KES and operational certificate.
For voting and certification also set `yano.block-producer.bls-skey-file`,
`yano.upstream.validation.level=praos-ledger` and
`yano.upstream.validation.opcert-counter-mode=strict`. Verify that the database
has the validation history needed for strict checking. For first-time
setup, stop the producer, configure its BLS signing key and restart on
the same database. This also works after the Dijkstra fork. Keep the
existing pool, VRF, KES and operational credentials. Register the BLS
key on chain and verify its inclusion in the effective voting snapshot.

On a Dijkstra tip Yano excludes all announcement slots through the latest
of the stored body, selected header and current network slot at enrollment.
The cutoff persists in the sibling `<storage path>-votes` journal. A
rollback, clock correction or key rotation cannot reopen those slots.
An older binary cannot read this extended identity. Preserve the journal
through upgrades and failover. Never delete it to downgrade or replace
lost voting history. The chain records enrollment even across rollback
to origin. A pool that has voted elsewhere must bring its original
journal and stop the old signer before running here.

Yano continues producing Conway blocks until governance enacts PV12. At the
boundary it waits for the first validated Dijkstra parent from the relay.
A network must have another producer able to forge that first block. Yano
then issues PV12 blocks in the same process. A rollback rechecks the selected
era. A peer advertising V16 cannot trigger the fork. The standalone
`devnet-dijkstra` profile is a separate direct-start path.

### Issuer activation after a governance fork

Run `qa/release-qa.sh --only haskell-dijkstra-fork-issuer-jvm` on a private
PV11 network. Yano uses ordinary pool credentials. A separate 12.0.1 relay
is its only peer and connects to a Haskell pool that proposes the hard fork.
Require the relay to adopt Yano hashes on both sides of the fork, and the
upstream pool to adopt a Yano hash after activation. Compare block times,
epoch nonces, rewards, Ada pots, governance and transaction results. The same
Yano process must remain up throughout.

Run `qa/release-qa.sh --only haskell-dijkstra-fork-batch-jvm,haskell-dijkstra-fork-batch-native`
to split the proposal change into three outputs. Submit the first batch via
cardano-cli and the second via Yano. Each spends a parent input and two
independently signed child inputs. Both nodes must agree on the three new
outpoints, including the child transaction IDs. Check both replays, two
1 ADA parent fees, zero child fees and the final 3,997,000,000 lovelace.

At epoch zero compare reserves, treasury and the active proposal. Genesis
deposits and fees reconcile at the first boundary. Check pending ratification
at epoch one and removal on enactment at epoch two. Compare every stake
reward balance and each deposit category against 12.0.1. From epoch two,
deduct the returned proposal deposit from balance growth before comparing
distributed rewards and reconciling treasury, reserves and prior fees.
The [embedded Testkit example](../testkit/README.md#dijkstra-client-tests)
builds and signs a separate batch with low-level CCL. The SDK compatibility
suite runs on Conway.

The first Dijkstra boundary freezes a mark for the next voting epoch.
During the activation epoch, use ordinary inclusion for pool updates.
Keep missing snapshot errors fatal to later elections.

Use `qa/release-qa.sh --only haskell-dijkstra-fork-leios-jvm,haskell-dijkstra-fork-leios-native`
to exercise certification through the same relay topology with a voting
Haskell pool. Use private magic 4242, validation
from Conway and a BLS key loaded before the fork. Require both eras of
Yano production and reject premature Leios activity. Register both pools
after enactment.
Once Yano has issued a block, restart the Haskell producer with an unstaked
ranking credential and its registered voting key. Require a certified
payment with both votes, a rejected replay, the exact certifying hash on
the independent Haskell receiver and the matching output in epoch six.
Match `vote.json` from the Haskell voter to Yano's announcement hash
and signed slot.

Run `qa/release-qa.sh --only haskell-dijkstra-fork-enroll-jvm,haskell-dijkstra-fork-enroll-native`
to test first-time setup after the fork. The issuer crosses the fork
without BLS, registers its pool update, then stops in epoch three.
Check that the chain exists and the journal is absent. On restart
with the key, require a journal on that same chain, matching epoch
four state and the same two-pool certificate checks as above.

The private fork-leios fixture uses `k=18` and `f=0.6`. This keeps the
90-slot forecast and 300-slot epoch while reducing the risk of sparse
blocks during handover. With two active issuers, simultaneous competing
branches can require a new ChainSync intersection. Require a successful
peer recovery, a non-origin intersection and a later checkpoint beyond
the disputed height that matches both Haskell nodes. A failed recovery
or a reference node rejecting an announcement fails the job.

### Partition and rollback

Use the `test-leios-rollback` skill for deterministic storage, signer and
era tests. A rollback must withdraw the orphan's live offer and vote even
if that parent returns. Keep the durable reservation. A clock correction
and restart must never allow a second vote in the same pool and slot.

Use `test-leios-partition` for the live four-node experiment. Both skills
are available under `.agents/skills` and `.claude/skills`. Run from the
repository root with the same private 12.0.1 fixture. The default ports
also require 13443 and 13444 for the loopback proxy and 3104 for the
second Haskell node.

```sh
qa/release-qa.sh --only haskell-dijkstra-partition-jvm,haskell-dijkstra-partition-native
```

1. Follow a shared prefix to epoch three, isolate a Haskell issuer and
   spend the same input on both branches. Record `partition-tip.json`.
2. Require the independent Haskell receiver to adopt Yano's certificate.
   Submit a child spend and wait for the second Yano node to vote.
3. Switch the receiver and voter to the longer Haskell branch during the
   second election. Stop the losing issuer before it can certify the child.
   Require `REAL_REORG` and `SwitchedToAFork` on the continuously running peers.
4. Restart the original issuer as a strict voting follower on its own
   database. Compare both Yano hashes at the old height, require both
   abandoned transactions to return 404, and check the winning payment,
   Haskell UTxOs and epoch-four ledger. Retain `spend.json`, `changed-*.json`,
   `winner.json` and the logs under the job's run directory.

This exercises a controlled switch within the rollback window. Longer
partitions, autonomous peer selection, simultaneous live clock drift and
sustained mempool load need separate qualification.

### Governance fork on cardano-node 11.3.0

Use [the separate sync jobs](README.md#dijkstra-reference-checks) to run the same
private network on the JVM and native binary. The Haskell producer starts in
Conway at PV11. Only the private copies of the two hard-fork voting thresholds
are zero. A fresh funded key submits a governance action with a 1,000 ADA
deposit. The producer has no upstream peers. A second Haskell node can
only reach it through Yano. Preserve strict Praos validation from origin.

| Epoch | Required observation |
|---|---|
| 0 | The receiver and Yano agree on a Conway block. Genesis deposits are reconciled at the first boundary. |
| 1 | The proposed action is ratified and the deposit is held. PV11 remains active. |
| 2 | The same action is enacted. Check the PV12 header, all 369 Plutus V4 costs, proposal refund, accepted spend and rejected replay. |
| 3 | The first reward update computed in Dijkstra still uses PV11 for the cost and margin split. |
| 4 | The next update applies PV12 floors. The receiver has the unspent output from epoch 2. |

Compare the receiver's hash at its exact height with Yano. Compare the
producer's nonce, treasury, reserves and protocol version with Yano in
each epoch. Starting at epoch 1, also compare the total deposit obligation,
fees and every registered reward balance at the boundary. The only
transactions are the proposal and the post-transition spend, both
submitted outside the boundary samples. Check lovelace as integers.
A previous run before [the split correction](https://github.com/bloxbean/yano/pull/444)
followed the same chain but overestimated the epoch 3 treasury by
37,908,075 lovelace and reserves by one lovelace.

The separate forced transition in `DijkstraDevnetTest` retains PV10.
Keep it for its deterministic fixtures. The governance run uses ordinary
ranking blocks. Use the Musashi run to check certified endorser data.

### Release checks on 22 December 2026

These checks used JuLC `16662156` before the #409 integration and the Yaci pin above. Keep public operation gated on
release artifacts. The two fork scenarios use test-only voting settings or a
direct genesis as documented above. Neither exercises a public vote.

**Musashi W51.** The JVM at `50c564e38` and a fresh 11.3.0 receiver started
at origin, with the receiver waiting for the first upstream block. They
reached block 17,485 in one downstream session with 3,807 Leios transaction
payloads. After a planned restart, the receiver observed fresh announcements
from `64787539d` at slots 374,425, 374,512 and 374,576, followed by retrieval
of each matching payload. The upstream and receiver agreed with Yano at block
17,660. All 280,234 UTxOs matched.

The macOS arm64 native distribution at `4bafa921e` followed from genesis
through epoch 17 with strict Praos and Java/JuLC validation. An upstream
restart after block 3,922 forced a reconnect. Yano recovered V16 without
restarting. The 11.3.0 downstream had Yano as its only peer, requested one
intersection and acquired 3,911 Leios transaction payloads. All three nodes
reached block 17,850 at slot 378,654 in about 41 minutes. The point hash was
`543e785fa52c1de07a6ee352c4cf47dc49654e55851d0b1145be29447c7079f4`.

The frozen database and receiver agreed on all 280,234 outputs totaling
29,997,165,697,849,887 lovelace. The ordered UTxO digest was
`7d9ece8ff3e5004e6406b562787a1c5b150e1cc34b08b4e338cf55392a83e8f8`.
The comparison included all 688 stake accounts, 141 pools, 271 delegations,
the DRep and six vote delegations, three committee entries, all three nonces,
treasury, reserves, fees, deposits and V1–V4 cost models. Active proposals
and pending enactments were empty. Competing certified branches remain untested.

**Public Conway profiles.** Ordinary V15 JVM replays from empty stores at
`aa4232952` matched Koios at the following heights. The checks cover indexed
state. They do not establish strict validation of every historical transaction.

| Network | Block | Slot | Epochs checked | Proposals | Registered DReps |
|---|---:|---:|---|---:|---:|
| Preprod | 5,558,901 | 142,242,745 | 5–333 | 151 | 311 |
| Preview | 4,983,134 | 131,271,655 | 1–1,519 | 1,629 | 9,429 |

Every observed epoch nonce, treasury, reserve, fee and categorized deposit
amount agreed with Koios. The distribution totals for the two most recent
epochs on each network also matched. On each network the ten most frequent
producing pools over 250 blocks supplied reward accounts for comparison.
All 20 current withdrawable balances matched. Historical individual payouts
were outside this sample.

The JVM distribution at `4bafa921e` resumed copies of these databases.
Preprod matched at block 5,559,120, slot 142,247,526 and preview at block
4,983,247, slot 131,274,699. The repeated epoch, governance and reward
sample checks found no mismatches.

**Historical Dijkstra network.** Magic 6 still uses 251 Plutus V4 entries.
Stock 11.3.0 rejected the original file. V15 comparison with 11.2.4 matched
at block 261,467, slot 5,640,901, including 11,129 UTxOs, 528 accounts and
14 pools. Replacing its genesis with the 369-entry template changes the
network and would invalidate this comparison.

**Local profiles.** On both ZIPs at `4bafa921e`, start Dijkstra, stop it,
run the Conway profile in the same extraction, then resume Dijkstra.
The two genesis hashes and databases remained independent. Both producers
advanced past a deliberately malformed faucet request with HTTP 400 and
a healthy runtime.

### Private V16 rollback

Use two sequential native or JVM producers with the private development keys.
On a fresh direct-PV12 chain with 2,400 slots per epoch and k=200, fund a
temporary payment key with 5,000,000,000 lovelace in genesis. Stop production
and copy the closed database before spending. Run the following topology
on loopback, with each arrow pointing from the source of blocks to its consumer.

```text
producer A or B → 11.3.0 selector → strict Yano relay → 11.3.0 receiver
```

1. Resume A. Spend the funding input with a 1,000,000 lovelace fee. Check
   the payment on the relay and both Haskell nodes. Save the receiver's
   block height and hash. Stop A within the rollback window.
2. Resume the untouched copy on another port at a later slot. Spend the
   same genesis input with a 2,000,000 lovelace fee. Reload only the
   selector's topology to follow B. The selector must validate the longer
   branch independently. Keep the relay and receiver connections open.
3. Require V16 and `SwitchedToAFork` on both Haskell nodes. Check the relay's
   `REAL_REORG` notification and the replacement hash at the original height.
   The old transaction must return HTTP 404. The new transaction must be present
   on the relay. Each Haskell node must report only the replacement output
   worth 4,998,000,000 lovelace for the funded address.
4. Match the receiver's new hash, epoch nonce, PV12 costs and account pots.
   Check block time against Shelley system start plus the rounded slot offset.

The first run at `4bafa921e` rolled back from block 76 to 26. The two
Haskell nodes adopted the same new branch at slot 186. A separate timestamp
check exposed a stale Byron template. That led to the shared start time in
`5b99d37b6`. In the next run, block zero at slot 4 was timestamped as
though four Byron slots preceded it. Commit `13717c64d` preserves the
header slot but records the direct era at slot zero. Use fresh stores to
test this change. Earlier prototype databases retain their old era marker.

Both runtimes passed the repeat with matching block times and 100% sync
reported by the receiver. The peers used ordinary ranking blocks.

| Yano relay | Producer | Rollback by height | Haskell fork selection slot | Receiver before and after |
|---|---|---|---:|---|
| JVM | Native | 76 → 26 | 185 | 74 → 85 |
| Native | JVM | 74 → 27 | 198 | 72 → 83 |

### Release QA and limits

On macOS arm64, `4bafa921e` passed 17 of 18 jobs in the initial run.

```sh
HASKELL_NODE_VERSION=11.3.0 qa/release-qa.sh --categories l1,e2e,compat,docker,dijkstra,ledger-rules
qa/release-qa.sh --only haskell-dijkstra-sync-native
```

Both Haskell syncs, sparse backfill, the Docker distribution, endpoints,
SDK compatibility and the PV9–11 native ledger matrix passed. The native
governance relay took 40 seconds to start, consuming the fixture's first
epoch. The receiver was at slot 22 and the producer at slot 208 during
the first checkpoint. The assertion correctly failed. On the unchanged
binary, the isolated retry passed all five checkpoints, ending at block
805. The JVM passed through block 804 on the initial run. Both checked
the payment, replay rejection and two reward boundaries. Retain the first
failure when reporting the retry.

The seven-module JVM regression run at `13717c64d` had 2,914 passes and
26 skips, including cached results for consensus, ledger-state and P2P.
The rebuilt JVM and macOS arm64 native ZIPs both passed profile switching.
The 11.3.0 standalone checks ran again on those binaries with the new
clock assertions. The receiver matched the JVM at blocks 10, 371 and 676
and native at 8, 352 and 683 in epochs 0, 1 and 2, including restart.
The full public and Musashi syncs above preceded the clock fixes.

Keep the independent [JuLC context and budget comparison](https://github.com/bloxbean/julc/issues/389)
open. Rerun qualification with published dependencies. Competing certified
branches and public block production are outside these checks.

## Daemon qualification

Use the local dependencies below with [Yaci #293](https://github.com/bloxbean/yaci/pull/293)
(`0.5.0-pre18-a1148cc-SNAPSHOT`) for the combined peer. Keep pipelining,
RocksDB, UTxO, accounts, rewards, stake snapshot amounts, governance,
AdaPot and protocol tracking enabled. Select `java-julc` and supply the
network's Dijkstra genesis and expected hash. Leave the file unset on
the public Conway networks. The existing header validation policy remains
independent of the checked PV12 transaction transition.

### Empty relay and catch-up

Use three fresh databases. Give a downstream 11.3.0 node only the Yano
server as a local root in Praos mode, disable bootstrap and ledger peers,
and keep Yano disconnected from its own upstream until the downstream
ChainSync session has received `AwaitReply` at origin. Connect Yano to
the 11.3.0 upstream. Require the same downstream session to fetch the
first block, catch up, wait and resume while Yano is still in initial
sync. Compare hashes at the same height. Also check certified blocks
and a subsequent epoch boundary. A reconnect can hide missed wakeups.

With [Yaci #292](https://github.com/bloxbean/yaci/pull/292) and
[Yano #440](https://github.com/bloxbean/yano/pull/440) the downstream
node connected at origin on 22 December 2026 and advanced beyond
block 4,062 without another intersection. Before these changes the
empty relay returned `IntersectNotFound`, and a client that connected
later stalled at the first local tip.

### Public testnet header checks

For a fresh database with a custom network profile, supply the five genesis
files and the published Shelley and Dijkstra hashes. Clear the packaged
`yano.genesis.protocol-parameters-file` when using genesis parameters.
Set `yano.upstream.validation.level=praos-ledger` and
`yano.upstream.validation.opcert-counter-mode=strict`. For both testnets
set `yano.upstream.validation.start.mode=immediate`, clear the inherited
`start.hash` and set `start.slot=-1`. Confirm that accepted header counts
advance at genesis. The packaged preprod Conway checkpoint and Shelley
hash are specific to preprod.

Dijkstra testnet (magic 6) uses ordinary blocks across the fork. Its
[published genesis](https://book.play.dev.cardano.org/environments-pre/dijkstra/dijkstra-genesis.json)
contains Leios parameters. Those fields alone do not activate the W49
wire format. Compare with Musashi W49a (magic 164) using a separate
database. Record the negotiated peer version, ledger protocol and block
layout independently.

`DijkstraBlockTest.ordinaryHeadersCanAdvertiseDifferentSoftwareVersionsAcrossTheFork`
uses complete signed CBOR blocks copied from the immutable database of
cardano-node 11.2.4 on Dijkstra testnet. Each file retains the original
two-element era envelope. The producer version does not change the
ledger parameters.

| Block | Slot | Header | Ledger | SHA-256 of `testnet-<block>.cbor` |
|---|---|---|---|---|
| 0 | 3 | 11.2 | 11.0 | `8435f8ad7afd1ad36d4083670f8caecc8894cc3a4bd3492f80ba0c3192b71412` |
| 64,973 | 1,300,799 | 12.69 | 12.0 | `59d532ba76fe59d07cfb71ebc2d637f49fd98420c1401bb054d8f2201c648261` |

### Live genesis to tip on 18 December 2026

Two instances of the packaged JVM follower at `6a1c5a513` used the same
JAR (SHA-256 `56b95ae42f2b8d87a160a4e799c46cc37414379e09acdb39c05894aaf377600a`)
and separate empty RocksDB stores. Each followed one local Haskell node
connected to its live network. No Yano snapshot, imported chain or
checkpoint was used. Use the profile overrides above, disable source-port
reuse across Docker NAT, keep body pruning off and enable Java/JuLC
shadow validation for Conway. The daemon checks PV12 in the synchronous
ledger path. All seven Praos header stages ran from genesis.

| Network | Haskell node | N2N | PV12 epoch | Graceful restart | SIGKILL recovery | Time to tip |
|---|---|---|---|---|---|---|
| Dijkstra | 11.2.4 | V15 | 15 | 70,987 | 83,221 | 41 min |
| Musashi W49a | 11.3.0.164 | V16 | 9 | 11,880 | 13,687 | 4 h 4 min |

Times include restarts and exclude Haskell bootstrap. Both restarts on
each network restored the nonce at the durable body tip and resumed.
Conway shadow validation agreed on all 659 Dijkstra testnet transactions
and 1,212 Musashi transactions. No rejected headers or engine failures
were observed in these runs.

Bracket the CLI ledger, protocol and whole-UTxO queries with matching
tip hashes. Compare the nonce via the node API and reopen a copy of the
paused daemon database. Use the account and UTxO checks from
`MusashiForkTest` and `MusashiUtxoReplay`. Include datum and script fields
together when both are present. For current fees subtract the snapshot
fee from the CLI fee pot.

| Network | Epoch | Height | Slot | Hash |
|---|---|---|---|---|
| Dijkstra | 61 | 246,643 | 5,304,148 | `74d94b0b58c4d1bcaa8040f5a991bac34a52b1d51ff5bcefb415b2298a48fcdd` |
| Dijkstra after five live rollback notifications | 61 | 247,150 | 5,316,359 | `fa9e2655387d525583f30797b60e4fc26139677882798f4754a4d085d2f3d6a0` |
| Musashi | 62 | 64,027 | 1,341,974 | `eb048d3a94d8297376904913c2fe1953983830fb8035bebe9d808d664789fb2e` |

Each hash, epoch nonce, full UTxO digest, registered account digest
(including rewards and pool delegations), active proposal set and pot
comparison matched. Both Dijkstra checks returned the same balances.
All amounts below are lovelace.

| Network | UTxOs | Accounts | Treasury | Reserves | Deposits | Current fees |
|---|---|---|---|---|---|---|
| Dijkstra | 11,129 | 528 | 493,739,090,452,820 | 14,505,381,031,442,825 | 8,556,000,000 | 0 |
| Musashi | 152,564 | 788 | 518,244,456,830,082 | 14,493,857,066,225,108 | 76,076,000,000 | 167,374,501,061 |

All three active proposal sets were empty. These runs qualify single-peer
following at the recorded points. Competing peers, live proposal contents,
public relay submission and production readiness require separate evidence.

### Daemon coverage

* `DijkstraNetworkTest.replayTestnet` now exercises ordinary body delivery
  through the fork to the 11.2 block at height 246,136. The UTxO and
  account digests and ADA pots matched epoch 61.
* `MusashiForkTest.replayThroughFork` now exercises the delivery listener,
  including 990 certified blocks, through height 15,470. The process
  crash, boundary resume, rewind and replay assertions passed.
* The local W49a reference also served the running `RuntimeNode` from
  genesis through the governance fork on the same connection. These
  historical checks use an isolated reference, with no public submissions.
* With `praos-ledger`, static multi-peer sync and fan-in from startup,
  two TCP endpoints served one isolated W49a chain. Restarted at heights
  1,110 and 9,646. After the epoch 9 fork, disconnecting the active peer
  at 10,446 triggered automatic recovery and validation through 12,108,
  slot 250,560, hash `d38bc0f40ddf760220915497d1a7a42c1081636c7d7a3966aa3af54c9ff24e60`.
  This exercises reconnect and resume on one chain. Independent competing
  chains and long-running public operation require separate evidence.
* [JuLC #402](https://github.com/bloxbean/julc/pull/402) repeats all
  2,101 official V4 inputs with the epoch 60 W49a prices. The 1,548
  numeric budgets matched. The epoch 61 historical 11.2 V4 model has
  251 entries. Its prefix matches W49a and the missing prices exhaust
  the script budget. Keep V3's own 350 prices, including its distinct
  value-operation coefficients.

### V16 transaction interoperability

Use the [current pins](#node-1130). The TCP sessions now run by default
and in `dijkstra-reference-jvm`. Only target an isolated, disconnected
Haskell node for the external historical transaction test. The evidence
below from 18 December 2026 used the W49a build.

```sh
./gradlew -PuseMavenLocal=true \
  -PlocalJulcVersion=0.1.0-pre23-76b2f17-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-390a34e-SNAPSHOT \
  :ledger-rules:test --tests '*JavaEngineFactoriesTest' \
  :runtime:test --tests '*EndorserStoreTest' --tests '*ServeSubsystemTest' \
  --tests '*Leios*' --tests '*YaciTxSubmissionHandlerTest'
```

1. The TCP test starts the normal server, submits a historical transaction
   to a recording admission handler and verifies the retained 31,395–31,396
   pair on a second connection. The protocol 18 window test issues 1,000
   requests. The peer receives the original announcing header, then offers
   for the body and transactions. The test cancels 997 unused credits and
   checks Done. Headers older than 300 seconds remain eligible for retained
   data fetches without triggering new offers.
2. For the external check, use a disposable copy of a caught-up W49a
   database. Restart with networking disabled, empty topology and only
   loopback connectivity. Verify that the node reports CaughtUp. Set
   `YANO_ISOLATED_MUSASHI_PORT` to the local N2N port for the optional
   spent-transaction test. TxSubmissionLogicV2 waits 60 seconds before
   requesting IDs. The reference decoded and acknowledged `dc4540f4…`,
   then rejected it at ledger validation. An acknowledgement proves only
   protocol progress.
3. To check a positive case, freeze at height 63,155, slot 1,322,718,
   hash `d8fe3dd2e1d3f1c007fe840a5dedac61af0eed8b91d850ba0f02633fe7ec664c`.
   Read the first inline transaction of 63,156 from a separate capture.
   Send the three-field encoding using the same client. Haskell logged
   `Mempool.AddedTx` and the CLI reported one transaction. With the Yano
   server as the sole local root, Haskell sent the same 10,538 bytes back
   over V16. The recording handler recovered the original ID
   `011bcbcb2cc1a577c93a56fccc497c4642c652f9c6cafb9bd1fd6a377a544437`.
4. Independently reopen the two-peer daemon database at 12,110, slot
   250,626, with the upstream client disabled. Use the first transaction
   from block 12,111. The running server admitted
   `cd250c6f7637a427985e496de8a065bcb1910363fff976f16c39e18314a4476b`
   through Java/JuLC. Check `isTransactionInMemPool` after the wire ack.

Never send these probes to a public peer. The checks cover canonical
companions. Propagation of unconfirmed offers, retention under pruning
and multi-relay soak testing remain release gates.

## Reproduce the evidence

Use the [current upstream pins](#node-1130). Record resolved artifact hashes with each release. A snapshot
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
| Haskell 11.3.0 local devnet | Conway control, forced transition and [governance fork](#governance-fork-on-cardano-node-1130) | Certified endorser traffic and nonzero voting thresholds |
| DijkstraNet, magic 6 | Ten-field header and unified body verification | Live independent validation |
| Musashi w49, magic 164 | Twelve-field headers, 31,395 announcement, 31,396 companion, 236 ordered IDs and exact replies | Continuous failover and multi-epoch validation |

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
| Follower | Negotiated V15 and V16 ranges, checked historical replay through epoch 60, restart, rewind and BLST proofs | Sustain checked sync across independent peers and compare fork choice with a reference |
| Submission | Child conflict detection, body-aware JuLC estimates, original signed bytes, fee and collateral predicates | Admission overlays, complete purpose and context coverage, remote acceptance and rollback revalidation |
| Relay | V15 for public Conway and 11.2, W49 V16 retained replies and [two-way submission](#v16-transaction-interoperability) | Unconfirmed offers, pruning and retention, query compatibility and sustained cross-node tests |
| Producer | [Private production](#leios-production-on-a-private-network), independent 11.3.0 certificate acceptance, quorum loss, BLS rotation, partition and rollback | Live topology, sustained load and skew, operator and key recovery review and a controlled Preview rehearsal |

An earlier CCL snapshot emitted 93 bytes for a reference spend whose
header commits to 97. The regular runtime suite checks that the current
writer reproduces the size, hash and complete block. Run it directly with

```sh
./gradlew :runtime:test --tests '*EndorserCandidateTest.cclMust*'
```

## Live Musashi and local dependencies

These instructions record the historical W49 fixture and dependencies.
For current builds use [the 12.0.1 pins](#node-1201).

The opt-in test uses the public relay on magic 164 and a temporary database.
It starts with the standalone 31,394, verifies 1,223 transactions at 31,395
and 236 at 31,396, then rewinds to 31,395 and repeats the second certificate.
It then checks a multi-batch EB at 31,399 with 1,518 transactions, reopens the
database, reconnects through 31,401, rolls back to 31,398 and requires identical
companion bytes after replay. It checks envelope validity and storage. Ledger application remains gated.

[CCL #774](https://github.com/bloxbean/cardano-client-lib/pull/774) at
`2ac804b1` passed the 97-byte writer gate and live test locally. Publish the
snapshot to Maven Local and run the following to use it throughout the app.

```sh
./gradlew -PuseMavenLocal=true -PlocalCclVersion=0.8.0-pre9-dijkstra-writer-SNAPSHOT \
  -Dyano.musashi=true -Dyano.qualifyDijkstraWriter=true verifyCardanoClientLibAlignment \
  :runtime:test --rerun --tests '*MusashiSyncTest' --tests '*Endorser*Test'
```

To exercise the Java machine, declared ledger budgets and reference-script estimation together,
publish [CCL #775](https://github.com/bloxbean/cardano-client-lib/pull/775)
at `a4b99499` and [JuLC #396](https://github.com/bloxbean/julc/pull/396) at
`4c223e5f`. These include the writer, VM and ledger argument changes. Run each command in its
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
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4c223e5f-SNAPSHOT \
  -Dyano.qualifyJulcDijkstra=true -Dyano.qualifyDijkstraWriter=true -Dyano.musashi=true \
  :runtime:test --tests '*TransactionValidationServiceTest' --tests '*MusashiSyncTest' \
  --tests '*EndorserCandidateTest' --tests '*EndorserStoreTest' \
  :script-evaluators:test :ledger-rules:test verifyCardanoClientLibAlignment
```

The guard has no script witness. The runtime supplies the V4 reference from
the caller's resolved UTxO, then clears the scope. At synthetic unit prices,
the guard consumes five memory units and five steps. This exercises estimation.
Ledger validation requires independent contexts and real network budgets.

The table identifies local development builds. Rebuilding a snapshot can change its digest.

| Local artifact | SHA-256 |
| --- | --- |
| `cardano-client-core-api` | `ec3de3187c4dbc2f1e514250a59109e4ae185b86cc3dbfc24faaf679ae644822` |
| `cardano-client-ledger-cbor` | `eace925f44bf8e59b64536708d04a9f135211d62eaf18502fd177d85725fdf27` |
| `julc-cardano-client-lib` | `95d5f0a25327c3d1133a468a4cf4c02e251d42b4f4fc8e1ce6dc469d04d7ea82` |
| `julc-vm-java` | `83c5b1c489cb61c85d1516150f8fa997f3ad3313e5b7e229615d9bec9b995bca` |

These overrides require the exact artifacts in Maven Local. Leave them unset
for normal builds. The release catalog and the era gates remain unchanged.

### Supervised Musashi peer

Publish [Yaci #285](https://github.com/bloxbean/yaci/pull/285) at `e830c392` with
`./gradlew -PskipSigning publishToMavenLocal`. Use the CCL and JuLC builds above.

```sh
./gradlew -PuseMavenLocal=true -PlocalYaciVersion=0.5.0-pre18-e830c39-SNAPSHOT \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-ref-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4c223e5f-SNAPSHOT \
  -Dyano.musashi=true :runtime:test --rerun --tests '*MusashiSyncTest'
```

The supervised test boots from the standalone 31,368 and fetches 31,369.
A connection-tracked PeerSession follows through at least 31,476, stops,
reopens RocksDB and follows from the durable body cursor. After rewind to
31,398 a fresh peer has to recover the announcing parent by hash for its
first certificate. The test compares the full 31,399 companion and verifies
that each stopped session releases its connection. It verifies all 17
certificates with the frozen epoch 30 keys and compares the 39 ranking
block hashes and 10,485 ordered endorsed transactions against the
[W49a range digest](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-the-live-range-digest).
The [UTxO replay](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-the-historical-utxo-comparison)
checks all 108 blocks after 31,368, including 49 certificates, 30,864
endorsed transactions and 1,657 inline transactions. It compares the
independent UTxO difference and fee sum across restart, rollback and reapplication.
The test then rolls the UTxO projection back to 31,368, removes the companion
for 31,399 from the temporary RocksDB and calls the production reconciliation
path. It must stop at 31,398. Restore the companion and reopen the database.
The durable cursor must still be at 31,398. Reconcile twice to the frozen
31,476 point and compare all 22,632 surviving outputs in this differential
fixture after each run. Rewind again and compare all 21,812 original inputs.
This exercises UTxO recovery from missing data. It does not establish atomic
recovery of all ledger stores or a power loss during a write.

The command above accepts the transaction validity flags for the projection.
The combined command below adds a second replay with independent PV12 checks.
Both runs use the selected chain. Neither starts a production follower.

Expect a JuLC V3 price warning in this range. The W49a protocol parameter
exports at epochs 12, 30, 56 and 57 contain 332 V1, 332 V2, 350 V3 and 369
V4 prices. The PV12 V3 schema has 369 names. JuLC fills the 19 missing
trailing prices with `Long.MAX_VALUE` during evaluation. Preserve the
supplied vector for the language view and script integrity hash. This
range does not establish costs for scripts using any missing price.

The interruption test starts at 31,394. Resolve the public Musashi name
once and use up to four distinct addresses, requiring at least two.
Route the first three sessions through separate loopback bridges. Cut a
protocol 19 transaction reply in half after each durable threshold at
31,394, 31,396 and 31,408. The first failure must leave neither the body
nor the companion for 31,395. At each handover, require no outstanding
connection and an intersection at the exact durable body hash and slot.
`LeiosRangeSync` must select the next peer without manual intervention.

On 17 December 2026 two consecutive live runs completed all three
interruptions. The replacement sessions intersected at slots 655187,
655242 and 655339. Check the range through 31,432 against its frozen
digest with 17 certificates and 10,485 endorsed transactions. This
checks repeated recovery at distinct IPs under the advertised hostname.
The bootstrap topology and initial peer snapshot identify a single relay name, so the
runs cannot establish independent operators or long-duration availability.

The loopback test serves the
retained 31,395–31,396 pair from RocksDB using the Yaci V16 responder.
It uses a real TCP socket and the same client as the public probe. Require
both notifications, the references, a sparse last-transaction fetch and a
clean quit on one connection. The public probe sends keep-alives while it
waits up to four minutes for a matching offer pair. An idle interval still
fails the live test. A loopback pass cannot replace live evidence.

### Checked block commit

With both qualification flags set, the supervised test also builds a separate
ledger database at 31,368. Include the 21,812 spent inputs and eleven
unchanged references and collateral inputs. Read those eleven back separately
at both ends of the differential and after rollback, including script bytes.
Capture the ticked parent with `SnapshotPurpose.SYNC` under the canonical
write lock. Require the published slot, hash and effective epoch to match.
Release the snapshot on success or failure. The independent in-memory view
receives the checked effects for comparison only.

Stage the selected header independently. Verify the
block against the ticked ledger, read the enacted limits and voting snapshot
from the account store, then commit the body, companion, UTxO, accounts,
issuer counts, checked fees and rollback data in one RocksDB write batch.
Hold the canonical write lock until the write returns. Discard the batch on
a staging error. Keep the epoch journal separate and require a completed tick.

Reject a pending boundary before 31,369 and a damaged companion at 31,399.
Retry the valid data. Reopen at 31,476 and check all seven script accounts,
108 issuer credits, 34,942,263,446 lovelace in new fees and the UTxO digest.
Rewind to 31,368 and verify the input digest and empty fee and issuer deltas.
`DijkstraAtomicCommitTest` also forces failure after staging the body and
accounts by requiring a missing input. Reopen before retrying to check
that no partial write survived. This is an injected failure before the
database write. The following test interrupts separate JVMs around a fork.

### Fork recovery

Run `./gradlew :runtime:test --tests '*DijkstraForkRecoveryTest'` with the
dependency overrides above. The first child JVM halts at the durable
post-rewards marker for epoch 9. The second recovers the tick, enacts a
pending PV12 action, commits the first Dijkstra block and halts. A third
child checks the protocol version, epoch marker, voting snapshot, tip and
ledger cursors. It rolls the chain back to the last Conway block and halts
before either ledger projection rewinds. None of the children closes RocksDB.
Reopen with both cursors still on the Dijkstra block. Use the existing
account and UTxO reconciliation paths to recover the Conway ledger.
Require the pending action to return, the finalized epoch 9 parameters and
committee snapshot to disappear and the issuer count to rewind. Reopen
again and repeat the transition.

The two original blocks contain no transactions. The fixture supplies a
sparse parent, era schedule, pending action and completed rewards step.
The test isolates crash recovery from Praos and full-history calculation.
The halts test process loss with an intact disk. Storage loss is outside this test.

### Fork recovery from Musashi genesis

Run the [archive test](#musashi-archive-replay) command with
`--tests '*MusashiForkTest'` in place of the history test. Also put the W49a
`alonzo-genesis.json` at the root of the capture (SHA-256
`5e5b1f0776c6d84bcd15bc7df4f9368884b7c433296657e54722175ce71f1318`).
The test loads the original Conway blocks into fresh RocksDB stores and
uses the runtime's synchronous event bus and ledger subsystem. For each
Conway transaction the Java engine must agree with the recorded result before
the block can advance the stores. The test checks body size, body hash,
reference script limits and execution budgets. The epoch-zero authorizations
must survive genesis committee installation for the hard fork to ratify.

Use a fresh database. Musashi uses decimal execution prices, and its direct
start overrides the default cost models by language with Alonzo
`extraConfig.costModels`. Dijkstra owner-signature checks need the original
active and pending pool registrations, including relays and metadata. On this
profile Yano keeps the certificate CBOR in both the live record and pool
history. An old projection missing this information requires replay.

Four child JVMs exit at different points.

1. Halt after the UTxO acknowledgement at block 9,726, before its account update.
2. Recover the account cursor, tick into epoch 9, then halt after the durable
   boundary checkpoint and before the post-epoch event.
3. Run startup recovery, check and commit the first PV12 block, then halt.
4. Verify the committed state, rewind the chain to 9,726 and halt before
   the projections rewind.

Reopen, reconcile both stores and require the original completed epoch 8,
the original balances and the absence of the orphaned epoch 9 parameters.
Repeat the fork. At both points the 11,032 UTxOs must have the same digest
because 9,727 is empty. The deposit obligation goes from 128,136,000,000
to 28,136,000,000 lovelace as the hard-fork deposit is refunded.

Continue using the checked Dijkstra block transition through the last
epoch before endorsements. Reopen after block 12,501 and check the
first 348 certificates using the voting stake and parameters derived by
the replay. Read references and transactions from the read-only
`history/leios.imm.db`. Require complete availability before handing the
companion to the checked transition. Of 86,669 transactions in epoch 12,
67,084 came from endorser blocks.

For independent exports, follow [the archive instructions](#frozen-musashi-tip-on-17-december-2026)
with each immutable prefix below.

| Epoch | Chunks | Last block | Transactions checked in range | UTxOs | Accounts |
|---|---|---|---|---|---|
| 0–8 | 180 | 9,726 | 1,212 | 11,032 | 568 |
| 9 | 200 | 10,780 | 185 | 11,557 | 594 |
| 10 | 220 | 11,550 | 28,755 | 131,230 | 605 |
| 11 | 240 | 12,501 | 24,423 | 127,998 | 617 |
| 12 | 260 | 13,430 | 86,669 | 128,000 | 622 |
| 13 | 280 | 14,439 | 51,596 | 128,002 | 633 |
| 14 | 300 | 15,470 | 579,501 | 127,984 | 636 |

For epochs 12–14 also copy the `ebs` table schema and rows with
`ebSlot < 21600 * (epoch + 1)` from the frozen `leios.imm.db` into a fresh
database of the same name alongside each immutable prefix. Run the reference node offline.
For epoch 12 require tip hash `45e22cd2a3f553f2ec3bec3e7798ff298b3c68b60f0f46b5f842962bb86d72aa`
before and after the export.

Require matching tip hashes, reserves, treasury and deposit obligations.
For epochs 9–14 the epoch fees equal the CLI fee pot plus the signed
`possibleRewardUpdate.deltaF`. Run `report` in
[`musashi_utxo.py`](tools/musashi_utxo.py) over each whole CLI UTxO map.
The epoch 10 map includes 67 reference scripts. Include the unwrapped
tag-24 bytes as lowercase hex after `s=`.
For accounts, sort by credential and SHA-256 the ASCII rows
`type:hash balance pool` with one LF each. Use types 0 for keys and 1 for
scripts, lowercase hex hashes, integer lovelace and `-` for no delegation.

The first parameter change is action
`faa8f006157bccfe73534337594fab0116a4eb666db349e640a935c79757546d#0`.
At 14,439 check the proposal and the next ratification state. At 15,470
require that the action is the last enacted parameter change and the
pending queue is empty. Its return account increases from 200,000 ADA
to 300,000 ADA. The deposit obligation also includes unrelated stake and
pool changes, so check the full obligation separately.

| Endorser limit | Epoch 13 | Epoch 14 |
|---|---|---|
| Reference bytes | 40,000 | 308,000 |
| Transaction bytes | 260,000 | 2,000,000 |
| Reference script bytes | 4,000,000 | 12,000,000 |
| Execution memory | 720,000,000 | 2,160,000,000 |
| Execution steps | 200,000,000,000 | 600,000,000,000 |

### Dijkstra archive recovery

Run the following with the same snapshot overrides.

```sh
./gradlew :runtime:test --tests '*DijkstraAtomicCommitTest' \
  :archive-modules:archive-core:test --tests '*ProjectionOutboxConsumerTest' \
  :archive-modules:archive-store-ducklake:test --tests '*DuckLakeProjectionSinkTest.publicationSurvivesHaltsBeforeAndAfterReceiptCommit'
```

The atomic commit test uses a synthetic Dijkstra block with a nested
transaction. The first child JVM halts while the real archive collector
stages its first section. Reopen RocksDB and require the parent ledger
cursors with no child companion, identity or section cursor. Retry in a
second JVM and halt after the write. The ledger, companion and three
archive sections must now be durable together, with the subtransaction
before its parent. A separate test assembles Musashi block 31,396 and
checks all 236 transaction hashes in wire order after duplicate delivery,
rollback and reapplication.

The consumer suite covers a crash after sink commit but before local
acknowledgement using a test sink. The DuckLake test uses its real catalog
and data files. Halt halfway through streaming a synthetic batch sized
like block 31,396. A second process opens the same archive identity and
must find no transaction rows, input rows or receipt. Commit the batch
and halt before acknowledging it. Reopen and retry, requiring one receipt,
236 transaction rows and 236 inputs. This exercises the publication
boundary separately from the canonical outbox and the original wire data.
Other subscribers and power loss remain outside these tests.

### Execution against the ledger

The assessed replay feeds original bytes to `DijkstraBlockTransition`. It checks
the parent, header and body limits, certificate and companion, and runs each
transaction through the Java engine against the preceding overlay. A failure
discards the whole block. The production entry reads enacted limits and the
voting snapshot from the account store. This historical test supplies the
epoch 30 captures directly. It checks the running RB and EB reference-script
budgets before advancing the overlay. For the historical transaction in
`MusashiDijkstraTest`, the seven V3 reference scripts total 26,228 bytes.
With a synthetic 30,000-byte EB limit, a preceding charge of 3,772 passes
and 3,773 produces `EbRefScriptsSizeTooBig`. The raw archive check cannot
substitute for this ledger-dependent calculation.

The second replay begins at 31,368 with the spent outputs, eleven unchanged
inputs and seven registered script accounts. It requires successful execution
of 33,091 Plutus V3 purposes in 2,053 transactions with positive measured CPU
and memory. A failed assessment stops replay before applying that transaction.
Compare each surviving output, the fee total, the seven account records, the
stake change by credential and the issuer counts against the W49a exports.
Repeat after restarting and rolling back. The selected sample contains only
valid, top-level transactions within epoch 30. Keep the invalid, nested, V4,
cost parity and cross-epoch checks separate.

For an offline check, select `:runtime:test --tests '*MusashiDijkstraTest'`.
It exercises the original 17-purpose transaction at slot 654650. The default build must run all 17 scripts and spend all 11 regular inputs.
The same test checks a false validity claim and the [W49a cost vectors](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-w49a-script-costs)
for that transaction and four isolated V1–V4 minting programs.

## W49 ledger replay

To reproduce the [expanded replay](../ledger-conformance/docs/dijkstra-imp.md#offline-replay)
use the CCL guards and Yaci builds from the combined run below. For this replay
publish [JuLC #400](https://github.com/bloxbean/julc/pull/400) at `4380d2ff`
using the [JuLC module list above](#live-musashi-and-local-dependencies) with
`-PcardanoClientLibVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT`. The Gradle build
inserts the revision into the snapshot name. Use
`-PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4380d2ff-SNAPSHOT` in Yano.
This includes unsigned PV12 slot bounds, language-specific reference input
translation and pointer addresses. Pass `-Dyano.qualifyJulcDijkstra=true` to
run the independent W49 argument, trace and budget comparisons. The historical Musashi and combined results retain their original pins.

### JuLC V4 execution

Use [JuLC #400](https://github.com/bloxbean/julc/pull/400) at `4380d2ff`
and the local CCL guards snapshot above. From the JuLC checkout run

```sh
./gradlew --offline -PuseMavenLocal=true \
  -PcardanoClientLibVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  :julc-vm-java:test --tests '*DijkstraEvaluationTest' \
  --tests '*PlutusConformanceTest.dijkstraBatch7*' \
  :julc-cardano-client-lib:test --tests '*LedgerParityTest'
```

On 17 December all 369 Java VM and 31 client library checks passed.
The [batch 7 inputs](https://github.com/bloxbean/julc/tree/4380d2ff/julc-vm-java/src/test/resources/conformance-pv12)
use the Plutus development pin. The separate [W49 replay](../ledger-conformance/docs/dijkstra-imp.md#offline-replay)
compares arguments, execution order, declared budgets, logs, verdicts
and successful consumption against Haskell. From Yano use that command
with the local profile, adding `:script-evaluators:test --tests '*JulcDijkstraTest'`
to verify activation, model switching, unit results and both budget limits.

[JuLC #401](https://github.com/bloxbean/julc/pull/401) extends this with the
[Plutus 1.73.0.0 evaluation corpus](https://github.com/IntersectMBO/plutus/tree/889179340895f53f3fbf00502d220fedfbb5b737/plutus-conformance/test-cases/uplc/evaluation).
Use the same command with `--tests '*PlutusConformanceTest.dijkstra*'`.
The JVM and a separate GraalVM 25 native runner over the extracted
vectors passed 1,102 text and 999 FLAT cases on 18 December. The encodings
overlap. JuLC selected PV12 V4, compared 1,548 numeric CPU and memory
pairs and distinguished decode errors from evaluation failures. The
upstream vectors cover UPLC evaluation. Ledger contexts, estimation and
the packaged native Yano node have separate gates.

## Combined W49 qualification

This opt-in run targets the W49 wire format with the committed W49a
network genesis kept separate. Preserve the [fixture hashes and provenance](../ledger-conformance/src/test/resources/dijkstra/README.md).
A hash supplied via `yano.genesis.dijkstra-genesis-hash` must match the original
file bytes. The pin authenticates the file against a trusted configuration.
Only the enacted fork and subsequent updates determine the parameters at a point.

Build [CCL #775 and JuLC #396](#live-musashi-and-local-dependencies) with the
commands below that heading. Then publish [CCL #776](https://github.com/bloxbean/cardano-client-lib/pull/776)
at `c98e21b7` with Java 17 and [Yaci #286](https://github.com/bloxbean/yaci/pull/286)
at `f0ddc7e6` with Java 25, each in its own checkout.

```sh
# cardano-client-lib
./gradlew -PskipSigning -Pversion=0.8.0-pre9-dijkstra-guards-SNAPSHOT publishToMavenLocal
# yaci
./gradlew -PskipSigning publishToMavenLocal
```

Use Java 25 in Yano. Point `AMARU_SCENARIOS_DIR` at the matching Amaru checkout
with the 368-scenario corpus for the loader tests. The live Musashi tests require
a reachable relay that retains the captured chain. Check the XML reports for
skipped tests. The build also checks CCL alignment and ADR-064.

```sh
./gradlew -PuseMavenLocal=true -PlocalCclVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4c223e5f-SNAPSHOT -Dyano.qualifyJulcDijkstra=true \
  -Dyano.qualifyDijkstraWriter=true -PlocalYaciVersion=0.5.0-pre18-f0ddc7e-SNAPSHOT \
  -Dyano.qualifyLeiosResponder=true -Dyano.musashi=true \
  :ledger-rules:test \
  :ledger-state:test \
  :script-evaluators:test \
  :ledger-conformance:test --tests '*DijkstraReferenceBlockTest' --tests '*DijkstraImpTest' \
  :cardano-api:test --tests '*StoredBlockUtilTest' --tests '*BlockTransactionsTest' \
  :runtime:test --rerun --tests '*MusashiSyncTest' --tests '*Endorser*Test' \
  --tests '*Dijkstra*Test' --tests '*Leios*Test' --tests '*BlockBuilder*Test' \
  --tests '*BlockProducer*Test' --tests '*BlockSigner*Test' --tests '*BlockPrunerTest' \
  --tests '*TransactionValidationServiceTest' --tests '*TxSubsystem*Test' \
  --tests '*MemPool*Test' --tests '*Mempool*Test' --tests '*TransactionOutputProjector*Test' \
  --tests '*TxProjection*Test' --tests '*ServeSubsystem*Test' --tests '*Wallet*Test' \
  --tests '*UtxoAsyncReconcileTest' --tests '*DefaultUtxoStoreTest' \
  --tests '*EraBoundary*Test' --tests '*PeerSession*Test' --tests '*ProtocolParamsMapperTest' \
  :p2p:test --tests '*DefaultPeerClientFactoryTest' --tests '*DefaultTxDiffusionTest' \
  :archive-modules:archive-core:test --tests '*DijkstraProjectionTest' \
  --tests '*Yaci*Test' --tests '*ProjectionDifferentialParityTest' \
  :node-api:test \
  :app:test --tests '*YanoProducerTest' --tests '*TransactionResourceTest' \
  --tests '*EvaluationResourceTest' \
  :testkit-ccl:test --tests '*YanoBackendServiceTest' \
  verifyCardanoClientLibAlignment \
  verifyNoYanoXDependency -PmempoolBenchmark=true --continue
```

After a successful build, check the selected suites and required opt-in cases.

```sh
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET

modules = ["cardano-api", "ledger-conformance", "testkit-ccl", "app", "runtime", "p2p",
           "ledger-state", "archive-modules/archive-core", "node-api", "ledger-rules", "script-evaluators"]
required = {"forecastUsesTheLedgerBasisAndRejectsBeforeExecutionEvenForInvalidClaims",
            "parentGuardTranslatesEveryChildButOrdinaryPurposesStayLocal",
            "checksTheEnactedReferenceLimitAcrossTheBatchBeforeChargingFees",
            "snapshotRetainsTheEnactedLimitAndExactTierAtTheSelectedEpoch",
            "checksHistoricalSpendAndRewardScriptsAgainstImmutableInputs",
            "signedReferenceSpendChecksDeclaredBudgetAndTheBatchFlag",
            "batchEffectsUseMemberIdsPreserveDatumBytesAndRollbackTogether",
            "runsMintingProgramsAcrossAllFourLanguagesWithTheDeclaredModel",
            "identicalPointersAreBoundToTheirOwnMemberBeforeExecution",
            "liveOfferAndFetchOnOneConnection", "verifiesHistoricalEndorsementFromTheLiveRelay",
            "deadlineDuringDurableWriteBurnsTheSlotWithoutReleasingAVote",
            "eachDijkstraBodyCommitsToItsOwnOriginalAuxiliaryBytes",
            "serverSessionNegotiatesBeforeDispatchingProtocol19", "liveRangeRestartAndReplay",
            "supervisedPeerRestartAndReplay", "releasePricesReachEachGuardOnlyAfterTheEraTransition",
            "releasePricesMatchGuardEstimationAndEnforceBothBudgetDimensions",
            "cclMustReproduceAcceptedHaskellSpendBeforeEnablingProduction",
            "chargesTheSameV4ReferenceOncePerBodyAndFloorsTheCombinedTierPrice"}
total = 0
for module in modules:
    reports = list(Path(module, "build/test-results/test").glob("TEST-*.xml"))
    if not reports:
        raise SystemExit(f"Missing reports for {module}")
    for report in reports:
        suite = ET.parse(report).getroot()
        if any(int(suite.get(k)) for k in ("skipped", "failures", "errors")):
            raise SystemExit(f"Incomplete qualification in {report}")
        required.difference_update(test.get("name").split("(")[0] for test in suite.findall("testcase"))
        total += int(suite.get("tests"))
if required:
    raise SystemExit(f"Missing cases {sorted(required)}")
print(f"{total} passed, no skips")
PY
```

On 2026-12-16 the combined JVM run at `9f7428bac` passed 1,551 tests
across 11 modules with zero skips and both dependency checks. It included
the negotiated V16 responder, live Musashi replay with independent checks,
restart and rollback. The W49a cost comparisons were added subsequently.
The catalog job runs separately with live cases disabled.

The Haskell 11.2.0 transition uses a forced fork. It does not establish
enacted PV12 or Yano parity. Archive the generated QA report and XML
outside the source tree and keep node credentials private.

| Resolved local artifact | SHA-256 |
| --- | --- |
| `yaci-core` | `c8f61428c67ea777df94b5b7edd73266e3a6dce4ec36c4acebeaa21d67da53d0` |
| `yaci-helper` | `912ae2dbcfa67b2bec4000aa8268483786ef296869d64b01b9c04aa500654fae` |
| `cardano-client-core-api` | `d99515b89576265d3009c749f9b48f748b6e37991eea6b10aec0d0af6f5b1f7f` |
| `cardano-client-ledger-cbor` | `c00ebe451fe3e6c0e33203a135f4bffd0eb20d7c8024a5b0bf46e78ae63bb013` |
| `cardano-client-transaction-spec` | `b336aab2ad6eaac0ee6d0a365b138f571f609538d8308bd87d0d96458b70e613` |
| `julc-cardano-client-lib` | `95d5f0a25327c3d1133a468a4cf4c02e251d42b4f4fc8e1ce6dc469d04d7ea82` |
| `julc-vm-java` | `83c5b1c489cb61c85d1516150f8fa997f3ad3313e5b7e229615d9bec9b995bca` |

**Live offer check.** Run `--tests '*LeiosNotifyTest'` with the same runtime
flags and an active Musashi relay. The client waits up to 240 seconds for
matching protocol 18 block and transaction offers. It fetches the references
and the last transaction on protocol 19, verifies both hashes and closes the
notification exchange with Quit and Done. At slot 1,144,359 the offer
contained 48,806 bytes and 1,319 entries. This samples current availability.
It cannot establish certification or authorize serving data. On 17 December
2026 a quiet interval timed out. A later probe succeeded in 2.2 seconds
after announcements resumed near block 59,928.

**Historical envelope check.** The live test at 14,498 → 14,499 fetches
1,533 transactions (1,994,332 bytes) and checks the original commitment,
the epoch 14 committee signature and the enacted byte and execution limits.
Reducing the transaction limit to 1,994,331 rejects the same bytes.
The test leaves the database empty. It has no predecessor ledger state.

**Evidence boundaries for the earlier run.** The relay supplied the original references and
transactions, including the 1,518-transaction companion at 31,399, after
restart and rewind. The protocol 19 server test used a negotiated, in-process
connection. BLST checked certificates built with generated committee keys.
The real parent establishes the bytes being signed. Its epoch committee
and the relay's ledger state were not independently verified.

Epoch translation and the estimator used all 369 V4 prices. Each of three
unit-return guards cost 500 memory units and 64,100 CPU steps. Either budget
one unit short failed. The guard ignores the context fields, so independent
argument bytes and traces still matter. The 236 captured transactions occupy
307,036 bytes. Both pinned genesis files specify 260,000 bytes. Retrieve the
actual protocol parameters at the capture point before interpreting that
difference as a ledger verdict.

## Public network replay

On 17 December 2026 (Singapore time), two fresh JVM stores followed their
public peers from genesis to steady state. These were single-peer indexers
with validation level `none`. The checks cover Byron through Conway.
They do not establish PV12 ledger, consensus or mainnet readiness.

Use the [combined build](#combined-w49-qualification) with JuLC `32f5dbf8`
from the [W49 ledger replay](#w49-ledger-replay), CCL `c98e21b7` and Yaci
`f0ddc7e6`. The tested application at the production revision `ab5121c51`
had SHA-256 `944f6d1907e412d6e9a26371d39a89b7def29ef8dc0df1b523d94ccfe75baeb5`.
Use a separate copy of the distribution with its `config/` tree and fresh
storage for each network. Set `NETWORK` to `preprod` or `preview`. Run one
at a time or assign separate HTTP ports. After initial sync, check
`/api/v1/node/epoch-calc-status` and `/api/v1/history/coverage`, then
run the [Koios checks](README.md) against that node.

```sh
java -Xmx4g -XX:ActiveProcessorCount=6 -Dquarkus.profile="$NETWORK,projection" \
  -Dyano.server.enabled=false -Dquarkus.http.host=127.0.0.1 \
  -Dyano.history.projection.sections=account-events:v1 \
  -Dyano.history.projection.epoch-artifacts=reward:v1,ada-pot:v1,drep-distribution:v1,governance-proposal-status:v1 \
  -Dyano.storage.path=./chainstate -Dyano.history.dir=./history -jar yano.jar
```

| Network | Block at steady state | Epoch | AdaPot epochs | Epoch nonces | Proposals | Registered DReps | Sampled payouts | Zero rows |
|---|---:|---:|---|---|---:|---:|---:|---:|
| Preprod | 5,537,392 | 331 | 5–331 | 4–331 | 150 | 307 | 2,036 | 1 |
| Preview | 4,965,268 | 1513 | 1–1513 | 0–1513 | 1,619 | 9,436 | 10,869 | 10 |

Both reports passed. Treasury, reserves, fees and deposit categories agreed
for all available epochs. Proposal status, registered DReps and the last two
DRep distribution totals agreed. The initial Shelley genesis hash, epoch nonce
logs and tip nonce matched Koios `epoch_params`. Both nodes resumed after
interruption. Preprod needed a forced restart after losing its peer. Each
node retried one locked history write. All four epoch datasets showed zero
gaps through the tip epoch.

Select the ten most frequent producers in Koios blocks 5,536,663–5,536,912
on preprod and 4,964,571–4,964,820 on preview. Pass each pool reward address
to `qa/tools/koios_compare.py` with a separate `--reward-account`. Compare
spendable leader and member payments through earned epochs 329 and 1511,
respectively. This sample favours pool operators. It does not cover every
stake account. Koios also returned the zero amounts above, which Yano omits
from its archive.

### Public restart checks after the checked commit change

The 17 December follow-up used the JVM artifact with the shared account and
UTxO writers from #392. Start from isolated copies of the completed genesis
runs above. Preserve the history files and point each copied DuckLake
catalog's data root at its copy. Keep the profile and projection settings
unchanged. Wait for steady state, compare with Koios, then stop gracefully
and restart. After catching up, terminate the isolated process abruptly and
restart again. Require the same epoch nonce and no selected history gaps.

| Network | Epoch crossing | After graceful restart | After abrupt restart | Nonces | AdaPot | Proposals |
|---|---|---:|---:|---|---|---:|
| Preprod | 331 → 332 | 5,539,602 | 5,539,603 | 4–332 | 5–331 | 150 |
| Preview | 1513 → 1514 | 4,966,996 | 4,966,997 | 0–1514 | 1–1513 | 1,621 |

Koios matched all listed nonces, proposal comparisons, treasury, reserves,
fees and deposit categories. Both boundary calculations reported success.
Reused the ten reward addresses per network from the first run.

* Preview matched 10,879 positive payments through earned epoch 1512.
  Ten additional Koios rows had zero value.
* Preprod initially returned HTTP 409 for the unpublished epoch 332
  rewards. The 11 sampled payouts matched the staged 7,777-row file.
  On 18 December the same sample passed through the published API at
  block 5,542,685. Koios matched the 11 payouts earned in epoch 330,
  three AdaPot comparisons for epochs 330–332, 308 registered DReps,
  two DRep distribution totals and 150 proposals. Epoch 332's nonce
  matched and all four history sections were contiguous through 332.

These are Conway restarts with the usual public profiles. Neither run
enables PV12 or establishes production Dijkstra sync.

### Network negotiation

One build should follow the configured network. Keep the existing public
Conway profiles. For Dijkstra load the network's genesis with its expected
hash. An enacted fork selects the rules. Peer negotiation only selects
the protocols available on that socket.

On 18 December 2026 the same runtime classes and local dependencies gave
the following results. The public checks used the ordinary supervised
client to fetch one block apiece and matched the Koios point and body
commitment. The other checks used the fetch-only supervised client.
A second Linux JVM run used the same fetch-only offer on all four
networks. Both public Conway points and body commitments matched again.
These two public probes are single-block checks. The longer Conway
restart and reward comparisons are separate evidence.

| Network | Magic | Negotiated | Evidence |
|---|---:|---|---|
| Preprod | 1 | V15 | Conway 5,542,727 |
| Preview | 2 | V15 | Conway 4,969,502 |
| Dijkstra | 6 | V15 after V16 decode refusal | Ordinary blocks 246,060–246,070 and database reopen |
| Musashi | 164 | V16 | Certified range, restart and rollback in `MusashiSyncTest.supervisedPeerRestartAndReplay` |

Use [Yaci #288](https://github.com/bloxbean/yaci/pull/288) at `a8d746eb`
for the supervised retry. The Dijkstra peer required a fifth V16 field
for Peras. The four-field Musashi proposal was refused. The client removed
V16 from that peer's offer and retried once. No protocol 19 request can
be made over V15. An unexpected certificate ends that range.

Download the [Dijkstra testnet files](https://book.play.dev.cardano.org/adv-dijkstra.html)
and set `YANO_DIJKSTRA_TESTNET` to the directory containing the Shelley and
Dijkstra genesis files. Run from the Yano checkout with the local builds.

```sh
./gradlew --offline -PuseMavenLocal=true \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-a8d746e-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4380d2ff-SNAPSHOT \
  -Dyano.musashi=true -Dyano.qualifyJulcDijkstra=true \
  :runtime:test --tests '*DijkstraNetworkTest' \
  --tests '*MusashiSyncTest.supervisedPeerRestartAndReplay'
```

The `testnet-*.cbor` fixtures are original BlockFetch bytes from
`dijkstra-node.play.dev.cardano.org:3001`. Block 246,059 is a range anchor.
The [Operations Book](https://book.play.dev.cardano.org/adv-dijkstra.html)
lists epoch 14 for the fork. The linked blocks show Conway at 64,738
(slot 1,295,959) and Dijkstra at 64,739 (slot 1,296,023). With 86,400 slots
per epoch the first Dijkstra block is in epoch 15. Both advertise major
12. The offline regression checks this pair. Never hard-code either
epoch in the runtime. This test verifies the wire boundary and durable
availability. The usual node still stops before PV12 ledger application.

### Dijkstra testnet registration proofs

A separate V15 ChainSync probe on 18 December followed 246,096 linked
headers from genesis to 246,095, slot 5,291,668, hash
`5956ac3c19a039f0658758cf67aed749dd3eac4274b8f719a89a5e6cdc50f310`.
The first advertisement of major 12 was at 47,195. No header announced
or certified an endorser block. Fetching the corresponding bodies in
ranges of up to 400 verified every header hash, parent, slot, height,
body size and commitment. The 213,341,914 bytes carried 659 Conway and
404 Dijkstra transactions. This pass establishes wire coverage only.

Ledger replay first stopped at pool registration 67,479. The exact
`testnet-genesis.json` is the [testnet genesis](https://book.play.dev.cardano.org/environments-pre/dijkstra/dijkstra-genesis.json).
For magic 6 and Blake2b-256
`ad58e282eff1f48c241faf6319f88ed54843821627a6be69470f05d7904e4601`
the [11.2 POOL rule](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Pool.hs#L253-L263)
uses [cardano-crypto-class 2.6.0.0](https://github.com/IntersectMBO/cardano-base/blob/12168e4b32b44d30dd401010ccd969accaf2add7/cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs#L542-L551).
Its 96-byte G2 key and 48-byte G1 proof are compressed and use the
`BLS_SIG` domain. The W49a profile uses 192 and 96 bytes and `BLS_POP`.
Both verify the compressed public key with BLST. Re-encoding a proof
does not change its domain. Never retry a failed proof under another
profile. The historical testnet format does not authorize Leios voting.

Run `DijkstraNetworkTest.registrationProofDependsOnTheOriginalGenesisAndNetwork`
offline. It exercises the original registration, the network and raw
genesis identity, an invalid proof and a re-encoded cross-domain proof.
This proof format applies to registration and state indexing only.
Musashi committee selection continues to require W49 proofs.

### Dijkstra testnet ledger replay

The reference is the public Dijkstra network, magic 6. Use a stopped
11.2.0 node with a copy of the four genesis files from the
[Operations Book](https://book.play.dev.cardano.org/adv-dijkstra.html).
Point `YANO_DIJKSTRA_HISTORY` at the directory containing
`shelley-genesis.json`, `alonzo-genesis.json`, `conway-genesis.json`,
`dijkstra-genesis.json` and `db/{immutable,volatile}`. The database
must include the reference block. It can be newer if the block is
immutable or still available on the volatile chain.

With the local snapshots from [network negotiation](#network-negotiation),
run `:runtime:test --tests '*DijkstraNetworkTest.replayTestnet'` with
`-PjunitTaskTimeoutMinutes=105`. The test reads the secondary indexes
and follows the volatile blocks back from the exact Haskell hash.
Yano builds a separate empty ledger and derives slot timing, epoch
length, magic and the phase-two forecast window from Shelley genesis.
The ledger uses Conway through 64,738 and PV12 from 64,739. The wire
scan verifies the same public history independently. This test relies
on the reference node for chain selection and header consensus.

The registered margin for pool
`7aeb13126bd3767babd0cf62718b0c4e8359f1b1f6eee4724fcaff6b`
changed from 1/100 to 1111/2000 at block 196,932 in epoch 47.
[11.2 POOLREAP](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053f/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/PoolReap.hs#L138-L155)
activates pending parameters [before SNAP](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs#L168-L239).
[W49 applies POOLUPDATE after SNAP](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Epoch.hs#L245-L263).
The margin therefore enters the epoch 49 set on 11.2 and the epoch
50 set under W49 ordering. Applying the latter schedule to 11.2 shifted
three reward balances in combination with the W49 reward floors.
The 11.2 ledger exposes a minimum margin of 1.5% but
[selects Shelley RUPD](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053f/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Era.hs#L295),
which [uses the snapshot cost and margin](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053f/eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs#L316-L369).
The W49 floors and leverage cap do not apply on this version. Keep the
active and pending ownership checks intact throughout the registration
epoch. Replay from before the fork when testing an older development
database.

The checked replay previews the pending hard fork under the canonical
write lock. It requires a configured upgrade, a selected child linked
to the parent, a valid body commitment, a PV11 parent and a governance
enactment to PV12 in the next epoch. Only then does it record the first
Dijkstra slot for epoch processing. The commit checks the actual PV12
parameters again. Both networks use this path. The running daemon uses
the same tick and commit path when configured for Dijkstra. Unconfigured
nodes retain the era stop.

The comparison point on 18 December was block **246,136**, epoch 61,
slot 5,292,551, hash
`34b13040cedf6583bd690aa0cb16d4a9e916fd54987227ecf2eb07cd1b3e520f`.
The reference node exported its ledger and whole UTxO between two
identical tip queries. Include both inline datum and script bytes
for the 26 outputs containing both fields.

A fresh Linux JVM replay on 18 December matched every field below.
It took about 2 minutes 15 seconds with the Haskell archive already
local. The time excludes network download, reference-node sync and
building the test classes. The negotiated V15 fetch through the same
hash found no announcements or certificates. The real governance action
`246f2783…#0` enacted protocol 12.0 on entry to epoch 15.
The same compiled classes passed the Musashi fork interruption,
restart, rollback and replay through 15,470 with 990 certificates.
During replay JuLC reported shorter historical PV12 cost vectors
(251 V4 entries on 11.2 and 350 V3 entries on W49a, against 369
positions in the evaluator). It filled missing trailing positions with
`Long.MAX_VALUE`. Matching these chains covers operations they use.
Keep independent cost-model checks for additional builtins.

| Check | Reference |
|---|---|
| Blocks from zero | 246,137 |
| Conway and Dijkstra transactions | 659 and 404 |
| Registered rewards and pool delegations | 528 |
| Live outputs | 11,129 |
| Treasury (lovelace) | 493,739,090,452,820 |
| Reserves (lovelace) | 14,505,381,031,442,825 |
| Deposits (lovelace) | 8,556,000,000 |
| Current fees (lovelace) | 0 |

### Musashi header check

A separate read-only V16 ChainSync probe on magic 164 reached the relay's
advertised block 57,473 at slot 1,201,665
(`cc2f6de0dfa200ea7e0cfe9047ee4bfcb3d591eed7bd648b6e61e34078c2d52e`).
From origin, `ShelleyHeaderView.from` compared original bytes and Yaci fields.
The probe checked all 57,474 header hashes, previous links, consecutive
heights and increasing slots, including a reconnect at slot 775,690.
There were 33,536 EB announcements and 17,146 certificate flags. This count
does not verify the certificates. The live range and archive tests below check bodies and endorsements separately. The role gates remain in force.

### Musashi archive replay

The W49a archive on magic 164 starts in Conway at PV11. The first Dijkstra
envelope is block 9,727 at slot 194421 in epoch 9. The header version alone
does not determine the enacted era.

The W49a Shelley genesis (SHA-256
`37a396d6cd03f6083bd971f8e8495d07d1af25a513ee2e7a244900dbe5b49a68`)
seeds one pool and one delegation via `extraConfig.stakePools.data` and
`extraConfig.stakeCredentials.data`. Ignoring them loses one account and
2,000,000 lovelace of deposits after the pool retires. The parser accepts
the embedded maps or the corresponding legacy maps, rejecting conflicting
definitions and unresolved file injections. The replay checks all 672 account
deposits and pool delegations at block 31,476, one DRep deposit and the full
72,844,000,000 lovelace deposit pot. Choose a comparison point without
outstanding proposals, whose deposits require a separate lifecycle check.

On 17 December the replay reached block 31,476 at slot 656761, hash
`9e02bd20884e0c1b887f4ae6fff55a90a0d095f53f951e80896795064bb135f4`.
It applied 6,924,203 transaction bodies and verified 5,907 certificates.
All 208,895 outputs, 649 instant stake balances, 142 active pools' key and
economic fields, issuer counts for two epochs, the fee snapshot (287,984,879,842)
and the fee pot (528,377,081,692 lovelace) agreed with the independent CLI.
The local Gradle invocation took 49 seconds with the archive already on disk.
This excludes network transfer, Haskell sync and CLI export.

Use an isolated W49a reference node and a fresh directory. During sync, capture
`cardano-cli dijkstra query` on magic 164 for every epoch with endorsements.
Store `tip.json`, `protocol-parameters.json`, `stake-snapshot.json` and
`leios-committee.json` under `reference/e<EPOCH>/`, using the command of the
same name without the suffix. Use `--all-stake-pools` for stake-snapshot.
Check the epoch before and after the queries. Include every epoch starting
with 12. Copy W49a's `shelley-genesis.json` and `conway-genesis.json` to the
root. The SHA-256 of the Conway file used here is
`e2cb1e34a6e0ec07f06e7fcf5495271f5a24a162d2a988c46ddd4836e013bfea`.

Stop and restart the reference node offline. At the root capture `tip.json`,
`ledger.json` and `utxo.cbor` with the [volatile CLI commands](../ledger-conformance/src/test/resources/dijkstra/README.md#reproduce-the-historical-utxo-comparison).
Check the same tip hash again. Shut down cleanly and copy the database's
`immutable/`, `volatile/`, `leios.imm.db` and `leios.vol.db` into `history/`.
Require checkpointed SQLite files with no outstanding WAL. The reader assumes
W49a's 56-byte secondary index and walks the volatile tail backwards from the CLI hash
to exclude forks. Keep the database outside Git.

```sh
YANO_MUSASHI_HISTORY=/absolute/path/to/capture ./gradlew -PuseMavenLocal=true \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4380d2ff-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-f0ddc7e-SNAPSHOT \
  :runtime:test --tests '*MusashiHistoryTest' --info
```

The replay starts with Shelley genesis and the pinned W49a Dijkstra upgrade
(`musashi-w49a-genesis.json`, SHA-256
`4cc8a76738048bb1b77e951be64a0fdd8e4e5d8eb683460383c6ecfda26bf6bd`).
It computes reward updates from GO, rolls the stake snapshots, promotes pool
registrations after SNAP and derives the voting stake, committee seats (including
zero-stake seats) and keys. It applies on-chain parameter changes with
`EpochParamTracker`. For epochs with endorsements the CLI stake distribution,
committee, Dijkstra parameters and V4 cost model serve as expected results.
The test checks block and EB commitments, references, limits, proofs of
possession and BLST aggregates. For UTxOs compare the address, coin, each
asset quantity, datum hash, inline bytes and reference script bytes because
the CLI may change the container or asset order.

The archive reads committee authorizations, vote delegations, proposals and
votes from transactions marked valid. It stores votes in temporary RocksDB
and passes the committee, DRep and pool distributions to Yano's
`RatificationEngine`. Each successful decision enacts at the next boundary.
The schedule below is an assertion. W49a has one voting DRep, a fixed
committee and one open proposal at a time. This fixture rejects overlapping
proposals. The broader Imp cases cover ordering, expiration and competing actions.

| Action | Submitted | Ratified | Enacted | Votes |
|---|---:|---:|---:|---:|
| Constitution | 0 | 1 | 2 | 4 |
| PV12 hard fork | 7 | 8 | 9 | 17 |
| Dijkstra limits | 12 | 13 | 14 | 17 |
| Dijkstra limits | 55 | 56 | 57 | 17 |

For epochs 8 and 56, group the CLI MARK balances by pool, add the open
proposal deposit to the return credential's delegated pool, then sum the
pools voting yes. These two independent checks use the epoch 8 immutable
prefix and epoch 56 opening ledger exports. The fork received
42,352,491,252,213 of 51,456,966,660,348 lovelace. The last change received
299,600,263,794,667 of 458,091,199,304,364 before excluding abstentions.
Conway refunds follow SNAP. Dijkstra includes the refund in the new mark.
The test compares the final action IDs by purpose, DRep expiry and dormant
epochs with the reference. Full transaction execution and live recovery
remain separate qualification steps. This archive replay uses recorded
transaction validity flags.

### Praos from Musashi genesis

Run the same archive command. For every header, require all seven stages of
the runtime `praos-ledger` pipeline to accept. Start the nonce with the
Shelley genesis file, roll it forward with the observed VRF outputs, and
derive the pool VRF keys, SET stake, total active stake and operational
certificate counters from the replay. Reuse that SET distribution when
checking the Leios committee weights against the CLI.

The epoch 57 archive includes **59,004** headers, starting at zero. W49a
producers advertise 12.0 from genesis. The archive harness checks this
producer version independently of the enacted ledger version. Require
Conway until block 9,727 begins Dijkstra at epoch 9. This fixture does
not change protocol-version acceptance on any public network.

### Frozen Musashi tip on 17 December 2026

W49a reported 100.00% at block **59,003**, slot **1234505**, epoch **57**,
hash `da9163efb4abf90b01918f5916dcb4343136a52bbcf82938d8b594ed9a4c6152`.
A separate Haskell node synced from genesis in about 36 minutes with three
CPU cores. It was then stopped and restarted without network access. All three
tip reads (online, before offline export and after export) agreed.

The Yano archive test read 58,896 immutable and 108 volatile blocks including block zero. It verified
17,841 certificates and replayed 16,304,356 transaction bodies. Earlier runs using
CLI stake and parameters took 180 seconds on Linux ARM64 and 2m 32s on
macOS including Gradle. Those timings measure offline replay before adding
reward and stake calculation. They do not measure Yano network sync.

| Independent CLI comparison | Result |
|---|---:|
| Unspent outputs, including asset quantities, datum and script fields | 149,952 |
| Instant stake balances | 683 |
| Registered stake accounts, reward balances and delegation targets | 678 |
| Active pools, including BLS keys and registration epochs | 147 |
| DReps with deposits | 1 |
| Pools producing blocks in previous and current epoch | 141 and 37 |
| Deposit pot in lovelace | 75,356,000,000 |
| Fee snapshot in lovelace | 421,779,520,353 |
| Fee pot in lovelace | 428,247,185,847 |
| Reserves in lovelace | 14,532,751,112,172,920 |
| Treasury in lovelace | 476,231,830,664,357 |

The tip had no open proposals. For independent early checkpoints, run W49a
without peers on copies of the first `20 * (epoch + 1)` immutable chunks
(including their primary and secondary indexes and the database's
`protocolMagicId` file). Export ledger state with magic 164. The replay
checks the first reward update in epoch 2 and the post-fork pots in epoch 11
before the first endorsement. The [reward comparison](#musashi-reward-parity)
also checks individual payouts. The [live transaction replay](#combined-w49-qualification)
executes a shorter range with JuLC.

The raw export SHA-256 digests identify this point only. The reference node
and its isolated restart both exited cleanly after capture.

| File | SHA-256 |
|---|---|
| `ledger.json` | `742015de45daec4e57d83187eda8fc61beebafb5479756acf4d7ab4b30e3a987` |
| `utxo.cbor` | `e97ea3ac1831fe7a84b8713362fd2e229ee72d68abfada1fec3467a5dc350881` |

Use the W49a `cardano-cli` on PATH with `CARDANO_NODE_SOCKET_PATH` pointing
at the reference node. Start the watcher before epoch 12. Use a fresh directory
per chain. The watcher checks for skipped epochs and writes each epoch's
`tip.json` last. After sync, isolate the reference node and restart it offline
before the second command.

```sh
python3 qa/tools/musashi_history.py watch /absolute/path/to/capture
# After the offline restart
python3 qa/tools/musashi_history.py export /absolute/path/to/capture
```

Then stop the node and copy its checkpointed database and Shelley genesis
as described in [Musashi archive replay](#musashi-archive-replay).

### Epoch 57 relay extension

Start with the frozen 59,003 archive above. Keep that checkpoint unchanged.
On a separate copy of the W49a node database, resume the non-producing
reference node with `--shutdown-on-block-synced 59752`. W49a can
apply several blocks before observing that limit. The original run
requested 59,675 and stopped at 59,752. Preserve the matching capture
for repeats. Restart offline and check that the volatile tip is block **59,752**, slot **1249973**, epoch
**57**, hash
`454017670a294bf1f634ed14a8f8614750fd4312e617faa97e5c27671ba00d5a`.
Capture `tip.json`, `ledger.json` and `utxo.cbor` as above under `relay/`
in the archive directory. Check the tip again after both exports. Reject
a different point even if its block number agrees.

Run the archive test with live mode enabled. Use a dedicated disposable
directory for the relay database. It may retain unverified network bytes.
Omit `YANO_MUSASHI_RELAY_DB` for a fresh temporary store. A populated store
resumes at its durable point. Once complete it allows a repeat without
contacting the relay.

```sh
YANO_MUSASHI_HISTORY=/absolute/path/to/capture \
YANO_MUSASHI_RELAY_DB=/absolute/path/to/scratch-db \
./gradlew -PuseMavenLocal=true \
  -PlocalCclVersion=0.8.0-pre9-dijkstra-guards-SNAPSHOT \
  -PlocalJulcVersion=0.1.0-pre22-dijkstra-ref-4380d2ff-SNAPSHOT \
  -PlocalYaciVersion=0.5.0-pre18-f0ddc7e-SNAPSHOT \
  -Dyano.musashi=true -Dyano.qualifyLeiosResponder=true \
  -Dyano.qualifyDijkstraWriter=true -Dyano.qualifyJulcDijkstra=true \
  :runtime:test --tests '*MusashiHistoryTest' --info
```

The test retains the genesis-derived nonce, voting stake, committee and
UTxOs after the first comparison. It uses the epoch 57 CLI protocol
parameters for transaction validation. After reopening the V16 store it
checks each header, body and certified companion in order. It runs the
Java engine with JuLC and compares the resulting fee total, transaction
count and live output count after every block against a second application
using recorded validity. At the end every surviving output, stake account
and pool registration must agree. The same CLI comparison runs at both
endpoints.

On 17 December the pinned range comprised 749 blocks with 492 announcements
and 249 certificates. It included one stake registration, one pool registration,
two stake delegations and one vote delegation. The Haskell fee pot rose from
428,247,185,847 to 1,501,818,819,131 lovelace. The deposit pot rose by
502,000,000 lovelace. Reserves and treasury were unchanged.

The Java engine checked 1,143,951 transactions, including 18,049 V3 script
executions with JuLC. At 59,752 the test matched all 149,836 UTxOs, 684
instant stake balances, 679 stake accounts, their pool and vote delegations,
148 pools, one DRep and the pots above. All 59,753 headers passed Praos and
18,090 certificates passed BLST verification across both portions.
A repeat with the complete relay store took 7m 49s including Gradle. That
time excludes fetching the blocks, Haskell sync and CLI export.

| W49a offline export at 59,752 | SHA-256 |
|---|---|
| `ledger.json` | `3996761082f1570c42e64c5eef46c56de1bc44675f268cd284fae9f3d420e0be` |
| `utxo.cbor` | `21629d4c1129eea32ed0f413a997ef4b501da1a0e1a23cc7422e33e4f199f915` |

This is a single-epoch test. The prefix through 59,003 uses recorded validity.
The transaction view includes accounts, vote delegations, DReps and active
and pending pool registrations. Committee, proposal and governance queries
fail closed in this fixture. The suffix uses V3 scripts with the
W49a price vector described above. Public activation still requires a
continuous checked follower, durable state recovery and independent peers.

### Checked history from genesis

Use the [epoch 57 relay extension](#epoch-57-relay-extension) command and
both environment variables. Add `-PjunitTaskTimeoutMinutes=375` and select
`--tests '*MusashiForkTest.checkedHistory'`. The default Gradle task limit
of 45 minutes stops this run before the method's six-hour timeout.
Supply the [Alonzo genesis](#fork-recovery-from-musashi-genesis) and the
two frozen reference exports. Keep the relay cache separate from the
temporary checked database. The latter starts empty on every run.
The shorter fork interruption test is
`--tests '*MusashiForkTest.replayThroughFork'`.

The archive driver verifies the chain and all seven Praos stages before
the persistent ledger applies each block. Its independent reconstruction
uses recorded validity for comparison. The persistent ledger requires
Conway agreement, ticks the fork at 9,727, and checks Dijkstra transactions
and certificates before committing their effects. It resolves parameters
and voting stake from its own stores. The two paths must agree with the
Haskell points at 59,003 and 59,752. Compare the complete UTxO and account
digests as in [fork recovery](#fork-recovery-from-musashi-genesis), as well
as treasury, reserves, deposits and current fees. At these points the
current fees are the CLI fee pot less the previous snapshot fees.

Count top-level engine results separately from nested bodies. Through
59,003 the archive contains 868,571 ordinary transactions and 15,435,756
endorsed transactions. Each valid batch contributes one verdict and its
children are applied within that verdict. The independent walk includes
29 additional child bodies. Block 18,049, transaction 914 also exercises
a chunked native script key hash in auxiliary data. Preserve the original
bytes for hashing and keep Conway's definite-length check.

The uninterrupted run on 17–18 December took **2h 59m 39s** including
Gradle, using the populated V16 relay cache. Both comparisons passed.
The time excludes network download and preparation of the Haskell exports.

| W49a point | Praos headers | BLST certificates | Top-level transactions | Bodies including children | UTxOs | Registered accounts |
|---|---|---|---|---|---|---|
| 59,003 | 59,004 | 17,841 | 16,304,327 | 16,304,356 | 149,952 | 678 |
| 59,752 | 59,753 | 18,090 | 17,448,278 | 17,448,307 | 149,836 | 679 |

The hashes and source exports are the [frozen tip](#frozen-musashi-tip-on-17-december-2026)
and [relay extension](#epoch-57-relay-extension) above. Both points matched
the Haskell treasury, reserves, deposits, fees, live outputs and registered
reward balances and pool delegations. The replay does not establish sustained
live following across independent peers. Public PV12 activation stays gated.

### Musashi epoch 60

Use the [checked history](#checked-history-from-genesis) run with one
additional variable, `YANO_MUSASHI_EPOCH60`. It points to the separate
W49a export for block **62,914**, slot **1,317,074**, hash
`90f76eee8015a32711446f3453fa277d90da96c7d2ecd65c75c315c4f370a889`.
Keep the earlier checkpoints. Supply `tip.json` and `ledger.json` at
this exact hash and use `utxo.cbor` from the same point for the independent
output digest. The V16 cache can already contain the range. The test
otherwise allows two hours to extend it, so include download time in
the Gradle and method time budgets or populate it first.

On 18 December the public V16 relay supplied blocks 59,753–60,933.
An independent fetch from a local W49a node at the frozen tip matched
all 1,181 ranking blocks and 408 companions byte for byte. The local
node supplied the rest through 62,914. This was a segmented run. The
persistent ledger resumed at 59,752 and 60,212. The independent walk
reconstructed Praos, committee and transaction state from genesis.
It derived the next three voting sets without intermediate CLI inputs.

The earlier 29 nested bodies grew to 32. The three additional children
occurred in blocks 61,936, 62,003 and 62,050. At the final point the
comparison covered 62,915 Praos headers, 19,293 BLST certificates,
19,977,326 top-level transactions and 19,977,358 bodies with children.

| Haskell field | Matched Yano value |
|---|---|
| Live outputs | 154,830 |
| Registered accounts with rewards and pool delegations | 788 |
| Treasury (lovelace) | 501,626,352,375,917 |
| Reserves (lovelace) | 14,509,218,417,098,893 |
| Deposits (lovelace) | 76,076,000,000 |
| Current fees (lovelace) | 943,783,440,894 |
| Live proposals | 0 |

The CLI fee pot was 1,554,767,611,648 with 610,984,170,754 carried
from the previous snapshot. This checkpoint covers validated replay.
Continuous multi-peer operation and production PV12 activation remain
separate release requirements.

### Pool relay handover

First populate `YANO_MUSASHI_RELAY_DB` and check it with the
[epoch 57 relay extension](#epoch-57-relay-extension). Close the cache
before reusing it. Run the same command with
`--tests '*MusashiSyncTest.followPoolRelays'`. The test starts a fresh
store at the cached 59,003 hash. Only the seed comes from that cache.
The comparison reads the cache again after network recovery.

The W49a `relay/ledger.json` pool registrations at
`stateBefore.esLState.delegationState.pstate.stakePools` include relay names
beyond the bootstrap snapshot. The test uses three explicit endpoints.
It does not dial arbitrary entries from the ledger. After each threshold
truncate a protocol 19 transaction response, drain the failed connection
and require intersection at the exact durable hash and slot.

| Peer | Start on 18 December 2026 | Interrupt at or after |
|---|---|---|
| `leios-node.play.dev.cardano.org:3001` | 59,003 | 59,100 |
| `musashi.nimuepool.io:2772` | 59,102 | 59,280 |
| `ncoding.li:3010` | 59,280 | 59,450 |
| `leios-node.play.dev.cardano.org:3001` | 59,450 | Finish at 59,752 |

The first trial exhausted the short test's four-minute peer budget at
59,398. With twelve minutes per peer, all three handovers completed.
The 749 ranking blocks and all 249 certified companions matched the
checked cache byte for byte. The long test took 885.6 seconds and the
short interruption regression took 30.1 seconds. Peer availability varies.
These are distinct advertised relay endpoints. Operator independence
and continuous ledger execution while following a moving tip remain open.

### Musashi reward parity

`MusashiRewardsTest` runs Yano's reward orchestrator on four W49a epoch
boundaries. For each row use the earlier state’s GO delegations, pool terms,
previous protocol parameters, preceding issuer counts, fee snapshot, treasury
and reserves. Independently compare every positive amount by role, pool and
credential with the completed Haskell reward update. Then apply the credits and
compare every account balance and both reserve and treasury totals against
the following epoch.

| Epochs | Payments | Zero entries omitted by Yano | Account balances | Fees consumed (lovelace) |
|---|---:|---:|---:|---:|
| 46 → 47 | 219 | 15 | 676 | 271,742,249,952 |
| 47 → 48 | 219 | 14 | 677 | 493,279,528,383 |
| 48 → 49 | 223 | 12 | 677 | 298,051,031,602 |
| 49 → 50 | 223 | 12 | 677 | 440,829,717,722 |

On a W49a reference node, save `cardano-cli dijkstra query ledger-state
--testnet-magic 164` as `eN/closing.json` during epochs 46–49 once
`possibleRewardUpdate.rs` is complete. Save the next state as
`e<N+1>/opening.json` before account changes. The capture used closing
queries around slots 14,455–15,326 within each epoch. The extractor validates
epoch numbers, GO stake and owner totals, and requires empty proposal lists.

```sh
python3 qa/tools/musashi_rewards.py ledger-state/src/test/resources/dijkstra/musashi-rewards.json.gz /path/to/reference
./gradlew :ledger-state:test --tests '*MusashiRewardsTest'
```

The uncompressed projection hashes to
`3cd8e42946e1aad8a2eeb83c70341c1b4b4ec58a45edca5f79943f1fa115c1b8`.
The four cases are independently seeded. They exercise a 1.5% margin floor
and no pledge cap. No proposals were active in these windows. Use the
[Imp epoch comparisons](../ledger-conformance/docs/dijkstra-imp.md) for
ratification and enactment evidence.

## Upgrade and recovery

Dijkstra proposal records store the metadata URL and hash at optional CBOR
key 11. Older rows remain readable with an absent anchor. Replaying from
before submission is required to recover omitted anchors. Conway proposal
writes and the DRep store format are unchanged.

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

### Direct Dijkstra genesis

The [Musashi W51 reset](https://github.com/input-output-hk/ouroboros-leios/releases/tag/rc-2026w51)
on 18 December 2026 starts in PV12. Run `./yano.sh start:musashi` in a
fresh distribution directory. The network magic is still 164. Keep any
W49a database and its configuration in a separate directory.

For a custom follower, configure the Shelley start at slot zero, Shelley
protocol major 12 and the Dijkstra genesis upgrade. The selected block zero
must be parentless, empty and uncertified in epoch zero. The follower stores
the first body with its era marker, then uses the usual genesis handlers to
seed ledger state. Subsequent blocks require the checked parent. A Conway
start still needs the PV11 to PV12 enactment.

`DirectDijkstraTest` replays the first two W51 BlockFetch responses captured
from the public relay, including restart at zero, rollback to origin and
negative PV11 and successor checks. The first point is slot 1,
`1327e5e9dbc9f23c5cff490b80761c2b1cdeed5b292f299e8c91a519ad99c748`.
The live genesis replay on 19 December reached block 4,574 at slot 94,308
after crossing the first endorsement at 2,178 and four epoch boundaries.
The W51 decoder follows [ledger #6326](https://github.com/IntersectMBO/cardano-ledger/pull/6326)
for native key hashes. The historical W49 profile still accepts the chunked
encoding in the archived chain.
