# Dijkstra wire references

[ADR-066 M0](../../../../../adr/066-dijkstra-and-linear-leios.md#m0--freeze-a-reproducible-target)
includes five offline decoding checks. Run from the repository root with the catalog dependencies available.

```sh
./gradlew :ledger-conformance:test --tests '*DijkstraReferenceBlockTest' verifyCardanoClientLibAlignment
```

The standard conformance task runs these checks without a node, Amaru checkout or network connection.
[The test](../../java/org/yanoproject/ledger/conformance/gate/DijkstraReferenceBlockTest.java)
pins SHA-256 over each binary input, including the decoded Conway envelope. Missing or changed bytes fail the test.
Keep old captures when adding a new protocol revision.

## Inputs and expected results

| Case | Origin and transformation | What to check |
|---|---|---|
| Conway | Reuse [conway2.block](../../../../../runtime/src/test/resources/wallet/eras/conway2.block) through the existing Gradle property. Decode the hex. | Block 1183499, parallel arrays, one transaction. |
| DijkstraNet, magic 6 | [Yaci vectors and attribution][dijkstra], from blinklabs-io/gouroboros v0.217.1 (Apache-2.0), cardano-node 11.2.0. Prefix decoded `dijkstranet-first-block.txt` with `82 08` to restore the era envelope. | Block 64739, ten header fields, unified empty body, no certificate flag. |
| Musashi, magic 164 | [Yaci w49 capture][w49] on 2026-12-10. Decode each same-named `.hex` into `.cbor` without re-encoding. | Block 31573, twelve header fields, flag false, one inline transaction. |
| Musashi W49a, 17 December archive | Original immutable block envelopes 9726 (slot 194381) and 9727 (slot 194421) at the epoch 9 fork. | Last Conway and first Dijkstra block. Both are empty. The runtime fork recovery test pins both header hashes. |
| Musashi, same capture | Blocks 31395 and 31396 and the two LeiosFetch V16 replies for EB `d0a14566…`. | The parent announces the EB. The child carries a certificate and zero inline transactions. Match all 236 ordered references and transaction IDs. |

For an independent check, take slices of the original CBOR. Use Blake2b-256 for the whole ten-field
header (including the signature), or for the twelve-field header body followed by the unwrapped KES
signature. The Conway body digest hashes the concatenated hashes of the four body segments.
Dijkstra hashes the encoded unified body directly. Check block hashes against the capture notes where available.

For the EB, hash the inner tag-24 payloads. Each map entry commits to the **whole transaction** and its
byte length. The transaction ID hashes only the first item, the body. The [release CDDL][cddl] and all
236 captured transactions put the validity boolean **last**, after auxiliary data or null. This corrects
the item order in the capture notes. The expected ID digest is SHA-256 of upstream `tx-ids-31396.txt`
(lowercase hexadecimal, one LF after every ID). These IDs were derived from the bytes independently
of Yaci's mapper. The capture has no db-sync verdicts.

## Local 11.2.0 ledger reference

`devnet-11.2.0` contains three unchanged envelopes from the immutable chunks produced by
[the historical testkit run](https://github.com/bloxbean/yano/blob/4bdc4eb50/testkit/README.md#conway-and-dijkstra-reference-producer-adr-066-m01).
The last Conway block at slot 59 links directly to the first Dijkstra block at 60.
Slot 68 contains the accepted spend. The intervening empty blocks are omitted.
The producer's `TraceAdoptedBlock` events supply the expected hashes. The CLI supplies
the transaction ID, UTxO changes, parameters and rejection verdict. The included genesis
checksums identify this capture, whose system start varies across runs.
Run `:testkit:dijkstraDevnetTest` for the live state and replay assertions.
The offline test checks decoding and the inputs, outputs and fee in the accepted block.

## Musashi release evidence

The [rc-2026w49 lock][lock] selects cardano-node `2d43d1c55d653dcdea665f638d24bc5a5349391a`.
Its [cabal.project][node] pins ledger `7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f`,
consensus `d6856cd1ef9bf303cd73798f5aff6032f555c5d6` and network `7732e7ec55aebe14248b4958fd58050a7d723d71`.
The [CDDL][cddl] specifies 192/96-byte BLS keys/proofs. The [Dijkstra genesis][config] has 369 V4
parameters. These are SHA-256 checksums of Git file contents, distinct from node genesis hashes.
The [local W49 release fixture](w49-release-genesis.json) preserves the bytes from [the release repository][config].
The release configuration alone cannot attest to a live relay's configuration. It caps EB transaction
bytes at 260,000, below the captured 307,036. Runtime tests separately check rejection at that limit
and the 369-element price vector through the era transition and JuLC batch estimator.

The [Musashi W49a fixture](musashi-w49a-genesis.json) preserves the
[published network file](https://book.play.dev.cardano.org/environments-pre/leios/dijkstra-genesis.json)
retrieved 2026-12-16. The [network configuration](https://book.play.dev.cardano.org/environments-pre/leios/config.json)
pins Blake2b-256 `62db904f6b629c4958faf8b322e25a273b2da0a176f351924437af7e9f141f23`.
The URL may change on a network reset. Preserve this capture and its startup check.

| Source | SHA-256 |
|---|---|
| Ledger `eras/dijkstra/impl/cddl/data/dijkstra.cddl` | `2d143bcb6763aa6d7512e9102df769ab3fc1f11549e553f568bab31741867c78` |
| `testnet/config/byron-genesis.json` | `abc6ba0be4d7e3bbd74c4388b222f963d4deb0614c324302d6189516d19754b8` |
| `testnet/config/shelley-genesis.json` | `c3fb5a489e3a45d82bfe68bc6991f34b8532000eae1b15e247be0c38319584b3` |
| `testnet/config/alonzo-genesis.json` | `5e5b1f0776c6d84bcd15bc7df4f9368884b7c433296657e54722175ce71f1318` |
| `testnet/config/conway-genesis.json` | `9a7bdb6f68c6672a8afa202e8cfc6fdf40b00de9cb9c27cbcec784cdc6deae0e` |
| `testnet/config/dijkstra-genesis.json` | `2418ce76a7262d60029cecf5bc7613b854dd1f52dec3968b88cf6c22797f2a89` |

## Historical Musashi committee evidence

An isolated, non-producing [W49a release](https://github.com/input-output-hk/ouroboros-leios/releases/tag/rc-2026w49a)
node synchronized from genesis on magic 164 using the [published network files](https://book.play.dev.cardano.org/adv-musashi.html).
The Linux ARM64 archive had SHA-256 `93348327d651cdb82b697cd5414593834fc593138a258e2d53792cf629a50d76`.
The node reported 11.3.0.164, revision `e03416909feecf583004640c7b914b40f780f95c`.
Keep the explicit `dijkstra` CLI prefix. In this distribution `latest query leios-committee`
selected Conway and failed with an era mismatch.

Query `tip`, `leios-committee`, `protocol-parameters`, `stake-snapshot --all-stake-pools`
and `ledger-state` with `cardano-cli dijkstra query`, `--testnet-magic 164` and the
local socket. Confirm the tip epoch before and after each capture. For epoch 14
the committee and parameter queries were bracketed by blocks 14,484 and 14,490.
The ledger dump’s `lastEpoch` was 14. The frozen set is
`stateBefore.esSnapshots.pstakeSet.snapShot.stakePoolsSnapShot`.
Today's pool state can already contain replacement keys. Preserve the registration
epoch and key from the frozen set.

* `musashi-w49/parameters-14.json` contains the original parameter response.
  The EB transaction cap increased from 260,000 in epoch 13 to 2,000,000 in epoch 14.
  The reference cap increased from 40,000 to 308,000. Recheck both at every target epoch.
* `committee-14.json` projects the 109 frozen pools to ID, integer stake, BLS key,
  registration epoch and proof. Sort by descending stake and ascending pool ID.
  Compare each key and exact stake fraction to both `pstakeSet.leiosCommittee`
  and the CLI’s `currentLeiosCommittee`. Match each 192-byte public key to its
  96-byte proof from pool registrations in the ranking block chunks or endorsed
  transaction payloads in the node's Leios database. Verify every proof with BLST.
  Keyless pools retain their weight. No private keys or node databases are fixtures.
* The two original ranking blocks are complete CBOR records from immutable
  chunk 281. Block 14,499 certifies 14,498. The 27 signers carry
  265,664,480,907,776 of 345,255,629,213,869 stake. The threshold is 3/4.
  The parent header hash is the signed message. The certificate test pins
  the four file hashes, rejects the wrong signing point and drops the largest
  signer to test quorum. This test does not apply the endorsed transactions.
* For epoch 30 the same node supplied the committee and parameter queries
  between blocks 31,079 and 31,083. The ledger dump between 31,100 and 31,106
  reports epoch 30. The parameter response is byte-identical to
  `parameters-14.json`. The original 260,000-byte genesis setting would
  reject the 307,036 bytes certified by 31,396. The enacted 2,000,000-byte
  limit admits the payload.
* `committee-30.json` uses the same projection and proof checks for all 142
  seats. The 94 signers carry 145,065,152,154,743 of 193,167,103,252,285
  stake. Verify the certificate against the announcing header at 31,395.
  Using the earlier committee must fail even though the limits are identical.

### Reproduce the live range digest

The same W49a node reopened its database, replayed the ledger and stopped
at 31,441 (slot 656087, hash `60aa9a7f897b1f4da65c01b8a7a817d078bdbfe008f2571f9f8ac1a4f7d19bd7`).
Follow its previous hashes back to 31,394. For W49 check each header hash as
BLAKE2b-256 of the original body CBOR concatenated with the KES signature
bytes. The 31,395 and 31,396 ranking blocks match the checked-in CBOR.

For each ranking block 31,394 through 31,432 in ascending order, feed the
following bytes to a single SHA-256 digest.

1. If the block certifies its parent, locate the complete `ebs` row in
   `leios.vol.db` or `leios.imm.db` by parent slot and announced hash.
   Require all entries of `txWritten` to be set. Check the byte length and
   BLAKE2b-256 hash of `body` against the announcement. Feed the binary
   SHA-256 of `body` followed by the binary SHA-256 of `txs`. The latter
   contains the concatenated full transactions in reference order.
2. Feed the raw 32-byte ranking block hash.

The expected SHA-256 is `df34fcf8f552a64ce80c82658be9ab4819db8a98cd9e8b77ca91b88eb9214306`.
The range has 39 ranking blocks, 17 certificates and 10,485 endorsed
transactions. The Yano test uses selected headers and the protocol 19
response payloads from RocksDB. It does not import the reference database.
This comparison covers chain identity and ordered data, leaving ledger
state comparison to a separate test.

### Reproduce the historical UTxO comparison

Reopen the reference database without network access. The W49a node
finished its queued blocks after replay. Check both tips before and after
the queries. They must be stable and match the following points.

| CLI point | Block | Slot | Header hash | UTxOs | Fee pot (lovelace) |
|---|---:|---:|---|---:|---:|
| Immutable | 31,368 | 654650 | `3f1ba65e8c03faa17fb45822f88536d024215e700c22830346e2f596bbaea229` | 208,075 | 493,434,818,246 |
| Volatile | 31,476 | 656761 | `9e02bd20884e0c1b887f4ae6fff55a90a0d095f53f951e80896795064bb135f4` | 208,895 | 528,377,081,692 |

Use the local socket and a fresh output directory. The comparison tool uses
Python with `cbor2` 5.8.0. It checks the SHA-256 of both CLI exports, verifies
that shared outpoints are unchanged and writes only the consumed entries.

```sh
for point in immutable volatile; do
  cardano-cli dijkstra query tip --testnet-magic 164 --"$point"-tip
  cardano-cli dijkstra query utxo --testnet-magic 164 --"$point"-tip \
    --whole-utxo --output-cbor-bin > "$point-utxo.cbor"
  cardano-cli dijkstra query ledger-state --testnet-magic 164 --"$point"-tip > "$point-ledger.json"
  cardano-cli dijkstra query tip --testnet-magic 164 --"$point"-tip
done
python3 "$YANO/qa/tools/musashi_utxo.py" immutable-utxo.cbor volatile-utxo.cbor spent-31368.cbor.gz
```

Read `stateBefore.esLState.utxoState.fees` from both ledger exports.
The difference is 34,942,263,446 lovelace. There was no epoch crossing.
The uncompressed CBOR map in `musashi-w49/spent-31368.cbor.gz` hashes to
`368fe956eed6a2bbdbf42b353d41ae86637e18e67b151b598b8da4e37ce1a5df`.

The replay starts with the 21,812 spent outputs. It omits 186,263 unchanged
outputs and checks that no spending input was unresolved. For both the seed
and the 22,632 surviving additions, compare the SHA-256 of lines sorted
by transaction hash bytes then numeric index. Each ASCII line contains
`txid#index addressBytes lovelace`, then assets in byte order as
`policy.name=quantity`, then `i=inlineDatumCBOR` when present. Use lowercase
hex, space separators and a final LF. Neither side has reference scripts
or datum hashes. The two digest constants in `MusashiUtxoReplay` are
independent of Yano's storage encoding. The test compares the fee sum
and UTxO difference, reopens RocksDB, checks the durable tip, rewinds
the UTxO store to 31,368 and repeats.

### Reproduce the independent ledger inputs

Use the same two CLI snapshots. In a directory named `payload` under the
snapshot directory, export each of the 49 complete certified EBs announced
at slots 654650 through 656709. From the reference node's `leios.*.db`
`ebs` table, use `<ebSlot>-<lowercase hex ebHashBytes>` as the file stem.
Write the original `body` bytes to `.ref` and the concatenated `txs` bytes to
`.txs`. Use the certified branch only. Do not decode and re-encode transactions.
Run the following in the snapshot directory with an empty output directory.

```sh
mkdir replay
python3 "$YANO/qa/tools/musashi_utxo.py" immutable-utxo.cbor volatile-utxo.cbor \
  replay/spent-31368.cbor.gz --reference .
```

The script checks both ledger JSON hashes and the EB and transaction hashes.
Those EBs identify all additional inputs and accounts necessary for this
range, including the inline transactions. The test fails on any unresolved
input. The additional map in `read-31368.cbor` contains eleven unchanged
outpoints, eight with Plutus V3 reference scripts. The accompanying account
map records seven script credentials, each with a deposit of 2,000,000
lovelace, zero balance and no delegation. All accounts are identical across
the snapshots. The SHA-256 of the file is
`8554d42b114472f807388ea6b7eb80db4340d805007689afabb8e57ff4b743a3`.

The sample `tx-32189ae4.cbor` comes from the first EB at slot 654650.
The EB commits to the entire transaction. Its ledger body ID starts with
`724522b2`. All its inputs are present at the immutable point. The test
pins both hashes and the original bytes.

Compare the change in `blocksCurrent` using one ASCII line per changed
pool, sorted by pool ID, with lowercase hex ID, one space, decimal count
and LF. The sum is 108 and SHA-256 is
`585ce0cdb4ac470079339f9be388ce143c69b5bbab16df01d36a0e10a21d00a8`.
Only `keyHash-a82c54a071d3b583ef5b14bc4601a50f0626aded2a96d96b9e2453e9`
changes under `stateBefore.esLState.utxoState.stake.credentials`, by
−12,874,894,161 lovelace.

### Reproduce W49a script costs

Use the W49a release's `cardano-cli` on PATH with `CARDANO_NODE_SOCKET_PATH`
pointing at the same isolated database. Install Python `cbor2`. Run from a
fresh output directory. The script checks the immutable tip on both sides
of the queries. The subsequent cost calculations run offline.

```sh
mkdir costs
cd costs
python3 "$YANO/qa/tools/musashi_costs.py"
```

The input data consist of the immutable era history, 22 resolved spending,
collateral and reference inputs, the Musashi system start and the captured
epoch 30 protocol parameters. The historical CBOR array changes from four
items to three for CLI submission. Only the array head and the trailing
validity flag change. The original body ID remains `724522b2…`.

The CLI's `dijkstra transaction calculate-plutus-script-cost offline` command
reports script hashes and execution units without the redeemer indices.
Compare all 17 triples with multiplicity. This transaction includes eleven
spending and six withdrawal purposes. The four additional minting vectors
reuse its key-locked collateral output as a normal input. They use the
constant programs from `JulcBatchPhaseTest` with declared budgets of
14,000,000 memory and 10,000,000,000 CPU steps. They lack signatures and
balance and exercise only phase two. The CLI reports 800 memory and
112,100 steps for V1 and V2, then 500 memory and 64,100 steps for V3 and V4.
These results establish neither argument-byte equality nor nested execution
parity. The SHA-256 of `costs-31368.json` is
`ae0989410e9dde4d5d0f544e5993872352fdd0b34b094c7c052ead742e90d2a7`.

## Development dependencies observed on 2026-12-15

The app runtime and conformance test runtime resolved identical JARs for the entries below. The first
three match the timestamped builds in the BloxBean snapshot repository for Yaci
`0.5.0-pre18-c6c1f43-SNAPSHOT` and CCL `0.8.0-pre9-SNAPSHOT`. These observations record the tested
builds. Snapshots can move. Recheck both classpaths and rerun conformance when they change.

| Artifact | Build | JAR SHA-256 |
|---|---|---|
| yaci-core | 0.5.0-pre18-c6c1f43-20261214.052551-1 | `a69ff00235d80db2e2e4ba745a74de5f8f90f19ffdd54421535cfdbf1f694d56` |
| cardano-client-ledger-cbor | 0.8.0-pre9-20261213.140520-1 | `e95c4d38934e5fad3d3959bdc7e5bb1b736840054ac0418cd389f19093a424d8` |
| cardano-client-transaction-spec | 0.8.0-pre9-20261213.140520-1 | `ee815852520d95c1b487339784a237eb62b1c3dd94c86bbaa0bbd317abc86e12` |
| julc-vm-java | 0.1.0-pre22 | `1770c0176e9a61ac320ce5bd4950e4470b6368b8f2bfdb3c06ae416b42cccdd2` |
| scalus_3 | 1.1.1 | `64de87af14f7da70afe8fdbad3e07d356bcd243b35736ea508ec8472d0bd3ff3` |
| scalus-cardano-ledger_3 | 1.1.1 | `da9f4560b3f0a6a8b90252383f14a32566fabe6d9361d9455551d7eaec2a17e6` |

## Remaining M0 evidence

- **0.1** Recheck the final candidate and enacted PV12 against the forced fork and the separate w49 network.
- **0.2** Repeat dependency checks after snapshot changes and when #274 removes the consumer override.
- **0.3** Extend the ordinary spend and replay reference to nested transactions, scripts and certified
  ledger effects as those capabilities land. The w49 parent serves only as an announcement and chain link.
  Its own certified EB is absent from the fixture. Full ledger parity remains open.

[dijkstra]: https://github.com/bloxbean/yaci/tree/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042/core/src/test/resources/block/dijkstra
[w49]: https://github.com/bloxbean/yaci/tree/c6c1f43eb36803fb0ba80f7cb67aa741d21ac042/core/src/test/resources/leios/w49
[lock]: https://github.com/input-output-hk/ouroboros-leios/blob/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/flake.lock
[node]: https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cabal.project
[cddl]: https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/eras/dijkstra/impl/cddl/data/dijkstra.cddl
[config]: https://github.com/input-output-hk/ouroboros-leios/tree/f29ddfb0e04ee76d80a2b95898e36c2fc410f35f/testnet/config
