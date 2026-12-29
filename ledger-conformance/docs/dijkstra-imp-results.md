# W49 Dijkstra replay

Pinned ledger `7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f`, seed 490012. See [scope and regeneration](dijkstra-imp.md).
Counts include setup. Applied and rejected count LEDGER matches. Epoch counts independent
projections. Boundaries include engine, wire and ledger-version differences. Formal differences are
upstream results and can overlap any column. Implementation suites have no formal hook.

| Suite | Examples | Applied | Rejected | Epoch | Boundaries | Differences | Formal differences |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Imp/CERT | 2 | 17 | 2 | 2 | 0 | 0 | 0 |
| Imp/ConwayCERTS | 1 | 9 | 0 | 8 | 2 | 0 | 0 |
| Imp/ENTITIES | 28 | 219 | 41 | 0 | 5 | 0 | 0 |
| Imp/ShelleyDELEG | 11 | 41 | 4 | 3 | 0 | 0 | 0 |
| Imp/ConwayDELEG | 21 | 133 | 6 | 61 | 15 | 0 | 2 |
| Imp/SUBDELEG | 9 | 24 | 9 | 32 | 0 | 0 | 0 |
| Imp/ConwayENACT | 16 | 329 | 0 | 58 | 0 | 0 | 0 |
| Imp/ShelleyEPOCH | 4 | 6 | 0 | 4 | 0 | 0 | 0 |
| Imp/ConwayEPOCH | 12 | 123 | 0 | 67 | 0 | 0 | 0 |
| Imp/ConwayGOV | 58 | 466 | 37 | 79 | 0 | 0 | 0 |
| Imp/ConwayGOVCERT | 20 | 80 | 18 | 7 | 0 | 0 | 0 |
| Imp/SUBGOVCERT | 12 | 53 | 15 | 2 | 0 | 0 | 0 |
| Imp/ShelleyLEDGER | 1 | 2 | 0 | 0 | 0 | 0 | 0 |
| Imp/ConwayLEDGER | 7 | 373 | 1 | 36 | 0 | 0 | 1 |
| Imp/ConwayLEDGERS | 2 | 3546 | 0 | 0 | 0 | 0 | 0 |
| Imp/LEDGER | 14 | 26 | 10 | 0 | 0 | 0 | 0 |
| Imp/SUBLEDGER | 5 | 12 | 3 | 0 | 0 | 0 | 0 |
| Imp/ConwayMEMPOOL | 2 | 9 | 1 | 0 | 0 | 0 | 0 |
| Imp/MEMPOOL | 9 | 20 | 0 | 0 | 0 | 0 | 0 |
| Imp/ShelleyPOOL | 26 | 137 | 12 | 23 | 0 | 0 | 11 |
| Imp/POOL | 87 | 674 | 57 | 96 | 0 | 0 | 29 |
| Imp/SUBPOOL | 21 | 163 | 25 | 7 | 0 | 0 | 5 |
| Imp/ConwayRATIFY | 57 | 991 | 0 | 320 | 0 | 0 | 0 |
| Imp/ConwaySNAP | 1 | 5 | 0 | 2 | 0 | 0 | 0 |
| Imp/SUBGOV | 47 | 184 | 29 | 3 | 0 | 0 | 0 |
| Imp/ShelleyUTXO | 4 | 1 | 4 | 0 | 0 | 0 | 0 |
| Imp/AllegraUTXO | 2 | 19 | 20 | 0 | 0 | 0 | 0 |
| Imp/MaryUTXO | 2 | 2 | 1 | 0 | 0 | 0 | 2 |
| Imp/AlonzoUTXO | 25 | 46 | 25 | 0 | 0 | 0 | 8 |
| Imp/BabbageUTXO | 1 | 0 | 1 | 0 | 0 | 0 | 1 |
| Imp/ConwayUTXO | 7 | 23 | 1 | 1 | 0 | 0 | 0 |
| Imp/UTXO | 36 | 353 | 11 | 0 | 0 | 0 | 7 |
| Imp/SUBUTXO | 30 | 48 | 24 | 0 | 0 | 0 | 0 |
| Imp/ShelleyUTXOW | 9 | 5 | 7 | 0 | 1 | 0 | 0 |
| Imp/AlonzoUTXOW | 72 | 132 | 33 | 0 | 0 | 0 | 12 |
| Imp/BabbageUTXOW | 41 | 89 | 19 | 0 | 0 | 0 | 9 |
| Imp/ConwayUTXOW | 13 | 21 | 9 | 0 | 0 | 0 | 4 |
| Imp/UTXOW | 49 | 129 | 21 | 0 | 0 | 0 | 5 |
| Imp/SUBUTXOW | 66 | 123 | 63 | 0 | 0 | 0 | 10 |
| Imp/AlonzoUTXOS | 74 | 180 | 8 | 16 | 0 | 0 | 4 |
| Imp/BabbageUTXOS | 8 | 20 | 5 | 0 | 0 | 0 | 1 |
| Imp/ConwayUTXOS | 58 | 321 | 31 | 32 | 0 | 0 | 1 |
| Implementation/BBODY | 11 | 68 | 0 | 6 | 0 | 0 | 0 |
| Implementation/EB | 15 | 263 | 0 | 0 | 0 | 0 | 0 |
| Implementation/EPOCH | 14 | 96 | 0 | 36 | 0 | 0 | 0 |
| Implementation/LEDGERS | 7 | 47 | 0 | 0 | 0 | 0 | 0 |
| Implementation/LEIOSCERT | 7 | 124 | 0 | 15 | 0 | 0 | 0 |
| Implementation/SNAP | 10 | 91 | 0 | 30 | 0 | 0 | 0 |
| Implementation/UTXOS | 4 | 12 | 0 | 0 | 0 | 0 | 0 |
| Implementation/POOL | 2 | 4 | 0 | 0 | 0 | 0 | 0 |
| Total | 1040 | 9859 | 553 | 946 | 23 | 0 | 112 |

The step trace is in `ledger-conformance/build/conformance/dijkstra-imp.tsv`.

## Examples with no captured LEDGER or NEWEPOCH transition

- Imp-ShelleyEPOCH/4 · EPOCH / Genesis staking seeds the mark, set and go snapshots
- Imp-ConwayGOVCERT/18 · GOVCERT / Potential future committee members / at protocol version 10, the vote is counted once the committee update is enacted
- Imp-ConwayGOVCERT/19 · GOVCERT / Potential future committee members / at protocol version 10, the vote is discarded when the committee update is rejected
- Imp-ConwayMEMPOOL/1 · MEMPOOL / Duplicate transactions
- Imp-MEMPOOL/3 · AllInputsAreSpent / a transaction with no inputs
- Imp-ConwayRATIFY/20 · RATIFY / Voting / SPO default votes / During bootstrap phase / Default vote is Abstain in general
- Imp-ConwayRATIFY/21 · RATIFY / Voting / SPO default votes / During bootstrap phase / HardForkInitiation - default vote is No
- Imp-AlonzoUTXOW/35 · UTXOW / Invalid transactions / PlutusV1 / PPViewHashesDontMatch / Mismatched
- Imp-AlonzoUTXOW/36 · UTXOW / Invalid transactions / PlutusV1 / PPViewHashesDontMatch / Missing
- Imp-AlonzoUTXOW/47 · UTXOW / Invalid transactions / PlutusV2 / PPViewHashesDontMatch / Mismatched
- Imp-AlonzoUTXOW/48 · UTXOW / Invalid transactions / PlutusV2 / PPViewHashesDontMatch / Missing
- Imp-AlonzoUTXOW/57 · UTXOW / Invalid transactions / PlutusV3 / PPViewHashesDontMatch / Mismatched
- Imp-AlonzoUTXOW/58 · UTXOW / Invalid transactions / PlutusV3 / PPViewHashesDontMatch / Missing
- Imp-AlonzoUTXOW/67 · UTXOW / Invalid transactions / PlutusV4 / PPViewHashesDontMatch / Mismatched
- Imp-AlonzoUTXOW/68 · UTXOW / Invalid transactions / PlutusV4 / PPViewHashesDontMatch / Missing
- Imp-ConwayUTXOW/1 · UTXOW / PlutusV1 / Fails with PPViewHashesDontMatch before PV 11
- Imp-ConwayUTXOW/4 · UTXOW / PlutusV2 / Fails with PPViewHashesDontMatch before PV 11
- Imp-ConwayUTXOW/7 · UTXOW / PlutusV3 / Fails with PPViewHashesDontMatch before PV 11
- Imp-ConwayUTXOW/10 · UTXOW / PlutusV4 / Fails with PPViewHashesDontMatch before PV 11
- Imp-AlonzoUTXOS/1 · UTXOS / transaction validity interval has closed upper bound when protocol version < 9 and open otherwise
- Imp-AlonzoUTXOS/15 · UTXOS / PlutusV1 / Scripts with bootstrap addresses pass
- Imp-AlonzoUTXOS/33 · UTXOS / PlutusV2 / Scripts with bootstrap addresses pass
- Imp-AlonzoUTXOS/51 · UTXOS / PlutusV3 / Scripts with bootstrap addresses pass
- Imp-AlonzoUTXOS/69 · UTXOS / PlutusV4 / Scripts with bootstrap addresses pass
- Implementation-BBODY/3 · EB announcement / Records the announcement made in the block header
- Implementation-BBODY/4 · EB announcement / Replaces it with a newer announcement
- Implementation-BBODY/5 · EB announcement / Clears it when a later block announces nothing
- Implementation-BBODY/9 · LeiosCertWithoutEbAnnouncement
- Implementation-SNAP/1 · maxKeyAgeEpochs is 21 epochs for mainnet parameters
- Implementation-SNAP/3 · Genesis staking seats the Leios committee in the set snapshot
