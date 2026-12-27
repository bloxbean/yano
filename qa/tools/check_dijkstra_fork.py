"""Compare Yano with the 12.0.1 pool and relay at one checkpoint, in lovelace."""
import json
import re
import sys
from decimal import Decimal, ROUND_HALF_UP, localcontext
from fractions import Fraction
from pathlib import Path


def compare(root, tag, era, epoch, major, proposal):
    def read(file):
        return json.loads((root / f"{tag}-{file}.json").read_text(), parse_float=Decimal)

    def check(field, expected, actual):
        if expected != actual:
            raise ValueError(f"{tag} {field} expected {expected}, got {actual}")

    def chain_total(snapshot):
        account = snapshot["esChainAccountState"]
        return account["treasury"] + account["reserves"]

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
    # Dijkstra PParams.hs keys 34–56. REST flattens execution units like max_block_ex_mem.
    for name in (
        "maxRefScriptSizePerBlock", "maxRefScriptSizePerTx", "refScriptCostStride",
        "refScriptCostMultiplier", "maxPledgeLeverage", "minPoolMargin",
        "leiosAnnouncementPeriodLength", "leiosVotePeriodLength", "leiosDiffusionPeriodLength",
        "leiosCommitteeSize", "leiosQuorumStakeThreshold", "maxEndorserBlockReferencesSize",
        "maxEndorserBlockTxsSize", "maxRefScriptSizePerEndorserBlock", "perasMinCandidateBlockAge",
        "perasHealingFactor", "perasCertBoost", "perasTargetCommitteeSize", "perasBootstrapRound",
        "perasQuorumThresholdSafetyMargin", "refInputsCostPerMultiAssetByte", "refInputsCostPerDatumByte",
    ):
        field = re.sub(r"([A-Z])", r"_\1", name).lower()
        if major == 12:
            expected = ref[name]
            if isinstance(expected, dict):
                # Match UnitInterval.safeRatio for Haskell's non-terminating fractions.
                with localcontext() as ctx:
                    ctx.prec, ctx.rounding = 35, ROUND_HALF_UP
                    expected = Decimal(expected["numerator"]) / Decimal(expected["denominator"])
            check(field, expected, params[field])
        else:
            check(field, False, field in params)
    for unit, suffix in (("memory", "mem"), ("steps", "steps")):
        field = "max_endorser_block_ex_" + suffix
        if major == 12:
            check(field, str(ref["maxEndorserBlockExecutionUnits"][unit]), params[field])
        else:
            check(field, False, field in params)
    if major == 12:
        if tag in ("after", "epoch-0"):
            check("12.0.1 initial minPoolMargin", 0, params["min_pool_margin"])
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
        utxo = ledger["utxoState"]
        proposals = utxo["ppups"]["proposals"]
        ratify = utxo["ppups"]["nextRatifyState"]
        action = {"txId": proposal, "govActionIx": 0}
        current = read("proposals")
        check("reference actions", [action] if epoch < 2 else [], [p["actionId"] for p in proposals])
        check("Yano actions", [p["actionId"] for p in proposals],
              [{"txId": p["tx_hash"], "govActionIx": p["cert_index"]} for p in current])
        for ref_action, row in zip(proposals, current):
            procedure = ref_action["proposalProcedure"]
            check("action type", "HardForkInitiation", procedure["govAction"]["tag"])
            check("proposal type", "hard_fork_initiation", row["governance_type"])
            check("proposal deposit", procedure["deposit"], int(row["deposit"]))
            check("proposed epoch", ref_action["proposedIn"], row["proposed_epoch"])
            check("expiry", ref_action["expiresAfter"], row["expires_after_epoch"])
            check("status", "active" if epoch == 0 else "pending_ratified", row["status"])
        if epoch > 0:
            pools = ledger["delegationState"]["pstate"]["stakePools"]
            check("key deposits", sum(a["deposit"] for a in accounts.values()), int(pots["deposits_key"]))
            check("pool deposits", sum(p["spsDeposit"] for p in pools.values()), int(pots["deposits_pool"]))
            check("proposal deposits", sum(p["proposalProcedure"]["deposit"] for p in proposals),
                  int(pots["deposits_proposal"]))
            check("DRep deposits", 0, int(pots["deposits_drep"]))
        if epoch == 1:
            check("ratification", action, ratify["enactedGovActions"][0]["actionId"])
        if epoch >= 2:
            check("enactment", action, ratify["nextEnactState"]["prevGovActionIds"]["HardFork"])
            # The only credit outside rewards is the returned hard-fork deposit.
            previous = ("ratification", "after", "stable", "floors", "committee")[epoch - 2]
            prev = json.loads((root / f"{previous}-ledger.json").read_text())["stateBefore"]
            prev_ledger = prev["esLState"]
            prev_utxo = prev_ledger["utxoState"]
            refunded = prev_utxo["deposited"] - utxo["deposited"]
            prev_accounts = prev_ledger["delegationState"]["dstate"]["accounts"]
            distributed = (sum(a["balance"] for a in accounts.values())
                           - sum(a["balance"] for a in prev_accounts.values()) - refunded)
            check("distributed rewards", distributed, int(pots["distributed_rewards"]))
            pool = state["esNonMyopic"]["rewardPotNM"]
            check("pool rewards", pool, int(pots["pool_rewards_pot"]))
            check("undistributed rewards", pool - distributed, int(pots["undistributed_rewards"]))
            gross = int(pots["rewards_pot"])
            check("treasury cut", gross * Fraction(str(ref["treasuryCut"])) // 1, gross - pool)
            check("reward conservation", chain_total(prev) + prev_utxo["fees"], chain_total(state) + distributed)
    print(f"{era} epoch {epoch} PV{major} block {tip['block']} matched {tip['hash']}")


if __name__ == "__main__":
    _, directory, name, expected_era, number, version, tx = sys.argv
    compare(Path(directory), name, expected_era, int(number), int(version), tx)
