# Two separately signed children. The second payment spends the first batch's
# three outputs by the IDs returned by cardano-cli, each at output index zero.
parent=$PROPOSAL#0
inputs=("$PROPOSAL#1" "$PROPOSAL#2")
for round in 1 2; do
  prefix="$RUN/batch-$round"
  children=()
  for index in 0 1; do
    sub="$prefix-$index"
    "$CLI" dijkstra sub-transaction build-raw --tx-in "${inputs[$index]}" --tx-out "$ADDR+1000000000" \
      --out-file "$sub.raw"
    "$CLI" dijkstra sub-transaction sign --sub-tx-file "$sub.raw" --signing-key-file "$KEYS/pay.skey" --out-file "$sub.tx"
    children+=(--signed-sub-tx-file "$sub.tx")
    inputs[$index]=$("$CLI" dijkstra sub-transaction txid --signed-sub-tx-file "$sub.tx" --output-text)#0
  done
  amount=$((1999000000 - round * 1000000))
  "$CLI" dijkstra transaction build-raw --tx-in "$parent" --tx-out "$ADDR+$amount" --fee 1000000 \
    "${children[@]}" --out-file "$prefix.raw"
  "$CLI" dijkstra transaction sign --tx-body-file "$prefix.raw" --signing-key-file "$KEYS/pay.skey" \
    --testnet-magic "$QA_MAGIC" --out-file "$prefix.tx"
  TX=$("$CLI" dijkstra transaction txid --tx-file "$prefix.tx" --output-text)
  parent=$TX#0
  if [ "$round" = 1 ]; then
    "$CLI" dijkstra transaction submit --tx-file "$prefix.tx" --testnet-magic "$QA_MAGIC"
  else
    test "$(submit batch-submit "batch-$round")" = 200
  fi
  for i in {1..20}; do
    if curl -fs "$API/txs/$TX" > "$prefix.json"; then break; fi
    sleep 1
  done
  jq -e --arg tx "$TX" '.hash==$tx and .block_height>0 and .valid_contract and .fees=="1000000"' "$prefix.json"
  for index in 0 1; do
    hash=${inputs[$index]%#0}
    curl -fsS "$API/txs/$hash" > "$prefix-$index.json"
    jq -e --arg tx "$TX" --arg hash "$hash" --arg block "$(jq -er .block "$prefix.json")" --argjson n "$index" '
      .block==$block and .hash==$hash and .valid_contract and .fees=="0" and
      .dijkstra.parent_hash==$tx and .dijkstra.sub_index==$n' "$prefix-$index.json"
  done
  jq -n --arg a "${inputs[0]}" --arg b "${inputs[1]}" --arg parent "$parent" --argjson amount "$amount" \
    '{($a):1000000000,($b):1000000000,($parent):$amount}' > "$prefix-expected.json"
  curl -fsS "$API/addresses/$ADDR/utxos" > "$prefix-utxos.json"
  jq -e --slurpfile expected "$prefix-expected.json" '
    length==3 and (map({key:(.tx_hash+"#"+(.output_index|tostring)),value:(.amount[0].quantity|tonumber)})|from_entries)==$expected[0]' "$prefix-utxos.json"
  for i in {1..15}; do
    if query utxo --address "$ADDR" --output-json | jq -e --arg key "$parent" 'has($key)' >/dev/null; then break; fi
    sleep 1
  done
  query utxo --address "$ADDR" --output-json > "$prefix-haskell.json"
  jq -e --slurpfile expected "$prefix-expected.json" 'map_values(.value.lovelace)==$expected[0]' "$prefix-haskell.json"
  test "$(submit batch-replay-$round "batch-$round")" = 400
  jq -e 'any(.validationErrors[]; .rule=="AllInputsAreSpent")' "$RUN/batch-replay-$round.json"
done
