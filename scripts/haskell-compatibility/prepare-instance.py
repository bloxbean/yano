"""Configure a private follower after Yano has finalized the devnet genesis files."""
import hashlib
import json
import sys
from pathlib import Path

source, target = map(Path, sys.argv[1:3])
config = json.loads(source.read_text())
if config.get("UseTraceDispatcher"):
    # 11.3 validates the genesis hashes at startup. Time shifts change the input bytes.
    for era in ("Byron", "Shelley", "Alonzo", "Conway", "Dijkstra"):
        data = (target.parent / config[era + "GenesisFile"]).read_bytes()
        if era == "Byron":
            # Byron hashes canonical JSON, later eras hash the exact file bytes.
            data = json.dumps(json.loads(data), sort_keys=True, separators=(",", ":")).encode()
        config[era + "GenesisHash"] = hashlib.blake2b(data, digest_size=32).hexdigest()
else:
    config["hasEKG"] = int(sys.argv[3])
    config["hasPrometheus"] = ["127.0.0.1", int(sys.argv[4])]
target.write_text(json.dumps(config, indent=2) + "\n")
