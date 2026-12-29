"""Inventory directly invoked Dijkstra Imp suites and flag upstream changes for review."""
import argparse
import re
import subprocess
import sys

PIN = "7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f"
IMP = "eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp"
CONF = "libs/cardano-ledger-conformance"
RUNNER = CONF + "/test/Test/Cardano/Ledger/Conformance"


def git(repo, *args):
    return subprocess.check_output(["git", "-C", repo, *args], text=True).strip()


def suites(repo, commit, runner):
    source = git(repo, "show", f"{commit}:{runner}")
    imports = re.findall(
        r"^import (?:qualified )?Test\.Cardano\.Ledger\.(\w+)\.Imp\.(\w+Spec)(?: qualified)? as (\w+)$",
        source, re.MULTILINE)
    called = set(re.findall(r"^\s*(\w+)\.spec\b", source, re.MULTILINE))
    if runner == IMP + ".hs":
        called.discard("ConwayImp")  # The implementation suite recursively includes earlier eras.
    if not called or called != {alias for _, _, alias in imports}:
        raise ValueError(f"Review the suite registration syntax in {runner} at {commit}")
    return {f"eras/{era.lower()}/impl/testlib/Test/Cardano/Ledger/{era}/Imp/{name}.hs"
            for era, name, alias in imports}


def inventory(repo, ref):
    commit = git(repo, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}")
    files = set(git(repo, "ls-tree", "-r", "--name-only", commit, "--", "eras", CONF).splitlines())
    runners = files.intersection({RUNNER + "/Imp/Dijkstra.hs", RUNNER + "/Dijkstra/Imp.hs"})
    if len(runners) != 1:
        raise ValueError(f"Expected one Dijkstra Imp conformance runner at {commit}")
    direct = suites(repo, commit, runners.pop())
    implementation = suites(repo, commit, IMP + ".hs")
    missing = (direct | implementation) - files
    if missing:
        raise ValueError(f"Missing suite sources at {commit}: {sorted(missing)}")
    local = {p for p in files if p.startswith(IMP + "/") and p.endswith("Spec.hs")}
    print(commit)
    for label, paths in (("Dijkstra conformance", direct & local),
                         ("Inherited conformance", direct - local),
                         ("Implementation only", implementation - direct),
                         ("Check registration", local - direct - implementation)):
        if paths:
            names = sorted(p.split("/")[1] + "/" + p.split("/")[-1][:-7] for p in paths)
            print(f"{label} ({len(paths)}): " + " ".join(names))
    return commit, direct


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", help="local IntersectMBO/cardano-ledger Git checkout")
    parser.add_argument("--compare", help="also inspect this revision and exit 1 on drift")
    args = parser.parse_args()
    repo = args.repository
    base, original = inventory(repo, PIN)
    if args.compare:
        tip, current = inventory(repo, args.compare)
        changes = git(repo, "diff", "--name-status", base, tip, "--", *sorted(original | current),
                      "eras/dijkstra/impl/testlib", "eras/dijkstra/impl/test",
                      CONF + "/test", CONF + "/src", "cabal.project")
        if changes:
            print(changes)
            return 1
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, subprocess.CalledProcessError) as exc:
        print(f"Inventory failed: {exc}", file=sys.stderr)
        sys.exit(2)
