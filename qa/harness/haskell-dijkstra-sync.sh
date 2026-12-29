#!/bin/bash
# Private Conway PV11 -> Dijkstra PV12 using a ledger-enacted governance action.
source "$(dirname "$0")/common.sh"
source "$(dirname "$0")/leios-common.sh"
MODE=${1:-jvm}
set -eo pipefail
SCENARIO=${2:-sync}
case "$SCENARIO" in
  fork-leios|fork-enroll) leios=true ;;
  sync|fork-issuer|fork-batch) leios=false ;;
  *) exit 2 ;;
esac
RUN=$SP/runs/haskell-dijkstra-$SCENARIO-$MODE
HS=$RUN/producer
RECEIVER=$RUN/receiver
G=$RUN/genesis
SOURCE=$REPO/app/config/network/devnet/pv10
CLI=$HASKELL_NODE_DIR/bin/cardano-cli
assert_ports_free "$HTTP_A" "$N2N_A" "$N2N_B" "$HS_PORT" || exit 2
mkdir -p "$RUN"
# Exercise the same era-based validation start as public producers on a distinct private network.
if "$leios"; then QA_MAGIC=4242; fi
prepare_dijkstra_fixture
mkdir "$G"
cp "$SOURCE/alonzo-genesis.json" "$G/"
# Private zero thresholds let a single producer enact a real hard fork without voting keys.
jq '.dRepVotingThresholds.hardForkInitiation=0 | .poolVotingThresholds.hardForkInitiation=0' \
  "$SOURCE/conway-genesis.json" > "$G/conway-genesis.json"
START=$(($(date +%s)+5))
jq --argjson magic "$QA_MAGIC" --argjson start "$START" --arg key "60$PAYMENT" '
  .networkMagic=$magic | .systemStart=($start|todateiso8601) | .securityParam=4 | .epochLength=200 |
  .protocolParams.protocolVersion.major=11 | .initialFunds[$key]=5000000000' \
  "$SOURCE/shelley-genesis.json" > "$G/shelley-genesis.json"
jq --argjson magic "$QA_MAGIC" --argjson start "$START" '.protocolConsts.protocolMagic=$magic | .startTime=$start | .protocolConsts.k=4' \
  "$SOURCE/byron-genesis.json" > "$G/byron-genesis.json"
issuer=()
certificates=()
witnesses=()
if "$leios"; then
  # Use a temporary first issuer so both pools can register voting keys after the fork.
  pool_keys "$KEYS/first"
  jq --arg pool "$POOL" --arg vrf "$VRF" '
    .staking.pools=(.staking.pools|to_entries|map(.key=$pool|.value.publicKey=$pool|.value.vrf=$vrf)|from_entries) |
    .staking.stake |= map_values($pool)' \
    "$G/shelley-genesis.json" > "$G/first.json"
  mv "$G/first.json" "$G/shelley-genesis.json"
fi
if [ "$SCENARIO" != sync ]; then
  dijkstra_issuer_keys "$KEYS"
  owner=$("$CLI" dijkstra stake-address key-hash --stake-verification-key-file "$KEYS/owner.vkey")
  # Keep the initial relay catch-up within k blocks. At k=4, the pool can
  # discard origin before the relay has announced its first intersection.
  # A 90-slot forecast (3k/f) also covers sparse elections after handover.
  jq '.protocolConsts.k=18' "$G/byron-genesis.json" > "$G/pools.json"
  mv "$G/pools.json" "$G/byron-genesis.json"
  funds=60000000000
  if "$leios"; then
    funds=300000000000
    pool_certificate "$KEYS"
  fi
  jq --argjson funds "$funds" --arg pool "$POOL" --arg vrf "$VRF" --arg owner "$owner" --arg key "00$PAYMENT$owner" '
    .staking.pools[$pool]=(.staking.pools[] | .publicKey=$pool | .vrf=$vrf | .rewardAccount.credential.keyHash=$owner) |
    .staking.stake[$owner]=$pool | .initialFunds[$key]=$funds | .activeSlotsCoeff=0.6 | .securityParam=18 | .epochLength=300' \
    "$G/shelley-genesis.json" > "$G/pools.json"
  mv "$G/pools.json" "$G/shelley-genesis.json"
  issuer=(-Dyano.block-producer.enabled=true -Dyano.block-producer.slot-leader-mode=true
    -Dyano.block-producer.vrf-skey-file="$KEYS/VRF.skey" -Dyano.block-producer.kes-skey-file="$KEYS/KES.skey"
    -Dyano.block-producer.opcert-file="$KEYS/op.cert")
  if "$leios"; then
    issuer+=(-Dyano.upstream.validation.start.mode=era -Dyano.upstream.validation.start.era=conway)
    if [ "$SCENARIO" = fork-leios ]; then issuer+=(-Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey"); fi
  fi
fi
# For all issuers exercise an actual front relay in both directions.
peer=$N2N_A
receiver_peer=$N2N_A
upstream=$N2N_B
if [ "$SCENARIO" != sync ]; then
  peer=$HS_PORT
  receiver_peer=$N2N_B
  upstream=$HS_PORT
fi
prepare_haskell "$HS" "$peer" "$G"
if [ "$SCENARIO" = sync ]; then
  echo '{"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}' > "$HS/files/topology.json"
fi
cp "$SOURCE/vrf.skey" "$KEYS/haskell-vrf.skey"
chmod 600 "$KEYS/haskell-vrf.skey"
original=(--shelley-kes-key "$SOURCE/kes.skey" --shelley-vrf-key "$KEYS/haskell-vrf.skey"
  --shelley-operational-certificate "$SOURCE/opcert.cert")
if "$leios"; then
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" --shelley-kes-key "$KEYS/first/KES.skey" \
    --shelley-vrf-key "$KEYS/first/VRF.skey" --shelley-operational-certificate "$KEYS/first/op.cert" \
    --shelley-bls-key "$KEYS/first/BLS.skey"
else
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" "${original[@]}"
fi
PRODUCER=$HS_PID
prepare_haskell "$RECEIVER" "$receiver_peer" "$G"
if [ "$SCENARIO" != sync ]; then
  # The pool can be more than k blocks ahead on a cold JVM start. Let Yano
  # catch up before the relay asks Yano to serve headers in the other direction.
  topology=$RECEIVER/files/topology.json
  start_haskell "$RECEIVER" "$RUN/receiver.log"
  RECEIVER_PID=$HS_PID
  # Connect as soon as the relay is live, before submitting the proposal.
  # cardano-node binds its sockets only after the network start time.
  for i in {1..60}; do
    kill -0 "$RECEIVER_PID"
    if hs_tip "$RECEIVER" >/dev/null; then break; fi
    sleep 0.25
  done
  start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$upstream" "${issuer[@]}"
fi
cd "$HS"
export CARDANO_NODE_SOCKET_PATH=db/node.socket
query() { "$CLI" query "$@" --testnet-magic "$QA_MAGIC"; }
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
outputs=(--tx-out "$ADDR+3999000000")
if [ "$SCENARIO" = fork-batch ]; then
  outputs=(--tx-out "$ADDR+1999000000" --tx-out "$ADDR+1000000000" --tx-out "$ADDR+1000000000")
fi
"$CLI" conway transaction build-raw --tx-in "$INPUT" "${outputs[@]}" \
  --fee 1000000 --proposal-file fork.action --out-file fork.raw
"$CLI" conway transaction sign --tx-body-file fork.raw --signing-key-file "$KEYS/pay.skey" \
  --testnet-magic "$QA_MAGIC" --out-file fork.tx
"$CLI" conway transaction submit --tx-file fork.tx --testnet-magic "$QA_MAGIC"
PROPOSAL=$("$CLI" conway transaction txid --tx-file fork.tx --output-text)
# The follower must fetch the proposal from history before following live.
if [ "$SCENARIO" = sync ]; then
  start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$upstream"
fi
API=http://127.0.0.1:$HTTP_A/api/v1
wait_ready "$HTTP_A" 45
if [ "$SCENARIO" = sync ]; then
  start_haskell "$RECEIVER" "$RUN/receiver.log"
  RECEIVER_PID=$HS_PID
fi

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
  # During a slot battle one node can still be serving the losing sibling.
  # Require exact matches with both reference nodes in the requested epoch.
  local matched=0
  for i in {1..12}; do
    echo "$tip" > "$RUN/$tag-tip.json"
    query tip > "$RUN/$tag-producer.json"
    block=$(echo "$tip"|jq -er '.block')
    if curl -fs "$API/blocks/$block" > "$RUN/$tag-block.json" &&
        jq -e --arg hash "$(echo "$tip"|jq -er .hash)" '.hash==$hash' "$RUN/$tag-block.json" >/dev/null &&
        curl -fs "$API/blocks/$(jq -er .block "$RUN/$tag-producer.json")" > "$RUN/$tag-upstream.json" &&
        jq -e --arg hash "$(jq -er .hash "$RUN/$tag-producer.json")" '.hash==$hash' "$RUN/$tag-upstream.json" >/dev/null; then
      matched=1
      break
    fi
    sleep 1
    tip=$(hs_tip "$RECEIVER")
  done
  if [ "$matched" != 1 ]; then
    echo "VERDICT: FAIL (selected chains did not converge at $tag)"
    exit 1
  fi
  # Slot time comes from genesis, even if the first elected slot is far from zero.
  jq -e --argjson start "$START" --argjson length "$(jq -er .slotLength "$G/shelley-genesis.json")" \
    '.time == ($start + (.slot * $length | round))' "$RUN/$tag-block.json"
  curl -fsS "$API/governance/proposals?status=all" > "$RUN/$tag-proposals.json"
  capture_dijkstra_ledger "$tag"
  python3 "$REPO/qa/tools/check_dijkstra_fork.py" "$RUN" "$tag" "$era" "$epoch" "$version" "$PROPOSAL"
}

# A pre-started issuer may already be at the tip when submission returns.
for i in {1..25}; do
  if curl -fs "$API/txs/$PROPOSAL" | jq -e --arg tx "$PROPOSAL" '.hash==$tx' >/dev/null; then break; fi
  sleep 1
done
checkpoint Conway 0 11 before
if [ "$SCENARIO" != sync ]; then
  jq --argjson port "$N2N_A" '
    .localRoots += [{"accessPoints":[{"address":"127.0.0.1","port":$port}],"valency":1}] |
    .bootstrapPeers += [{"address":"127.0.0.1","port":$port}]' "$topology" > "$RUN/relay.json"
  mv "$RUN/relay.json" "$topology"
  kill -HUP "$RECEIVER_PID"
fi
checkpoint Conway 1 11 ratification
checkpoint Dijkstra 2 12 after

if [ "$SCENARIO" = fork-batch ]; then
  source "$REPO/qa/harness/dijkstra-batch.sh"
else
  payment "$PROPOSAL#0" 3998000000 1000000 spend
  TX=$("$CLI" dijkstra transaction txid --tx-file "$RUN/spend.tx" --output-text)
  submit_local() { "$CLI" dijkstra transaction submit --tx-file "$RUN/spend.tx" --testnet-magic "$QA_MAGIC"; }
  submit_local
  for i in {1..15};do
    if curl -fs "$API/txs/$TX" > "$RUN/spend.json";then break;fi
    sleep 1
  done
  jq -e --arg tx "$TX" '.hash==$tx and .block_height>0 and .valid_contract and .output_amount==[{"unit":"lovelace","quantity":"3998000000"}]' "$RUN/spend.json"
  if submit_local >"$RUN/replay.txt" 2>&1; then echo "Unexpected accepted replay"; exit 1; fi
  grep -q AllInputsAreSpent "$RUN/replay.txt"
fi
checkpoint Dijkstra 3 12 stable
issuer_logs=("$RUN/yano.log")
if [ "$SCENARIO" = fork-enroll ]; then
  # The pool registered on chain at PV12 without loading its BLS signing key into Yano.
  stop_tracked "$YANO_PID"
  cp "$RUN/chainstate/IDENTITY" "$RUN/original-chain-id"
  test ! -e "$RUN/chainstate-votes"
  mv "$RUN/yano.log" "$RUN/before-enrollment.log"
  issuer_logs=("$RUN/before-enrollment.log" "$RUN/yano.log")
  start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$upstream" "${issuer[@]}" \
    -Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey"
  wait_ready "$HTTP_A" 45
  cmp "$RUN/original-chain-id" "$RUN/chainstate/IDENTITY"
  test -f "$RUN/chainstate-votes/CURRENT"
  cutoff=$(sed -nE 's/.*Leios voting journal excludes announcement slots through ([0-9]+)$/\1/p' "$RUN/yano.log")
  test "$cutoff" -ge "$(jq -er .slot "$RUN/stable-block.json")"
fi
checkpoint Dijkstra 4 12 floors
if [ "$SCENARIO" = fork-batch ]; then
  jq -e '.fees=="2000000"' "$RUN/stable-pots.json"
  jq -e '.fees=="0"' "$RUN/floors-pots.json"
fi
if [ "$SCENARIO" != sync ]; then
  first_slot=$((2 * $(jq -er .epochLength "$G/shelley-genesis.json")))
  # The same producer must issue on both sides of the on-chain transition.
  for node in receiver producer; do
    grep -E '"ns":"ChainDB[.]AddBlockEvent[.](AddedToCurrentChain|SwitchedToAFork)"' "$RUN/$node.log" |
      jq -r '.data.newtip' > "$RUN/$node-adopted.txt"
  done
  awk -v hf="$first_slot" '
    FNR==NR {adopted[$1]=1; next}
    /Block #[0-9]+ produced: slot=/ {
      split($0, a, "slot="); split(a[2], b, ","); slot=b[1]
      split($0, a, "hash="); split(a[2], b, " "); point=b[1] "@" slot
      if (slot+0<hf && /Leios announcement/) exit 1
      if (adopted[point]) {
        print "Haskell receiver adopted Yano block " point
        if (slot+0<hf) conway=1; else dijkstra=1
      }
    }
    /Leios vote signed for slot/ {split($0, vote, "slot "); if (vote[2]+0<hf) exit 1}
    END {if (!conway || !dijkstra) exit 1}
  ' "$RUN/receiver-adopted.txt" "${issuer_logs[@]}"
  # Also prove propagation upstream after activation.
  awk -v hf="$first_slot" -F@ '$2>=hf' "$RUN/producer-adopted.txt" |
    grep -Fxf <(sed -nE 's/.*Block #[0-9]+ produced: slot=([0-9]+), txs=[0-9]+, hash=([0-9a-f]+).*/\2@\1/p' "${issuer_logs[@]}")
fi
amount=3998000000
if "$leios"; then
  # Keep the first pool voting while Yano is the sole staked ranking issuer.
  before_stop=$(awk 'END {print NR}' "${issuer_logs[@]}")
  stop_tracked "$PRODUCER"
  HS_PORT=$N2N_B start_haskell "$HS" "$RUN/voter.log" "${original[@]}" --shelley-bls-key "$KEYS/first/BLS.skey"
  PRODUCER=$HS_PID
  checkpoint Dijkstra 5 12 committee
  after_stop=$(awk 'END {print NR}' "${issuer_logs[@]}")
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
if [ "$SCENARIO" = fork-batch ]; then
  jq -e --slurpfile expected "$RUN/batch-2-expected.json" 'map_values(.value.lovelace)==$expected[0]' "$RUN/utxo.json"
else
  jq -e --arg tx "$TX#0" --argjson amount "$amount" 'length==1 and .[$tx].value.lovelace==$amount' "$RUN/utxo.json"
fi
# A second competing header while both branches advance forces a fresh intersection.
# Require successful recovery and an independently matched checkpoint beyond that height.
# A reset during the explicit issuer stop is the only expected transport error.
if ! awk -v low="${before_stop:-0}" -v high="${after_stop:-0}" -v native_errors="$NATIVE_IMAGE_ERRORS" \
    -v issuer="$SCENARIO" -v height="$(jq -er .height "$RUN/floors-block.json")" '
    NR>low && NR<=high && /MiniProtoServerInboundHandler.*java.net.SocketException: Connection reset$/ { next }
    issuer!="sync" && / ERROR .*HeaderSyncManager.*blockNumber=[0-9]+: java.lang.IllegalStateException: Re-intersect competing Praos branches$/ {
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
  ' "${issuer_logs[@]}" ||
    grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure|CandidateTooSparse' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
