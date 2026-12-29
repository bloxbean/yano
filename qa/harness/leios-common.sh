# Shared private Dijkstra producer fixtures. Sourced after common.sh.

pool_keys() {
  local dir=$1
  dijkstra_issuer_keys "$dir"
  pool_certificate "$dir"
}

pool_certificate() {
  local dir=$1
  "$CLI" dijkstra stake-pool registration-certificate --cold-verification-key-file "$dir/cold.vkey" \
    --vrf-verification-key-file "$dir/VRF.vkey" --bls-signing-key-file "$dir/BLS.skey" \
    --pool-pledge 0 --pool-cost 340000000 --pool-margin 0 --testnet-magic "$QA_MAGIC" \
    --pool-reward-account-verification-key-file "$dir/owner.vkey" \
    --pool-owner-stake-verification-key-file "$dir/owner.vkey" --out-file "$dir/pool.cert"
  certificates+=(--certificate-file "$dir/pool.cert")
  witnesses+=(--signing-key-file "$dir/cold.skey" --signing-key-file "$dir/owner.skey")
}

stop_tracked() {
  kill -TERM "$1"
  wait "$1" || test $? = 143
  untrack_pid "$1"
}

untrack_pid() {
  awk -v stopped="$1" '$1 != stopped' "$PIDFILE" > "$PIDFILE.tmp"
  mv "$PIDFILE.tmp" "$PIDFILE"
}

require_certificate() {
  grep -F "$1" "$RUN/receiver.log" | jq -e -s --arg hash "$1" \
    'any(.[] | select(.ns=="ChainDB.AddBlockEvent.AddedToCurrentChain" or
                      .ns=="ChainDB.AddBlockEvent.SwitchedToAFork") | .data.leiosBlocks[]?; .certifies and .block.hash==$hash)'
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

payment() {
  "$CLI" dijkstra transaction build-raw --tx-in "$1" --tx-out "$ADDR+$2" \
    --fee "$3" "${certificates[@]}" --out-file "$RUN/$4.raw"
  "$CLI" dijkstra transaction sign --tx-body-file "$RUN/$4.raw" --signing-key-file "$KEYS/pay.skey" \
    "${witnesses[@]}" --testnet-magic "$QA_MAGIC" --out-file "$RUN/$4.tx"
}
