# Sourced by haskell-dijkstra-devnet.sh. The voter and reference receiver
# keep running throughout the fork. Only the local test link changes target.
partition_link() {
  python3 "$REPO/scripts/network/tcp_fault_proxy.py" --listen-port "$relay_source" \
    --target-host 127.0.0.1 --target-port "$1" --control-port "$control" > "$RUN/link-$1.log" 2>&1 &
  link_pid=$!
  track_pid "$link_pid" leios-link
  for i in {1..50}; do
    kill -0 "$link_pid"
    if curl -fs "http://127.0.0.1:$control/status" > "$RUN/link-$1.json"; then return; fi
    sleep 0.1
  done
  return 1
}

prepare_partition() {
  relay_source=$((N2N_B + 1))
  control=$((N2N_B + 2))
  other_port=$((HS_PORT + 1))
  other=$RUN/issuer
  assert_ports_free "$relay_source" "$control" "$other_port" || exit 2
  partition_link "$N2N_A"
  prepare_direct "$other" "$N2N_A"
  HS_PORT=$other_port start_haskell "$other" "$RUN/connected.log"
  other_pid=$HS_PID
}

isolate_issuer() {
  local receiver=$HS_PID
  hs_tip "$other" > "$RUN/partition-tip.json"
  jq -e '.epoch==3' "$RUN/partition-tip.json"
  curl -fsS "$API/blocks/$(jq -er .block "$RUN/partition-tip.json")" |
    jq -e --arg hash "$(jq -er .hash "$RUN/partition-tip.json")" '.hash==$hash'
  stop_tracked "$other_pid"
  echo '{"localRoots":[],"publicRoots":[],"useLedgerAfterSlot":-1}' > "$other/files/topology.json"
  # Only the second pool's ranking credentials move to this issuer.
  # Its BLS key stays with the voting Yano node on the other side.
  HS_PORT=$other_port start_haskell "$other" "$RUN/isolated.log" \
    --shelley-vrf-key "$KEYS/second/VRF.skey" --shelley-kes-key "$KEYS/second/KES.skey" \
    --shelley-operational-certificate "$KEYS/second/op.cert"
  other_pid=$HS_PID
  HS_PID=$receiver
  payment "$INPUT" 4998000000 2000000 competing
  winner=$("$CLI" dijkstra transaction txid --tx-file "$RUN/competing.tx" --output-text)
  for i in {1..60}; do
    kill -0 "$other_pid"
    if hs_tip "$other" > "$RUN/isolated-tip.json"; then break; fi
    sleep 0.25
  done
  (cd "$other" && "$CLI" dijkstra transaction submit --testnet-magic 42 --socket-path db/node.socket \
    --tx-file "$RUN/competing.tx")
}

heal_partition() {
  local slot height api code
  require_certificate "$BLOCK"
  height=$(jq -er .block_height "$RUN/spend.json")
  hs_tip "$other" > "$RUN/winning-tip.json"
  jq -e --argjson height "$height" '.block > $height' "$RUN/winning-tip.json"
  (cd "$other" && "$CLI" dijkstra query utxo --address "$ADDR" --testnet-magic 42 \
    --socket-path db/node.socket --output-json) > "$RUN/winning-utxo.json"
  jq -e --arg out "$winner#0" 'length==1 and .[$out].value.lovelace==4998000000' "$RUN/winning-utxo.json"

  # Extend the certified output in a second election. Cut the link after the vote,
  # before the parent can be certified. The replacement branch spends its ancestor.
  payment "$TX#0" 4998000000 1000000 pending
  pending=$("$CLI" dijkstra transaction txid --tx-file "$RUN/pending.tx" --output-text)
  test "$(submit pending pending)" = 200
  for i in {1..80}; do
    if [ "$(grep -c 'Leios vote signed' "$RUN/relay/yano.log")" -ge 2 ]; then break; fi
    sleep 0.1
  done
  slot=$(sed -nE 's/.*Leios vote signed for slot ([0-9]+).*/\1/p' "$RUN/relay/yano.log" | tail -1)
  test "$(grep -c 'Leios vote signed' "$RUN/relay/yano.log")" = 2
  grep -F "slot=$slot," "$RUN/yano.log" | grep -F 'Leios announcement'
  stop_tracked "$link_pid"
  partition_link "$other_port"
  stop_tracked "$PRODUCER"
  test "$(grep -c 'Leios certificate' "$RUN/yano.log")" = 1
  mv "$RUN/yano.log" "$RUN/losing.log"
  await_relay_tx "$winner" winner
  grep -F 'type=REAL_REORG' "$RUN/relay/yano.log"
  # Recover the original issuer's own database against the winning branch.
  start_dijkstra_relay "$RUN" "$HTTP_A" "$N2N_A" "$N2N_B" \
    -Dyano.block-producer.bls-skey-file="$KEYS/BLS.skey"
  wait_ready "$HTTP_A" 45
  for i in {1..80}; do
    if curl -fs "$API/txs/$winner" > "$RUN/winner.json"; then break; fi
    sleep 0.25
  done
  jq -e --arg tx "$winner" '.hash==$tx and .dijkstra.source=="RB"' "$RUN/winner.json"
  for port in "$HTTP_A" "$HTTP_B"; do
    api=http://127.0.0.1:$port/api/v1
    for old in "$TX" "$pending"; do
      code=$(curl -sS "$api/txs/$old" -o "$RUN/removed-$port-$old.json" -w '%{http_code}')
      test "$code" = 404
    done
    curl -fsS "$api/blocks/$height" > "$RUN/changed-$port.json"
    jq -e --arg old "$BLOCK" '.hash!=$old and (.hash|length)==64' "$RUN/changed-$port.json"
  done
  test "$(jq -er .hash "$RUN/changed-$HTTP_A.json")" = "$(jq -er .hash "$RUN/changed-$HTTP_B.json")"
  checkpoint 4
  grep -m1 -F 'SwitchedToAFork' "$RUN/receiver.log" | cut -c1-240
  query utxo --address "$ADDR" --output-json > "$RUN/utxo.json"
  diff -u <(jq -S . "$RUN/winning-utxo.json") <(jq -S . "$RUN/utxo.json")
  if grep -E 'InvalidBlock|ChainValidationFailure|ExnLeios|CandidateTooSparse|PastHorizon' "$RUN"/{receiver,isolated}.log |
       cut -c1-240; then exit 1; fi
  # ChainSync probes for the old tip must miss before the common ancestor is found.
  if grep -Eh " ERROR |$NATIVE_IMAGE_ERRORS|CATASTROPHIC ROLLBACK|[Nn]once mismatch" "$RUN"/{yano,losing,relay/yano}.log |
      grep -Ev 'ChainsyncAgent.*I(n)?tersect not found. Tip:|N2NPeerFetcher.*IntersectNotFound: Tip[(]point=|MiniProtoServerInboundHandler.*java.net.SocketException: Connection reset$'; then
    exit 1
  fi
  echo "Partition healed, replaced $BLOCK with $(jq -er .hash "$RUN/changed-$HTTP_A.json") at height $height, withdrew vote at slot $slot"
  echo "VERDICT: PASS"
}
