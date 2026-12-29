"""Check W49a execution costs with cardano-cli against the immutable point at block 31368."""
import json
import subprocess
from pathlib import Path

import cbor2

FIXTURES = Path(__file__).resolve().parents[2] / "ledger-conformance/src/test/resources/dijkstra/musashi-w49"


def query(name, *args):
    return subprocess.check_output(["cardano-cli", "dijkstra", "query", name, "--testnet-magic", "164",
                                    "--immutable-tip", *args])


def check_point():
    tip = json.loads(query("tip"))
    if tip["block"] != 31368 or tip["hash"] != "3f1ba65e8c03faa17fb45822f88536d024215e700c22830346e2f596bbaea229":
        raise ValueError("Expected W49a immutable block 31368")


def check_costs(name, cbor_hex, expected):
    envelope = dict(type="Tx DijkstraEra", description="", cborHex=cbor_hex)
    tx_file = Path(name + ".json")
    tx_file.write_text(json.dumps(envelope))
    raw = subprocess.check_output([
        "cardano-cli", "dijkstra", "transaction", "calculate-plutus-script-cost", "offline",
        "--start-time-utc", "2026-12-03T00:00:00Z", "--era-history-file", "history.json",
        "--utxo-file", "inputs.json", "--protocol-params-file", "parameters.json", "--tx-file", str(tx_file)
    ])
    actual = [dict(scriptHash=row["scriptHash"], **row["executionUnits"]) for row in json.loads(raw)]
    # The CLI returns only hashes and costs. Keep repeated uses of a script.
    def key(cost):
        return cost["scriptHash"], cost["memory"], cost["steps"]

    if sorted(actual, key=key) != sorted(expected, key=key):
        raise ValueError(f"Unexpected execution costs for {name}: {actual}")
    print(name, len(actual), "matched")


def main():
    if any(Path.cwd().iterdir()):
        raise ValueError("Run in an empty output directory")
    tx = (FIXTURES / "tx-32189ae4.cbor").read_bytes()
    if tx[0] != 0x84 or tx[-1] != 0xf5:
        raise ValueError("Expected four-item Dijkstra block encoding with a true validity flag")
    body = cbor2.loads(tx)[0]
    filters = []
    for field in (0, 13, 18):
        for tx_id, index in body[field]:
            filters.extend(["--tx-in", f"{tx_id.hex()}#{index}"])
    check_point()
    Path("history.json").write_bytes(query("era-history"))
    Path("inputs.json").write_bytes(query("utxo", *filters, "--output-json"))
    check_point()
    Path("parameters.json").write_bytes((FIXTURES / "parameters-14.json").read_bytes())
    costs = json.loads((FIXTURES / "costs-31368.json").read_bytes())
    # Submit the original three fields unchanged, removing only the block validity flag.
    check_costs("historical", "83" + tx[1:-1].hex(), costs["historical"])
    for case in costs["mint"]:
        check_costs(f"mint-{case['language']}", case["cborHex"], [case["expected"]])


if __name__ == "__main__":
    main()
