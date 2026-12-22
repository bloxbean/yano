#!/bin/bash
# ADR-066 reference evidence. This job does not exercise live PV12 application.
source "$(dirname "$0")/common.sh"
RUN=$SP/runs/dijkstra-reference-jvm
mkdir -p "$RUN" || exit 2
cd "$REPO" || exit 2

# Include local TCP V16 sessions. The isolated external transaction test is opt-in.
store_cases=(
    notifyAndFetchRetainedPairOnOneTcpConnection
    serverSessionNegotiatesBeforeDispatchingProtocol19
    runningRelayAcceptsV16TransactionsAndServesCertifiedData
    exactV16RepliesAndSparseWindows
    pipelinedRepliesRunOffLoopInOrderAndUseTheResponderMuxFlag
    responderRejectsLegacyPeersBitmapsQueueOverflowAndLateCompletions
    offersOnlyRetainedPairsAndRechecksRollback
    notificationWindowRepliesInOrderAndCancelsOnlyUnusedCredits
    staleCertifiedTipRemainsFetchableWithoutAnOffer
    endorserReferenceMapsMustBeNonemptyAndFitTheLedgerIndex
    quietNotifyQuitCancelsOnceAndDropsLateCompletions
    rocksRestartAndRollback
    pruneAndRestoreKeepCompanionWithItsCertifier
    ordinaryBodyNeedsNoResolver
    aCanonicalMutationDuringPointResolutionInvalidatesTheReply
    memoryRollback
)
store_filters=()
for method in "${store_cases[@]}"; do
    store_filters+=(--tests "*EndorserStoreTest.$method")
done

if ! ./gradlew --console=plain :ledger-state:test --tests '*DijkstraAccountsTest' \
    --tests '*DijkstraPoolRewardsTest' --tests '*LeiosStakeSnapshotTest' \
    :ledger-rules:test --tests '*JavaEngineFactoriesTest' --tests '*ConwayRuleSetManifestTest' \
    --tests '*DijkstraWitnessNeedsTest' --tests '*ScriptIntegrityTest' --tests '*PlutusScriptDecoderTest' \
    :runtime:test --tests '*MusashiDijkstraTest' --tests '*DijkstraBlockTest' --tests '*DijkstraDirectTest' --tests '*EraBoundaryTest' \
    --tests '*LeiosVoteSignerTest' --tests '*ProtocolParamsMapperTest' "${store_filters[@]}" --tests '*LeiosCommitteeTest' \
    --tests '*EndorserCandidateTest.reproduceAnnouncementInExecutionOrder' \
    --tests '*EndorserCandidateTest.checksTheWholeEndorserExecutionBudgetBeforeCommittingReferences' \
    --tests '*EndorserCandidateTest.unsupportedProductionCannotSelectOrStoreHeaders' \
    --tests '*ServeSubsystemTest' --tests '*DefaultUtxoStoreTest.dijkstra*' \
    :testkit:dijkstraDevnetTest; then
    echo "VERDICT: FAIL (Dijkstra reference suite)"
    exit 1
fi

# Do not count a skipped or absent reference as evidence.
if ! python3 - "$RUN" "${store_cases[@]}" <<'PY'
from pathlib import Path
import shutil
import sys
import xml.etree.ElementTree as ET

out = Path(sys.argv[1])
for module, task, suites in [
    ("ledger-state", "test", ["DijkstraAccountsTest", "DijkstraPoolRewardsTest", "LeiosStakeSnapshotTest"]),
    ("ledger-rules", "test", ["JavaEngineFactoriesTest", "ConwayRuleSetManifestTest", "DijkstraWitnessNeedsTest",
                              "ScriptIntegrityTest", "PlutusScriptDecoderTest"]),
    ("runtime", "test", ["MusashiDijkstraTest", "DijkstraBlockTest", "DijkstraDirectTest", "EraBoundaryTest", "ProtocolParamsMapperTest", "EndorserStoreTest",
                        "LeiosCommitteeTest", "LeiosVoteSignerTest", "EndorserCandidateTest", "ServeSubsystemTest", "DefaultUtxoStoreTest"]),
    ("testkit", "dijkstraDevnetTest", ["DijkstraDevnetTest"]),
]:
    root = Path(module, "build/test-results", task)
    for suite in suites:
        path, = root.glob(f"TEST-*.{suite}.xml")
        result = ET.parse(path).getroot()
        if int(result.get("tests")) < (2 if suite == "DijkstraDevnetTest" else 1) or any(
                int(result.get(key)) for key in ("skipped", "failures", "errors")):
            sys.exit(f"Missing or unsuccessful cases in {suite}")
        if suite == "EndorserStoreTest":
            ran = {case.get("name").split("(")[0] for case in result.findall("testcase")}
            missing = set(sys.argv[2:]) - ran
            if missing:
                sys.exit(f"Missing store checks: {sorted(missing)}")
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
