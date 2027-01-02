---
title: "Configuration guide"
description: "Understand configuration layers, defaults, profiles, and build-time settings."
sidebar:
  order: 1
---

Yano's runnable application uses Quarkus configuration. Edit `config/application.yml` in your extracted release directory for operator overrides. The application also carries bundled defaults; the generated catalog describes the current source version, so check your downloaded release's config for supported settings.

## Layering

Run from the extracted distribution directory. Put persistent local overrides in `config/application.yml`; compose optional `application-<profile>.yml` files through the launcher:

```bash
./yano.sh start:preprod,relay,praos-lite
```

System properties use the full property name, such as `-Dquarkus.http.port=7071`. When invoking Java directly, JVM `-D` arguments go **before** `-jar`.

```bash
java -Dquarkus.profile=devnet -Dquarkus.http.port=7071 -jar yano.jar
```

Environment aliases explicitly supplied by packaged YAML are preserved in the [generated configuration catalog](/reference/configuration-catalog/). That catalog separates each file/profile; a profile value is not a universal default.

## Common settings

| Setting | Meaning |
| --- | --- |
| `quarkus.http.port` | HTTP API and console port; bundled value `7070` |
| `yano.network` | Network identity; bundled value `preprod` |
| `yano.remote.host` / `port` | Selected upstream connection |
| `yano.storage.path` | Local node database |
| `yano.server.port` | Node-to-node server port |
| `yano.n2c.socket-path` | Local node-to-client socket; empty (bundled) keeps it off |
| `yano.block-producer.block-time-millis` | `0` derives timing from genesis |
| `yano.plugins.directory` | JVM plugin directory |

## Local node-to-client socket

Set `yano.n2c.socket-path` to a Unix socket path to serve cardano-node's local (node-to-client) protocols, for clients such as Ogmios that expect a cardano-node socket:

```yaml
yano:
  n2c:
    socket-path: ./node.socket
```

The socket uses the node's protocol magic and serves four mini-protocols:

- **Chain sync** of full blocks, as stored.
- **Local state query** of the ledger state at Yano's canonical tip, the only state Yano keeps: acquiring the tip, or a point that is the tip, works; any older point, including the immutable tip, fails with `AcquireFailurePointTooOld`. With `yano.utxo.applyAsync=true` no consistent snapshot exists and every acquire fails that way.
- **Local transaction submission**, with rejections in cardano-node's Conway `ApplyTxError` encoding.
- **Local transaction monitor** over Yano's mempool; its capacity is `yano.tx.mempool.max-bytes`.

The server runs whether or not `yano.server.enabled` is set. On macOS, Docker Desktop cannot pass a Unix socket from the host into a container: run a containerised client on Linux, or in the same container or VM as Yano.

**Socket permissions.** Yano creates the socket file with the permissions of its process umask, as cardano-node does. A client running as another user, such as a sidecar container with its own uid, gets a permission error on connect: run the client as the same user or group (in Kubernetes, a shared `fsGroup`), or loosen the umask Yano starts with.

**Local state queries need tracked protocol parameters.** Every acquire resolves the protocol parameters of the tip's epoch from the epoch-parameter tracker, which needs `yano.account-state.enabled` and `yano.epoch-params.tracking-enabled`. Both are on in the bundled configuration; bootstrap mode turns them off. Without them, every acquire fails with `AcquireFailurePointTooOld`.

**What a query reads.** Queries answer from the snapshot taken at acquire, with two exceptions:

- `GetUTxOByAddress` reads the live UTxO store, so it can already reflect blocks applied after the acquire. It returns every output at the address, as cardano-node does.
- The era history (`GetInterpreter`) and the current era come from the era starts Yano has recorded, up to the acquired state. A hard fork that is scheduled but not yet enacted is not reflected: the tip's era keeps the safe-zone bound it has while no transition is known, where cardano-node already ends it at the fork's epoch. The new era appears once its first block is stored.

**Pruned block bodies.** With `yano.chain.block-body-prune-depth` set, a point whose block body has been pruned is not offered to chain-sync clients: finding an intersection at it answers `IntersectNotFound`. A client that follows the chain must start from a point whose body Yano still stores, such as the tip.

## Find every documented setting

The [configuration catalog](/reference/configuration-catalog/) is generated from active YAML values in the current checkout. It also lists declared Yano property keys, including settings that are not assigned in packaged YAML. A declared key is not a promise that every possible value is supported.

Download [configuration JSON](/ai/configuration.json) for tooling. Comments and commented examples are deliberately excluded from the active-value tables; consult feature guides for semantics and constraints.

## Build-time REST prefix

`/api/v1` is the normal REST prefix. A custom prefix is selected when building using `-PyanoApiPrefix=/your-prefix`. It is fixed in the artifact and cannot be changed at launch by setting `yano.api-prefix`, `quarkus.resteasy.path`, or `quarkus.http.root-path`.

See [distribution details](/contribute/build-from-source/) before building a custom-prefix artifact.
