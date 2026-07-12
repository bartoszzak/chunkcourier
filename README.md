# ChunkCourier

A Fabric mod that lets a Minecraft server **delegate new-terrain chunk generation to
trusted players' clients**. When a hash-matched client is online, virgin chunks are
generated on that client in a local *shadow world*, uploaded, validated hard, and committed
by the server as if they had been read from disk — the vanilla pipeline still does lighting,
mob spawning, and promotion to full status. No client available, client too slow, upload
invalid, client disconnects mid-flight? The server generates the chunk itself, exactly as
before. Vanilla clients are completely unaffected and never need the mod.

- **Server owns canon**: uploads become real only after validation and commit on the server
  thread; first commit wins atomically per chunk position.
- **Determinism gate**: a client may generate only if its *generation stack hash* (game and
  data version, worldgen registries hashed by content, opted-in worldgen mods, dimension
  config) matches the server's exactly.
- **Fallback always available**: every delegation has a deadline; every failure path ends in
  normal server generation.

Design details, the verified vanilla hook points, and the rationale behind every decision
live in [DESIGN.md](DESIGN.md).

## When it helps — and when it won't

ChunkCourier offloads exactly one workload: **generation of terrain nobody has visited
yet**. That workload is what crushes small servers during fresh-map launches, on
RTP-/wild-heavy survival servers, and on borderless maps where pre-generation isn't an
option — and it scales with player count in the right direction, because every modded
explorer brings their own CPU. Once terrain exists, the mod is dormant by design.

It does **nothing** for entity, redstone, farm, or network lag in already-explored worlds.
If you can put a world border on your map and pre-generate it overnight, do that instead —
this mod is for when you can't.

## Versions

| Component | Version |
|---|---|
| Minecraft | **26.2** (exact — the handshake refuses mismatched DataVersions) |
| Fabric Loader | ≥ 0.16 |
| Fabric API | 0.154.2+26.2 or any 26.2 build |
| Java | 25 (server) |

## Installation

Download `chunkcourier-<version>.jar` from
[Releases](https://github.com/bartoszzak/chunkcourier/releases), or build it from source
(see [Building](#building)). One jar for both sides.

- **Server**: drop the jar (plus Fabric API) into `mods/`. On first boot
  `config/chunkcourier.json` is written with defaults.
- **Client**: same jar in `mods/`, next to Fabric API. Works with any launcher — with
  Prism Launcher, create a 26.2 instance with the Fabric loader, then add both jars on the
  Mods page. Nothing to configure; after joining a modded server the client handshakes
  automatically. If the handshake is rejected (version or worldgen mismatch) the game plays
  on exactly like vanilla.

Players *without* the mod join and play normally — the server simply never delegates to
them.

## Configuration (`config/chunkcourier.json`)

| Field | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Master switch. On the client it gates the handshake. |
| `mode` | `"race"` | `race`: client must *start* uploading within `graceMs`, finish within `timeoutMs`. `strict`: full `timeoutMs` regardless of when the upload starts. |
| `graceMs` | `500` | Race mode: how long the server holds a chunk waiting for `UploadBegin`. |
| `timeoutMs` | `3000` | Total budget from assignment to validated commit. |
| `maxConcurrentPerClient` | `4` | In-flight assignments per client. This is the delegation throttle: raise it (8–16) if a fast client should carry more of an elytra flight; chunks beyond the cap fall back to server generation instantly. |
| `maxUploadBytes` | `4194304` | Cap on one upload (compressed). |
| `verifySampleRate` | `0.0` | Fraction of uploads re-generated server-side and hash-compared before commit. On mismatch the server's version is committed and the uploader is revoked for the rest of the server run. `0.05` is a reasonable audit level; the first sample builds a server-side shadow world (one-time cost). |
| `debugLogging` | `false` | Per-chunk decision/latency log lines (used by the verification steps below). |

## Security model — read before enabling

**The server defends itself; the client is trusted with knowledge, not with authority.**

- Every uploaded byte is treated as hostile: size caps before allocation, fragment/hash
  verification, zip-bomb-guarded inflation, NBT allocation caps, structural validation, and
  a whitelist *rebuild* of the committed tag (unknown keys, entities, lighting, tick queues
  and carving masks cannot survive). A tag that still fails vanilla parsing lands in
  vanilla's own chunk-load failure handler and is regenerated — malformed uploads cannot
  crash the server.
- **Seed disclosure tradeoff**: the handshake sends the world seed to hash-matched, modded
  clients (they cannot generate without it). Anyone who can run the mod and match your
  generation stack can learn your seed — and locate strongholds, slime chunks, and so on.
  Do not enable ChunkCourier on servers where the seed is a secret. (Vanilla clients learn
  nothing; rejected handshakes receive no seed.)
- **The hash gate is an equivalence check, not an integrity proof.** A malicious *matched*
  client can still upload structurally valid but wrong terrain. Enable the verification
  sampler (`verifySampleRate > 0`): sampled uploads are re-generated in the server's own
  shadow world and compared by canonical hash *before* commit; a mismatch commits the
  server's version and revokes the uploader for the rest of the server run. Unsampled
  commits remain a trust decision — delegate to players you trust at the "could edit the
  map anyway" level, and let the sampler audit them.
- Uploads are only accepted for chunks that were actually assigned, from the assignee, once,
  within deadline, for chunks that did not exist on disk.

## How a chunk gets delegated

```
player approaches virgin terrain
  server: chunk read from region file comes back empty        (the only hook: one mixin)
  server: nearest hash-matched client gets AssignChunk        (worldgen thread → server thread)
  client: shadow world generates chunk to FEATURES status      (1 worker thread, never render)
  client: vanilla-serialize → strip → deflate → fragment → upload (≤30 KB fragments)
  server: reassemble → verify hash → inflate → parse → validate → rebuild
  server: commit = complete the held read with the rebuilt NBT (server thread)
  vanilla: lighting, spawn pass, promotion to FULL — as if loaded from disk
```

If the grace/timeout deadline passes, the client declines, disconnects, or anything fails
validation: the held read completes empty and vanilla generates the chunk. The pending map
is scanned every server tick, so deadlines overshoot by at most 50 ms.

## Verifying your setup

With `debugLogging: true`, the server logs one line per delegated chunk with its source
(`client`/`server`), latency, and reason.

1. **Delegation under load**: fresh world; a player with the mod elytra-flies over new
   terrain. Expect a large majority of `source=client` lines for the flight corridor (tune
   `maxConcurrentPerClient` upward if the client outruns its cap) and no errors.
2. **Fallback**: kill the client process mid-flight (do not disconnect gracefully). The
   server must log `client_disconnected` releases and keep generating seamlessly; the
   player reconnects into intact terrain.
3. **Vanilla coexistence**: join with an unmodded client — no handshake, no delegation, all
   `source=server`, no protocol errors in either log.
4. **Parity**: `./gradlew test -Pchunkcourier.heavyTests=true` runs two independent shadow
   harnesses over the same seed and compares canonicalized per-chunk hashes (see
   DESIGN.md). For a live cross-check, generate the same area on a control server without
   ChunkCourier and compare canonical hashes of the region files.

## Known limitations

- Entities that vanilla structures place at generation time (e.g. armor stands in some
  structures) are absent from *delegated* chunks: uploaded entities are stripped and the
  server runs its own spawn pass. Mobs spawn normally.
- Worldgen-modifying mods participate in the hash gate only if they declare
  `"custom": { "chunkcourier:worldgen": true }` in their `fabric.mod.json`; datapack
  *registry* content is hashed directly, but structure template `.nbt` files are a known
  blind spot (the verification sampler is the backstop).
- Flat, debug, and custom world presets never match the gate — those servers simply never
  delegate (fail closed).
- Servers with per-dimension seeds (modded) are declined client-side.
- Synchronous main-thread chunk loads that hit a delegated chunk can stall up to the
  grace/timeout budget; keep `graceMs`/`timeoutMs` modest.

## Building

```bash
./gradlew build      # jar lands in build/libs/chunkcourier-<version>.jar
./gradlew test       # unit tests (fast, no game boot)
./gradlew test -Pchunkcourier.heavyTests=true   # + parity acceptance test (minutes)
```

## License

[MIT](LICENSE)
