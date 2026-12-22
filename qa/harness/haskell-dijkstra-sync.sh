#!/bin/bash
# Private Conway PV11 -> Dijkstra PV12 using a ledger-enacted governance action.
source "$(dirname "$0")/common.sh"
MODE=${1:-jvm}
set -eo pipefail
RUN=$SP/runs/haskell-dijkstra-sync-$MODE
HS=$RUN/producer
RECEIVER=$RUN/receiver
G=$RUN/genesis
SOURCE=$REPO/app/config/network/devnet/pv10
CLI=$HASKELL_NODE_DIR/bin/cardano-cli
assert_ports_free "$HTTP_A" "$N2N_A" "$N2N_B" "$HS_PORT" || exit 2
mkdir -p "$RUN"
"$HASKELL_NODE_DIR/bin/cardano-node" --version > "$RUN/version.txt"
grep -q 7dbbe7a9217ba3a7f8d1c1cbc7aad7e66f0ee917 "$RUN/version.txt" &&
  cmp -s "$HASKELL_NODE_DIR/files/dijkstra-genesis.json" "$REPO/testkit/src/main/resources/dijkstra/genesis-11.3.0.json" || {
  echo "VERDICT: BLOCKED (requires cardano-node 11.3.0 and its genesis)"; exit 2;
}
umask 077
KEYS=$(mktemp -d)
trap 'set +e; kill_tracked; rm -rf "$KEYS"' EXIT
"$CLI" address key-gen --verification-key-file "$KEYS/pay.vkey" --signing-key-file "$KEYS/pay.skey"
PAYMENT=$("$CLI" address key-hash --payment-verification-key-file "$KEYS/pay.vkey")
ADDR=$("$CLI" address build --payment-verification-key-file "$KEYS/pay.vkey" --testnet-magic 42)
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
prepare_haskell "$HS" "$N2N_A" "$G"
echo '{"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}' > "$HS/files/topology.json"
cp "$SOURCE/vrf.skey" "$KEYS/vrf.skey"
chmod 600 "$KEYS/vrf.skey"
HS_PORT=$N2N_B start_haskell "$HS" "$RUN/producer.log" \
  --shelley-kes-key "$SOURCE/kes.skey" --shelley-vrf-key "$KEYS/vrf.skey" \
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
genesis_options=()
for era in byron shelley alonzo conway dijkstra; do
  genesis_options+=("-Dyano.genesis.$era-genesis-file=$HS/files/$era-genesis.json")
done
start_yano "$MODE" "$RUN" "$HTTP_A" "$N2N_A" "$RUN/yano.log" \
  -Dquarkus.http.host=127.0.0.1 -Dyano.genesis.protocol-parameters-file= \
  -Dyano.upstream.validation.level=praos-ledger -Dyano.upstream.validation.opcert-counter-mode=strict \
  -Dyano.upstream.validation.start.mode=immediate -Dyano.upstream.validation.start.slot=-1 \
  -Dyano.upstream.validation.start.hash= -Dyano.relay.connection.source-port-reuse=false \
  -Dyano.network=custom-42 -Dyano.remote.protocol-magic=42 \
  -Dyano.remote.host=127.0.0.1 -Dyano.remote.port="$N2N_B" -Dyano.server.enabled=true \
  -Dyano.validation.engine=java-julc "${genesis_options[@]}" \
  -Dyano.genesis.shelley-genesis-hash="$(jq -r .ShelleyGenesisHash "$HS/configuration.json")" \
  -Dyano.genesis.dijkstra-genesis-hash="$(jq -r .DijkstraGenesisHash "$HS/configuration.json")"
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
  curl -fsS "$API/epochs/latest/parameters" > "$RUN/$tag-params.json"
  curl -fsS "$API/node/epoch-nonce" > "$RUN/$tag-nonce.json"
  query protocol-parameters > "$RUN/$tag-reference.json"
  query protocol-state > "$RUN/$tag-protocol.json"
  query ledger-state > "$RUN/$tag-ledger.json"
  curl -fsS "$API/epochs/latest/adapot" > "$RUN/$tag-pots.json"
  curl -fsS "$API/accounts/registrations" > "$RUN/$tag-accounts.json"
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
(cd "$RECEIVER" && query utxo --address "$ADDR" --output-json) > "$RUN/utxo.json"
jq -e --arg tx "$TX#0" 'length==1 and .[$tx].value.lovelace==3998000000' "$RUN/utxo.json"
if grep -E " ERROR |$NATIVE_IMAGE_ERRORS" "$RUN/yano.log" || grep -E 'ExnLeios|InvalidBlock|ChainValidationFailure' "$RUN/receiver.log"; then
  echo "VERDICT: FAIL (node errors)"
  exit 1
fi
echo "VERDICT: PASS"
