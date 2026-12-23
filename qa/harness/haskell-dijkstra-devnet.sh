#!/bin/bash
# Standalone Yano producer, with a passive 11.3.0 node validating from origin.
source "$(dirname "$0")/common.sh"
set -eo pipefail
MODE=${1:-jvm}
SCENARIO=${2:-devnet}
case "$SCENARIO" in devnet|leios|mixed|multi) ;; *) echo "Unknown Dijkstra scenario" >&2; exit 2 ;; esac
RUN=$SP/runs/haskell-dijkstra-$SCENARIO-$MODE
HS=$RUN/receiver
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
pool_keys() {
  local dir=$1
  mkdir -p "$dir"
  "$CLI" dijkstra node key-gen --cold-verification-key-file "$dir/cold.vkey" --cold-signing-key-file "$dir/cold.skey" \
    --operational-certificate-issue-counter-file "$dir/op.count"
  for algorithm in VRF BLS; do
    "$CLI" dijkstra node key-gen-"$algorithm" --verification-key-file "$dir/$algorithm.vkey" --signing-key-file "$dir/$algorithm.skey"
  done
  "$CLI" dijkstra stake-address key-gen --verification-key-file "$dir/owner.vkey" --signing-key-file "$dir/owner.skey"
  "$CLI" dijkstra stake-pool registration-certificate --cold-verification-key-file "$dir/cold.vkey" \
    --vrf-verification-key-file "$dir/VRF.vkey" --bls-signing-key-file "$dir/BLS.skey" \
    --pool-pledge 0 --pool-cost 340000000 --pool-margin 0 --testnet-magic 42 \
    --pool-reward-account-verification-key-file "$dir/owner.vkey" \
    --pool-owner-stake-verification-key-file "$dir/owner.vkey" --out-file "$dir/pool.cert"
  certificates+=(--certificate-file "$dir/pool.cert")
  witnesses+=(--signing-key-file "$dir/cold.skey" --signing-key-file "$dir/owner.skey")
  POOL=$("$CLI" dijkstra stake-pool id --cold-verification-key-file "$dir/cold.vkey" --output-hex)
  VRF=$("$CLI" dijkstra node key-hash-VRF --verification-key-file "$dir/VRF.vkey")
}
prepare_leios_pool() {
  assert_ports_free "$HTTP_B" "$N2N_B" || exit 2
  pool_keys "$KEYS"
  "$CLI" dijkstra node key-gen-KES --verification-key-file "$KEYS/KES.vkey" --signing-key-file "$KEYS/KES.skey"
  "$CLI" dijkstra node issue-op-cert --kes-verification-key-file "$KEYS/KES.vkey" --cold-signing-key-file "$KEYS/cold.skey" \
    --operational-certificate-issue-counter-file "$KEYS/op.count" --kes-period 0 --out-file "$KEYS/op.cert"
  jq --arg pool "$POOL" --arg vrf "$VRF" --arg key "60$PAYMENT" '
    .staking.pools=(.staking.pools | to_entries | map(.key=$pool | .value.publicKey=$pool | .value.vrf=$vrf) | from_entries) |
    .staking.stake |= map_values($pool) | .securityParam=25 | .epochLength=250 | .initialFunds[$key]=5001000000' \
    "$G/shelley-genesis.json" > "$G/leios.json"
  mv "$G/leios.json" "$G/shelley-genesis.json"
  jq '.protocolConsts.k=25' "$G/byron-genesis.json" > "$G/leios.json"
  mv "$G/leios.json" "$G/byron-genesis.json"
  # Keep the immutable tip within the 3k/f forecast horizon of an election on the next epoch's first slots.
  producer_args=(-Dyano.block-producer.vrf-skey-file="$KEYS/VRF.skey" -Dyano.block-producer.kes-skey-file="$KEYS/KES.skey"
    -Dyano.block-producer.opcert-file="$KEYS/op.cert" -Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey"
    -Dyano.block-producer.block-time-millis=300)
  if [ "$SCENARIO" = mixed ] || [ "$SCENARIO" = multi ]; then
    pool_keys "$KEYS/second"
    local owner
    owner=$("$CLI" dijkstra stake-address key-hash --stake-verification-key-file "$KEYS/second/owner.vkey")
    jq --arg pool "$POOL" --arg vrf "$VRF" --arg owner "$owner" --arg key "00$PAYMENT$owner" '
      .staking.pools[$pool]=(.staking.pools[] | .publicKey=$pool | .vrf=$vrf | .rewardAccount.credential.keyHash=$owner) |
      .staking.stake[$owner]=$pool | .initialFunds[$key]=300000000000' "$G/shelley-genesis.json" > "$G/mixed.json"
    mv "$G/mixed.json" "$G/shelley-genesis.json"
    local voter_port=$HS_PORT
    if [ "$SCENARIO" = mixed ]; then
      # At f=1 Praos elects even an unstaked issuer. Use nontrivial VRF elections and enough slots for 10k/f.
      jq '.activeSlotsCoeff=0.9 | .epochLength=300' "$G/shelley-genesis.json" > "$G/elections.json"
      mv "$G/elections.json" "$G/shelley-genesis.json"
      # 11.3.0 reads BLS keys only with leader credentials. The original devnet issuer has
      # no stake in this replacement genesis, so the Haskell node can vote without racing the RB issuer.
      cp "$BASE/devnet/vrf.skey" "$KEYS/receiver.vrf"
      chmod 600 "$KEYS/receiver.vrf"
      receiver_args+=(--shelley-bls-key "$KEYS/second/BLS.skey" --shelley-vrf-key "$KEYS/receiver.vrf"
        --shelley-kes-key "$BASE/devnet/kes.skey" --shelley-operational-certificate "$BASE/devnet/opcert.cert")
    else
      voter_port=$N2N_B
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
start_producer yano
start=$(jq -er '.systemStart | fromdateiso8601' "$G/shelley-genesis.json")
slot_length=$(jq -er '.slotLength' "$G/shelley-genesis.json")
jq -e --argjson start "$start" '.startTime == $start' "$G/byron-genesis.json"
prepare_haskell "$HS" "$N2N_A" "$G"
jq '.TestDijkstraHardForkAtEpoch=0' "$HS/configuration.json" > "$HS/direct.json"
mv "$HS/direct.json" "$HS/configuration.json"
start_haskell "$HS" "$RUN/receiver.log" "${receiver_args[@]}"
query() { (cd "$HS" && "$CLI" query "$@" --socket-path db/node.socket --testnet-magic 42); }
checkpoint() {
  local epoch=$1 tag=epoch-$1
  for i in {1..115}; do
    kill -0 "$YANO_PID" "$HS_PID"
    if hs_tip "$HS" > "$RUN/$tag-tip.json" && jq -e --argjson e "$epoch" \
        '.epoch==$e and .block>0 and .era=="Dijkstra"' "$RUN/$tag-tip.json" >/dev/null; then break; fi
    sleep 1
  done
  jq -e --argjson e "$epoch" '.epoch==$e and .era=="Dijkstra" and .block>0' "$RUN/$tag-tip.json" >/dev/null
  curl -fsS "$API/blocks/$(jq -er .block "$RUN/$tag-tip.json")" > "$RUN/$tag-block.json"
  jq -e --argjson start "$start" --argjson length "$slot_length" '.time == ($start + (.slot * $length | round))' "$RUN/$tag-block.json"
  capture_dijkstra_ledger "$tag"
  python3 "$REPO/qa/tools/check_dijkstra_fork.py" "$RUN" "$tag" Dijkstra "$epoch" 12 direct
}
submit() {
  local code
  for i in {1..8}; do
    code=$(jq -er .cborHex "$RUN/${2:-spend}.tx" | curl -sS -H 'Content-Type: text/plain' --data-binary @- \
      "$API/tx/submit" -o "$RUN/$1.json" -w '%{http_code}')
    if [ "$code" != 503 ] || ! jq -e '.status=="CATCHING_UP"' "$RUN/$1.json" >/dev/null; then break; fi
    sleep 0.3
  done
  echo "$code"
}
checkpoint 0
INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
if [ "$SCENARIO" != devnet ]; then
  "$CLI" dijkstra transaction build-raw --tx-in "$INPUT" --tx-out "$ADDR+5000000000" --fee 1000000 \
    "${certificates[@]}" --out-file "$RUN/pool.raw"
  "$CLI" dijkstra transaction sign --tx-body-file "$RUN/pool.raw" --signing-key-file "$KEYS/pay.skey" \
    "${witnesses[@]}" --testnet-magic 42 --out-file "$RUN/pool.tx"
  test "$(submit register pool)" = 200
  PRODUCER=$YANO_PID
  start_dijkstra_relay "$RUN/relay" "$HTTP_B" "$N2N_B" "$N2N_A" "${relay_args[@]}"
  wait_ready "$HTTP_B" 45
  RELAY=$YANO_PID
  YANO_PID=$PRODUCER
  checkpoint 1
  checkpoint 2
  checkpoint 3
  INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
fi
"$CLI" dijkstra transaction build-raw --tx-in "$INPUT" --tx-out "$ADDR+4999000000" \
  --fee 1000000 --out-file "$RUN/spend.raw"
"$CLI" dijkstra transaction sign --tx-body-file "$RUN/spend.raw" --signing-key-file "$KEYS/pay.skey" \
  --testnet-magic 42 --out-file "$RUN/spend.tx"
TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/spend.tx" --output-text)
test "$(submit submit)" = 200
jq -e --arg tx "$TX" '.==$tx' "$RUN/submit.json"
for i in {1..30}; do
  if curl -fs "$API/txs/$TX" > "$RUN/spend.json"; then break; fi
  sleep 1
done
jq -e --arg tx "$TX" '.hash==$tx and .valid_contract' "$RUN/spend.json"
test "$(submit replay)" = 400
jq -e 'any(.validationErrors[]; .rule=="AllInputsAreSpent")' "$RUN/replay.json"
if [ "$SCENARIO" != devnet ]; then
  jq -e '.dijkstra.source=="EB"' "$RUN/spend.json"
  BLOCK=$(jq -er .block "$RUN/spend.json")
  for i in {1..20}; do
    kill -0 "$RELAY"
    if curl -fs "http://127.0.0.1:$HTTP_B/api/v1/txs/$TX" > "$RUN/relay/spend.json"; then break; fi
    sleep 1
  done
  jq -e --arg tx "$TX" --arg block "$BLOCK" '.hash==$tx and .block==$block and .dijkstra.source=="EB" and .valid_contract' "$RUN/relay/spend.json"
  grep 'Leios certificate' "$RUN/yano.log"
  checkpoint 4
  grep -F "$BLOCK" "$RUN/receiver.log" | jq -e -s --arg hash "$BLOCK" \
    'any(.[] | select(.data.kind=="AddedToCurrentChain") | .data.leiosBlocks[]?; .certifies and .block.hash==$hash)'
  if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN/relay/yano.log"; then exit 1; fi
else
  checkpoint 1
fi
kill -TERM "$YANO_PID"
wait "$YANO_PID" || test $? = 143
awk -v stopped="$YANO_PID" '$1 != stopped' "$PIDFILE" > "$PIDFILE.tmp"
mv "$PIDFILE.tmp" "$PIDFILE"
start_producer restart
if [ "$SCENARIO" != devnet ]; then checkpoint 5; else checkpoint 2; fi
query utxo --address "$ADDR" --output-json > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" 'length==1 and .[$tx].value.lovelace==4999000000' "$RUN/utxo.json"
if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN"/{yano,restart}.log ||
    grep -E 'ExnLeios|PastHorizon|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
