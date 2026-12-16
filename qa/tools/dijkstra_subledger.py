"""Build source-derived SUBLEDGER examples. This does not execute Haskell."""
import hashlib
import json
import re
import subprocess
import sys

import cbor2
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

from dijkstra_imp import IMP, PIN

SOURCE = IMP + "/SubLedgerSpec.hs"
DIGEST = "c092b710ed6097a5a2b939115070398220f9792696f8cd874ecf4a38cc4dfadc"
TREASURY = 1_000_000_000_000
COIN = 10_000_000
KEY = Ed25519PrivateKey.from_private_bytes(b"\x42" * 32)  # MutationWorld DEV_42


def witness(body):
    tx_id = hashlib.blake2b(cbor2.dumps(body), digest_size=32).digest()
    return {0: [[KEY.public_key().public_bytes_raw(), KEY.sign(tx_id)]]}


def example(name, fields, mismatches, valid=True):
    # Each member spends a separate key input. The parent pays the aggregate balance as fees.
    inputs = [[bytes([i]) * 32, 0] for i in range(1, len(fields) + 2)]
    children = []
    for tx_in, field in zip(inputs, fields):
        child = {0: [tx_in], 1: [], **field}
        children.append([child, witness(child), None])
    donated = sum(field.get(22, 0) for field in fields)
    fee = COIN * len(inputs) - donated
    parent = {0: [inputs[-1]], 1: [], 2: fee, 23: children}
    tx = cbor2.dumps([parent, witness(parent), None, valid])  # W49 in-block order
    return dict(name=name, txCborHex=tx.hex(), inputs=[ref.hex() for ref, _ in inputs],
                mismatchedDeclarations=mismatches, donation=donated, fee=fee)


def main(repo):
    source = subprocess.check_output(["git", "-C", repo, "show", f"{PIN}:{SOURCE}"])
    if hashlib.sha256(source).hexdigest() != DIGEST:
        raise ValueError("Review the source scenarios before regenerating")
    names = re.findall(r'^\s*it "([^"]+)"', source.decode(), re.MULTILINE)
    first, both, equal, donated, invalid = names
    one, two = TREASURY + 1, TREASURY + 2
    cases = [
        example(first, [{21: one}], [one]),
        example(both, [{21: one}, {21: two}], [one, two]),
        example(equal, [{21: TREASURY}], []),
        example(donated, [{22: 1000}, {21: TREASURY}], []),
        example(invalid, [{21: one}], [one], valid=False),
    ]
    # Isolate the second mismatch because the Yano API only returns the first failure.
    control = example("Only the second declaration is wrong", [{21: TREASURY}, {21: two}], [two])
    print(json.dumps(dict(origin="source-port", revision=PIN, source=SOURCE, sourceSha256=DIGEST,
                          treasury=TREASURY, inputCoin=COIN, cases=cases, control=control), indent=2))


if __name__ == "__main__":
    main(sys.argv[1])
