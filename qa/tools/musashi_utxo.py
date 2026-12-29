"""Reproduce the W49a net UTxO difference from two independent CLI queries. Requires cbor2."""
import argparse
import gzip
import hashlib
import json
from collections import Counter
from pathlib import Path

import cbor2


def checked(path, expected):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"Unexpected W49a snapshot at {path}")
    return data


def load(path, expected):
    return cbor2.loads(checked(path, expected))


def report(label, rows):
    digest = hashlib.sha256()
    total = 0
    for (tx_id, index), output in sorted(rows.items()):
        value = output[1]
        coin, assets = (value, {}) if isinstance(value, int) else value
        total += coin
        fields = [f"{tx_id.hex()}#{index}", output[0].hex(), str(coin)]
        for policy, amounts in sorted(assets.items()):
            for name, quantity in sorted(amounts.items()):
                fields.append(f"{policy.hex()}.{name.hex()}={quantity}")
        if isinstance(output, dict) and set(output) == {0, 1, 3}:
            if not isinstance(output[3], cbor2.CBORTag) or output[3].tag != 24:
                raise ValueError("Expected a tag-24 reference script")
            fields.append("s=" + output[3].value.hex())
        elif len(output) > 2:
            if not isinstance(output, dict) or set(output) != {0, 1, 2} or output[2][0] != 1:
                raise ValueError("Expected an inline datum and no reference script")
            fields.append("i=" + output[2][1].value.hex())
        digest.update((" ".join(fields) + "\n").encode("ascii"))
    print(label, len(rows), total, digest.hexdigest())
    return total


def ledger_fixture(directory, before, after, target):
    """Select the read-only state needed in addition to the spent set, using W49a EB bytes."""
    first, last = [
        json.loads(checked(directory / f"{name}-ledger.json", digest))
        for name, digest in [
            ("immutable", "3a4a1ff78733ed6203548e96f0cf26d09099197e5c5246ac6352356b2a669d0b"),
            ("volatile", "da6adb036718da10bb009753b30a450e85adc62e2d0767039eb7f3028c58cca6"),
        ]
    ]
    pools = Counter(last["blocksCurrent"])
    pools.subtract(first["blocksCurrent"])
    lines = "".join(f"{k} {v}\n" for k, v in sorted(pools.items()) if v)
    print("Blocks per issuer", sum(pools.values()), hashlib.sha256(lines.encode("ascii")).hexdigest())
    start, end = (state["stateBefore"]["esLState"] for state in (first, last))
    stake = Counter(end["utxoState"]["stake"]["credentials"])
    stake.subtract(start["utxoState"]["stake"]["credentials"])
    print("Stake change", {k: v for k, v in stake.items() if v})
    accounts = start["delegationState"]["dstate"]["accounts"]
    if accounts != end["delegationState"]["dstate"]["accounts"]:
        raise ValueError("Unexpected account changes")
    reads, credentials = set(), set()
    sample = None
    count = 0
    for path in sorted((directory / "payload").glob("*.ref")):
        slot, block_hash = path.stem.split("-")
        if not 654650 <= int(slot) <= 656709:
            continue
        refs = path.read_bytes()
        if hashlib.blake2b(refs, digest_size=32).hexdigest() != block_hash:
            raise ValueError(f"Wrong EB hash for {path}")
        data = path.with_suffix(".txs").read_bytes()
        offset = 0
        for wire_hash, size in cbor2.loads(refs).items():
            tx = data[offset:offset + size]
            offset += size
            count += 1
            body = cbor2.loads(tx)[0]
            for key in (13, 18):
                reads.update(map(tuple, body.get(key, ())))
            credentials.update(body.get(5, {}))
            if hashlib.blake2b(tx, digest_size=32).digest() != wire_hash:
                raise ValueError(f"Wrong transaction hash for {path}")
            if wire_hash.hex() == "32189ae45a227982e22bcd391e4319d5d1427ed2d632642d1316537ff93a42c4":
                sample = tx
        if offset != len(data):
            raise ValueError(f"Wrong payload length for {path}")
    if count != 30864 or sample is None:
        raise ValueError("Missing historical transactions")
    outputs = {p: before[p] for p in sorted(reads & before.keys() & after.keys())}
    deposits = {}
    for address in sorted(credentials):
        row = accounts["scriptHash-" + address[1:].hex()]
        if address[0] != 0xf0 or row != dict(balance=0, deposit=2000000, drep=None, reward=0, spool=None):
            raise ValueError(f"Unexpected account {address.hex()}")
        deposits[address[1:]] = row["deposit"]
    for name, data in [("read-31368", cbor2.dumps([outputs, deposits])), ("tx-32189ae4", sample)]:
        print(name, hashlib.sha256(data).hexdigest())
        with (target / f"{name}.cbor").open("xb") as f:
            f.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("immutable", type=Path)
    parser.add_argument("volatile", type=Path)
    parser.add_argument("fixture", type=Path)
    parser.add_argument("--reference", type=Path, help="Directory with the ledger JSON and payload/ exports")
    args = parser.parse_args()
    before = load(args.immutable, "5c82c0a6703ab70b8335934f9a988036e74b36e4522087b9fa65687dbd724a4d")
    after = load(args.volatile, "3d359fc01d56583e3514dcd797acaf2b892cc603caa6f43eef59dc5981f45c42")
    if any(before[k] != after[k] for k in before.keys() & after.keys()):
        raise ValueError("Unexpected change at a shared outpoint")
    if args.reference:
        ledger_fixture(args.reference, before, after, args.fixture.parent)
    removed = {k: before[k] for k in sorted(before.keys() - after.keys())}
    added = {k: after[k] for k in after.keys() - before.keys()}
    print("Lovelace difference", report("Spent", removed) - report("Created", added))
    data = cbor2.dumps(removed)
    print("Uncompressed fixture SHA-256", hashlib.sha256(data).hexdigest())
    with args.fixture.open("xb") as f:
        f.write(gzip.compress(data, compresslevel=9, mtime=0))


if __name__ == "__main__":
    main()
