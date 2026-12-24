#!/bin/bash
# Private Conway PV11 -> Dijkstra PV12 using a ledger-enacted governance action.
source "$(dirname "$0")/common.sh"
source "$(dirname "$0")/leios-common.sh"
MODE=${1:-jvm}
set -eo pipefail
SCENARIO=${2:-sync}
case "$SCENARIO" in sync|fork-issuer|fork-leios) ;; *) exit 2 ;; esac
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
certificates=()
witnesses=()
if [ "$SCENARIO" = fork-leios ]; then
  # Use a temporary first issuer so both pools can register voting keys after the fork.
  pool_keys "$KEYS/first"
  jq --arg pool "$POOL" --arg vrf "$VRF" '
    .staking.pools=(.staking.pools|to_entries|map(.key=$pool|.value.publicKey=$pool|.value.vrf=$vrf)|from_entries) |
    .staking.stake |= map_values($pool) | .securityParam=18 | .epochLength=300' \
    "$G/shelley-genesis.json" > "$G/first.json"
  mv "$G/first.json" "$G/shelley-genesis.json"
  jq '.protocolConsts.k=18' "$G/byron-genesis.json" > "$G/first.json"
  mv "$G/first.json" "$G/byron-genesis.json"
fi
if [ "$SCENARIO" != sync ]; then
  dijkstra_issuer_keys "$KEYS"
  owner=$("$CLI" dijkstra stake-address key-hash --stake-verification-key-file "$KEYS/owner.vkey")
  coefficient=0.2
  funds=60000000000
  if [ "$SCENARIO" = fork-leios ]; then
    # With only half the stake issuing after handover, sparse slots can
    # put an announcement beyond the immutable tip's 3k/f forecast.
    # Scale k and f together to keep the same 90-slot horizon and 300-slot epoch.
    coefficient=0.6
    funds=300000000000
    pool_certificate "$KEYS"
  fi
  jq --argjson coefficient "$coefficient" --argjson funds "$funds" --arg pool "$POOL" --arg vrf "$VRF" --arg owner "$owner" --arg key "00$PAYMENT$owner" '
    .staking.pools[$pool]=(.staking.pools[] | .publicKey=$pool | .vrf=$vrf | .rewardAccount.credential.keyHash=$owner) |
    .staking.stake[$owner]=$pool | .initialFunds[$key]=$funds | .activeSlotsCoeff=$coefficient' \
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
original=(--shelley-kes-key "$SOURCE/kes.skey" --shelley-vrf-key "$KEYS/haskell-vrf.skey"
  --shelley-operational-certificate "$SOURCE/opcert.cert")
if [ "$SCENARIO" = fork-leios ]; then
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" --shelley-kes-key "$KEYS/first/KES.skey" \
    --shelley-vrf-key "$KEYS/first/VRF.skey" --shelley-operational-certificate "$KEYS/first/op.cert" \
    --shelley-bls-key "$KEYS/first/BLS.skey"
else
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" "${original[@]}"
fi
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
RECEIVER_PID=$HS_PID

# Capture the receiver's own header and compare it at that exact height, even while tips move.
checkpoint() {
  local era=$1 epoch=$2 version=$3 tag=$4 tip block
  for i in {1..80}; do
    kill -0 "$PRODUCER" "$YANO_PID" "$RECEIVER_PID"
    tip=$(hs_tip "$RECEIVER" || true)
    if echo "$tip" | jq -e --arg era "$era" --argjson epoch "$epoch" \
      '.era==$era and .epoch==$epoch and .block>=1 and (.hash|length)==64' >/dev/null; then break; fi
    sleep 1
  done
  echo "$tip" > "$RUN/$tag-tip.json"
  query tip > "$RUN/$tag-producer.json"
  block=$(echo "$tip"|jq -er '.block')
  curl -fsS "$API/blocks/$block" > "$RUN/$tag-block.json"
  # Slot time comes from genesis, even if the first elected slot is far from zero.
  jq -e --argjson start "$START" --argjson length "$(jq -er .slotLength "$G/shelley-genesis.json")" \
    '.time == ($start + (.slot * $length | round))' "$RUN/$tag-block.json"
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

payment "$PROPOSAL#0" 3998000000 1000000 spend
TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/spend.tx" --output-text)
submit_local() { "$CLI" dijkstra transaction submit --tx-file "$RUN/spend.tx" --testnet-magic 42; }
submit_local
for i in {1..15};do
  if curl -fs "$API/txs/$TX" > "$RUN/spend.json";then break;fi
  sleep 1
done
jq -e --arg tx "$TX" '.hash==$tx and .block_height>0 and .valid_contract and .output_amount==[{"unit":"lovelace","quantity":"3998000000"}]' "$RUN/spend.json"
if submit_local >"$RUN/replay.txt" 2>&1; then echo "Unexpected accepted replay"; exit 1; fi
grep -q AllInputsAreSpent "$RUN/replay.txt"
checkpoint Dijkstra 3 12 stable
checkpoint Dijkstra 4 12 floors
if [ "$SCENARIO" != sync ]; then
  first_slot=$((2 * $(jq -er .epochLength "$G/shelley-genesis.json")))
  # No local blocks in PV11. Require a PV12 block signed by Yano and accepted on the producer chain.
  proved=0
  while read -r slot hash; do
    test "$slot" -ge "$first_slot"
    if grep -F '"ns":"ChainDB.AddBlockEvent.AddedToCurrentChain"' "$RUN/producer.log" | grep -F "$hash" >/dev/null; then
      echo "Producer adopted Yano block $hash at slot $slot after the hard fork"
      proved=1
    fi
  done < <(sed -nE 's/.*Block #[0-9]+ produced: slot=([0-9]+), txs=[0-9]+, hash=([0-9a-f]+).*/\1 \2/p' "$RUN/yano.log")
  test "$proved" = 1
fi
amount=3998000000
if [ "$SCENARIO" = fork-leios ]; then
  # Keep the first pool voting while Yano is the sole staked ranking issuer.
  before_stop=$(wc -l < "$RUN/yano.log")
  stop_tracked "$PRODUCER"
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/voter.log" "${original[@]}" --shelley-bls-key "$KEYS/first/BLS.skey"
  PRODUCER=$HS_PID
  checkpoint Dijkstra 5 12 committee
  after_stop=$(wc -l < "$RUN/yano.log")
  certificates=()
  witnesses=()
  amount=3997000000
  payment "$TX#0" "$amount" 1000000 certified
  TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/certified.tx" --output-text)
  test "$(submit payment certified)" = 200
  for i in {1..40}; do
    if curl -fs "$API/txs/$TX" > "$RUN/certified.json"; then break; fi
    sleep 1
  done
  jq -e --arg tx "$TX" '.hash==$tx and .valid_contract and .dijkstra.source=="EB"' "$RUN/certified.json"
  test "$(submit replay certified)" = 400
  jq -e 'any(.validationErrors[]; .rule=="AllInputsAreSpent")' "$RUN/replay.json"
  checkpoint Dijkstra 6 12 certified
  require_certificate "$(jq -er .block "$RUN/certified.json")"
  # Attribute both votes to the same announcement, independently of the committee weights.
  grep -F '"ns":"Leios.Voting.Voted"' "$RUN/voter.log" | jq -es '
    [.[].data | select(.kind=="Voted")] | select(length==1) | .[0]' > "$RUN/vote.json"
  slot=$(jq -er .slot "$RUN/vote.json")
  grep -F "slot=$slot, txs=0, hash=$(jq -er .rbHash "$RUN/vote.json") Leios announcement" "$RUN/yano.log"
  grep -E "Leios vote signed for slot $slot$" "$RUN/yano.log"
  if grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/voter.log"; then exit 1; fi
fi
(cd "$RECEIVER" && query utxo --address "$ADDR" --output-json) > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" --argjson amount "$amount" 'length==1 and .[$tx].value.lovelace==$amount' "$RUN/utxo.json"
# A second competing header while both branches advance forces a fresh intersection.
# Require successful recovery and an independently matched checkpoint beyond that height.
# A reset during the explicit issuer stop is the only expected transport error.
if ! awk -v low="${before_stop:-0}" -v high="${after_stop:-0}" -v native_errors="$NATIVE_IMAGE_ERRORS" \
    -v issuer="$SCENARIO" -v height="$(jq -er .height "$RUN/floors-block.json")" '
    NR>low && NR<=high && /MiniProtoServerInboundHandler.*java.net.SocketException: Connection reset$/ { next }
    issuer!="sync" && / ERROR .*HeaderSyncManager.*blockNumber=[0-9]+: java.lang.IllegalStateException: Re-intersect competing Dijkstra branches$/ {
        split($0, parts, "blockNumber=")
        if (pending || parts[2]+0 >= height) bad=1
        pending=1
        print
        next
    }
    pending==1 && /Upstream peer session recovered successfully: reason=APPLY_FAILED/ { pending=2 }
    pending==2 && /Header intersection found at: .*slot=[0-9]+, hash=.[0-9a-f]{64}./ { pending=0; print }
    / ERROR / || $0 ~ native_errors { bad=1; print }
    END { exit (bad || pending) }
  ' "$RUN/yano.log" ||
    grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
