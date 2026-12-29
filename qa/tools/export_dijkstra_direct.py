"""Export W49 direct block and genesis checks. Requires cbor2 5.8.0."""
import argparse
import base64
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile

import cbor2

from export_dijkstra_imp import PATCH, PIN, SEED, build, ordered

DIRECT = PATCH.with_name("w49-direct.patch")
SUITES = ("Implementation/BBODY", "Implementation/EB", "Implementation/LEDGERS",
          "Implementation/LEIOSCERT", "Implementation/SNAP", "Imp/ShelleyEPOCH")


def blob(data):
    return base64.b64encode(data).decode()


def announcement(value):
    if value:
        (digest, size), slot, header, applied = value[0]
        return dict(hash=digest.hex(), size=size, slot=slot, header=header.hex(), applied=applied)


def committee(snapshot, example):
    # Active registrations no longer store the proof. Recover it from the
    # original registration signal, never from a fabricated test key.
    proofs = {}
    for step in ordered(example / "steps"):
        if (step / "rule").read_text().strip() == "LEDGER":
            tx = cbor2.loads((step / "signal.cbor").read_bytes())
            for cert in tx[0].get(4, ()):
                if cert[0] == 3 and len(cert) == 11:
                    key, proof = cert[3]
                    proofs[key] = proof.hex()
    rows = []
    for pool, state in snapshot[1][0][1].items():
        reg = state[5]
        key, since = reg[0] if reg else (None, None)
        rows.append(dict(poolId=pool.hex(), stake=state[0], key=key.hex() if key else None,
                         proof=proofs[key] if key else None, registered=since))
    return sorted(rows, key=lambda row: row["poolId"])


def records(example, name):
    stream = io.BytesIO((example / "direct.cbor").read_bytes())
    decoder = cbor2.CBORDecoder(stream)
    index = 0
    while stream.tell() < len(stream.getbuffer()):
        raw = decoder.decode()
        index += 1
        prior = cbor2.loads(raw[0])
        state = prior[4][1]
        pp = state[1][3][3]
        eb = len(raw) == 7
        if not eb and len(raw) != 13:
            raise ValueError("Unexpected signal layout")
        failures = raw[2].decode().splitlines()
        result = None if failures else announcement(cbor2.loads(raw[3])[4][1][2])
        row = dict(name=f"{name}/{index}", failures=failures, outcome=blob(raw[3]) if failures else None,
                   slot=prior[0], epoch=prior[1], prior=announcement(state[2]), result=result,
                   utxo=blob(raw[1]), major=pp[12][0], units=pp[18], scripts=pp[31],
                   periods=pp[37:40], size=pp[40], quorum=[pp[41].numerator, pp[41].denominator],
                   refBytes=pp[42], txBytes=pp[43], ebUnits=pp[44], ebScripts=pp[45])
        if eb:
            row.update(validate=cbor2.loads(raw[4]), refs=blob(raw[5]), body=blob(raw[6]))
        else:
            header, slot, version, announced, flag, size, digest, issuer = map(cbor2.loads, raw[5:])
            next_ann = [[announced[0], slot, header, False]] if announced else []
            row.update(body=blob(raw[4]), blockSlot=slot, headerMajor=version[0], flag=flag,
                       announcement=announcement(next_ann), bodySize=size, bodyHash=digest.hex())
            if cbor2.loads(raw[4])[1] and state[2]:
                row.update(pools=committee(prior[4][2], example), age=prior[4][2][0][3])
        yield row


def collect(suite, root):
    signals, genesis = [], []
    for example in ordered(root):
        path = (example / "path").read_text().splitlines()
        if path[:4] != ["Conformance", "Dijkstra", *suite.split("/")] or (example / "status").read_text() != "Success":
            raise ValueError(f"Unexpected example {path}")
        name = f"{suite}/{int(example.name) + 1}"
        if (example / "direct.cbor").exists():
            signals.extend(records(example, name))
        if (example / "genesis.cbor").exists():
            mark, seated, go, _ = cbor2.loads((example / "genesis.cbor").read_bytes())[4][2]
            if mark[0] != seated[0] or seated[0] != go[0]:
                raise ValueError("Unexpected genesis rotation")
            genesis.append(dict(name=name, size=mark[2], age=mark[3], pools=committee([mark, seated], example),
                                weights=[[w.numerator, w.denominator] for w, _ in seated[1]]))
    return signals, genesis


def write(groups, output):
    signals = [item for group, _ in groups for item in group]
    genesis = [item for _, group in groups for item in group]
    if len(signals) != 84 or len(genesis) != 2:
        raise ValueError("Review changed W49 signal coverage")
    data = dict(revision=PIN, seed=SEED, patch=hashlib.sha256(DIRECT.read_bytes()).hexdigest(),
                signals=signals, genesis=genesis)
    payload = json.dumps(data, sort_keys=True, separators=(",", ":")).encode()
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("wb") as file, gzip.GzipFile(filename="", fileobj=file, mode="wb", mtime=0) as stream:
        stream.write(payload)
    print(hashlib.sha256(payload).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledger", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    ledger = args.ledger.resolve()
    binary = build(ledger, DIRECT.read_text() + PATCH.read_text())
    groups = []
    for suite in SUITES:
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([binary, "--ignore-dot-hspec", "--jobs=1", "--seed", str(SEED),
                            "--match", f"/Conformance/Dijkstra/{suite}/", "--no-color"],
                           cwd=ledger, env=dict(os.environ, YANO_IMP_ROOT=root), check=True)
            groups.append(collect(suite, Path(root)))
    write(groups, args.output)


if __name__ == "__main__":
    main()
