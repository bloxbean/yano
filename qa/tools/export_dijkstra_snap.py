"""Project W49 NEWEPOCH steps for the RocksDB SNAP replay. Requires cbor2 5.8.0 and zstd."""
import gzip
import hashlib
import json
import re
import subprocess
from pathlib import Path

import cbor2

ROOT = Path(__file__).resolve().parents[2]
CORPUS = ROOT / "ledger-conformance/src/test/resources/dijkstra/w49-imp"
OUT = ROOT / "ledger-state/src/test/resources/dijkstra/w49-snap.json.gz"


def rows():
    manifest = (CORPUS / "manifest.json").read_bytes()
    if hashlib.sha256(manifest).hexdigest() != "b8ae31cc28566beb311f99e5ae24610c00c20cdadd2d8ba32e06f5f9a70be80e":
        raise ValueError("Review changed Imp manifest")
    for suite in json.loads(manifest)["suites"]:
        name = suite["suite"].replace("/", "-")
        digest = hashlib.sha256()
        with subprocess.Popen(["zstd", "-dc", CORPUS / (name + ".bin.zst")], stdout=subprocess.PIPE) as proc:
            def read(n):
                data = proc.stdout.read(n)
                if len(data) != n:
                    raise ValueError("Truncated " + name)
                digest.update(data)
                return data

            def header():
                return json.loads(read(int.from_bytes(read(4), "big")))

            for i in range(1, suite["examples"] + 1):
                for j in range(1, header()["steps"] + 1):
                    step = header()
                    parts = {k: read(n) for k, n in step["cbor"].items()}
                    if step["rule"] == "NEWEPOCH":
                        yield project(f"{name}/{i}/{j}", step["globals"], cbor2.loads(parts["before"]),
                                      cbor2.loads(parts["after"])[4])
            if proc.stdout.read(1) or proc.wait() or digest.hexdigest() != suite["sha256"]:
                raise ValueError("Unexpected data in " + name)


def ratio(x):
    return [x.numerator, x.denominator] if x is not None else None


def credential(key):
    return str(key[0]) + key[1].hex()


def reward_update(before):
    # startStep uses the previous parameters and GO, prior to POOLREAP and SNAP.
    account, ledger, snapshots, _ = before[4]
    pp = ledger[1][3][4]
    stake, pools = snapshots[2][0]
    blocks = before[2]
    delta_t, spent, rewards, fees, *_ = before[5][0][1]
    earned = {}
    for key, entries in rewards.items():
        for role, pool, amount in entries:
            earned[f"{role}/{pool.hex()}/{credential(key)}"] = amount

    sources = []
    for pool, state in sorted(pools.items()):
        if pool not in blocks:
            continue
        members = {credential(k): amount for k, (amount, delegated) in stake.items() if delegated == pool}
        sources.append(dict(id=pool.hex(), blocks=blocks[pool], owners=sorted("0" + k.hex() for k in state[2]),
                            pledge=state[6], cost=state[7], margin=ratio(state[8]), reward=credential(state[10]),
                            members=members))
    return dict(treasury=account[0], reserves=account[1], fees=snapshots[3], totalBlocks=sum(blocks.values()),
                active=sum(v[0] for v in stake.values()), pools=sources, major=pp[12][0], nOpt=pp[8],
                influence=ratio(pp[9]), rho=ratio(pp[10]), tau=ratio(pp[11]), minCost=pp[13],
                cap=ratio(pp[35]), floor=ratio(pp[36]), earned=earned, deltaTreasury=delta_t,
                spentReserves=spent, spentFees=fees)


def action_id(ident):
    return ident[0].hex() + "#" + str(ident[1])


def ratification(before, after):
    certs, utxo, _ = before[4][1]
    gov = utxo[3]
    pp = gov[3]
    auth = certs[0][1]
    terms, quorum = gov[1][0] if gov[1] else ({}, None)
    committee = []
    for key in sorted(set(terms) | set(auth)):
        state = auth.get(key)
        hot = state[1] if state and state[0] == 0 else None
        committee.append(dict(kind=key[0], hash=key[1].hex(), expiry=terms.get(key, 0),
                              hotType=hot[0] if hot else -1, hot=hot[1].hex() if hot else None,
                              resigned=bool(state and state[0] == 1)))
    roots = [action_id(v[0]) if v else None for v in gov[0][0]]
    votes = []
    for ident, cc, drep, spo, *_ in gov[0][1]:
        for offset, voters in enumerate((cc, drep, spo)):
            for key, vote in voters.items():
                kind, digest = (0, key) if offset == 2 else key
                votes.append(dict(tx=ident[0].hex(), index=ident[1], role=offset * 2 + kind,
                                  voter=digest.hex(), choice=vote))

    result = after[1][1][3][-1][1]
    return dict(treasury=after[0][0], reserves=after[0][1],
                poolThresholds=list(map(ratio, pp[22])), drepThresholds=list(map(ratio, pp[23])),
                minSize=pp[24], maxTerm=pp[25], quorum=ratio(quorum), committee=committee,
                dormant=certs[0][2], donations=utxo[5], roots=roots, votes=votes,
                ratified=[action_id(p[0]) for p in result[1]], expired=sorted(map(action_id, result[2])))


def anchor(value):
    url, data_hash = value
    return dict(url=url, dataHash=data_hash.hex())


def project(name, globals_text, before, after):
    if "maxLovelaceSupply = 45000000000000000," not in globals_text or "unActiveSlotVal = 1 % 5," not in globals_text:
        raise ValueError("Review changed Imp reward globals")
    certs, utxo, _ = before[4][1]
    accounts = []
    for cred, (balance, deposit, pool, drep) in certs[2][0].items():
        accounts.append(dict(kind=cred[0], hash=cred[1].hex(), deposit=deposit, reward=balance,
                             pool=pool.hex() if pool else None, stake=utxo[4].get(cred, 0),
                             drep=drep[0] if drep else None, delegate=drep[1].hex() if drep and len(drep) > 1 else None))
    dreps = [dict(kind=k[0], hash=k[1].hex(), expiry=v[0], deposit=v[2],
                  anchor=anchor(v[1][0]) if v[1] else None) for k, v in certs[0][0].items()]
    if {k: v[1] for k, v in certs[0][0].items()} != {k: v[1] for k, v in after[1][0][0][0].items()}:
        raise ValueError("DRep anchors changed at boundary " + name)

    # POOLREAP returns a deposit to the latest registered reward address.
    _, active, pending, retiring, _ = certs[1]
    pools = []
    for key, pool in active.items():
        kind, hash_bytes = pool[5]
        address = bytes([0xe0 + kind * 16]) + hash_bytes
        if key in pending:
            update = pending[key]
            address = update[5 if len(update) == 9 else 6]
        pools.append(dict(id=key.hex(), deposit=pool[9], address=address.hex(), retire=retiring.get(key)))

    gov = utxo[3]
    _, enacted, expired, _ = gov[-1][1]
    proposals = []
    for ident, _, _, _, (deposit, address, action, metadata), start, end in gov[0][1]:
        prev = action[1] if action[0] in (0, 1, 3, 4, 5) else None
        proposals.append(dict(tx=ident[0].hex(), index=ident[1], deposit=deposit, address=address.hex(),
                              prev=prev[0].hex() if prev else None, prevIndex=prev[1] if prev else None,
                              start=start, end=end, anchor=anchor(metadata), action=cbor2.dumps(action, canonical=True).hex(),
                              enactOrder=next((i for i, p in enumerate(enacted) if ident == p[0]), None), drop=tuple(ident) in expired))

    def param(key):
        return int(re.search(key + r" = (\d+)", globals_text).group(1))

    # Keep expected mark data separate from every input above.
    voting = after[1][1][3][-1][0]
    drep_votes = {str(k[0]) + (k[1].hex() if len(k) > 1 else ""): v for k, v in voting[1].items()}
    spo_votes = {k.hex(): v for k, v in voting[3].items() if v}
    mark = after[2][0]
    balances = {str(k[0]) + k[1].hex(): v[0] for k, v in after[1][0][2][0].items()}
    remaining = {action_id(p[0]): anchor(p[4][3]) for p in after[1][1][3][0][1]}
    stake = {str(k[0]) + k[1].hex(): [v[0], v[1].hex()] for k, v in mark[0][0].items()}
    totals = {k.hex(): v[0] for k, v in mark[0][1].items()}
    return dict(name=name, update=reward_update(before), governance=ratification(before, after),
                epoch=before[1], slot=before[0], size=gov[3][40], kes=param("slotsPerKESPeriod"),
                periods=param("maxKESEvo"), accounts=accounts, pools=pools, proposals=proposals,
                markEpoch=mark[1], committee=mark[2], age=mark[3], stake=stake, totals=totals,
                balances=balances, remaining=remaining, dreps=dreps, drepVotes=drep_votes, spoVotes=spo_votes)


if __name__ == "__main__":
    cases = list(rows())
    if len(cases) != 946:
        raise ValueError("Review changed NEWEPOCH coverage")
    payload = json.dumps(cases, sort_keys=True, separators=(",", ":")).encode()
    OUT.parent.mkdir(parents=True, exist_ok=True)
    with OUT.open("wb") as file, gzip.GzipFile(filename="", fileobj=file, mode="wb", mtime=0) as stream:
        stream.write(payload)
    print(hashlib.sha256(payload).hexdigest())
