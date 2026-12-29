"""Extract completed W49a reward updates and the GO data needed to recompute them."""
import argparse
import gzip
import hashlib
import json
from decimal import Decimal
from fractions import Fraction
from pathlib import Path


def ratio(value):
    if value is None:
        return None
    r = Fraction(value)
    return [r.numerator, r.denominator]


def balances(state):
    accounts = state["esLState"]["delegationState"]["dstate"]["accounts"]
    return {k: v["balance"] for k, v in accounts.items()}


def project(data, following):
    epoch = data["lastEpoch"]
    previous = data["stateBefore"]
    account = previous["esChainAccountState"]
    ledger = previous["esLState"]
    snapshots = previous["esSnapshots"]
    go = snapshots["pstakeGo"]["snapShot"]
    stake = go["activeStake"]
    pp = ledger["utxoState"]["ppups"]["previousPParams"]
    blocks = data["blocksBefore"]
    reward = data["possibleRewardUpdate"]
    if not reward or "rs" not in reward or pp["protocolVersion"]["major"] != 12:
        raise ValueError(f"Expected a completed Dijkstra reward update in epoch {epoch}")

    earned = {}
    for credential, entries in reward["rs"].items():
        for entry in entries:
            role = {"MemberReward": 0, "LeaderReward": 1}[entry["rewardType"]]
            key = f'{role}/{entry["rewardPool"]}/{credential}'
            if key in earned:
                raise ValueError(f"Duplicate reward {key}")
            earned[key] = entry["rewardAmount"]

    sources = []
    for pool, state in sorted(go["stakePoolsSnapShot"].items()):
        if pool not in blocks:
            continue
        members = {k: v["swdStake"] for k, v in stake.items() if v["swdDelegation"] == pool}
        owners = sorted("keyHash-" + k for k in state["selfDelegatedOwners"])
        [(kind, key)] = state["accountId"].items()
        if sum(members.values()) != state["stake"] or sum(members.get(k, 0) for k in owners) != state["selfDelegatedOwnersStake"]:
            raise ValueError(f"Inconsistent stake for {pool}")
        sources.append(dict(id=pool, blocks=blocks[pool], owners=owners, pledge=state["pledge"],
                            cost=state["cost"], margin=ratio(state["margin"]),
                            reward=f"{kind}-{key}", members=members))
    update = dict(treasury=account["treasury"], reserves=account["reserves"], fees=snapshots["feeSS"],
                  totalBlocks=sum(blocks.values()), active=sum(v["swdStake"] for v in stake.values()),
                  pools=sources, major=12, nOpt=pp["stakePoolTargetNum"], influence=ratio(pp["poolPledgeInfluence"]),
                  rho=ratio(pp["monetaryExpansion"]), tau=ratio(pp["treasuryCut"]), minCost=pp["minPoolCost"],
                  cap=ratio(pp["maxPledgeLeverage"]), floor=ratio(pp["minPoolMargin"]), earned=earned,
                  deltaTreasury=reward["deltaT"], spentReserves=-reward["deltaR"], spentFees=-reward["deltaF"])
    after = following["stateBefore"]
    if following["lastEpoch"] != epoch + 1:
        raise ValueError("Expected consecutive epochs")
    if ledger["utxoState"]["ppups"]["proposals"] or after["esLState"]["utxoState"]["ppups"]["proposals"]:
        raise ValueError("Review governance actions separately")
    # The archive omits zero payments. Count them explicitly, retaining exact keys for every payment.
    update["earned"] = {k: v for k, v in earned.items() if v != 0}
    return dict(epoch=epoch, update=update, omittedZeros=len(earned) - len(update["earned"]),
                before=balances(previous), after=balances(after),
                treasury=after["esChainAccountState"]["treasury"], reserves=after["esChainAccountState"]["reserves"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("reference", type=Path, help="Directory of eN/closing.json and eN/opening.json CLI captures")
    args = parser.parse_args()
    def read(epoch, phase):
        path = args.reference / f"e{epoch}" / f"{phase}.json"
        ledger = json.loads(path.read_bytes(), parse_float=Decimal)
        if ledger["lastEpoch"] != epoch:
            raise ValueError(f"Wrong epoch in {path}")
        return ledger

    cases = [project(read(e, "closing"), read(e + 1, "opening")) for e in range(46, 50)]
    payload = json.dumps(cases, sort_keys=True, separators=(",", ":")).encode()
    with args.output.open("wb") as file, gzip.GzipFile(filename="", fileobj=file, mode="wb", mtime=0) as stream:
        stream.write(payload)
    print(hashlib.sha256(payload).hexdigest(), sum(len(c["update"]["earned"]) for c in cases))
