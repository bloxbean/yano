# Connect to Cardano

Configure public-network profiles and upstream peers.

Canonical URL: https://getyano.dev/node/networks/

Yano defaults to Cardano **preprod**, with the upstream host `preprod-node.world.dev.cardano.org`, port `30000`, and network magic `1` in the bundled application configuration.

From an extracted distribution:

```bash
./yano.sh start:preprod
```

Other packaged network profiles include `mainnet`, `preview`, and `sanchonet`. Use a **separate storage directory for each network**. Do not point a new network profile at another network's chain state.

## Temporary Dijkstra and Musashi testnets

Use a Dijkstra-capable JVM distribution that includes both the selected
`config/application-<network>.yml` and its `config/network/<network>/`
directory. Check for these files first. The launcher accepts custom
names even when their settings are missing, which can leave preprod
defaults in effect.

Run one of the following commands from the extracted ZIP:

| Command | Network | Magic | Data directory |
| --- | --- | ---: | --- |
| `./yano.sh start:dijkstra` | Dijkstra testnet, ordinary blocks | 6 | `./chainstate-dijkstra` |
| `./yano.sh start:musashi` | Musashi W51, Linear Leios | 164 | `./chainstate-musashi` |

Each profile selects its public relay and five genesis files. Both run as
followers with the inbound node-to-node server disabled and strict Praos
header checks from genesis. No local Haskell node is required. To also
check Conway transactions during sync, append `,shadow-sync` to the command.

Check `curl -fsS http://localhost:7070/api/v1/node/config` for the expected
network and magic. Both use the default HTTP port, so use separate ports
and installation directories if running them concurrently. These networks
can reset or retire. After a reset, use updated configuration and a fresh
data directory for that network.

The [W51 reset](https://github.com/input-output-hk/ouroboros-leios/releases/tag/rc-2026w51)
on 18 December 2026 kept magic 164. Keep W49a data separate and start W51
with the new genesis files in an empty directory. The same follower supports
a custom network with Shelley protocol major 12, a Dijkstra genesis file,
and an empty first ranking block at height zero in epoch zero. A network
starting in Conway must still enact its fork before applying Dijkstra blocks.

## Configure the node

Place overrides in `config/application.yml` relative to the working directory. For example:

```yaml
yano:
  storage:
    path: ./chainstate-preprod
  remote:
    host: preprod-node.world.dev.cardano.org
    port: 30000
```

Profiles compose with a comma-separated list. Network profiles set genesis/network values; additional profiles enable optional behavior:

```bash
./yano.sh start:preprod,relay
./yano.sh start:preprod,wallet
./yano.sh start:mainnet,small,wallet
```

The first enables the packaged relay profile. The second enables wallet discovery indexes and requires a fresh sync for complete coverage. The third also selects memory-bounded runtime settings. See [runtime profiles](/start/runtime-profiles/) to choose a size and combine it with wallet support.

## Observe synchronization

```bash
curl -fsS http://localhost:7070/api/v1/status
curl -fsS http://localhost:7070/api/v1/node/tip
```

Readiness and sync completion are different. A healthy process can still be catching up. Compare the local tip, remote tip, peer state, and recent progress before relying on current data.

The N2N server normally listens on `13337`. A downstream consumer must use matching network magic and genesis. For a local devnet, that magic is `42`; do not connect a public-network consumer using it.

## Upstream selection and validation

Yano supports trusted-single, trusted-failover, static-multi, and p2p-relay modes. See [upstream configuration](/node/upstream/) for their tradeoffs and the current validation boundary.
