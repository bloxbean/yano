#!/bin/bash
# Shared helpers for the release-QA harness (see qa/README.md).
# Isolation rules: developer nodes commonly hold 7070/13337, 7079/18337, 3002,
# 31000/32000 and their Prometheus ports. The harness uses its own ports below,
# never kills by port, and only kills PIDs it started (tracked in $PIDFILE).

REPO=${REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}
QA_MAGIC=42
QA_HOME=${QA_HOME:-$REPO/qa/work}
QA_BIN=${QA_BIN:-$QA_HOME/bin}          # yano.jar and native-dist/ from the build step
SP=${SP:-$QA_HOME}                      # runs/ and pids.txt for the current run
JAR=${JAR:-$QA_BIN/yano.jar}
NATIVE=${NATIVE:-$(ls -d "$QA_BIN"/native-dist/yano-native-*/yano 2>/dev/null | head -1)}
if [ -z "${JAVA:-}" ]; then
  if [ -n "${JAVA_HOME:-}" ]; then JAVA=$JAVA_HOME/bin/java; else JAVA=java; fi
fi
HASKELL_NODE_DIR=${HASKELL_NODE_DIR:-$REPO/test-data-dir/haskell-node}

# Overridable for a manual run next to nodes that hold these ports (release-qa uses the defaults).
HTTP_A=${HTTP_A:-7171}
N2N_A=${N2N_A:-13441}
HTTP_B=${HTTP_B:-7172}
N2N_B=${N2N_B:-13442}
HS_PORT=${HS_PORT:-3103}
HS_EKG=12889
HS_PROM=12899

# Log lines that mean a native-image gap (missing reachability metadata, unsupported feature, a service provider
# that cannot be loaded, a JNI library not loaded at run time). JVM runs are checked with the same pattern.
NATIVE_IMAGE_ERRORS='NoClassDefFoundError|ClassNotFoundException|UnsupportedFeature|Missing(Reflection|Resource|JNI|Foreign)Registration|UnsatisfiedLinkError|ServiceConfigurationError|InvalidDefinitionException'

PIDFILE=${PIDFILE:-$SP/pids.txt}
mkdir -p "$SP"

log() { echo "[$(date +%H:%M:%S)] $*"; }

track_pid() { echo "$1 $2" >> "$PIDFILE"; }

kill_tracked() {
  [ -f "$PIDFILE" ] || return 0
  while read -r pid name; do
    if kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null
      for _ in 1 2 3 4 5 6 7 8 9 10; do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
      kill -9 "$pid" 2>/dev/null
      log "killed $name ($pid)"
    fi
  done < "$PIDFILE"
  rm -f "$PIDFILE"
}

assert_ports_free() {
  for p in "$@"; do
    if lsof -nP -iTCP:"$p" -sTCP:LISTEN >/dev/null 2>&1; then
      echo "PORT $p IS BUSY" >&2; lsof -nP -iTCP:"$p" -sTCP:LISTEN >&2; return 1
    fi
  done
}

# start_yano <mode jvm|native> <run_dir> <http_port> <n2n_port> <logfile> [extra -D args...]
# Runs with cwd=app/ (devnet profile resolves key files relative to it) but every
# mutable path (chainstate, history, log file) is pointed into run_dir.
start_yano() {
  local mode=$1 run=$2 http=$3 n2n=$4 out=$5; shift 5
  mkdir -p "$run"
  local common=(-Dquarkus.http.port=$http -Dyano.server.port=$n2n
    -Dyano.storage.path=$run/chainstate -Dyano.history.dir=$run/history
    -Dquarkus.log.file.path=$run/yano-file.log)
  cd "$REPO/app" || return 1
  if [ "$mode" = native ]; then
    "$NATIVE" "${common[@]}" "$@" > "$out" 2>&1 &
  else
    "$JAVA" "${common[@]}" "$@" -jar "$JAR" > "$out" 2>&1 &
  fi
  YANO_PID=$!
  cd - >/dev/null
  track_pid $YANO_PID "yano-$mode-$http"
  log "started yano $mode pid=$YANO_PID http=$http n2n=$n2n"
}

wait_ready() { # <http_port> <timeout_s>
  local t=${2:-60}
  for i in $(seq 1 "$t"); do
    curl -sf "http://localhost:$1/q/health/ready" >/dev/null 2>&1 && { log "ready on $1 after ${i}s"; return 0; }
    sleep 1
  done
  log "NOT READY on $1 after ${t}s"; return 1
}

yano_tip() { curl -s "http://localhost:$1/api/v1/node/tip"; }

# Prepare an isolated Haskell node dir: bin symlinked, config copied, ports patched.
prepare_haskell() { # <hs_dir> <yano_n2n_port> <genesis_dir>
  local hs=$1 yport=$2 gdir=$3 src=$HASKELL_NODE_DIR
  rm -rf "$hs"; mkdir -p "$hs/files" "$hs/db"
  ln -s "$src/bin" "$hs/bin"
  cp "$src/tip.sh" "$hs/"
  cp "$src/files/dijkstra-genesis.json" "$hs/files/"
  for g in shelley byron alonzo conway; do cp "$gdir/$g-genesis.json" "$hs/files/"; done
  python3 "$REPO/scripts/haskell-compatibility/prepare-instance.py" \
    "$src/configuration.json" "$hs/configuration.json" "$HS_EKG" "$HS_PROM" || return 1
  sed "s/13337/$yport/g" "$src/files/topology.json" > "$hs/files/topology.json"
}

start_haskell() { # <hs_dir> <logfile> [producer options...]
  cd "$1" || return 1
  ./bin/cardano-node run --topology files/topology.json --database-path db \
    --socket-path db/node.socket --host-addr 127.0.0.1 --port $HS_PORT \
    --config configuration.json "${@:3}" > "$2" 2>&1 &
  HS_PID=$!
  cd - >/dev/null
  track_pid $HS_PID "haskell-$HS_PORT"
  log "started haskell pid=$HS_PID port=$HS_PORT"
}

# Relative socket path: the absolute scratchpad path exceeds macOS's 104-byte sun_path limit.
hs_tip() { (cd "$1" && CARDANO_NODE_SOCKET_PATH=db/node.socket ./bin/cardano-cli query tip --testnet-magic "$QA_MAGIC" 2>/dev/null); }

# The 12.0.0 scenarios fund an ephemeral key only on their private chain.
prepare_dijkstra_fixture() {
  "$HASKELL_NODE_DIR/bin/cardano-node" --version > "$RUN/version.txt"
  "$CLI" --version > "$RUN/cli-version.txt"
  local revision=d9ee5c7aae585c611c1f16111da100955451b998
  grep -qx "git rev $revision" "$RUN/version.txt" &&
    grep -qx "git rev $revision" "$RUN/cli-version.txt" &&
    grep -qx 'software tag 0x000c0010 - 786448' "$RUN/version.txt" &&
    cmp -s "$HASKELL_NODE_DIR/files/dijkstra-genesis.json" "$REPO/app/config/network/devnet-dijkstra/dijkstra-genesis.json" || {
    echo "VERDICT: BLOCKED (requires cardano-node 12.0.0 and its genesis)"; exit 2;
  }
  umask 077
  KEYS=$(mktemp -d)
  trap 'set +e; kill_tracked; rm -rf "$KEYS"' EXIT
  "$CLI" address key-gen --verification-key-file "$KEYS/pay.vkey" --signing-key-file "$KEYS/pay.skey"
  PAYMENT=$("$CLI" address key-hash --payment-verification-key-file "$KEYS/pay.vkey")
  ADDR=$("$CLI" address build --payment-verification-key-file "$KEYS/pay.vkey" --testnet-magic "$QA_MAGIC")
}

# query targets the Haskell node whose ledger is authoritative for this scenario.
capture_dijkstra_ledger() {
  local tag=$1
  curl -fsS "$API/epochs/latest/parameters" > "$RUN/$tag-params.json"
  curl -fsS "$API/node/epoch-nonce" > "$RUN/$tag-nonce.json"
  query protocol-parameters > "$RUN/$tag-reference.json"
  query protocol-state > "$RUN/$tag-protocol.json"
  query ledger-state > "$RUN/$tag-ledger.json"
  curl -fsS "$API/epochs/latest/adapot" > "$RUN/$tag-pots.json"
  curl -fsS "$API/accounts/registrations" > "$RUN/$tag-accounts.json"
}

# Validate a private chain from genesis with strict Praos and opcert checks.
dijkstra_issuer_keys() {
  local dir=$1
  mkdir -p "$dir"
  "$CLI" dijkstra node key-gen --cold-verification-key-file "$dir/cold.vkey" --cold-signing-key-file "$dir/cold.skey" \
    --operational-certificate-issue-counter-file "$dir/op.count"
  for algorithm in VRF BLS; do
    "$CLI" dijkstra node key-gen-"$algorithm" --verification-key-file "$dir/$algorithm.vkey" --signing-key-file "$dir/$algorithm.skey"
  done
  "$CLI" dijkstra node key-gen-KES --verification-key-file "$dir/KES.vkey" --signing-key-file "$dir/KES.skey"
  "$CLI" dijkstra node issue-op-cert --kes-verification-key-file "$dir/KES.vkey" --cold-signing-key-file "$dir/cold.skey" \
    --operational-certificate-issue-counter-file "$dir/op.count" --kes-period 0 --out-file "$dir/op.cert"
  "$CLI" dijkstra stake-address key-gen --verification-key-file "$dir/owner.vkey" --signing-key-file "$dir/owner.skey"
  POOL=$("$CLI" dijkstra stake-pool id --cold-verification-key-file "$dir/cold.vkey" --output-hex)
  VRF=$("$CLI" dijkstra node key-hash-VRF --verification-key-file "$dir/VRF.vkey")
}

start_dijkstra_relay() { # run directory, HTTP port, N2N port, upstream port
  local era genesis_options
  genesis_options=()
  for era in byron shelley alonzo conway dijkstra; do
    genesis_options+=("-Dyano.genesis.$era-genesis-file=$HS/files/$era-genesis.json")
  done
  start_yano "$MODE" "$1" "$2" "$3" "$1/yano.log" \
    -Dquarkus.http.host=127.0.0.1 -Dyano.genesis.protocol-parameters-file= \
    -Dyano.upstream.validation.level=praos-ledger -Dyano.upstream.validation.opcert-counter-mode=strict \
    -Dyano.upstream.validation.start.mode=immediate -Dyano.upstream.validation.start.slot=-1 \
    -Dyano.upstream.validation.start.hash= -Dyano.relay.connection.source-port-reuse=false \
    -Dyano.network=custom-"$QA_MAGIC" -Dyano.remote.protocol-magic="$QA_MAGIC" \
    -Dyano.remote.host=127.0.0.1 -Dyano.remote.port="$4" -Dyano.server.enabled=true \
    -Dyano.validation.engine=java-julc "${genesis_options[@]}" "${@:5}" \
    -Dyano.genesis.shelley-genesis-hash="$(jq -r .ShelleyGenesisHash "$HS/configuration.json")" \
    -Dyano.genesis.dijkstra-genesis-hash="$(jq -r .DijkstraGenesisHash "$HS/configuration.json")"
}
