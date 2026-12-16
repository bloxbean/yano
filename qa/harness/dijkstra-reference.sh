#!/bin/bash
# ADR-066 reference evidence. This job does not exercise live PV12 application.
source "$(dirname "$0")/common.sh"
RUN=$SP/runs/dijkstra-reference-jvm
mkdir -p "$RUN" || exit 2
cd "$REPO" || exit 2

if ! ./gradlew --console=plain :ledger-state:test --tests '*DijkstraAccountsTest' \
    --tests '*DijkstraPoolRewardsTest' --tests '*LeiosStakeSnapshotTest' \
    :ledger-rules:test --tests '*JavaEngineFactoriesTest' --tests '*ConwayRuleSetManifestTest' \
    :runtime:test --tests '*DijkstraBlockTest' --tests '*EraBoundaryTest' \
    --tests '*ProtocolParamsMapperTest' --tests '*EndorserStoreTest' --tests '*LeiosCommitteeTest' \
    --tests '*EndorserCandidateTest.reproduceAnnouncementInExecutionOrder' \
    --tests '*EndorserCandidateTest.unsupportedProductionCannotSelectOrStoreHeaders' \
    --tests '*ServeSubsystemTest' --tests '*DefaultUtxoStoreTest.dijkstra*' \
    :testkit:dijkstraDevnetTest; then
    echo "VERDICT: FAIL (Dijkstra reference suite)"
    exit 1
fi

# Do not count a skipped or absent reference as evidence.
if ! python3 - "$RUN" <<'PY'
from pathlib import Path
import shutil
import sys
import xml.etree.ElementTree as ET

out = Path(sys.argv[1])
for module, task, suites in [
    ("ledger-state", "test", ["DijkstraAccountsTest", "DijkstraPoolRewardsTest", "LeiosStakeSnapshotTest"]),
    ("ledger-rules", "test", ["JavaEngineFactoriesTest", "ConwayRuleSetManifestTest"]),
    ("runtime", "test", ["DijkstraBlockTest", "EraBoundaryTest", "ProtocolParamsMapperTest", "EndorserStoreTest",
                        "LeiosCommitteeTest", "EndorserCandidateTest", "ServeSubsystemTest", "DefaultUtxoStoreTest"]),
    ("testkit", "dijkstraDevnetTest", ["DijkstraDevnetTest"]),
]:
    root = Path(module, "build/test-results", task)
    for suite in suites:
        path, = root.glob(f"TEST-*.{suite}.xml")
        result = ET.parse(path).getroot()
        if int(result.get("tests")) < (2 if suite == "DijkstraDevnetTest" else 1) or any(
                int(result.get(key)) for key in ("skipped", "failures", "errors")):
            sys.exit(f"Missing or unsuccessful cases in {suite}")
        shutil.copyfile(path, out / path.name)
        print(f"  PASS  {suite} ({result.get('tests')})")
for run in ("conway", "fork"):
    source = Path("testkit/build/dijkstra", run)
    files = ["before.cbor", "after.cbor", "version.txt", "genesis-sha256.json"]
    if run == "fork":
        files.extend(["spend.cbor", "replay.txt"])
    for name in files:
        shutil.copyfile(source / name, out / f"{run}-{name}")
PY
then
    echo "VERDICT: FAIL (incomplete Dijkstra evidence)"
    exit 1
fi
echo "VERDICT: PASS"
