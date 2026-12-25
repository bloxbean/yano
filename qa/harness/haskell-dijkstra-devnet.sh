#!/bin/bash
# Direct PV12 producers and voters, with cardano-node 12.0.0 validating from origin.
source "$(dirname "$0")/common.sh"
source "$(dirname "$0")/leios-common.sh"
set -eo pipefail
MODE=${1:-jvm}
SCENARIO=${2:-devnet}
case "$SCENARIO" in devnet|leios|mixed|multi|live|dual|cross|partition) ;; *) echo "Unknown Dijkstra scenario" >&2; exit 2 ;; esac
RUN=$SP/runs/haskell-dijkstra-$SCENARIO-$MODE
HS=$RUN/receiver
relay_source=$N2N_A
G=$RUN/genesis
BASE=$REPO/app/config/network
CLI=$HASKELL_NODE_DIR/bin/cardano-cli
API=http://127.0.0.1:$HTTP_A/api/v1
assert_ports_free "$HTTP_A" "$N2N_A" "$HS_PORT" || exit 2
mkdir -p "$G"
prepare_dijkstra_fixture
cp "$BASE"/devnet/pv10/{alonzo,conway}-genesis.json "$G/"
# The forecast window (3k/f) must accommodate the producer restart.
jq '.protocolConsts.k=40' "$BASE/devnet-dijkstra/byron-genesis.json" > "$G/byron-genesis.json"
jq --arg key "60$PAYMENT" '.securityParam=40 | .epochLength=400 | .initialFunds[$key]=5000000000' \
  "$BASE/devnet-dijkstra/shelley-genesis.json" > "$G/shelley-genesis.json"
# Each pool starts in Shelley genesis without BLS. The signed update must go through the ordinary mempool.
prepare_leios_pool() {
  assert_ports_free "$HTTP_B" "$N2N_B" || exit 2
  pool_keys "$KEYS"
  jq --arg pool "$POOL" --arg vrf "$VRF" --arg key "60$PAYMENT" '
    .staking.pools=(.staking.pools | to_entries | map(.key=$pool | .value.publicKey=$pool | .value.vrf=$vrf) | from_entries) |
    .staking.stake |= map_values($pool) | .securityParam=25 | .epochLength=250 | .initialFunds[$key]=5001000000' \
    "$G/shelley-genesis.json" > "$G/leios.json"
  mv "$G/leios.json" "$G/shelley-genesis.json"
  jq '.protocolConsts.k=25' "$G/byron-genesis.json" > "$G/leios.json"
  mv "$G/leios.json" "$G/byron-genesis.json"
  # Keep the immutable tip within the 3k/f forecast horizon of an election on the next epoch's first slots.
  local poll_ms=300
  if [ "$SCENARIO" = partition ]; then
    # Two successive elections must fit within the forecast from the immutable tip.
    poll_ms=150
    jq '.securityParam=48 | .epochLength=480' "$G/shelley-genesis.json" > "$G/elections.json"
    mv "$G/elections.json" "$G/shelley-genesis.json"
    jq '.protocolConsts.k=48' "$G/byron-genesis.json" > "$G/elections.json"
    mv "$G/elections.json" "$G/byron-genesis.json"
  fi
  if [ "$SCENARIO" = dual ] || [ "$SCENARIO" = cross ]; then
    # 27s of forecast covers the 14s vote and diffusion window plus the wait for a Praos leader.
    poll_ms=80
    jq '.activeSlotsCoeff=0.1 | .slotLength=0.1 | .securityParam=9 | .epochLength=900' "$G/shelley-genesis.json" > "$G/elections.json"
    mv "$G/elections.json" "$G/shelley-genesis.json"
    jq '.protocolConsts.k=9' "$G/byron-genesis.json" > "$G/elections.json"
    mv "$G/elections.json" "$G/byron-genesis.json"
  fi
  producer_args=(-Dyano.block-producer.vrf-skey-file="$KEYS/VRF.skey" -Dyano.block-producer.kes-skey-file="$KEYS/KES.skey"
    -Dyano.block-producer.opcert-file="$KEYS/op.cert" -Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey"
    -Dyano.block-producer.block-time-millis=$poll_ms)
  if [ "$SCENARIO" != leios ]; then
    pool_keys "$KEYS/second"
    SECOND_POOL=$POOL
    local owner
    owner=$("$CLI" dijkstra stake-address key-hash --stake-verification-key-file "$KEYS/second/owner.vkey")
    jq --arg pool "$POOL" --arg vrf "$VRF" --arg owner "$owner" --arg key "00$PAYMENT$owner" '
      .staking.pools[$pool]=(.staking.pools[] | .publicKey=$pool | .vrf=$vrf | .rewardAccount.credential.keyHash=$owner) |
      .staking.stake[$owner]=$pool | .initialFunds[$key]=300000000000' "$G/shelley-genesis.json" > "$G/mixed.json"
    mv "$G/mixed.json" "$G/shelley-genesis.json"
    local voter_port=$HS_PORT
    if [ "$SCENARIO" = cross ]; then
      # A second active issuer. Keep the default 14s election and space out Praos leaders.
      jq --arg key "00$PAYMENT$owner" '.initialFunds[$key]=10000000000' "$G/shelley-genesis.json" > "$G/elections.json"
      mv "$G/elections.json" "$G/shelley-genesis.json"
      receiver_args+=(--shelley-bls-key "$KEYS/second/BLS.skey" --shelley-vrf-key "$KEYS/second/VRF.skey"
        --shelley-kes-key "$KEYS/second/KES.skey" --shelley-operational-certificate "$KEYS/second/op.cert")
    elif [ "$SCENARIO" = live ] || [ "$SCENARIO" = mixed ]; then
      # At f=1 Praos elects even an unstaked issuer. Use nontrivial VRF elections and enough slots for 10k/f.
      jq '.activeSlotsCoeff=0.9 | .epochLength=300' "$G/shelley-genesis.json" > "$G/elections.json"
      mv "$G/elections.json" "$G/shelley-genesis.json"
      # 12.0.0 reads BLS keys only with leader credentials. The original devnet issuer has
      # no stake in this replacement genesis, so the Haskell node can vote without racing the RB issuer.
      cp "$BASE/devnet/vrf.skey" "$KEYS/receiver.vrf"
      chmod 600 "$KEYS/receiver.vrf"
      receiver_args+=(--shelley-bls-key "$KEYS/second/BLS.skey" --shelley-vrf-key "$KEYS/receiver.vrf"
        --shelley-kes-key "$BASE/devnet/kes.skey" --shelley-operational-certificate "$BASE/devnet/opcert.cert")
    else
      voter_port=$N2N_B
      if [ "$SCENARIO" = dual ]; then
        relay_args+=(-Dyano.block-producer.enabled=true -Dyano.block-producer.slot-leader-mode=true
          -Dyano.block-producer.vrf-skey-file="$KEYS/second/VRF.skey" -Dyano.block-producer.kes-skey-file="$KEYS/second/KES.skey"
          -Dyano.block-producer.opcert-file="$KEYS/second/op.cert")
      fi
      relay_args+=("-Dyano.block-producer.bls-skey-file=$KEYS/second/BLS.skey")
    fi
    producer_args+=("-Dyano.upstream.peers[0].host=127.0.0.1" "-Dyano.upstream.peers[0].port=$voter_port")
  fi
}
producer_args=()
receiver_args=()
relay_args=()
certificates=()
witnesses=()
if [ "$SCENARIO" != devnet ]; then prepare_leios_pool; fi
start_producer() {
  start_yano "$MODE" "$RUN" "$HTTP_A" "$N2N_A" "$RUN/$1.log" -Dquarkus.profile=devnet-dijkstra \
    -Dquarkus.http.host=127.0.0.1 -Dyano.genesis.shelley-genesis-file="$G/shelley-genesis.json" \
    -Dyano.genesis.byron-genesis-file="$G/byron-genesis.json" "${producer_args[@]}"
  wait_ready "$HTTP_A" 45
}
launch_relay() {
  start_dijkstra_relay "$RUN/relay" "$HTTP_B" "$N2N_B" "$relay_source" "${relay_args[@]}"
}
verify_missing_journal() {
  # Only move this stopped, freshly generated fixture's current journal. Never use a stale copy.
  local journal="$RUN/relay/chainstate-votes"
  test -f "$journal/CURRENT"
  mv "$journal" "$RUN/saved-votes"
  launch_relay
  # Quarkus keeps the diagnostics endpoint alive after runtime startup fails.
  local code
  for i in {1..180}; do
    kill -0 "$YANO_PID"
    code=$(curl -s --max-time 2 -o "$RUN/missing-journal-health.json" -w '%{http_code}' \
      "http://127.0.0.1:$HTTP_B/q/health/ready" || true)
    if [ "$code" != 000 ]; then break; fi
    sleep 0.25
  done
  test "$code" = 503
  jq -e '.status=="DOWN" and any(.checks[]; .name=="yano" and .status=="DOWN")' "$RUN/missing-journal-health.json"
  grep -q 'YANO_STARTUP_FAILURE code=RUNTIME_INITIALIZATION_FAILED' "$RUN/relay/yano.log"
  if grep -q 'Leios vote signed' "$RUN/relay/yano.log"; then exit 1; fi
  stop_tracked "$YANO_PID"
  mv "$RUN/relay/yano.log" "$RUN/missing-journal.log"
  grep -m1 'Cannot open Leios voting journal' "$RUN/missing-journal.log"
  test ! -e "$journal/CURRENT"
  if [ -d "$journal" ]; then mv "$journal" "$RUN/refused-journal"; fi
  mv "$RUN/saved-votes" "$journal"
}
start_relay() {
  launch_relay
  wait_ready "$HTTP_B" 45
  RELAY=$YANO_PID
  YANO_PID=$PRODUCER
}
await_relay_tx() {
  local file="$RUN/relay/$2.json"
  for i in {1..80}; do
    kill -0 "$RELAY"
    if curl -fs "http://127.0.0.1:$HTTP_B/api/v1/txs/$1" > "$file"; then break; fi
    sleep 0.25
  done
  jq -e --arg hash "$1" '.hash==$hash' "$file"
}
live_issuer() { [ "$SCENARIO" = live ] || [ "$SCENARIO" = dual ] || [ "$SCENARIO" = cross ]; }
start_live() {
  local upstream=$HS_PORT
  if [ "$SCENARIO" = dual ]; then upstream=$N2N_B; fi
  if [ "$1" = restart ]; then mv "$RUN/yano.log" "$RUN/live.log"; fi
  start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$upstream" -Dyano.block-producer.enabled=true \
    -Dyano.block-producer.slot-leader-mode=true "${producer_args[@]}"
  wait_ready "$HTTP_A" 45
}
start_producer yano
start=$(jq -er '.systemStart | fromdateiso8601' "$G/shelley-genesis.json")
slot_length=$(jq -er '.slotLength' "$G/shelley-genesis.json")
jq -e --argjson start "$start" '.startTime == $start' "$G/byron-genesis.json"
prepare_direct() {
  prepare_haskell "$1" "$2" "$G"
  jq '.TestDijkstraHardForkAtEpoch=0' "$1/configuration.json" > "$1/direct.json"
  mv "$1/direct.json" "$1/configuration.json"
}
if [ "$SCENARIO" = partition ]; then
  source "$REPO/qa/harness/leios-partition.sh"
  prepare_partition
fi
prepare_direct "$HS" "$relay_source"
start_haskell "$HS" "$RUN/receiver.log" "${receiver_args[@]}"
query() { (cd "$HS" && "$CLI" query "$@" --socket-path db/node.socket --testnet-magic 42); }
checkpoint() {
  local epoch=$1 tag=epoch-$1
  for i in {1..135}; do
    kill -0 "$YANO_PID" "$HS_PID"
    if hs_tip "$HS" > "$RUN/$tag-tip.json" && jq -e --argjson e "$epoch" \
        '.epoch==$e and .block>0 and .era=="Dijkstra"' "$RUN/$tag-tip.json" >/dev/null; then break; fi
    sleep 1
  done
  jq -e --argjson e "$epoch" '.epoch==$e and .era=="Dijkstra" and .block>0' "$RUN/$tag-tip.json" >/dev/null
  # During healing the reference receiver can be a few blocks ahead of the restarted issuer.
  local height
  height=$(jq -er .block "$RUN/$tag-tip.json")
  for i in {1..40}; do
    if curl -fs "$API/blocks/$height" > "$RUN/$tag-block.json"; then break; fi
    sleep 0.25
  done
  test -s "$RUN/$tag-block.json"
  jq -e --argjson start "$start" --argjson length "$slot_length" '.time == ($start + (.slot * $length | round))' "$RUN/$tag-block.json"
  capture_dijkstra_ledger "$tag"
  python3 "$REPO/qa/tools/check_dijkstra_fork.py" "$RUN" "$tag" Dijkstra "$epoch" 12 direct
}
capture_committee() {
  # Node 12 reports the pool identity for each seat. Verify ownership as well as membership.
  local flags=(--socket-path db/node.socket --testnet-magic 42 --output-json)
  (cd "$HS" && "$CLI" dijkstra query pool-state --all-stake-pools "${flags[@]}") > "$RUN/pools-$1.json"
  (cd "$HS" && "$CLI" dijkstra query leios-committee "${flags[@]}") > "$RUN/committee-$1.json"
  jq -e --slurpfile pools "$RUN/pools-$1.json" '
    .currentLeiosCommittee | length==2 and
    all(.[]; .vKey!=null and .weight.numerator*4 < .weight.denominator*3) and
    all(.[]; .vKey == $pools[0][.poolId].blsKey.key) and
    (map(.poolId)|sort)==($pools[0]|keys)' "$RUN/committee-$1.json"
}
checkpoint 0
INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
if [ "$SCENARIO" != devnet ]; then
  payment "$INPUT" 5000000000 1000000 pool
  test "$(submit register pool)" = 200
  # Wait for inclusion. Stopping the bootstrap issuer with the registration still in its mempool loses it.
  registered=$(jq -er . "$RUN/register.json")
  for i in {1..50}; do
    if query utxo --address "$ADDR" --output-json | jq -e --arg tx "$registered#0" 'has($tx)' >/dev/null; then break; fi
    sleep 1
  done
  query utxo --address "$ADDR" --output-json | jq -e --arg tx "$registered#0" 'has($tx)'
  PRODUCER=$YANO_PID
  start_relay
  if [ "$SCENARIO" = dual ]; then await_relay_tx "$registered" register; fi
  if live_issuer; then
    stop_tracked "$YANO_PID"
    mv "$RUN/yano.log" "$RUN/bootstrap.log"
    start_live
  fi
  checkpoint 1
  checkpoint 2
  checkpoint 3
  if [ "$SCENARIO" = multi ]; then capture_committee 3; fi
  INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
fi
# A competing Haskell leader may include this payment in an ordinary ranking block
# before the certificate window. Require an actual EB and retain every preempted spend.
amount=5000000000
certificates=()
witnesses=()
next_epoch=4
if [ "$SCENARIO" = partition ]; then isolate_issuer; fi
for attempt in 1 2 3; do
  if [ "$SCENARIO" = multi ] && [ "$attempt" = 2 ]; then
    # Rotate the second BLS key after it voted. The pool identity and the journal must survive.
    checkpoint 4
    require_certificate "$(jq -er .block "$RUN/before-rotation.json")"
    stop_tracked "$RELAY"
    mv "$RUN/relay/yano.log" "$RUN/relay/before-stop.log"
    dir=$KEYS/second
    "$CLI" dijkstra node key-gen-BLS --verification-key-file "$dir/BLS.vkey" --signing-key-file "$dir/BLS.skey"
    pool_certificate "$dir"
  fi
  amount=$((amount - 1000000))
  payment "$INPUT" "$amount" 1000000 spend
  TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/spend.tx" --output-text)
  test "$(submit submit)" = 200
  jq -e --arg tx "$TX" '.==$tx' "$RUN/submit.json"
  for i in {1..50}; do
    if curl -fs "$API/txs/$TX" > "$RUN/spend.json"; then break; fi
    sleep 1
  done
  jq -e --arg tx "$TX" '.hash==$tx and .valid_contract' "$RUN/spend.json"
  test "$(submit replay)" = 400
  jq -e 'any(.validationErrors[]; .rule=="AllInputsAreSpent")' "$RUN/replay.json"
  if [ "$SCENARIO" = multi ] && [ "$attempt" = 1 ]; then
    jq -e '.dijkstra.source=="EB"' "$RUN/spend.json"
    mv "$RUN/spend.json" "$RUN/before-rotation.json"
    await_relay_tx "$TX" before-rotation
    jq -e --arg hash "$(jq -er .block "$RUN/before-rotation.json")" \
      '.block==$hash and .dijkstra.source=="EB"' "$RUN/relay/before-rotation.json"
    INPUT="$TX#0"
    continue
  fi
  if [ "$SCENARIO" = multi ] && [ "$attempt" = 2 ]; then
    jq -e '.dijkstra.source=="RB"' "$RUN/spend.json"
    grep -F 'No Leios quorum' "$RUN/yano.log"
    mv "$RUN/spend.json" "$RUN/fallback.json"
    INPUT="$TX#0"
    certificates=()
    witnesses=()
    verify_missing_journal
    start_relay
    await_relay_tx "$TX" fallback
    # Re-registration takes effect next epoch and feeds the voting snapshot two epochs later.
    checkpoint 5
    checkpoint 6
    checkpoint 7
    capture_committee 7
    jq -se --arg pool "$SECOND_POOL" '
      .[0] as $old | .[1] as $new |
      ($old|keys)==($new|keys) and
      [$old|keys[]|select($old[.].blsKey.key!=$new[.].blsKey.key)]==[$pool]' \
      "$RUN/pools-3.json" "$RUN/pools-7.json"
    next_epoch=8
    jq -e '.dijkstra.source=="RB"' "$RUN/relay/fallback.json"
    continue
  fi
  if [ "$SCENARIO" != cross ] || jq -e '.dijkstra.source=="EB"' "$RUN/spend.json" >/dev/null; then break; fi
  block=$(jq -er 'select(.dijkstra.source=="RB") | .block' "$RUN/spend.json")
  grep -F '"ns":"Forge.Loop.ForgedBlock"' "$RUN/receiver.log" | grep -F "$block"
  mv "$RUN/spend.json" "$RUN/preempted-$attempt.json"
  INPUT="$TX#0"
done
if [ "$SCENARIO" != devnet ]; then
  jq -e '.dijkstra.source=="EB"' "$RUN/spend.json"
  BLOCK=$(jq -er .block "$RUN/spend.json")
  await_relay_tx "$TX" spend
  jq -e --arg tx "$TX" --arg block "$BLOCK" '.hash==$tx and .block==$block and .dijkstra.source=="EB" and .valid_contract' "$RUN/relay/spend.json"
  grep 'Leios certificate' "$RUN/yano.log" "$RUN/relay/yano.log"
  if [ "$SCENARIO" = dual ]; then
    grep -m1 'Block #.* produced:' "$RUN/yano.log"
    grep -m1 'Block #.* produced:' "$RUN/relay/yano.log"
  fi
  if [ "$SCENARIO" = partition ]; then
    heal_partition
    exit 0
  fi
  checkpoint "$next_epoch"
  if [ "$SCENARIO" = cross ]; then
    # Prove a Haskell-issued block is on Yano's canonical chain, beyond the bootstrap handover.
    found=0
    while read -r number hash; do
      if curl -fsS "$API/blocks/$number" | jq -e --arg hash "$hash" '.hash==$hash' >/dev/null; then
        echo "Haskell block $number on Yano $hash"
        found=1
        break
      fi
    done < <(grep -F '"ns":"Forge.Loop.ForgedBlock"' "$RUN/receiver.log" | jq -r '[.data.blockNo,.data.block]|@tsv')
    test "$found" = 1
    grep -m1 'Block #.* produced:' "$RUN/yano.log"
  fi
  require_certificate "$BLOCK"
  if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN/relay/"*.log; then exit 1; fi
else
  checkpoint 1
fi
stop_tracked "$YANO_PID"
if live_issuer; then start_live restart; else start_producer restart; fi
if [ "$SCENARIO" != devnet ]; then checkpoint "$((next_epoch + 1))"; else checkpoint 2; fi
if live_issuer; then
  mv "$RUN/yano.log" "$RUN/restart.log"
  mv "$RUN/live.log" "$RUN/yano.log"
fi
query utxo --address "$ADDR" --output-json > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" --argjson amount "$amount" 'length==1 and .[$tx].value.lovelace==$amount' "$RUN/utxo.json"
if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN"/{yano,restart}.log ||
    grep -E 'ExnLeios|PastHorizon|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
