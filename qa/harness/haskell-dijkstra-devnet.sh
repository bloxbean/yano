#!/bin/bash
# Standalone Yano producer, with a passive 11.3.0 node validating from origin.
source "$(dirname "$0")/common.sh"
set -eo pipefail
MODE=${1:-jvm}
RUN=$SP/runs/haskell-dijkstra-devnet-$MODE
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
start_producer() {
  start_yano "$MODE" "$RUN" "$HTTP_A" "$N2N_A" "$RUN/$1.log" -Dquarkus.profile=devnet-dijkstra \
    -Dquarkus.http.host=127.0.0.1 -Dyano.genesis.shelley-genesis-file="$G/shelley-genesis.json" \
    -Dyano.genesis.byron-genesis-file="$G/byron-genesis.json"
  wait_ready "$HTTP_A" 45
}
start_producer yano
start=$(jq -er '.systemStart | fromdateiso8601' "$G/shelley-genesis.json")
slot_length=$(jq -er '.slotLength' "$G/shelley-genesis.json")
jq -e --argjson start "$start" '.startTime == $start' "$G/byron-genesis.json"
prepare_haskell "$HS" "$N2N_A" "$G"
jq '.TestDijkstraHardForkAtEpoch=0' "$HS/configuration.json" > "$HS/direct.json"
mv "$HS/direct.json" "$HS/configuration.json"
start_haskell "$HS" "$RUN/receiver.log"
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
checkpoint 0
INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
"$CLI" dijkstra transaction build-raw --tx-in "$INPUT" --tx-out "$ADDR+4999000000" \
  --fee 1000000 --out-file "$RUN/spend.raw"
"$CLI" dijkstra transaction sign --tx-body-file "$RUN/spend.raw" --signing-key-file "$KEYS/pay.skey" \
  --testnet-magic 42 --out-file "$RUN/spend.tx"
TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/spend.tx" --output-text)
submit() {
  jq -er .cborHex "$RUN/spend.tx" | curl -sS -H 'Content-Type: text/plain' --data-binary @- \
    "$API/tx/submit" -o "$RUN/$1.json" -w '%{http_code}'
}
test "$(submit submit)" = 200
jq -e --arg tx "$TX" '.==$tx' "$RUN/submit.json"
for i in {1..15}; do
  if curl -fs "$API/txs/$TX" > "$RUN/spend.json"; then break; fi
  sleep 1
done
jq -e --arg tx "$TX" '.hash==$tx and .valid_contract' "$RUN/spend.json"
test "$(submit replay)" = 400
jq -e 'any(.validationErrors[]; .rule=="AllInputsAreSpent")' "$RUN/replay.json"
checkpoint 1
kill -TERM "$YANO_PID"
wait "$YANO_PID" || test $? = 143
awk -v stopped="$YANO_PID" '$1 != stopped' "$PIDFILE" > "$PIDFILE.tmp"
mv "$PIDFILE.tmp" "$PIDFILE"
start_producer restart
checkpoint 2
query utxo --address "$ADDR" --output-json > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" 'length==1 and .[$tx].value.lovelace==4999000000' "$RUN/utxo.json"
if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN"/{yano,restart}.log ||
    grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
