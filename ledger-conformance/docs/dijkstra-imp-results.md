# W49 Dijkstra Imp replay

Ledger revision `7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f` with seed 490012. The 101 examples include 273 transitions, counting setup.

| Applied with projected state | Rejected with matching constructor | Ordered multiple failures | Unsupported | Differences | Formal discrepancies |
| --- | --- | --- | --- | --- | --- |
| 183 | 58 | 32 | 0 | 0 | 10 |

The comparison uses Haskell results. It checks the blueprint state projection, fees and donations on success.
Failures are compared by rule and constructor in order, including the script collection reason.
Unsupported transitions do not count as matches. Full payloads remain available for review.
The formal hook observed 10 discrepancies in the 22 steps where upstream enabled
an expected exception. A joint rejection in that hook does not compare failure details.

| Example | Step | Rule | Haskell | Yano | Comparison | Formal check |
| --- | --- | --- | --- | --- | --- | --- |
| SUBLEDGER / SubTreasuryValueMismatch / a sub-transaction declares a treasury value other than the actual one | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / SubTreasuryValueMismatch / a sub-transaction declares a treasury value other than the actual one | 2 | LEDGER | SUBLEDGER.SubTreasuryValueMismatch | SUBLEDGER.SubTreasuryValueMismatch | constructor | both rejected |
| SUBLEDGER / SubTreasuryValueMismatch / every sub-transaction is checked against the same treasury value | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / SubTreasuryValueMismatch / every sub-transaction is checked against the same treasury value | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / SubTreasuryValueMismatch / every sub-transaction is checked against the same treasury value | 3 | LEDGER | SUBLEDGER.SubTreasuryValueMismatch, SUBLEDGER.SubTreasuryValueMismatch | SUBLEDGER.SubTreasuryValueMismatch, SUBLEDGER.SubTreasuryValueMismatch | ordered constructors | both rejected |
| SUBLEDGER / Accepted at the boundary / a sub-transaction declares the actual treasury value | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / Accepted at the boundary / a sub-transaction declares the actual treasury value | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / Accepted at the boundary / a treasury donation in an earlier sub-transaction does not change the value checked | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / Accepted at the boundary / a treasury donation in an earlier sub-transaction does not change the value checked | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / Accepted at the boundary / a treasury donation in an earlier sub-transaction does not change the value checked | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / A phase-2 invalid top level transaction / is rejected when a sub-transaction declares a treasury value other than the actual one | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / A phase-2 invalid top level transaction / is rejected when a sub-transaction declares a treasury value other than the actual one | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / A phase-2 invalid top level transaction / is rejected when a sub-transaction declares a treasury value other than the actual one | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / A phase-2 invalid top level transaction / is rejected when a sub-transaction declares a treasury value other than the actual one | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBLEDGER / A phase-2 invalid top level transaction / is rejected when a sub-transaction declares a treasury value other than the actual one | 5 | LEDGER | SUBLEDGER.SubTreasuryValueMismatch | SUBLEDGER.SubTreasuryValueMismatch | constructor | both rejected |
| SUBUTXO / SubOutsideValidityIntervalUTxO / the validity interval starts after the current slot | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutsideValidityIntervalUTxO / the validity interval starts after the current slot | 2 | LEDGER | SUBUTXO.SubOutsideValidityIntervalUTxO | SUBUTXO.SubOutsideValidityIntervalUTxO | constructor | both rejected |
| SUBUTXO / SubOutsideValidityIntervalUTxO / the validity interval ends at the current slot | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutsideValidityIntervalUTxO / the validity interval ends at the current slot | 2 | LEDGER | SUBUTXO.SubOutsideValidityIntervalUTxO | SUBUTXO.SubOutsideValidityIntervalUTxO | constructor | both rejected |
| SUBUTXO / SubOutputTooBigUTxO / an output holding a minted asset, once only ada-only values fit | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutputTooBigUTxO / an output holding a minted asset, once only ada-only values fit | 2 | LEDGER | SUBUTXO.SubOutputTooBigUTxO | SUBUTXO.SubOutputTooBigUTxO | constructor | both rejected |
| SUBUTXO / SubOutputTooBigUTxO / several such outputs, reported in the reverse of their order in the body | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutputTooBigUTxO / several such outputs, reported in the reverse of their order in the body | 2 | LEDGER | SUBUTXO.SubOutputTooBigUTxO | SUBUTXO.SubOutputTooBigUTxO | constructor | both rejected |
| SUBUTXO / SubInputSetEmptyUTxO / a sub-transaction with no inputs | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubInputSetEmptyUTxO / a sub-transaction with no inputs | 2 | LEDGER | SUBUTXO.SubInputSetEmptyUTxO | SUBUTXO.SubInputSetEmptyUTxO | constructor | both rejected |
| SUBUTXO / SubBadInputsUTxO / a reference input in no UTxO fails only the check against the original UTxO | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubBadInputsUTxO / a reference input in no UTxO fails only the check against the original UTxO | 2 | LEDGER | UTXO.BadInputsUTxO | UTXO.BadInputsUTxO | constructor | both rejected |
| SUBUTXO / SubBadInputsUTxO / an input spent by an earlier sub-transaction fails only the check against the threaded UTxO | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubBadInputsUTxO / an input spent by an earlier sub-transaction fails only the check against the threaded UTxO | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubBadInputsUTxO / an input spent by an earlier sub-transaction fails only the check against the threaded UTxO | 3 | LEDGER | SUBUTXO.SubBadInputsUTxO | SUBUTXO.SubBadInputsUTxO | constructor | both rejected |
| SUBUTXO / SubBadInputsUTxO / an input in no UTxO fails both checks | 1 | LEDGER | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | ordered constructors | both rejected |
| SUBUTXO / SubBadInputsUTxO / the original UTxO check reports both bad inputs, the threaded check only the bad spend input | 1 | LEDGER | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | ordered constructors | both rejected |
| SUBUTXO / Inputs produced or spent within the batch / spending an output from an earlier sub-tx fails | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / spending an output from an earlier sub-tx fails | 2 | LEDGER | UTXO.BadInputsUTxO | UTXO.BadInputsUTxO | constructor | both rejected |
| SUBUTXO / Inputs produced or spent within the batch / referencing an output from an earlier sub-tx fails | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / referencing an output from an earlier sub-tx fails | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / referencing an output from an earlier sub-tx fails | 3 | LEDGER | UTXO.BadInputsUTxO | UTXO.BadInputsUTxO | constructor | both rejected |
| SUBUTXO / Inputs produced or spent within the batch / same input in different sub-transactions | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / same input in different sub-transactions | 2 | LEDGER | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | ordered constructors | both rejected |
| SUBUTXO / Inputs produced or spent within the batch / referencing an out that another sub-tx spends is accepted | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / referencing an out that another sub-tx spends is accepted | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Inputs produced or spent within the batch / referencing an out that another sub-tx spends is accepted | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutputBootAddrAttrsTooBig / an output to a bootstrap address whose attributes exceed the limit | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutputBootAddrAttrsTooBig / an output to a bootstrap address whose attributes exceed the limit | 2 | LEDGER | SUBUTXO.SubOutputBootAddrAttrsTooBig | SUBUTXO.SubOutputBootAddrAttrsTooBig | constructor | both rejected |
| SUBUTXO / SubOutputBootAddrAttrsTooBig / several such outputs, reported in their order in the body | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubOutputBootAddrAttrsTooBig / several such outputs, reported in their order in the body | 2 | LEDGER | SUBUTXO.SubOutputBootAddrAttrsTooBig | SUBUTXO.SubOutputBootAddrAttrsTooBig | constructor | both rejected |
| SUBUTXO / SubBabbageOutputTooSmallUTxO / an output that holds less than the minimum coin | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubBabbageOutputTooSmallUTxO / an output that holds less than the minimum coin | 2 | LEDGER | SUBUTXO.SubBabbageOutputTooSmallUTxO | SUBUTXO.SubBabbageOutputTooSmallUTxO | constructor | both rejected |
| SUBUTXO / SubBabbageOutputTooSmallUTxO / several such outputs, reported in their order in the body | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubBabbageOutputTooSmallUTxO / several such outputs, reported in their order in the body | 2 | LEDGER | SUBUTXO.SubBabbageOutputTooSmallUTxO | SUBUTXO.SubBabbageOutputTooSmallUTxO | constructor | both rejected |
| SUBUTXO / SubWrongNetwork / an output to a mainnet address | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubWrongNetwork / an output to a mainnet address | 2 | LEDGER | SUBUTXO.SubWrongNetwork | SUBUTXO.SubWrongNetwork | constructor | both rejected |
| SUBUTXO / SubWrongNetwork / several outputs to mainnet addresses | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubWrongNetwork / several outputs to mainnet addresses | 2 | LEDGER | SUBUTXO.SubWrongNetwork | SUBUTXO.SubWrongNetwork | constructor | both rejected |
| SUBUTXO / SubWrongNetworkInTxBody / a sub-transaction body with a mainnet network id | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / SubWrongNetworkInTxBody / a sub-transaction body with a mainnet network id | 2 | LEDGER | SUBUTXO.SubWrongNetworkInTxBody | SUBUTXO.SubWrongNetworkInTxBody | constructor | both rejected |
| SUBUTXO / a sub-transaction larger than maxTxSize is rejected only by the top level rule | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / a sub-transaction larger than maxTxSize is rejected only by the top level rule | 2 | LEDGER | UTXO.MaxTxSizeUTxO | UTXO.MaxTxSizeUTxO | constructor | both rejected |
| SUBUTXO / one input listed as both a spend and a reference input is accepted, and consumed | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / one input listed as both a spend and a reference input is accepted, and consumed | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Composite tests / seven failures of one sub-transaction, in the order the rule checks them | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Composite tests / seven failures of one sub-transaction, in the order the rule checks them | 2 | LEDGER | SUBUTXO.SubOutsideValidityIntervalUTxO, SUBUTXO.SubOutputTooBigUTxO, SUBUTXO.SubOutputBootAddrAttrsTooBig, SUBUTXO.SubBabbageOutputTooSmallUTxO, SUBUTXO.SubWrongNetwork, SUBUTXO.SubWrongNetworkInTxBody, UTXO.BadInputsUTxO | SUBUTXO.SubOutsideValidityIntervalUTxO, SUBUTXO.SubOutputTooBigUTxO, SUBUTXO.SubOutputBootAddrAttrsTooBig, SUBUTXO.SubBabbageOutputTooSmallUTxO, SUBUTXO.SubWrongNetwork, SUBUTXO.SubWrongNetworkInTxBody, UTXO.BadInputsUTxO | ordered constructors | both rejected |
| SUBUTXO / Composite tests / failures of several sub-transactions, in sub-transaction order | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Composite tests / failures of several sub-transactions, in sub-transaction order | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Composite tests / failures of several sub-transactions, in sub-transaction order | 3 | LEDGER | SUBUTXO.SubWrongNetworkInTxBody, SUBUTXO.SubOutsideValidityIntervalUTxO | SUBUTXO.SubWrongNetworkInTxBody, SUBUTXO.SubOutsideValidityIntervalUTxO | ordered constructors | both rejected |
| SUBUTXO / Accepted at the boundary / a validity interval that starts at the current slot and ends at the next one | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Accepted at the boundary / a validity interval that starts at the current slot and ends at the next one | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Accepted at the boundary / an output that holds exactly the minimum coin | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Accepted at the boundary / an output that holds exactly the minimum coin | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Accepted at the boundary / an output to a bootstrap address whose payload is the largest allowed size | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / Accepted at the boundary / an output to a bootstrap address whose payload is the largest allowed size | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / still rejects a sub-transaction with the wrong network id in its body | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / still rejects a sub-transaction with the wrong network id in its body | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / still rejects a sub-transaction with the wrong network id in its body | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / still rejects a sub-transaction with the wrong network id in its body | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / still rejects a sub-transaction with the wrong network id in its body | 5 | LEDGER | SUBUTXO.SubWrongNetworkInTxBody | SUBUTXO.SubWrongNetworkInTxBody | constructor | both rejected |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 5 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / does not check the threaded UTxO, so two sub-transactions may name one input | 6 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / spending an output from an earlier sub-tx fails twice | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / spending an output from an earlier sub-tx fails twice | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / spending an output from an earlier sub-tx fails twice | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / spending an output from an earlier sub-tx fails twice | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXO / A phase-2 invalid top level transaction / spending an output from an earlier sub-tx fails twice | 5 | LEDGER | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | SUBUTXO.SubBadInputsUTxO, UTXO.BadInputsUTxO | ordered constructors | both rejected |
| SUBUTXOW / SubInvalidWitnessesUTXOW | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubInvalidWitnessesUTXOW | 2 | LEDGER | SUBUTXOW.SubInvalidWitnessesUTXOW | SUBUTXOW.SubInvalidWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / spending a key hash locked input | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / spending a key hash locked input | 2 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / unregistering a staking credential | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / unregistering a staking credential | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / unregistering a staking credential | 3 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / withdrawing from an account | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / withdrawing from an account | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / withdrawing from an account | 3 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / requiring a key hash guard | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / requiring a key hash guard | 2 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 5 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 6 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a DRep | 7 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a committee member | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a committee member | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a committee member | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a committee member | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a committee member | 5 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 5 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / voting as a stake pool | 6 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / spending a bootstrap address input | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / spending a bootstrap address input | 2 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / registering a stake pool with an owner | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / registering a stake pool with an owner | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingVKeyWitnessesUTXOW / registering a stake pool with an owner | 3 | LEDGER | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | SUBUTXOW.SubMissingVKeyWitnessesUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / spending | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / spending | 2 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / certifying | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / certifying | 2 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / guarding | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / guarding | 2 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / withdrawing | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / withdrawing | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / withdrawing | 3 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / voting | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / voting | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / voting | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / voting | 4 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / voting | 5 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / minting | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptWitnessNotValidatingUTXOW / minting | 2 | LEDGER | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | SUBUTXOW.SubScriptWitnessNotValidatingUTXOW | constructor | both rejected |
| SUBUTXOW / SubMissingTxMetadata | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingTxMetadata | 2 | LEDGER | SUBUTXOW.SubMissingTxMetadata | SUBUTXOW.SubMissingTxMetadata | constructor | both rejected |
| SUBUTXOW / SubConflictingMetadataHash | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubConflictingMetadataHash | 2 | LEDGER | SUBUTXOW.SubConflictingMetadataHash | SUBUTXOW.SubConflictingMetadataHash | constructor | both rejected |
| SUBUTXOW / SubMissingTxBodyMetadataHash | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMissingTxBodyMetadataHash | 2 | LEDGER | SUBUTXOW.SubMissingTxBodyMetadataHash | SUBUTXOW.SubMissingTxBodyMetadataHash | constructor | both rejected |
| SUBUTXOW / SubExtraRedeemers / for a native script, which takes no redeemer | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubExtraRedeemers / for a native script, which takes no redeemer | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubExtraRedeemers / for a native script, which takes no redeemer | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers | SUBUTXOW.SubExtraRedeemers | constructor | both rejected |
| SUBUTXOW / SubExtraRedeemers / at an index that points at no item | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubExtraRedeemers / at an index that points at no item | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubExtraRedeemers / at an index that points at no item | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers | SUBUTXOW.SubExtraRedeemers | constructor | both rejected |
| SUBUTXOW / SubScriptIntegrityHashMismatch / when no script requires an integrity hash | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubScriptIntegrityHashMismatch / when no script requires an integrity hash | 2 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch | SUBUTXOW.SubScriptIntegrityHashMismatch | constructor | both rejected |
| SUBUTXOW / SubMalformedGuardDatums / a key hash guard carrying a datum | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMalformedGuardDatums / a key hash guard carrying a datum | 2 | LEDGER | SUBUTXOW.SubMalformedGuardDatums | SUBUTXOW.SubMalformedGuardDatums | constructor | both rejected |
| SUBUTXOW / SubMalformedGuardDatums / a native script guard carrying a datum | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMalformedGuardDatums / a native script guard carrying a datum | 2 | LEDGER | SUBUTXOW.SubMalformedGuardDatums | SUBUTXOW.SubMalformedGuardDatums | constructor | both rejected |
| SUBUTXOW / SubMalformedGuardDatums / a Plutus script guard without a datum | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMalformedGuardDatums / a Plutus script guard without a datum | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubMalformedGuardDatums / a Plutus script guard without a datum | 3 | LEDGER | SUBUTXOW.SubMalformedGuardDatums | SUBUTXOW.SubMalformedGuardDatums | constructor | both rejected |
| SUBUTXOW / SupplementalDatums / Datum of the output of a sub-transaction | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SupplementalDatums / Datum of the output of a sub-transaction | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SupplementalDatums / Datum of the reference input of a sub-transaction | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SupplementalDatums / Datum of the reference input of a sub-transaction | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SupplementalDatums / Datum of the reference input of a sub-transaction | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV1 | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV1 | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV1 | 3 | LEDGER | SUBUTXOW.SubUnspendableUTxONoDatumHash, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubUnspendableUTxONoDatumHash, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV2 | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV2 | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / SubUnspendableUTxONoDatumHash, for languages that require a spending datum / PlutusV2 | 3 | LEDGER | SUBUTXOW.SubUnspendableUTxONoDatumHash, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubUnspendableUTxONoDatumHash, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / Required top-level guards / PlutusV4 / Succeeds when required guard is provided | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / Required top-level guards / PlutusV4 / Succeeds when required guard is provided | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / Required top-level guards / PlutusV4 / Succeeds when required guard is provided | 3 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMissingRequiredDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMissingRequiredDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMissingRequiredDatums | 3 | LEDGER | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubNotAllowedSupplementalDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubNotAllowedSupplementalDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubNotAllowedSupplementalDatums | 3 | LEDGER | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubMissingRedeemers | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMissingRedeemers | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMissingRedeemers | 3 | LEDGER | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubExtraRedeemers, alongside a needed redeemer | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubExtraRedeemers, alongside a needed redeemer | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubExtraRedeemers, alongside a needed redeemer | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubMalformedScriptWitnesses | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMalformedScriptWitnesses | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV1 / SubMalformedScriptWitnesses | 3 | LEDGER | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV1) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV1 / SubMalformedReferenceScripts [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV1 / SubMalformedReferenceScripts [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubMalformedReferenceScripts | SUBUTXOW.SubMalformedReferenceScripts | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV1 / SubInvalidMetadata [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV1 / SubInvalidMetadata [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubInvalidMetadata | SUBUTXOW.SubInvalidMetadata | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV2 / SubMissingRequiredDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMissingRequiredDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMissingRequiredDatums | 3 | LEDGER | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubNotAllowedSupplementalDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubNotAllowedSupplementalDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubNotAllowedSupplementalDatums | 3 | LEDGER | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubMissingRedeemers | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMissingRedeemers | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMissingRedeemers | 3 | LEDGER | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubExtraRedeemers, alongside a needed redeemer | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubExtraRedeemers, alongside a needed redeemer | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubExtraRedeemers, alongside a needed redeemer | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubMalformedScriptWitnesses | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMalformedScriptWitnesses | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV2 / SubMalformedScriptWitnesses | 3 | LEDGER | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV2) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV2 / SubMalformedReferenceScripts [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV2 / SubMalformedReferenceScripts [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubMalformedReferenceScripts | SUBUTXOW.SubMalformedReferenceScripts | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV2 / SubInvalidMetadata [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV2 / SubInvalidMetadata [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubInvalidMetadata | SUBUTXOW.SubInvalidMetadata | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV3 / SubMissingRequiredDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMissingRequiredDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMissingRequiredDatums | 3 | LEDGER | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubMissingRequiredDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubNotAllowedSupplementalDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubNotAllowedSupplementalDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubNotAllowedSupplementalDatums | 3 | LEDGER | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubNotAllowedSupplementalDatums, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubMissingRedeemers | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMissingRedeemers | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMissingRedeemers | 3 | LEDGER | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubExtraRedeemers, alongside a needed redeemer | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubExtraRedeemers, alongside a needed redeemer | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubExtraRedeemers, alongside a needed redeemer | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is wrong | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubScriptIntegrityHashMismatch, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubMalformedScriptWitnesses | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMalformedScriptWitnesses | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV3 / SubMalformedScriptWitnesses | 3 | LEDGER | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | SUBUTXOW.SubMalformedScriptWitnesses, UTXOS.CollectErrors (UnsupportedScriptInSubTx PlutusV3) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV3 / SubMalformedReferenceScripts [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV3 / SubMalformedReferenceScripts [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubMalformedReferenceScripts | SUBUTXOW.SubMalformedReferenceScripts | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV3 / SubInvalidMetadata [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV3 / SubInvalidMetadata [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubInvalidMetadata | SUBUTXOW.SubInvalidMetadata | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV4 / SubMissingRequiredDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubMissingRequiredDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubMissingRequiredDatums | 3 | LEDGER | SUBUTXOW.SubMissingRequiredDatums | SUBUTXOW.SubMissingRequiredDatums | constructor | both rejected |
| SUBUTXOW / PlutusV4 / SubNotAllowedSupplementalDatums | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubNotAllowedSupplementalDatums | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubNotAllowedSupplementalDatums | 3 | LEDGER | SUBUTXOW.SubNotAllowedSupplementalDatums | SUBUTXOW.SubNotAllowedSupplementalDatums | constructor | both rejected |
| SUBUTXOW / PlutusV4 / SubMissingRedeemers | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubMissingRedeemers | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubMissingRedeemers | 3 | LEDGER | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | SUBUTXOW.SubMissingRedeemers, UTXOS.CollectErrors (NoRedeemer) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV4 / SubExtraRedeemers, alongside a needed redeemer | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubExtraRedeemers, alongside a needed redeemer | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubExtraRedeemers, alongside a needed redeemer | 3 | LEDGER | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (RedeemerPointerPointsToNothing) | SUBUTXOW.SubExtraRedeemers, UTXOS.CollectErrors (RedeemerPointerPointsToNothing) | ordered constructors | both rejected |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is wrong [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is wrong [disabled in conformance] | 2 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is wrong [disabled in conformance] | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch | SUBUTXOW.SubScriptIntegrityHashMismatch | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 1 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 2 | LEDGER | apply | apply | state, fees, donations | normalized state |
| SUBUTXOW / PlutusV4 / SubScriptIntegrityHashMismatch / the supplied hash is missing | 3 | LEDGER | SUBUTXOW.SubScriptIntegrityHashMismatch | SUBUTXOW.SubScriptIntegrityHashMismatch | constructor | both rejected |
| SUBUTXOW / PlutusV4 / SubMalformedScriptWitnesses [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubMalformedScriptWitnesses [disabled in conformance] | 2 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubMalformedScriptWitnesses [disabled in conformance] | 3 | LEDGER | SUBUTXOW.SubMalformedScriptWitnesses | SUBUTXOW.SubMalformedScriptWitnesses | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV4 / SubMalformedReferenceScripts [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubMalformedReferenceScripts [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubMalformedReferenceScripts | SUBUTXOW.SubMalformedReferenceScripts | constructor | difference (exception enabled) |
| SUBUTXOW / PlutusV4 / SubInvalidMetadata [disabled in conformance] | 1 | LEDGER | apply | apply | state, fees, donations | normalized state (exception enabled) |
| SUBUTXOW / PlutusV4 / SubInvalidMetadata [disabled in conformance] | 2 | LEDGER | SUBUTXOW.SubInvalidMetadata | SUBUTXOW.SubInvalidMetadata | constructor | difference (exception enabled) |
