#!/bin/bash
# Private Conway PV11 -> Dijkstra PV12 using a ledger-enacted governance action.
source "$(dirname "$0")/common.sh"
MODE=${1:-jvm}
set -eo pipefail
SCENARIO=${2:-sync}
case "$SCENARIO" in sync|fork-issuer) ;; *) exit 2 ;; esac
RUN=$SP/runs/haskell-dijkstra-$SCENARIO-$MODE
HS=$RUN/producer
RECEIVER=$RUN/receiver
G=$RUN/genesis
SOURCE=$REPO/app/config/network/devnet/pv10
CLI=$HASKELL_NODE_DIR/bin/cardano-cli
assert_ports_free "$HTTP_A" "$N2N_A" "$N2N_B" "$HS_PORT" || exit 2
mkdir -p "$RUN"
prepare_dijkstra_fixture
mkdir "$G"
cp "$SOURCE/alonzo-genesis.json" "$G/"
# Private zero thresholds let a single producer enact a real hard fork without voting keys.
jq '.dRepVotingThresholds.hardForkInitiation=0 | .poolVotingThresholds.hardForkInitiation=0' \
  "$SOURCE/conway-genesis.json" > "$G/conway-genesis.json"
START=$(($(date +%s)+5))
jq --argjson start "$START" --arg key "60$PAYMENT" '
  .systemStart=($start|todateiso8601) | .securityParam=4 | .epochLength=200 |
  .protocolParams.protocolVersion.major=11 | .initialFunds[$key]=5000000000' \
  "$SOURCE/shelley-genesis.json" > "$G/shelley-genesis.json"
jq --argjson start "$START" '.startTime=$start | .protocolConsts.k=4' \
  "$SOURCE/byron-genesis.json" > "$G/byron-genesis.json"
issuer=()
if [ "$SCENARIO" = fork-issuer ]; then
  dijkstra_issuer_keys "$KEYS"
  owner=$("$CLI" dijkstra stake-address key-hash --stake-verification-key-file "$KEYS/owner.vkey")
  # Give Yano one sixth of initial stake so a short run normally includes multiple elected slots.
  jq --arg pool "$POOL" --arg vrf "$VRF" --arg owner "$owner" --arg key "00$PAYMENT$owner" '
    .staking.pools[$pool]=(.staking.pools[] | .publicKey=$pool | .vrf=$vrf | .rewardAccount.credential.keyHash=$owner) |
    .staking.stake[$owner]=$pool | .initialFunds[$key]=60000000000 | .activeSlotsCoeff=0.2' \
    "$G/shelley-genesis.json" > "$G/pools.json"
  mv "$G/pools.json" "$G/shelley-genesis.json"
  issuer=(-Dyano.block-producer.enabled=true -Dyano.block-producer.slot-leader-mode=true
    -Dyano.block-producer.vrf-skey-file="$KEYS/VRF.skey" -Dyano.block-producer.kes-skey-file="$KEYS/KES.skey"
    -Dyano.block-producer.opcert-file="$KEYS/op.cert" -Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey")
fi
prepare_haskell "$HS" "$N2N_A" "$G"
if [ "$SCENARIO" = sync ]; then
  echo '{"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}' > "$HS/files/topology.json"
fi
cp "$SOURCE/vrf.skey" "$KEYS/haskell-vrf.skey"
chmod 600 "$KEYS/haskell-vrf.skey"
HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" \
  --shelley-kes-key "$SOURCE/kes.skey" --shelley-vrf-key "$KEYS/haskell-vrf.skey" \
  --shelley-operational-certificate "$SOURCE/opcert.cert"
PRODUCER=$HS_PID
prepare_haskell "$RECEIVER" "$N2N_A" "$G"
cd "$HS"
export CARDANO_NODE_SOCKET_PATH=db/node.socket
query() { "$CLI" query "$@" --testnet-magic 42; }
for i in {1..60}; do
  kill -0 "$PRODUCER" || exit 1
  if hs_tip "$HS" | jq -e '.block >= 1' >/dev/null; then break; fi
  sleep 1
done
query tip > "$RUN/conway.json"
query protocol-parameters > "$RUN/params-before.json"
jq -e '.era=="Conway"' "$RUN/conway.json"
jq -e '.protocolVersion.major==11' "$RUN/params-before.json"
STAKE=$(jq -r '.staking.stake | keys[0]' "$G/shelley-genesis.json")
"$CLI" conway governance action create-hardfork --testnet --governance-action-deposit 1000000000 \
  --deposit-return-stake-key-hash "$STAKE" --anchor-url https://example.org/fork \
  --anchor-data-hash "$(printf '%064d' 0)" --protocol-major-version 12 --protocol-minor-version 0 \
  --out-file fork.action
INPUT=$(query utxo --address "$ADDR" --output-json | jq -er 'keys[0]')
"$CLI" conway transaction build-raw --tx-in "$INPUT" --tx-out "$ADDR+3999000000" \
  --fee 1000000 --proposal-file fork.action --out-file fork.raw
"$CLI" conway transaction sign --tx-body-file fork.raw --signing-key-file "$KEYS/pay.skey" \
  --testnet-magic 42 --out-file fork.tx
"$CLI" conway transaction submit --tx-file fork.tx --testnet-magic 42
PROPOSAL=$("$CLI" conway transaction txid --tx-file fork.tx --output-text)
# Start the relay after the proposal. It must fetch history before following live.
start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$N2N_B" "${issuer[@]}"
API=http://127.0.0.1:$HTTP_A/api/v1
wait_ready "$HTTP_A" 45
start_haskell "$RECEIVER" "$RUN/receiver.log"

# Capture the receiver's own header and compare it at that exact height, even while tips move.
checkpoint() {
  local era=$1 epoch=$2 version=$3 tag=$4 tip block
  for i in {1..55}; do
    kill -0 "$PRODUCER" "$YANO_PID" "$HS_PID"
    tip=$(hs_tip "$RECEIVER" || true)
    if echo "$tip" | jq -e --arg era "$era" --argjson epoch "$epoch" \
      '.era==$era and .epoch==$epoch and .block>=1 and (.hash|length)==64' >/dev/null; then break; fi
    sleep 1
  done
  echo "$tip" > "$RUN/$tag-tip.json"
  query tip > "$RUN/$tag-producer.json"
  block=$(echo "$tip"|jq -er '.block')
  curl -fsS "$API/blocks/$block" > "$RUN/$tag-block.json"
  block=$(jq -er '.block' "$RUN/$tag-producer.json")
  for i in {1..10}; do
    if curl -fs "$API/blocks/$block" > "$RUN/$tag-upstream.json"; then break; fi
    sleep 1
  done
  if [ ! -s "$RUN/$tag-upstream.json" ]; then
    echo "VERDICT: FAIL (Yano did not receive producer block $block at $tag)"
    exit 1
  fi
  capture_dijkstra_ledger "$tag"
  python3 "$REPO/qa/tools/check_dijkstra_fork.py" "$RUN" "$tag" "$era" "$epoch" "$version" "$PROPOSAL"
}

checkpoint Conway 0 11 before
checkpoint Conway 1 11 ratification
checkpoint Dijkstra 2 12 after

"$CLI" dijkstra transaction build-raw --tx-in "$PROPOSAL#0" --tx-out "$ADDR+3998000000" \
  --fee 1000000 --out-file spend.raw
"$CLI" dijkstra transaction sign --tx-body-file spend.raw --signing-key-file "$KEYS/pay.skey" \
  --testnet-magic 42 --out-file spend.tx
TX=$("$CLI" dijkstra transaction txid --tx-file spend.tx --output-text)
submit() { "$CLI" dijkstra transaction submit --tx-file spend.tx --testnet-magic 42; }
submit
for i in {1..15};do
  if curl -fs "$API/txs/$TX" > "$RUN/spend.json";then break;fi
  sleep 1
done
jq -e --arg tx "$TX" '.hash==$tx and .block_height>0 and .valid_contract and .output_amount==[{"unit":"lovelace","quantity":"3998000000"}]' "$RUN/spend.json"
if submit >"$RUN/replay.txt" 2>&1; then echo "Unexpected accepted replay"; exit 1; fi
grep -q AllInputsAreSpent "$RUN/replay.txt"
checkpoint Dijkstra 3 12 stable
checkpoint Dijkstra 4 12 floors
if [ "$SCENARIO" = fork-issuer ]; then
  # No local blocks in PV11. Require a PV12 block signed by Yano and accepted on the producer chain.
  proved=0
  while read -r slot hash; do
    test "$slot" -ge 400
    if grep -F '"ns":"ChainDB.AddBlockEvent.AddedToCurrentChain"' "$RUN/producer.log" | grep -F "$hash" >/dev/null; then
      echo "Producer adopted Yano block $hash at slot $slot after the hard fork"
      proved=1
    fi
  done < <(sed -nE 's/.*Block #[0-9]+ produced: slot=([0-9]+), txs=[0-9]+, hash=([0-9a-f]+).*/\1 \2/p' "$RUN/yano.log")
  test "$proved" = 1
fi
(cd "$RECEIVER" && query utxo --address "$ADDR" --output-json) > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" 'length==1 and .[$tx].value.lovelace==3998000000' "$RUN/utxo.json"
if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN/yano.log" || grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
