# HTTP API

Discover release-matched OpenAPI schemas and the main API groups.

Canonical URL: https://getyano.dev/reference/http-api/

The default application API prefix is `/api/v1`. Management endpoints under `/q` and the console under `/ui/` sit outside that prefix.

For transaction-building SDK integrations, see [Build with any SDK](/develop/blockfrost/).

## Explore the running node

Open `http://localhost:7070/q/swagger-ui`. The node supplies these OpenAPI documents:

| Document | Scope |
| --- | --- |
| `/q/openapi-core` | Chain, ledger, transactions, evaluation, read-only node status |
| `/q/openapi-devnet` | Local faucet, snapshots, rollback, time controls |
| `/q/openapi-admin` | Node lifecycle, plugin operations, diagnostics |
| `/q/openapi-history` | Historical coverage and maintenance |
| `/q/openapi` | All API groups |

Download the schema from **your actual binary**:

```bash
curl -fsS 'http://localhost:7070/q/openapi?format=json' -o yano-openapi.json
```

The main route families under the prefix are `node`, `status`, `blocks`, `epochs`, `accounts`, `addresses`, `utxos`, `credentials`, `txs`, `tx`, `utils/txs`, `scripts`, `governance`, `network`, `genesis`, `events` (SSE), `history`, `devnet`, `plugin-operations`, and `admin/mempool/transactions`.

The site provides a [source-derived route inventory](/ai/routes.json), not a substitute for a complete OpenAPI schema. Routes can be feature-gated, require credentials, or return unavailable when required data is absent.

## Common requests

```bash
curl -fsS http://localhost:7070/api/v1/node/tip
curl -fsS http://localhost:7070/api/v1/status
curl -fsS http://localhost:7070/api/v1/epochs/latest/parameters
curl -fsS http://localhost:7070/q/health/ready
```

Node lifecycle and debug operations are administrative actions. Do not expose a development node's complete API surface to untrusted clients. Consult the relevant feature guide for authentication and configuration.

Swagger UI can be disabled with `YANO_SWAGGER_UI_ENABLED=false` or `-Dquarkus.swagger-ui.always-include=false`. Disabling a documentation UI does not disable the underlying APIs.

## Dijkstra protocol parameters

`GET /api/v1/epochs/latest/parameters` and `GET /api/v1/epochs/{number}/parameters` expose
the [Dijkstra parameters](https://github.com/IntersectMBO/cardano-ledger/blob/3fba378154ad704ad9988594c4bc4427b65a6d5b/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs#L799-L1120)
from the requested epoch, starting with protocol version 12. Conway responses omit these fields.

| Group | REST fields |
| --- | --- |
| Pool rewards | `max_pledge_leverage`, `min_pool_margin` |
| Reference scripts | `max_ref_script_size_per_block`, `max_ref_script_size_per_tx`, `ref_script_cost_stride`, `ref_script_cost_multiplier` |
| Leios | `leios_announcement_period_length`, `leios_vote_period_length`, `leios_diffusion_period_length`, `leios_committee_size`, `leios_quorum_stake_threshold` |
| Endorser blocks | `max_endorser_block_references_size`, `max_endorser_block_txs_size`, `max_endorser_block_ex_mem`, `max_endorser_block_ex_steps`, `max_ref_script_size_per_endorser_block` |
| Peras | `peras_min_candidate_block_age`, `peras_healing_factor`, `peras_cert_boost`, `peras_target_committee_size`, `peras_bootstrap_round`, `peras_quorum_threshold_safety_margin` |
| Reference inputs | `ref_inputs_cost_per_multi_asset_byte`, `ref_inputs_cost_per_datum_byte` |

The endorser execution limits use decimal strings, like the existing block limits.
A `null` leverage means the cap is disabled. A `null` bootstrap round disables Peras,
while `0` is a valid round. The historical 11.2 Dijkstra testnet reports
`ref_inputs_cost_per_multi_asset_policy` in place of the per-byte price.
