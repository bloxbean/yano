"""Capture the W49a per-epoch committee inputs or export a frozen Musashi point."""
import argparse
import json
import subprocess
import time
from pathlib import Path


def query(name, *args):
    return subprocess.check_output(["cardano-cli", "dijkstra", "query", name,
                                    "--testnet-magic", "164", *args])


def watch(root):
    # The first certified EB in this archive is in epoch 12. Do not backfill past stake with current data.
    reference = root / "reference"
    epoch = 12
    while True:
        tip = query("tip")
        point = json.loads(tip)
        current = point.get("epoch")
        if current is None:
            time.sleep(3)
            continue
        while epoch < current and (reference / f"e{epoch}" / "tip.json").exists():
            epoch += 1
        if current > epoch:
            raise ValueError(f"Missing reference epoch {epoch}. Restart from an earlier database.")
        if current == epoch:
            directory = reference / f"e{epoch}"
            if not (directory / "tip.json").exists():
                inputs = {"leios-committee": query("leios-committee"),
                          "protocol-parameters": query("protocol-parameters"),
                          "stake-snapshot": query("stake-snapshot", "--all-stake-pools")}
                if json.loads(query("tip"))["epoch"] != epoch:
                    raise ValueError(f"Reference crossed epoch {epoch} during capture")
                directory.mkdir(parents=True, exist_ok=True)
                for name, data in inputs.items():
                    json.loads(data)
                    (directory / f"{name}.json").write_bytes(data)
                (directory / "tip.json").write_bytes(tip)
                print("Captured epoch", epoch, "at block", point["block"], flush=True)
            if float(point["syncProgress"]) >= 100:
                return
        time.sleep(3)


def export(root):
    for name in ("ledger.json", "utxo.cbor", "tip.json"):
        if (root / name).exists():
            raise FileExistsError(root / name)
    tip = query("tip")
    point = json.loads(tip)
    for epoch in range(12, point["epoch"] + 1):
        if not (root / "reference" / f"e{epoch}" / "tip.json").exists():
            raise ValueError(f"Missing committee inputs for epoch {epoch}")
    ledger = query("ledger-state")
    outputs = query("utxo", "--whole-utxo", "--output-cbor-bin")
    if json.loads(query("tip"))["hash"] != point["hash"] or json.loads(ledger)["lastEpoch"] != point["epoch"]:
        raise ValueError("Reference moved. Isolate the node before export.")
    for name, data in (("ledger.json", ledger), ("utxo.cbor", outputs), ("tip.json", tip)):
        with (root / name).open("xb") as file:
            file.write(data)
    print("Captured block", point["block"], point["hash"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["watch", "export"])
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.mode == "watch":
        watch(args.directory)
    else:
        export(args.directory)
