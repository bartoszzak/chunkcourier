# ChunkCourier — Design & Decision Log

The actual integration points, the architecture, and the rationale behind every
non-obvious decision, kept current with the code.

---

## 1. Version target & port record

**Target: Minecraft 26.2, Fabric Loader 0.19.3, Fabric API 0.154.2+26.2, Java 25,
Loom 1.17.14 (`net.fabricmc.fabric-loom`).**

The project was originally built against a deliberate 1.21.1 pin and then **ported to
26.2**, the latest stable at the time of the port (July 2026). 26.x ships **unobfuscated** — piston-meta carries no
`client_mappings`/`server_mappings` for it — so there is no mappings dependency, nothing is
remapped (`implementation`, not `modImplementation`), and the class names below are simply
vanilla's own (which match the Mojang-mapped names the 1.21.1 line compiled against, modulo
the renames noted here). Every hook point in this file was **re-verified against the
decompiled 26.2 source** (Vineflower via Loom `genSources`); line numbers cite that decompile.

The record below is kept deliberately: each bullet names a vanilla surface this mod depends
on, so porting to a future Minecraft version means re-verifying exactly this list against
the new decompile.

### Port record (1.21.1 → 26.2), everything re-verified
- **The single mixin target survives unchanged**: `ChunkMap.scheduleChunkLoad`
  (ChunkMap.java:548) still wraps its one `this.readChunk(pos)` call (:549), and `readChunk`
  (:907) kept the exact signature `CompletableFuture<Optional<CompoundTag>>` — the
  `@WrapOperation` descriptor did not change. `isExistingChunkFull` (:778) still `join()`s
  `readChunk` on the caller thread (:786), so the do-not-hook-readChunk-itself rationale
  stands. `applyStep` still routes the EMPTY step to `scheduleChunkLoad` (:622), and
  `handleChunkLoadFailure` (:572) still regenerates instead of crashing for non-`Error`s.
- **`ChunkSerializer` → `SerializableChunkData`**: reading is now
  `parse` (NBT → record, on a background "parseChunk" executor) + `read` (record →
  `ProtoChunk`, on the server thread); writing is `copyOf(level, chunk).write()`. A tag whose
  shape `parse` rejects maps to an empty Optional → `createEmptyChunk` → regeneration; a tag
  that throws deeper lands in `handleChunkLoadFailure` → regeneration. Same safety net.
- **`shouldSave` is gone — and no replacement is needed.** In 26.2,
  `SerializableChunkData.read` calls `setPersistedStatus` on the loaded `ProtoChunk`
  (SerializableChunkData.java:278), which calls `markUnsaved()` (ProtoChunk.java:231), and
  the `ProtoChunk → LevelChunk` promotion constructor ends in `markUnsaved()`
  (LevelChunk.java:165). Saving is still gated on `isUnsaved()` (ChunkMap.java:716), so a
  committed chunk — including wavefront chunks that never advance past FEATURES — is
  persisted on unload by vanilla itself. The whitelist rebuild no longer adds any marker.
- **NBT API overhaul (1.21.5-era)**: compound getters return `Optional`s (`getIntOr`/
  `getListOrEmpty`/… for defaults), `getAllKeys` → `keySet`, primitive tags are records
  (`intValue()`, `StringTag.value()`), and **in-memory `ListTag` is heterogeneous** (no
  `getElementType()`). Consequences: the canonical NBT encoding writes a per-element type
  byte for lists (**hash format v2 → `PROTOCOL_VERSION = 2`**), and the validator's
  `typedList` checks every element's type instead of trusting a per-list element type.
- **Chunk NBT field names**: identical set except `CarvingMasks` → `carving_mask`; `Lights`
  no longer exists. Strip lists updated. `DataVersion` still gates everything: the handshake
  refuses clients whose DataVersion differs, so any residual mis-port fails closed.
- **Vanilla renames absorbed**: `ResourceLocation` → `resources.Identifier`,
  `ResourceKey.location()` → `identifier()`, `net.minecraft.Util` → `util.Util`
  (`backgroundExecutor()` returns a `TracingExecutor`), `ChunkPos` is record-like
  (`x()`/`z()`, `toLong()`→`pack()`, ctor-from-long → `unpack`),
  `RegistryAccess.registryOrThrow` → `lookupOrThrow`, `Registry.getHolder` →
  `get(…): Optional<Holder.Reference>` / `getValue(id)`, `getMinSection()` →
  `getMinSectionY()`, `SharedConstants.getCurrentVersion().dataVersion().version()`,
  authlib `GameProfile.getName()` → `name()`, `GameRules` moved to
  `world.level.gamerules` (and out of `LevelSettings`), `ChunkProgressListener` →
  `LevelLoadListener`, `EndDragonFight` → `EnderDragonFight` (constructor still schedules
  no chunk work — §6's inertness claim re-verified).
- **World-gen settings moved out of `level.dat`**: `WorldOptions`+`WorldDimensions` now live
  in a `WorldGenSettings` **SavedData** (`data/world_gen_settings`), reachable via
  `MinecraftServer.getWorldGenSettings().options()` (seed, generateStructures — used by the
  handshake and the shadow build). `WorldStem`'s cookie is
  `LevelDataAndDimensions.WorldDataAndGenSettings(worldData, genSettings)`;
  `PrimaryLevelData` is constructed `(LevelSettings, SpecialWorldProperty, Lifecycle)`.
  The shadow harness's `loadStem` mirrors the dedicated server's fresh-world recipe
  (Main.java:259-265) verbatim.
- **`MinecraftServer`/`ServerLevel` construction**: the server ctor gained
  `Optional<GameRules>` (empty = defaults), a direct `LevelLoadListener` (factories gone),
  **`propagatesCrashes`** — the shadow server passes `false`, which retires the old caveat
  about a shadow crash poisoning `MinecraftServer.fatalException` for a co-hosted
  integrated server — and a `NotificationManager` (empty one is inert). `PlayerList`'s ctor
  takes a `NotificationService` instead of `maxPlayers` (still zero abstract methods → the
  anonymous no-op subclass survives); `getMaxPlayers()` moved onto the server. `ServerLevel`
  lost its progress-listener and `RandomSequences` parameters (10 args now).
  `ServerChunkCache` still captures its constructor thread as `mainThread`
  (ServerChunkCache.java:93) — the self-pumping worker-thread design is intact, and the
  status chain `…carvers → features → initialize_light → light → spawn → full` is unchanged.
- **Fabric API renames**: `ServerWorldEvents` → `ServerLevelEvents` (same LOAD/UNLOAD
  shape), `PayloadTypeRegistry.playC2S()/playS2C()` → `serverboundPlay()/clientboundPlay()`
  (play registries are typed over `RegistryFriendlyByteBuf`; our
  `StreamCodec<FriendlyByteBuf, …>` codecs remain assignable), `C2SPlayChannelEvents` →
  `ServerboundPlayChannelEvents`. Serverbound custom-payload cap re-verified at 32767
  (`ServerboundCustomPayloadPacket.MAX_PAYLOAD_SIZE`), so `FRAGMENT_SIZE = 30000` stands.
- `ProcessorMailbox`/`ChunkTaskPriorityQueueSorter` are gone from the chunk system;
  this affected only the threading *narrative* (§4.3), not our code —
  `scheduleChunkLoad` still runs off the server thread and all our transitions still run on
  it.

---

## 2. What this mod is

A Fabric mod (one jar, `main` + `client` entrypoints) that lets a server delegate
**virgin-terrain chunk generation** to trusted, hash-matched clients:

- Client proves generator equivalence via a **generation-stack hash** handshake (§7).
- Server assigns not-yet-generated chunks to a matched client; the client generates the chunk
  to `FEATURES` status in a local **shadow world** (§6), serializes it with the vanilla
  serializer, deflates, fragments, uploads.
- Server validates hard (§4.4) and **commits on the server thread** by completing the held
  chunk-load future with the uploaded NBT — the vanilla pipeline then finishes lighting,
  spawn pass, and promotion to FULL exactly as if the chunk had been read from disk.
- Any failure (timeout, disconnect, validation, hash mismatch, vanilla client) falls back to
  normal server generation. Vanilla clients are untouched; the mod is optional client-side.

Core invariants: determinism gate; server owns canon; first commit wins atomically per
ChunkPos; fallback always available; vanilla clients work; only virgin terrain is
delegated.

---

## 3. Repository layout

```
src/main/java/dev/bartoszzak/chunkcourier/
  ChunkCourier.java             — main entrypoint: payload + handler + event registration
  config/CourierConfig.java     — GSON config, config/chunkcourier.json
  protocol/                     — pure protocol layer (payload records, fragmentation, deflate)
  hash/                         — canonical NBT encoding + generation-stack hash
  server/                       — sessions, delegation manager, validator, commit logic
  shadow/                       — the shadow-server generation harness (see note below)
  mixin/                        — ChunkMapMixin (behavior) + MinecraftServerAccessor (field access)
src/client/java/dev/bartoszzak/chunkcourier/client/
  ChunkCourierClient.java       — client entrypoint
  ClientCourierSession.java     — handshake + assignment handling (render thread)
  GenWorker.java                — single worker thread driving the shadow harness + uploads
src/test/java/                  — unit tests + the opt-in parity acceptance test
```

Split source sets (`loom.splitEnvironmentSourceSets()`): `main` loads everywhere; `client`
only on physical clients. The dedicated server never classloads client code.

The shadow harness lives in **main**, not client, although only the client entrypoint drives
it in production: it references exclusively common classes (`MinecraftServer`, `WorldLoader`,
`ServerLevel`, …), the server-side verification sampler needs the identical harness,
and the parity acceptance test (src/test, fabric-loader-junit) can only reach main classes.
Same class, three consumers, zero duplication.

---

## 4. Server side

### 4.1 The hook point (verified)

`net.minecraft.server.level.ChunkMap` (26.2, decompiled):

```java
// ChunkMap.java:548
private CompletableFuture<ChunkAccess> scheduleChunkLoad(final ChunkPos pos) {
    CompletableFuture<Optional<SerializableChunkData>> chunkDataFuture =
        this.readChunk(pos).thenApplyAsync(chunkData -> chunkData.map(tag ->
            SerializableChunkData.parse(this.level, this.level.palettedContainerFactory(), tag)
        ), Util.backgroundExecutor().forName("parseChunk"));
    CompletableFuture<?> poiFuture = this.poiManager.prefetch(pos);
    return chunkDataFuture.thenCombine(poiFuture, (chunkData, ignored) -> chunkData)
        .thenApplyAsync(chunkData -> {
            if (chunkData.isPresent()) {
                ChunkAccess chunk = chunkData.get().read(this.level, this.poiManager, this.storageInfo(), pos);
                ...
            } else {
                return this.createEmptyChunk(pos);   // ← virgin chunk: vanilla generates
            }
        }, this.mainThreadExecutor)
        .exceptionallyAsync(throwable -> this.handleChunkLoadFailure(throwable, pos), this.mainThreadExecutor);
}
```

`ChunkCourier` wraps **the `this.readChunk(chunkPos)` call inside `scheduleChunkLoad`** with a
MixinExtras `@WrapOperation` and composes the result:

- `Optional.isPresent()` → chunk exists on disk → pass through untouched. We never delegate
  chunks that exist on disk (only virgin terrain, ever).
- `Optional.empty()` → virgin chunk → `DelegationManager.offerVirginChunk(pos)` which either
  returns the empty optional immediately (no eligible client, feature off, cap reached — the
  common path costs one map lookup) or returns a *held future* that is completed later with
  either the validated uploaded `CompoundTag` (commit) or empty (fallback → vanilla generates).

Why this exact site and not `readChunk` itself: `readChunk` is also called from
`ChunkMap.isExistingChunkFull` (ChunkMap.java:778) which `.join()`s the future on the caller
thread (:786); holding *that* call would deadlock. Wrapping the call site inside
`scheduleChunkLoad` scopes us to the generation pipeline's EMPTY step only
(`ChunkMap.applyStep`, ChunkMap.java:622:
`if (step.targetStatus() == ChunkStatus.EMPTY) return this.scheduleChunkLoad(pos);`).

Why interception at the read layer is safe (all verified in source):
- While the future is held, the chunk is simply "still loading". Nothing ticks it, no player
  sees it, the `GenerationChunkHolder` just waits.
- The committed tag is parsed by **vanilla** `SerializableChunkData.parse` (background
  "parseChunk" executor) and materialized by `read` on the **server thread**
  (`mainThreadExecutor` hop is vanilla code, see above). A tag whose shape `parse` rejects
  maps to an empty Optional → `createEmptyChunk` → regenerated.
- If the committed tag is somehow unparseable despite validation,
  `handleChunkLoadFailure` (ChunkMap.java:572) logs via `reportChunkLoadFailure` and returns
  `createEmptyChunk` → the chunk is **regenerated**, the server does not crash. (Only
  `Error` subclasses rethrow, same as vanilla disk corruption.)
- Persistence needs no marker field in 26.2: `SerializableChunkData.read` sets the persisted
  status on the loaded `ProtoChunk` (SerializableChunkData.java:278), and
  `ProtoChunk.setPersistedStatus` calls `markUnsaved()` (ProtoChunk.java:231) — saving is
  still gated on `isUnsaved()` (ChunkMap.java:716), so a committed chunk is written on
  unload even if nothing ever modified it and even if it never advances past FEATURES.
  (On the 1.21.1 line this required injecting `shouldSave: true` into the committed tag;
  that mechanism was removed by vanilla and by this port.)
- Statuses *after* the persisted status run through the **generation** pyramid
  (`GenerationChunkHolder.applyStep` uses `ChunkPyramid.GENERATION_PYRAMID` past the persisted
  status), so a committed FEATURES chunk gets vanilla `initialize_light → light → spawn → full`
  (status chain re-verified in 26.2, ChunkStatus.java:21-32): the server recomputes lighting
  itself and runs **its own** mob-spawn pass (client lighting and entities are stripped
  before commit anyway, §4.4).

### 4.2 Delegation state machine

Per `MinecraftServer` there is one `DelegationManager`, created at **SERVER_STARTING** —
it must exist before `ServerLevelEvents.LOAD` fires for the initial levels during
`createLevels`, which is earlier than SERVER_STARTED — and torn down at SERVER_STOPPING
(all pendings released; a `stopped` flag closes the offer path against late worldgen-thread
stragglers). Pending delegations are keyed by `(dimension, chunkPos)` and by `assignmentId`.

```
offerVirginChunk (worldgen worker thread)
  └─ gates: enabled? real ServerLevel? matched client near? per-client cap? not already pending?
     no  → return empty (vanilla generates; zero latency added)
     yes → create Pending{ASSIGNED, deadlines}, hop to server thread, send AssignChunk
AssignChunk ──(client)──► UploadBegin within graceMs?
     no  → RELEASE: complete future empty (vanilla generates); late fragments dropped silently
     yes → UPLOADING; fragments accumulate in Reassembler (bounded, hash-checked)
           upload complete + validation pass *before* timeoutMs deadline?
             yes → COMMIT (server thread): complete future with sanitized tag; UploadResult(accepted)
             no  → RELEASE + UploadResult(rejected, reason)
```

- **First commit wins atomically per ChunkPos**: the pending map entry is removed exactly once
  (all transitions run on the server thread; the map is only mutated there). A second upload
  for the same chunk, an upload after release, or an upload for an unknown assignment id is
  acknowledged with `UploadResult{accepted: false}` and otherwise ignored.
- **Fallback inventory** (every path releases the future):
  - grace/timeout deadline passes → tick handler releases (deadlines checked every server tick)
  - client disconnects → all its pendings release immediately (`ServerPlayConnectionEvents.DISCONNECT`)
  - client declines (`AssignmentDecline`) → release immediately
  - validation fails → release immediately
  - server stopping → all pendings release (`ServerLifecycleEvents.SERVER_STOPPING`)
- **Race mode (default)**: `graceMs` (500) to see `UploadBegin`, then `timeoutMs` (3000) total
  to finish. **Strict mode**: no separate grace; the full `timeoutMs` is allowed regardless of
  when `UploadBegin` arrives.

**Design note — the "race" is a deadline, not two generators.** We do **not** run server
generation concurrently with the upload for the same chunk: once the grace/timeout deadline
releases the future, vanilla generation owns the chunk and late uploads are discarded.
Swapping a chunk that is mid-promotion is not supported by the vanilla pipeline and would
violate "server owns canon". The observable semantics are the intuitive ones (upload wins
iff it lands within its deadlines; otherwise server generation proceeds); the deadline is
simply checked before generation starts rather than during.

### 4.3 Threading model (verified)

- `scheduleChunkLoad` runs on the **worldgen scheduler** (`ChunkTaskDispatcher`/
  `ConsecutiveExecutor` in 26.2, which replaced `ProcessorMailbox`/
  `ChunkTaskPriorityQueueSorter` exactly as the original porting notes predicted) — *not*
  the server thread. Therefore `offerVirginChunk` is thread-safe (concurrent maps + atomics)
  and does no I/O.
- All state transitions (assign, begin, fragment, commit, release) run on the **server
  thread**: Fabric's `ServerPlayNetworking` play handlers are invoked there, and deadline
  scans run in `END_SERVER_TICK`. The held future is always completed from the server thread.
- The chunk-load continuation after our future completes hops to `mainThreadExecutor`
  (vanilla code) regardless of which thread completes it.
- Packet decoding caps allocations *before* they happen: `UploadFragment` reads its byte array
  with `readByteArray(32000)`; `UploadBegin` declarations are validated against
  `maxUploadBytes` before a reassembly buffer is allocated (`Reassembler.begin`).

### 4.4 Validation & commit sanitation (server-authoritative)

Uploaded bytes are treated as hostile until proven otherwise, in this order:

1. **Transport**: declared compressed size ∈ [0, maxUploadBytes]; fragment count must match
   declared size; each fragment length must be exact; SHA-256 over the reassembled blob must
   match `UploadBegin.contentHash` (all in `Reassembler`).
2. **Inflate** with a hard output cap (declared uncompressed size, itself capped by
   `4 × maxUploadBytes`); a stream that exceeds the cap or misdeclares its size is rejected
   (zip-bomb guard).
3. **NBT parse** via `NbtIo.read` with an `NbtAccounter` allocation cap.
4. **Structural validation** (`UploadValidator`): `DataVersion` equals the server's exactly;
   `xPos`/`zPos` match the assignment; `yPos` matches the level; `Status` is
   `minecraft:features`; `sections` y-range within level bounds, no duplicate y; every
   section's `block_states.palette` entry names a block in the registry (properties must be
   a compound); `biomes.palette` entries resolve in the server's biome registry; packed
   `data` word arrays are size-consistent with palette bit width; `block_entities` positions
   lie inside the chunk and ids parse as resource locations; `structures.starts` ids resolve.
   Any failure → reject with reason, fallback generation, one log line (no throw).
5. **Sanitation (always, even for valid uploads)** — fields the server refuses to trust are
   stripped before commit: `entities` (the server runs its own spawn pass), `Heightmaps`
   (vanilla recomputes missing heightmaps on promotion), `isLightOn` + per-section
   `BlockLight`/`SkyLight` (server relights via `initialize_light`/`light` steps),
   `block_ticks`/`fluid_ticks` (saved relative to *game time*, which differs between shadow
   world and server), `carving_mask` (renamed from `CarvingMasks` in the 26.2 format),
   `below_zero_retrogen`, `blending_data`, `UpgradeData`. Nothing is added: persistence is
   vanilla behavior now (§4.1), and the rebuild-from-whitelist guarantees unknown keys never
   reach the committed tag in the first place.

Malformed input can therefore fail at five independent layers before touching vanilla code,
and even a bug that slips a bad tag through lands in `handleChunkLoadFailure` → regenerate,
never a crash.

### 4.5 Assignment policy

Nearest matched client: among sessions that passed the hash gate and are below
`maxConcurrentPerClient`, pick the one whose player is closest (squared distance) to the
chunk. Clients in other dimensions are eligible at a large score penalty (generation depends
only on the seed, but same-dimension players are likelier to keep the area loaded).
No eligible client → not delegated (instant empty, vanilla generates).

**Which chunks get offered — deliberately *all* virgin reads.** `scheduleChunkLoad` runs for
every chunk in a generation target's dependency cone (each target at FULL pulls neighbors at
descending statuses, so most EMPTY-step reads belong to chunks that will only reach
`STRUCTURE_STARTS`-ish status for now). We considered gating offers on the chunk's ticket
level (only delegate chunks whose current target status ≥ FEATURES) and rejected it: by the
time a band chunk *becomes* a full target (player moved closer), its EMPTY step already ran
and there is no second read — the delegation opportunity is gone forever. Under steady
exploration that would exclude almost the entire wavefront and gut the client-sourced
fraction exactly where delegation matters most (sustained flight over new terrain). Offering every virgin read instead over-delegates by
a bounded factor (view distance V, structure margin 8: per new column ~`2(V+8)+1` offers vs
`2V+1` displayed chunks ≈ 1.8× at V=10), and the "extra" chunks are not wasted: they commit
at FEATURES, persist, and are exactly what the server needs when the player advances —
delegation doubles as deterministic pre-generation. The per-client in-flight cap is the
throttle; offers beyond it fall back instantly.

---

### 4.6 Verification sampler

With probability `verifySampleRate`, a **validated** upload is not committed immediately:
the pending enters `VERIFYING` and the chunk is re-generated in the *server's own* shadow
harness (the identical `ShadowWorldHarness` class the client runs, on a dedicated
`ChunkCourier-Verifier` thread, built lazily from the matched preset + the server's seed).
Canonical chunk hashes (§8) are compared:

- **Match** → commit the upload (the sampled roll cost one extra generation, nothing else).
- **Mismatch** → the client produced structurally valid but *wrong* terrain: commit the
  **server-generated** version ("keep the server version" — trivially correct here because
  the sampled upload was never committed), log loudly, and **revoke** the uploader — session
  removed, UUID refused on re-hello for the rest of the server run, all their other
  in-flight assignments released to server generation.
- **Sampler unavailable** (harness failed to build, verify threw, or exceeded
  `timeoutMs + 30 s`) → commit the upload unverified with a warning. Sampling is an audit,
  not a gate; a broken auditor must never reduce availability or punish anyone.

Design note: the obvious alternative — commit immediately, re-verify in the background —
would require swapping an already-committed, possibly already-promoted chunk, which the
vanilla pipeline does not support (§4.2's no-mid-pipeline-swap reasoning); so the sampled
chunk's commit is held until the verdict instead. The sampled
chunk's load simply takes one server-side generation longer. VERIFYING pendings are exempt
from the disconnect sweep — the upload is complete and valid; the uploader leaving doesn't
invalidate it. Revocation is in-memory only (per server run), not persisted.

## 5. Protocol

Channel ids are `chunkcourier:<name>`, protocol version negotiated in the hello.
All payloads are Fabric `CustomPacketPayload`s registered via `PayloadTypeRegistry`
(`playC2S()`/`playS2C()`), handlers via `ServerPlayNetworking`/`ClientPlayNetworking`
(both deliver on their side's main thread — verified against fabric-networking-api-v1
0.116.13 sources). Serverbound custom payloads are capped at 32767 bytes by vanilla
(`ServerboundCustomPayloadPacket.MAX_PAYLOAD_SIZE`, verified), hence `FRAGMENT_SIZE = 30000`
with headroom for the channel id + fields; clientbound cap is 1 MiB.

| Payload | Dir | Fields |
|---|---|---|
| `HandshakeHello` | C→S | `protocolVersion`, `mcVersion`, `dataVersion`, `presetHashes: Map<presetId, byte[32]>` |
| `HandshakeAck` | S→C | `accepted`, `reason`, `matchedPresetId`, `perDimensionSeeds: Map<dimensionId, long>`, `generateStructures`, `raceGraceMs`, `uploadTimeoutMs`, `maxConcurrent` |
| `AssignChunk` | S→C | `assignmentId`, `dimensionId`, `chunkX`, `chunkZ` |
| `AssignmentDecline` | C→S | `assignmentId`, `reason` |
| `UploadBegin` | C→S | `assignmentId`, `totalFragments`, `compressedSize`, `uncompressedSize`, `contentHash: byte[32]` |
| `UploadFragment` | C→S | `assignmentId`, `index`, `bytes` (≤30000) |
| `UploadResult` | S→C | `assignmentId`, `accepted`, `reason` |

**Wire-format decisions:**
- `HandshakeHello` carries a **map of per-preset hashes** instead of a single `genStackHash`.
  The client cannot know the server's world preset before the handshake (chicken-and-egg), so
  it offers hashes for the presets it can reconstruct (`normal`, `amplified`, `large_biomes`);
  the server compares each against the hash of its *actual* dimension registry and answers
  with `matchedPresetId`. Servers on flat/debug/custom presets simply never match → those
  setups fall back to pure server generation (fail closed).
- `HandshakeAck` additionally carries `generateStructures` (the client's shadow world must
  reproduce `worldGenOptions().generateStructures()` — `ChunkStatusTasks.generateStructureStarts`
  consults it) and `uploadTimeoutMs` (so the client can stop wasting work when the deadline
  passed).
- `UploadBegin` carries `compressedSize` next to `uncompressedSize`: fragments carry
  the *deflated* blob, so the receiver must know the compressed size to validate fragment
  counts and allocate exactly once; `uncompressedSize` bounds the inflater. `contentHash` is
  the SHA-256 of the **compressed** blob (verifies exactly the bytes that were transported).
- Assignment ids are per-connection sequence numbers chosen by the server; they appear in
  every subsequent payload so stale/cross-session confusion is detectable.

A client whose hello is rejected (or that never sends one — vanilla) is simply never assigned
anything; everything else about its session is untouched.

---

## 6. Client side: the shadow-generation harness

The client must run the *vanilla* generation pipeline to FEATURES with vanilla neighbor
semantics, off the render thread. Options considered:

- **(A) hand-rolled mini-pipeline** (call biome/noise/carver/feature steps directly):
  rejected — `buildSurface`/`applyCarvers`/features take a concrete `WorldGenRegion` with a
  real `ServerLevel` behind it; replicating step wiring by hand is a parity minefield.
- **(B) fake `ServerLevel` via Unsafe allocation**: rejected as fragile (constructor side
  effects are exactly what make generation work).
- **(C) fully *running* local `MinecraftServer`** (ticking thread, its own scheduler):
  rejected — heavyweight, hard to keep inert, fights the integrated-server singleton logic.
- **(D) chosen: real-but-never-run server + manually built levels.** A minimal
  `ShadowServer extends MinecraftServer` is **constructed but never started** (no thread, no
  tick loop), and the needed `ServerLevel`s are built manually on the **gen-worker thread**,
  mimicking `MinecraftServer.createLevels` (MinecraftServer.java:353) minus spawn
  initialization. Because `ServerChunkCache` captures its constructor thread as `mainThread`
  (ServerChunkCache.java:83), the worker thread *is* the shadow world's main thread:
  `getChunk(x, z, FEATURES, true)` self-pumps via `mainThreadProcessor.managedBlock` — no
  second thread, no ticking, deterministic.

Bootstrap recipe (cribbed from the dedicated server's fresh-world path, Main.java:259-265
in the 26.2 decompile, all constructors verified in source):
1. `LevelStorageSource.createDefault(<gamedir>/chunkcourier/shadow)` →
   `createAccess("<server-identity>")` — an isolated throwaway save dir per server identity,
   wiped on session end (bounded disk).
2. `ServerPacksSource.createVanillaTrustedRepository()` + `WorldLoader.load(...)` → registries
   + `WorldStem`. The data-load lambda mirrors Main.java: bake the matched preset's
   `WorldDimensions` against the datapack `LEVEL_STEM` registry, build a `PrimaryLevelData`
   `(LevelSettings, specialWorldProperty, lifecycle)` (the `LevelSettings` record no longer
   carries `GameRules`), and return a `WorldDataAndGenSettings(levelData,
   new WorldGenSettings(WorldOptions(seed, generateStructures, false), dimensions))` cookie —
   world-gen options live in that SavedData object now, not in `level.dat`.
   `InitConfig` takes a `PermissionSet` for function compilation
   (`LevelBasedPermissionSet.GAMEMASTER`, the old integrated-server level 2).
3. `new ShadowServer(currentThread, storageAccess, packRepo, worldStem)` — constructor only,
   passing `Optional.empty()` game rules (defaults), a no-op `LevelLoadListener`,
   **`propagatesCrashes = false`**, and an empty `NotificationManager`; `PlayerList` is an
   anonymous no-op subclass (abstract but has **no** abstract members, re-verified in 26.2)
   over an `EmptyNotificationService`, installed via `setPlayerList`.
4. Per needed dimension: `new ServerLevel(server, workerExecutor, storageAccess,
   serverLevelData/DerivedLevelData, dimensionKey, stem, false,
   biomeZoomSeed(obfuscated from seed as vanilla does), List.of(), false(no tickTime))`,
   constructed **on the worker thread** (the 26.2 ctor lost the progress-listener and
   `RandomSequences` parameters); registered in the shadow server's level map (our
   accessor mixin), keyed via `Registries.levelStemToLevel`.
5. Generate: `level.getChunkSource().getChunk(x, z, ChunkStatus.FEATURES, true)`; serialize
   with `SerializableChunkData.copyOf(level, chunk).write()`; strip the same field list the
   server strips (§4.4-5) so uploads never contain data the server would discard; NBT →
   bytes → `Deflater` → `Fragmenter.split` → send.
6. Periodically `level.getChunkSource().tick(() -> true, false)` to purge expired tickets and
   unload distant generated chunks (bounded memory); `getChunk`'s own `TicketType.UNKNOWN`
   ticket has a 1-tick timeout (verified). Unloaded chunks land in the shadow region files
   and act as an intra-session cache.
7. Teardown: `level.close()` per level (vanilla `Level.close()` already closes the chunk
   source — final save plus region/light workers; closing the chunk source *first* makes the
   second flush hand a task to the already-closed IO worker and join it forever — found the
   hard way, via thread dump, in the parity test), then `WorldStem.close()`,
   `LevelStorageAccess.close()`, and directory deletion.

Safety properties:
- The shadow server never runs `initServer`, never binds a port, never ticks, never spawns.
  `EnderDragonFight` (renamed in 26.2) construction is inert — re-verified: chunk scanning
  lives in `tick()`, which never runs on a never-started server.
- Shadow `ServerLevel`s are **never** announced via Fabric's `ServerLevelEvents.LOAD` (that
  event fires from vanilla `createLevels`, which we bypass) — this is exactly how the server
  side distinguishes *real* levels (registered in a weak set on LOAD) from shadow ones, so a
  player hosting a LAN world with the mod cannot have its own shadow worlds delegated.
- The 26.2 `MinecraftServer` constructor takes `propagatesCrashes`; the shadow server passes
  **false**, so a crash inside shadow generation cannot poison a co-hosted integrated server
  (this retires the 1.21.1-era caveat about the static `fatalException` field). The worker
  additionally still catches `Throwable` around generation and declines the assignment.
- The client is not a trust boundary — the server is (§4.4) — but the shadow world still
  runs entirely in the client's own process/sandbox with its own save dir — no interaction
  with the client's real singleplayer saves.

Memory bounds: one worker thread (`workerThreads` fixed to 1, §12), `maxConcurrent`
assignment queue cap (server-enforced too), shadow chunk cache trimmed by ticket expiry each
assignment batch, upload buffers are per-assignment and freed on completion.

---

## 7. Generation-stack hash (`genStackHash`)

Goal: prove *identical generation inputs* — same seed (server-sent, not hashed), same
MC/DataVersion, same worldgen-relevant code and data.

`GenStackHash.compute(registryAccess, presetStems)` = SHA-256 over a canonical byte stream of:
1. `SharedConstants.getCurrentVersion().getName()` + `getDataVersion().getVersion()`;
2. the mod's own `PROTOCOL_VERSION` (hash format version);
3. sorted list of **worldgen-opt-in mods**: every loaded Fabric mod that declares the custom
   key `"chunkcourier:worldgen": true` in its `fabric.mod.json` contributes `id@version`.
   Rationale: hashing *all* mods would spuriously reject cosmetic client mods; worldgen mods
   that don't declare the key are invisible to the gate (documented limitation — the
   verification sampler is the backstop for undeclared divergence);
4. canonical NBT (§8 encoding) of every entry, sorted by id, of the worldgen data registries:
   `dimension_type`, `worldgen/biome`, `worldgen/configured_carver`, `worldgen/configured_feature`,
   `worldgen/placed_feature`, `worldgen/structure`, `worldgen/structure_set`,
   `worldgen/template_pool`, `worldgen/processor_list`, `worldgen/noise_settings`,
   `worldgen/noise`, `worldgen/density_function`, `worldgen/multi_noise_biome_source_parameter_list`,
   `worldgen/flat_level_generator_preset` — encoded via their codecs with `RegistryOps`.
   Hashing registry *contents* (not datapack id lists) means any datapack that actually
   changes worldgen data changes the hash, while irrelevant packs don't;
5. canonical NBT of the `LevelStem` registry being compared (dimension → generator config;
   seed-independent since 1.19).

The server computes its own hash once (async at server-started). The client computes one hash
per constructible preset inside its shadow-registry bootstrap. Match ⇒ delegation eligible.

Known blind spots (the verification sampler is the backstop): structure template `.nbt` files
are loaded from the resource manager on demand and are not registry entries — a datapack that
only swaps template files slips the gate; likewise code-level worldgen mixins from mods that
don't opt in.

---

## 8. Canonical NBT encoding & chunk canonicalization

Used by the hash gate (§7), the parity test, and the verification sampler (§4.6).

`NbtCanonicalizer.writeCanonical(tag)`: deterministic byte encoding — type byte, then
big-endian scalars; UTF-8 length-prefixed strings; lists as (count, then per element:
type byte + body — hash format v2: in-memory lists are heterogeneous since the 1.21.5 NBT
rework, so a single element-type header no longer exists); compounds as (count, entries
**sorted by UTF-8 key bytes**). This sidesteps `CompoundTag`'s hash-map iteration order,
which vanilla NBT serialization does not define. Any change to this format bumps
`PROTOCOL_VERSION` (v2 as of the 26.2 port).

`NbtCanonicalizer.chunkHash(tag)`: strips fields that legitimately differ between
two honest generations of the same chunk before hashing: `LastUpdate`, `InhabitedTime`,
`entities`, `block_ticks`, `fluid_ticks` (game-time-relative), `isLightOn`, `Heightmaps`,
per-section `BlockLight`/`SkyLight`, `carving_mask`, `blending_data`,
`below_zero_retrogen`, `UpgradeData`. Everything that describes *terrain* (sections,
palettes, biomes, block entities, structure starts/references, status, positions) is hashed.

---

## 9. Config (`config/chunkcourier.json`, GSON, created with defaults on first run)

| Field | Default | Meaning |
|---|---|---|
| `enabled` | `true` | master switch (server) |
| `mode` | `"race"` | `race` or `strict` (§4.2) |
| `graceMs` | `500` | race: how long to wait for `UploadBegin` |
| `timeoutMs` | `3000` | total budget from assignment to validated commit |
| `maxConcurrentPerClient` | `4` | in-flight assignments per client |
| `maxUploadBytes` | `4194304` | cap on the reassembled (compressed) upload |
| `verifySampleRate` | `0.0` | fraction of commits re-verified server-side (§4.6) |
| `debugLogging` | `false` | per-chunk decision/latency logging |

The same file is read client-side; clients honor `enabled` and `debugLogging`.

---

## 10. Failure-mode inventory

| Failure | Where handled | Outcome |
|---|---|---|
| Client never sends hello (vanilla client) | no session created | never assigned; plays normally |
| Hash mismatch | handshake | `HandshakeAck{accepted:false}`; never assigned |
| Client declines assignment | `AssignmentDecline` handler | immediate release → server generates |
| No `UploadBegin` within grace | tick scan | release → server generates; late fragments dropped |
| Upload incomplete/oversized/bad hash | `Reassembler` | reject + release |
| Inflate bomb / NBT parse failure | validator layers 2–3 | reject + release |
| Wrong pos/status/DataVersion/palette/… | validator layer 4 | reject + release |
| Client disconnects mid-upload | DISCONNECT event | all its pendings release |
| Server stopping | SERVER_STOPPING event | all pendings release |
| Committed tag still fails vanilla parse | `handleChunkLoadFailure` (vanilla) | logged + regenerated, no crash |
| Shadow generation throws client-side | worker catch-all | `AssignmentDecline{internal_error}` |

The pending-map scan runs every server tick; a delegation can therefore overshoot its
deadline by at most one tick (50 ms), which the defaults absorb.

---

## 11. Testing strategy

- **Pure unit tests** (no MC boot): fragmentation/reassembly round-trips + hostile-input
  rejections (`FragmenterTest`); canonical-NBT determinism (key order, nesting, all tag
  types) and chunk-hash strip list (`NbtCanonicalizerTest`); validator structural checks
  against handcrafted malformed/truncated tags (`UploadValidatorTest`, registry-free subset).
- **Bootstrapped tests** (fabric-loader-junit, still no server): validator checks that need
  the block/biome registries.
- **Parity acceptance (heavy, opt-in via `-Pchunkcourier.heavyTests=true`)**:
  `GenerationParityTest` boots the game via fabric-loader-junit and runs two completely
  independent shadow harnesses (separate datapack/registry loads, separate storage) over the
  same seed, comparing canonicalized per-chunk hashes plus the preset hash maps themselves,
  and asserts a different seed changes the hashes (vacuousness guard). This exercises the
  exact generation → serialization → canonicalization path production clients use.
  Cross-machine parity is additionally covered by the verification sampler in live use.
  26.2 quirk: the test bootstrap must call `BuiltInRegistries.bootStrap()` after
  `Bootstrap.bootStrap()` — Fabric's registry-sync defers the registry freeze+validate out
  of `Bootstrap` so mods can register, and the game-entry hook that performs it in
  production never runs under fabric-loader-junit; without it, 26.2's freeze-time tag
  validation fails inside `WorldLoader.load` ("Unbound tags in registry …").
- **Manual verification procedures** are documented in the README (elytra flight with
  `debugLogging` on → large majority of `client` source lines; kill client mid-flight →
  seamless server fallback; vanilla client join → works, all `server` lines).

---

## 12. Decision log

1. **Built against 1.21.1 first, then ported to 26.2** — the latest stable at port time;
   §1 is the port record. The port bumped
   `PROTOCOL_VERSION` to 2 (canonical list encoding changed with heterogeneous NBT lists),
   retired the `shouldSave` commit marker (vanilla marks loaded proto chunks unsaved
   itself), renamed the strip-list entry `CarvingMasks` → `carving_mask`, and switched the
   shadow server to `propagatesCrashes = false` (retiring the fatalException caveat).
2. **Per-preset hash map in hello** instead of single `genStackHash` (chicken-and-egg);
   server answers `matchedPresetId`. See §5.
3. **`UploadBegin.compressedSize` added**; `contentHash` hashes the compressed blob. See §5.
4. **`HandshakeAck.generateStructures` + `uploadTimeoutMs` added.** See §5.
5. **Race semantics**: deadline gates *entry* into commit; no mid-generation swap after
   release. See §4.2.
6. **Entities in delegated chunks**: uploaded entities are always stripped and the server
   runs its own spawn pass; consequence (documented limitation): *structure-template*
   entities (e.g. armor stands in some structures) are absent from client-generated chunks.
7. **Hash gate scope**: worldgen mods must opt in via `chunkcourier:worldgen` custom key to be
   hashed; data registries are hashed by content; structure templates are a known blind spot
   (§7). Fail-closed for flat/debug/custom presets.
8. **`workerThreads` fixed at 1**: the shadow world's chunk cache is single-pump-thread by
   design (§6); parallelism would need N harnesses (a natural extension, §13).
9. **Client shadow worlds excluded from delegation** by construction (never fire
   `ServerLevelEvents.LOAD`); delegation is active on integrated servers only for genuine
   remote LAN guests.
10. **Every virgin read is offered, not just FEATURES-targeted chunks** — see §4.5 for why
    ticket-level gating would permanently miss the exploration wavefront. Bounded ~1.8×
    over-delegation, which doubles as deterministic pre-generation.
11. **Validation runs inline on the server thread** (inflate + parse + walk, bounded by
    `maxUploadBytes`). Simple and safe; revisit with the metrics summary if commit latency
    shows up in profiles.
12. **Client-side queue guard**: more than 64 undrained assignments → instant decline
    (`overloaded`), bounding memory against a runaway/hostile server. The client also
    declines assignments older than the server's own timeout instead of generating dead
    uploads (`expired_in_queue`).
13. **Sampler holds the sampled commit** instead of re-checking "in the background" after
    commit — see §4.6 for why (no mid-pipeline swap). Verifier failure/timeout commits the
    (validated) upload unverified rather than falling back — an audit must not reduce
    availability.
14. **Revocation is per-server-run** (in-memory UUID set), not persisted to disk. A restart
    forgives; persistent banning is an operator decision (`ban` exists for that).

## 13. Verification record

- **Full suite: 52 tests, 0 failures from a clean build** (parity included) — pure unit
  tests (fragmentation/reassembly, canonical NBT, validator), bootstrapped registry tests,
  and the seeded fuzz suite over every pipeline boundary: mutated tags, bit-flipped and
  truncated NBT binaries, hostile reassembly sequences, random-bytes inflate, deep
  nesting — all asserting reject-not-throw — plus whitelist idempotence (rebuilt tags
  re-validate).
- **Parity**: `GenerationParityTest` (opt-in) ran two fully independent shadow harnesses —
  separate datapack/registry loads, separate storage — over seed 6021977: 25 chunks each,
  all reaching FEATURES with real terrain (≥20 sections, varied palettes — asserted, not
  assumed), *all 25 canonical hash pairs identical* (`hash(0,0)=4b83fe5cabd1cc3e` on both),
  preset hash maps identical across registry loads, and the different-seed guard held.
- **Throughput**: warm shadow generation ~35–60 ms/chunk on the dev machine, on par with
  the original 1.21.1 line.
- **26.2 port**: every hook point re-verified against the decompiled 26.2 source; §1
  records the full delta (unobfuscated jars, Java 25, `SerializableChunkData`, NBT
  Optional/heterogeneous-list rework → hash format v2, `WorldGenSettings` SavedData, ctor
  changes, Fabric API renames). The mixin descriptor survived unchanged.
- **Observability**: a 5-minute metrics summary line
  (offered/committed/fallbacks/rejected/sampled/mismatches) plus opt-in per-chunk debug
  logging.
- **Not built (natural extensions)**: multi-client sharding beyond nearest-pick, upload
  resume, compression tuning, `workerThreads > 1`.
