"""Export the pinned W49 Dijkstra Imp scenarios from a patched cardano-ledger checkout."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import struct
import subprocess
import tempfile

from dijkstra_imp import PIN, RUNNER, git

PATCH = Path(__file__).resolve().parents[1] / "haskell/w49-imp.patch"
TARGET = "cardano-ledger-conformance:test:tests"
IMPLEMENTATION = ("BBODY", "EB", "EPOCH", "LEDGERS", "LEIOSCERT", "SNAP", "UTXOS", "POOL")
SEED = 490012


def suites(ledger):
    source = git(ledger, "show", f"{PIN}:{RUNNER}/Imp/Dijkstra.hs")
    formal = re.findall(r"^\s*(\w+)\.spec$", source, re.MULTILINE)
    if len(set(formal)) != 42:
        raise ValueError("Review the W49 conformance registrations")
    return ["Imp/" + name for name in formal] + ["Implementation/" + name for name in IMPLEMENTATION]


def ordered(root):
    for index in range(len(list(root.iterdir()))):
        path = root / str(index)
        if not path.is_dir():
            raise ValueError(f"Missing step or example {path}")
        yield path


def transition(path, implementation):
    rule = (path / "rule").read_text()
    if rule not in ("LEDGER", "NEWEPOCH"):
        raise ValueError(f"Unexpected rule {rule}")
    expected = (path / "expected-exception").read_text()
    if expected not in ("True", "False"):
        raise ValueError(f"Invalid formal exception flag at {path}")
    formal = (path / "formal").read_text()
    if implementation:
        if formal != "implementation only":
            raise ValueError(f"Unexpected formal outcome {formal} at {path}")
    elif formal not in ("normalized state", "both rejected") and not (
            expected == "True" and formal in ("translation failed", "difference")):
        raise ValueError(f"Unexpected formal outcome {formal} at {path}")
    files = {"context", "env", "before", "signal", "utxo-before"}
    if (path / "after.cbor").exists():
        files.add("after")
        files.add("utxo-after")
        failures = []
    else:
        files.add("failures")
        failures = (path / "failures.txt").read_text().splitlines()
        if not failures or rule != "LEDGER":
            raise ValueError(f"Missing result at {path}")
    if {p.stem for p in path.glob("*.cbor")} != files:
        raise ValueError(f"Inconsistent transition files at {path}")
    refs = {}
    for name in sorted(files):
        data = (path / (name + ".cbor")).read_bytes()
        if not data:
            raise ValueError(f"Empty {name} at {path}")
        refs[name] = data
    return dict(rule=rule, formal=formal, expectedException=expected == "True", globals=(path / "globals").read_text(),
                failures=failures, cbor=refs)


def write_suite(root, suite, output):
    digest = hashlib.sha256()
    target = output / (suite.replace("/", "-") + ".bin.zst")
    examples = steps = 0
    # Length-prefixed JSON headers followed by raw CBOR fields in header order.
    with subprocess.Popen(["zstd", "-q", "-f", "-5", "--long=25", "-o", target],
                          stdin=subprocess.PIPE) as compressor:
        def send(data):
            digest.update(data)
            compressor.stdin.write(data)

        def emit(record):
            fields = record.pop("cbor", {})
            if fields:
                record["cbor"] = {key: len(value) for key, value in fields.items()}
            header = json.dumps(record, sort_keys=True, separators=(",", ":")).encode()
            send(struct.pack(">I", len(header)))
            send(header)
            for key in sorted(fields):
                send(fields[key])

        for item in ordered(root):
            labels = (item / "path").read_text().splitlines()
            if labels[:4] != ["Conformance", "Dijkstra", *suite.split("/")]:
                raise ValueError(f"Unexpected example {labels}")
            status = (item / "status").read_text()
            if status != "Success" and not status.startswith("Pending "):
                raise ValueError(f"Failed example {labels} with status {status}")
            paths = list(ordered(item / "steps"))
            emit(dict(path=labels, status=status, steps=len(paths)))
            examples += 1
            for step in paths:
                emit(transition(step, suite.startswith("Implementation/")))
                steps += 1
    if compressor.returncode or not examples:
        raise ValueError(f"Export failed for {suite}")
    print(f"{suite} {examples} examples, {steps} steps", flush=True)
    return dict(suite=suite, examples=examples, steps=steps, sha256=digest.hexdigest())


def manifest(output, results):
    data = dict(revision=PIN, patch=hashlib.sha256(PATCH.read_bytes()).hexdigest(), seed=SEED, suites=results)
    (output / "manifest.json").write_text(json.dumps(data, indent=2) + "\n")


def build(ledger, expected, base="HEAD"):
    if git(ledger, "rev-parse", "HEAD") != PIN:
        raise ValueError("Check out the pinned W49 ledger first")
    diff = git(ledger, "diff", "--no-color", "--no-ext-diff", "--abbrev=10",
               "--src-prefix=a/", "--dst-prefix=b/", "-U3", base)
    if "\n".join(line.rstrip() for line in diff.splitlines()) != expected.strip():
        raise ValueError("Expected only the W49 export patch in the ledger checkout")
    flags = ["--disable-optimization", "--disable-benchmarks", "--ghc-options=-Wwarn"]
    subprocess.run(["cabal", "build", TARGET, *flags], cwd=ledger, check=True)
    binary = subprocess.check_output(["cabal", "list-bin", TARGET, *flags], cwd=ledger, text=True).strip()
    return binary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledger", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    ledger = args.ledger.resolve()
    binary = build(ledger, PATCH.read_text())
    # The two maxPool properties compare the implementation and the formal spec directly.
    subprocess.run([binary, "--ignore-dot-hspec", "--jobs=1", "--seed", str(SEED),
                    "--match", "/Conformance/Dijkstra/Spec/", "--no-color"], cwd=ledger, check=True)
    args.output.mkdir(parents=True, exist_ok=True)
    results = []
    for suite in suites(ledger):
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([binary, "--ignore-dot-hspec", "--jobs=1", "--seed", str(SEED),
                            "--match", f"/Conformance/Dijkstra/{suite}/", "--no-color"],
                           cwd=ledger, env=dict(os.environ, YANO_IMP_ROOT=root), check=True)
            results.append(write_suite(Path(root), suite, args.output))
    manifest(args.output, results)


if __name__ == "__main__":
    main()
