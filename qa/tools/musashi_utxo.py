"""Reproduce the W49a net UTxO difference from two independent CLI queries. Requires cbor2."""
import argparse
import gzip
import hashlib
from pathlib import Path

import cbor2


def load(path, expected):
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"Unexpected W49a snapshot at {path}")
    return cbor2.loads(data)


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
        if len(output) > 2:
            if not isinstance(output, dict) or set(output) != {0, 1, 2} or output[2][0] != 1:
                raise ValueError("Expected an inline datum and no reference script")
            fields.append("i=" + output[2][1].value.hex())
        digest.update((" ".join(fields) + "\n").encode("ascii"))
    print(label, len(rows), total, digest.hexdigest())
    return total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("immutable", type=Path)
    parser.add_argument("volatile", type=Path)
    parser.add_argument("fixture", type=Path)
    args = parser.parse_args()
    before = load(args.immutable, "5c82c0a6703ab70b8335934f9a988036e74b36e4522087b9fa65687dbd724a4d")
    after = load(args.volatile, "3d359fc01d56583e3514dcd797acaf2b892cc603caa6f43eef59dc5981f45c42")
    if any(before[k] != after[k] for k in before.keys() & after.keys()):
        raise ValueError("Unexpected change at a shared outpoint")
    removed = {k: before[k] for k in sorted(before.keys() - after.keys())}
    added = {k: after[k] for k in after.keys() - before.keys()}
    print("Lovelace difference", report("Spent", removed) - report("Created", added))
    data = cbor2.dumps(removed)
    print("Uncompressed fixture SHA-256", hashlib.sha256(data).hexdigest())
    with args.fixture.open("xb") as f:
        f.write(gzip.compress(data, compresslevel=9, mtime=0))


if __name__ == "__main__":
    main()
