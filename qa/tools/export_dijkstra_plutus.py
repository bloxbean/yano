"""Export verbose W49 Plutus executions alongside the pinned Imp steps."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

from export_dijkstra_imp import PATCH, PIN, SEED, build, suites

PLUTUS = PATCH.with_name("w49-plutus.patch")


def collect(root, suite):
    result = {}
    for first in root.glob("*/steps/*/args-0.cbor"):
        path = first.parent
        # A context can be constructed even when phase one rejects the transaction.
        failure = path / "failures.txt"
        if failure.exists() and "ValidationTagMismatch" not in failure.read_text():
            continue
        example = int(path.parent.parent.name) + 1
        key = f"{suite.replace('/', '-')}/{example}/{int(path.name) + 1}"
        count = len(list(path.glob("args-*.cbor")))
        if count != len(list(path.glob("result-*.cbor"))) or (path / "rule").read_text() != "LEDGER":
            raise ValueError(f"Incomplete script trace for {key}")
        runs = [dict(args=(path / f"args-{i}.cbor").read_bytes().hex(),
                     result=(path / f"result-{i}.cbor").read_bytes().hex()) for i in range(count)]
        result[key] = dict(signal=hashlib.sha256((path / "signal.cbor").read_bytes()).hexdigest(), runs=runs)
    return result


def write(output, traces):
    data = dict(revision=PIN, seed=SEED, patch=hashlib.sha256(PLUTUS.read_bytes()).hexdigest(), traces=traces)
    payload = json.dumps(data, sort_keys=True, separators=(",", ":")).encode()
    with output.open("wb") as file, gzip.GzipFile(filename="", fileobj=file, mode="wb", mtime=0) as stream:
        stream.write(payload)
    print(hashlib.sha256(payload).hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledger", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    ledger = args.ledger.resolve()
    # The two patches edit the same files. Check the second against the tree of the first.
    with tempfile.TemporaryDirectory() as temp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(temp) / "index"))
        subprocess.run(["git", "read-tree", PIN], cwd=ledger, env=env, check=True)
        subprocess.run(["git", "apply", "--cached", PATCH], cwd=ledger, env=env, check=True)
        base = subprocess.check_output(["git", "write-tree"], cwd=ledger, env=env, text=True).strip()
    binary = build(ledger, PLUTUS.read_text(), base)
    traces = {}
    for suite in suites(ledger):
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([binary, "--ignore-dot-hspec", "--jobs=1", "--seed", str(SEED),
                            "--match", f"/Conformance/Dijkstra/{suite}/", "--no-color"],
                           cwd=ledger, env=dict(os.environ, YANO_IMP_ROOT=root), check=True)
            traces.update(collect(Path(root), suite))
    write(args.output, traces)


if __name__ == "__main__":
    main()
