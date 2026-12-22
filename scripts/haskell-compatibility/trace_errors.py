"""Read a running cardano-node trace, accounting for zero-valued 11.3 mux counters."""
import json
import re
import sys

SUSPECT = re.compile("error|invalid|reject", re.I)
IGNORED = re.compile("Node configuration|EKGView|TraceNoLedgerView")
COUNTERS = ("otherErrors", "protocolErrors", "readErrors", "writeErrors", "miniProtocolFailures")


def is_error(line):
    if not SUSPECT.search(line) or IGNORED.search(line):
        return False
    if "Net.Mux.Counters." in line:
        try:
            event = json.loads(line)
        except ValueError:
            return True
        if event.get("ns") in ("Net.Mux.Counters.Local", "Net.Mux.Counters.Remote") and event.get("sev") == "Info":
            data = event["data"]
            return (any(data.get(k) != 0 for k in COUNTERS)
                    or bool(data.get("miniProtocolFailuresByProtocol"))
                    or any(SUSPECT.search(k) and k not in COUNTERS for k in data))
    return True


if __name__ == "__main__":
    with open(sys.argv[1], errors="replace") as trace:
        for row in trace:
            if is_error(row):
                print(row.rstrip())
