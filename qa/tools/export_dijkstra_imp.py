"""Export the pinned W49 Dijkstra Imp scenarios from a patched cardano-ledger checkout."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

from dijkstra_imp import PIN, git

PATCH = Path(__file__).resolve().parents[1] / "haskell/w49-imp.patch"
TARGET = "cardano-ledger-conformance:test:tests"
SUITES = ("SUBLEDGER", "SUBUTXO", "SUBUTXOW")
SEED = 490012


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def ordered(root):
    for index in range(len(list(root.iterdir()))):
        path = root / str(index)
        if not path.is_dir():
            raise ValueError(f"Missing step or example {path}")
        yield path


def transition(path, blobs):
    rule = (path / "rule").read_text()
    if rule not in ("LEDGER", "NEWEPOCH"):
        raise ValueError(f"Unexpected rule {rule}")
    expected = (path / "expected-exception").read_text()
    if expected not in ("True", "False"):
        raise ValueError(f"Invalid formal exception flag at {path}")
    formal = (path / "formal").read_text()
    if formal not in ("normalized state", "both rejected") and not (
            expected == "True" and formal in ("translation failed", "difference")):
        raise ValueError(f"Unexpected formal outcome {formal} at {path}")
    files = {"context", "env", "before", "signal"}
    if rule == "LEDGER":
        files.add("utxo-before")
    if (path / "after.cbor").exists():
        files.add("after")
        if rule == "LEDGER":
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
        refs[name] = sha256(data)
        blobs[refs[name]] = data.hex()
    return dict(rule=rule, formal=formal, expectedException=expected == "True", globals=(path / "globals").read_text(),
                failures=failures, cbor=refs)


def collect(root, suite, blobs):
    examples = []
    for item in ordered(root):
        labels = (item / "path").read_text().splitlines()
        if labels[:4] != ["Conformance", "Dijkstra", "Imp", suite]:
            raise ValueError(f"Unexpected example {labels}")
        status = (item / "status").read_text()
        if status != "Success" and not status.startswith("Pending "):
            raise ValueError(f"Failed example {labels} with status {status}")
        steps = [transition(step, blobs) for step in ordered(item / "steps")]
        examples.append(dict(path=labels, status=status, steps=steps))
    if not any(example["steps"] for example in examples):
        raise ValueError(f"No transitions captured for {suite}")
    return examples


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ledger", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    ledger = args.ledger.resolve()
    if git(ledger, "rev-parse", "HEAD") != PIN:
        parser.error("Check out the pinned W49 ledger first")
    diff = git(ledger, "diff", "--no-color", "--no-ext-diff", "--abbrev=10",
               "--src-prefix=a/", "--dst-prefix=b/", "-U3", "HEAD")
    if "\n".join(line.rstrip() for line in diff.splitlines()) != PATCH.read_text().strip():
        parser.error("Expected only the W49 export patch in the ledger checkout")
    flags = ["--disable-optimization", "--disable-benchmarks", "--ghc-options=-Wwarn"]
    subprocess.run(["cabal", "build", TARGET, *flags], cwd=ledger, check=True)
    binary = subprocess.check_output(["cabal", "list-bin", TARGET, *flags], cwd=ledger, text=True).strip()
    blobs = {}
    examples = []
    for suite in SUITES:
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([binary, "--ignore-dot-hspec", "--jobs=1", "--seed", str(SEED),
                            "--match", f"/Conformance/Dijkstra/Imp/{suite}/"],
                           cwd=ledger, env=dict(os.environ, YANO_IMP_ROOT=root), check=True)
            examples.extend(collect(Path(root), suite, blobs))
    corpus = dict(revision=PIN, patch=sha256(PATCH.read_bytes()), seed=SEED, examples=examples, blobs=blobs)
    data = json.dumps(corpus, sort_keys=True, separators=(",", ":")).encode()
    args.output.write_bytes(gzip.compress(data, mtime=0))
    print(f"{len(examples)} examples, {sum(len(e['steps']) for e in examples)} steps, SHA-256 {sha256(data)}")


if __name__ == "__main__":
    main()
