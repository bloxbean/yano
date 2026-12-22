"""Check one Haskell producer -> Yano -> Haskell receiver checkpoint with exact lovelace."""
import json
import sys
from pathlib import Path


def compare(root, tag, era, epoch, major, proposal):
    def read(file):
        return json.loads((root / f"{tag}-{file}.json").read_text())

    def check(field, expected, actual):
        if expected != actual:
            raise ValueError(f"{tag} {field} expected {expected}, got {actual}")

    tip, block = read("tip"), read("block")
    check("era", era, tip["era"])
    check("epoch", epoch, tip["epoch"])
    check("header hash length", 64, len(tip["hash"]))
    check("block hash", tip["hash"], block["hash"])
    check("height", tip["block"], block["height"])
    check("slot", tip["slot"], block["slot"])
    check("block era", 7 if era == "Conway" else 8, block["era"])
    if proposal != "direct":
        producer, upstream = read("producer"), read("upstream")
        check("producer era", era, producer["era"])
        check("producer epoch", epoch, producer["epoch"])
        check("producer hash length", 64, len(producer["hash"]))
        check("upstream block hash", producer["hash"], upstream["hash"])
        check("upstream height", producer["block"], upstream["height"])
    ref, params = read("reference"), read("params")
    check("enacted protocol", major, ref["protocolVersion"]["major"])
    check("Yano protocol", major, params["protocol_major_ver"])
    if major == 12:
        costs = ref["costModels"]["PlutusV4"]
        check("Plutus V4 length", 369, len(costs))
        check("Plutus V4", costs, params["cost_models_raw"]["PlutusV4"])
    nonce = read("protocol")["epochNonce"]
    check("nonce length", 64, len(nonce))
    check("nonce epoch", epoch, read("nonce")["epoch"])
    check("epoch nonce", nonce, read("nonce")["nonce"])

    state, pots = read("ledger")["stateBefore"], read("pots")
    ledger = state["esLState"]
    check("pot epoch", epoch, pots["epoch"])
    for key in ("reserves", "treasury"):
        check(key, state["esChainAccountState"][key], int(pots[key]))
    # Genesis deposits and the in-epoch proposal are reconciled at the first epoch boundary.
    if epoch > 0:
        check("deposits", ledger["utxoState"]["deposited"], int(pots["deposits"]))
        check("fees", ledger["utxoState"]["fees"], int(pots["fees"]))
        accounts = ledger["delegationState"]["dstate"]["accounts"]
        check("rewards", {k: v["balance"] for k, v in accounts.items()},
              {"keyHash-" + a["credential"]: int(a["reward_balance"]) for a in read("accounts")})
    if proposal != "direct":
        ratify = ledger["utxoState"]["ppups"]["nextRatifyState"]
        action = {"txId": proposal, "govActionIx": 0}
        if epoch == 1:
            check("ratification", action, ratify["enactedGovActions"][0]["actionId"])
        if epoch >= 2:
            check("enactment", action, ratify["nextEnactState"]["prevGovActionIds"]["HardFork"])
    print(f"{era} epoch {epoch} PV{major} block {tip['block']} matched {tip['hash']}")


if __name__ == "__main__":
    _, directory, name, expected_era, number, version, tx = sys.argv
    compare(Path(directory), name, expected_era, int(number), int(version), tx)
