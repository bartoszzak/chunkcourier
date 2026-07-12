package dev.bartoszzak.chunkcourier.server;

import dev.bartoszzak.chunkcourier.config.CourierConfig;
import dev.bartoszzak.chunkcourier.hash.GenStackHash;
import dev.bartoszzak.chunkcourier.hash.NbtCanonicalizer;
import dev.bartoszzak.chunkcourier.protocol.Compression;
import dev.bartoszzak.chunkcourier.protocol.ProtocolConstants;
import dev.bartoszzak.chunkcourier.protocol.Reassembler;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignChunkPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignmentDeclinePayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeAckPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.HandshakeHelloPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadBeginPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadFragmentPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadResultPayload;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Util;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.LevelStem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-server delegation state: handshake sessions, pending delegations, the
 * grace/timeout scheduler, validation and commit. All state transitions run on
 * the server thread (Fabric play handlers and the end-of-tick scan); the only
 * cross-thread entry point is {@link #offerVirginChunk}, called from the
 * worldgen mailbox, which touches nothing but concurrent maps before hopping
 * to the server thread. See DESIGN.md §4.
 */
public final class DelegationManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");
    private static final Map<MinecraftServer, DelegationManager> ACTIVE = new ConcurrentHashMap<>();
    private static final CompletableFuture<Optional<CompoundTag>> EMPTY =
            CompletableFuture.completedFuture(Optional.empty());

    /** Accounting cap for parsing an uploaded NBT tag (heap tags cost more than their binary form). */
    private static final long NBT_HEAP_CAP = 192L * 1024 * 1024;

    private final MinecraftServer server;
    private final CourierConfig config;
    private final Set<ServerLevel> realLevels = ConcurrentHashMap.newKeySet();
    private final Map<UUID, ClientSession> sessions = new ConcurrentHashMap<>();
    private final Map<Long, Pending> byId = new ConcurrentHashMap<>();
    private final Map<PosKey, Pending> byPos = new ConcurrentHashMap<>();
    private final AtomicLong nextAssignmentId = new AtomicLong();
    private final CompletableFuture<byte[]> genStackHash;
    /** Hellos that arrived before the hash finished computing. Server thread only. */
    private final List<DeferredHello> pendingHellos = new ArrayList<>();
    /** Fast-path gate read from the worldgen threads. */
    private volatile boolean anyMatched;
    /** Set on SERVER_STOPPING; new offers decline instantly from then on. */
    private volatile boolean stopped;

    private final AtomicLong offered = new AtomicLong();
    private final AtomicLong committedTotal = new AtomicLong();
    private final AtomicLong fallbacks = new AtomicLong();
    private final AtomicLong rejectedTotal = new AtomicLong();
    private final AtomicLong sampled = new AtomicLong();
    private final AtomicLong sampleMismatches = new AtomicLong();

    /** UUIDs whose uploads failed verification; refused on re-hello for this server run. */
    private final Set<UUID> revoked = ConcurrentHashMap.newKeySet();
    /** The preset the (identical) client hashes matched; seeds the verifier's world. */
    private volatile String matchedPresetId;
    /** Server thread only. */
    private UploadVerifier verifier;
    private long tickCount;
    private long lastSummaryCommits = -1;

    private record PosKey(ResourceKey<Level> dimension, long pos) {
    }

    private record DeferredHello(UUID player, HandshakeHelloPayload payload) {
    }

    private enum Phase {
        ASSIGNED, UPLOADING, VERIFYING
    }

    /** Grace on top of finishDeadline for sampled uploads awaiting the verifier. */
    private static final long VERIFY_EXTRA_MS = 30_000;

    /** Mutable fields are written on the server thread only. */
    private static final class Pending {
        final long id;
        final ServerLevel level;
        final ChunkPos pos;
        final CompletableFuture<Optional<CompoundTag>> future = new CompletableFuture<>();
        final long createdAt = Util.getMillis();
        UUID assignee;
        ClientSession session;
        Phase phase = Phase.ASSIGNED;
        long beginDeadline;
        long finishDeadline;
        Reassembler reassembler;
        int declaredUncompressedSize;
        /** Validated, commit-ready tag parked while the sampler re-generates. */
        CompoundTag verifyingCandidate;
        boolean settled;

        Pending(long id, ServerLevel level, ChunkPos pos) {
            this.id = id;
            this.level = level;
            this.pos = pos;
        }
    }

    private DelegationManager(MinecraftServer server, CourierConfig config) {
        this.server = server;
        this.config = config;
        this.genStackHash = CompletableFuture.supplyAsync(() -> {
            long start = Util.getMillis();
            Map<ResourceKey<LevelStem>, LevelStem> stems = new java.util.HashMap<>();
            server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).entrySet()
                    .forEach(entry -> stems.put(entry.getKey(), entry.getValue()));
            byte[] hash = GenStackHash.compute(server.registryAccess(), stems);
            LOGGER.info("[chunkcourier] generation-stack hash computed in {} ms", Util.getMillis() - start);
            return hash;
        }, Util.backgroundExecutor());
    }

    // ---------------------------------------------------------------- lifecycle

    /** SERVER_STARTING, so the manager exists before the initial ServerLevelEvents.LOAD. */
    public static void onServerStarting(MinecraftServer server, CourierConfig config) {
        if (config.enabled) {
            ACTIVE.put(server, new DelegationManager(server, config));
        }
    }

    public static void onServerStopping(MinecraftServer server) {
        DelegationManager manager = ACTIVE.remove(server);
        if (manager != null) {
            manager.stopped = true;
            for (Pending pending : List.copyOf(manager.byId.values())) {
                manager.settle(pending, Optional.empty(), "server_stopping", false);
            }
            if (manager.verifier != null) {
                manager.verifier.closeAsync();
            }
            LOGGER.info("[chunkcourier] shutdown: {} offered, {} committed by clients, {} fell back to server generation",
                    manager.offered.get(), manager.committedTotal.get(), manager.fallbacks.get());
        }
    }

    public static DelegationManager get(MinecraftServer server) {
        return ACTIVE.get(server);
    }

    public void onLevelLoad(ServerLevel level) {
        realLevels.add(level);
    }

    public void onLevelUnload(ServerLevel level) {
        realLevels.remove(level);
    }

    /**
     * The mixin's entry: cheap, thread-safe gate used on the worldgen mailbox.
     * Returns null when delegation cannot happen so the wrapped read keeps its
     * vanilla result without any future composition.
     */
    public static DelegationManager forLevel(ServerLevel level) {
        DelegationManager manager = ACTIVE.get(level.getServer());
        if (manager == null || !manager.anyMatched || !manager.realLevels.contains(level)) {
            return null;
        }
        return manager;
    }

    // ---------------------------------------------------------------- offer path (worldgen threads)

    /**
     * Called from the worldgen mailbox when a chunk read came back empty
     * (virgin terrain). Either declines instantly or parks a future that the
     * server thread later completes with the validated upload (commit) or
     * empty (fallback to vanilla generation).
     */
    public CompletableFuture<Optional<CompoundTag>> offerVirginChunk(ServerLevel level, ChunkPos pos) {
        if (!anyMatched || stopped) {
            return EMPTY;
        }
        Pending pending = new Pending(nextAssignmentId.incrementAndGet(), level, pos);
        PosKey key = new PosKey(level.dimension(), pos.pack());
        Pending existing = byPos.putIfAbsent(key, pending);
        if (existing != null) {
            // Same chunk offered again while a delegation is live (holder was
            // recreated). Join the in-flight delegation; its deadlines bound us.
            return existing.future;
        }
        byId.put(pending.id, pending);
        if (stopped) {
            // raced SERVER_STOPPING's sweep; nobody will settle us, so self-settle
            byId.remove(pending.id);
            byPos.remove(key);
            pending.future.complete(Optional.empty());
            return pending.future;
        }
        offered.incrementAndGet();
        server.execute(() -> assignOrRelease(pending));
        return pending.future;
    }

    // ---------------------------------------------------------------- server-thread transitions

    private void assignOrRelease(Pending pending) {
        if (pending.settled) {
            return;
        }
        ClientSession best = null;
        ServerPlayer bestPlayer = null;
        double bestScore = Double.MAX_VALUE;
        double chunkX = pending.pos.getMiddleBlockX();
        double chunkZ = pending.pos.getMiddleBlockZ();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            ClientSession session = sessions.get(player.getUUID());
            if (session == null || session.inflight.get() >= config.maxConcurrentPerClient) {
                continue;
            }
            double dx = player.getX() - chunkX;
            double dz = player.getZ() - chunkZ;
            double score = dx * dx + dz * dz;
            if (player.level() != pending.level) {
                // other-dimension clients generate just as deterministically, but
                // same-dimension players keep the area loaded — prefer them
                score += 1.0E12;
            }
            if (score < bestScore) {
                bestScore = score;
                best = session;
                bestPlayer = player;
            }
        }
        if (best == null) {
            settle(pending, Optional.empty(), "no_available_client", false);
            return;
        }
        pending.assignee = best.uuid;
        pending.session = best;
        long now = Util.getMillis();
        pending.finishDeadline = now + config.timeoutMs;
        pending.beginDeadline = config.raceMode() ? now + config.graceMs : pending.finishDeadline;
        best.inflight.incrementAndGet();
        best.assigned.incrementAndGet();
        ServerPlayNetworking.send(bestPlayer, new AssignChunkPayload(pending.id,
                pending.level.dimension().identifier().toString(), pending.pos.x(), pending.pos.z()));
        if (config.debugLogging) {
            LOGGER.info("[chunkcourier] assigned {} {} to {}", pending.level.dimension().identifier(),
                    pending.pos, best.playerName);
        }
    }

    /** Every-tick deadline scan; a pending can overshoot its deadline by at most one tick. */
    public void tick() {
        tickCount++;
        if (!pendingHellos.isEmpty() && genStackHash.isDone()) {
            List<DeferredHello> deferred = List.copyOf(pendingHellos);
            pendingHellos.clear();
            for (DeferredHello hello : deferred) {
                ServerPlayer player = server.getPlayerList().getPlayer(hello.player());
                if (player != null) {
                    handleHello(player, hello.payload());
                }
            }
        }
        if (tickCount % 6000 == 0) { // every 5 minutes
            logSummary();
        }
        if (byId.isEmpty()) {
            return;
        }
        long now = Util.getMillis();
        for (Pending pending : List.copyOf(byId.values())) {
            if (pending.settled || pending.assignee == null) {
                continue; // not yet assigned; assignOrRelease will run this tick or the next
            }
            if (pending.phase == Phase.ASSIGNED && now > pending.beginDeadline) {
                if (pending.session != null) {
                    pending.session.expired.incrementAndGet();
                }
                settle(pending, Optional.empty(), config.raceMode() ? "grace_expired" : "timeout", true);
            } else if (pending.phase == Phase.UPLOADING && now > pending.finishDeadline) {
                if (pending.session != null) {
                    pending.session.expired.incrementAndGet();
                }
                settle(pending, Optional.empty(), "timeout", true);
            } else if (pending.phase == Phase.VERIFYING && now > pending.finishDeadline + VERIFY_EXTRA_MS) {
                // a slow sampler must not hold the chunk hostage; commit the
                // (fully validated) upload unverified — same as an unsampled roll
                LOGGER.warn("[chunkcourier] verifier timed out for {} {}; committing unverified",
                        pending.level.dimension().identifier(), pending.pos);
                commitUpload(pending, pending.verifyingCandidate);
            }
        }
    }

    /** Metrics: one summary line every 5 minutes while anything happened. */
    private void logSummary() {
        long commits = committedTotal.get();
        if (commits == lastSummaryCommits && !config.debugLogging) {
            return;
        }
        lastSummaryCommits = commits;
        LOGGER.info("[chunkcourier] stats: offered={} committed={} fallbacks={} rejected={} sampled={} mismatches={} sessions={} pending={}",
                offered.get(), commits, fallbacks.get(), rejectedTotal.get(),
                sampled.get(), sampleMismatches.get(), sessions.size(), byId.size());
    }

    /**
     * Single exit point for every pending: completes the held chunk-load
     * future exactly once (first commit wins; everything later is a no-op),
     * removes the entry, and optionally tells the client to stop working.
     */
    private void settle(Pending pending, Optional<CompoundTag> result, String reason, boolean notifyClient) {
        if (pending.settled) {
            return;
        }
        pending.settled = true;
        byId.remove(pending.id);
        byPos.remove(new PosKey(pending.level.dimension(), pending.pos.pack()));
        if (pending.session != null && pending.assignee != null) {
            pending.session.inflight.decrementAndGet();
        }
        if (result.isPresent()) {
            committedTotal.incrementAndGet();
        } else {
            fallbacks.incrementAndGet();
        }
        pending.future.complete(result);
        if (notifyClient && pending.assignee != null) {
            ServerPlayer player = server.getPlayerList().getPlayer(pending.assignee);
            if (player != null && ServerPlayNetworking.canSend(player, UploadResultPayload.TYPE)) {
                ServerPlayNetworking.send(player,
                        new UploadResultPayload(pending.id, result.isPresent(), reason));
            }
        }
        if (config.debugLogging) {
            LOGGER.info("[chunkcourier] {} {} {} source={} ({} ms{})", pending.level.dimension().identifier(),
                    pending.pos, result.isPresent() ? "committed" : "released",
                    result.isPresent() ? "client" : "server", Util.getMillis() - pending.createdAt,
                    reason.isEmpty() ? "" : ", " + reason);
        }
    }

    // ---------------------------------------------------------------- packet handlers (server thread)

    public void handleHello(ServerPlayer player, HandshakeHelloPayload payload) {
        if (sessions.containsKey(player.getUUID())) {
            return; // duplicate hello; keep the first session
        }
        if (revoked.contains(player.getUUID())) {
            sendAck(player, HandshakeAckPayload.rejected("revoked"));
            return;
        }
        if (payload.protocolVersion() != ProtocolConstants.PROTOCOL_VERSION) {
            sendAck(player, HandshakeAckPayload.rejected("protocol_version"));
            return;
        }
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (payload.dataVersion() != dataVersion) {
            sendAck(player, HandshakeAckPayload.rejected("data_version"));
            return;
        }
        if (!genStackHash.isDone()) {
            pendingHellos.add(new DeferredHello(player.getUUID(), payload));
            return;
        }
        byte[] serverHash = genStackHash.join();
        String matched = null;
        for (Map.Entry<String, byte[]> entry : payload.presetHashes().entrySet()) {
            if (java.security.MessageDigest.isEqual(serverHash, entry.getValue())) {
                matched = entry.getKey();
                break;
            }
        }
        if (matched == null) {
            sendAck(player, HandshakeAckPayload.rejected("genstack_mismatch"));
            LOGGER.info("[chunkcourier] {} offered {} preset hashes, none matched — falling back to server generation for them",
                    player.getGameProfile().name(), payload.presetHashes().size());
            return;
        }
        ClientSession session = new ClientSession(player.getUUID(), player.getGameProfile().name(), matched);
        sessions.put(player.getUUID(), session);
        anyMatched = true;
        if (matchedPresetId == null) {
            matchedPresetId = matched; // all clients match the same server hash → same preset set
        }
        Map<String, Long> seeds = new TreeMap<>();
        for (ServerLevel level : realLevels) {
            seeds.put(level.dimension().identifier().toString(), level.getSeed());
        }
        boolean structures = server.getWorldGenSettings().options().generateStructures();
        sendAck(player, new HandshakeAckPayload(true, "", matched, seeds, structures,
                config.graceMs, config.timeoutMs, config.maxConcurrentPerClient));
        LOGGER.info("[chunkcourier] {} matched generation stack (preset {}) — delegation enabled",
                session.playerName, matched);
    }

    private void sendAck(ServerPlayer player, HandshakeAckPayload ack) {
        if (ServerPlayNetworking.canSend(player, HandshakeAckPayload.TYPE)) {
            ServerPlayNetworking.send(player, ack);
        }
    }

    public void handleDecline(ServerPlayer player, AssignmentDeclinePayload payload) {
        Pending pending = byId.get(payload.assignmentId());
        if (pending == null || !player.getUUID().equals(pending.assignee)) {
            return;
        }
        if (pending.session != null) {
            pending.session.declined.incrementAndGet();
        }
        settle(pending, Optional.empty(), "declined:" + payload.reason(), false);
    }

    public void handleUploadBegin(ServerPlayer player, UploadBeginPayload payload) {
        Pending pending = byId.get(payload.assignmentId());
        if (pending == null || !player.getUUID().equals(pending.assignee)) {
            sendResult(player, payload.assignmentId(), false, "unknown_assignment");
            return;
        }
        if (pending.phase != Phase.ASSIGNED) {
            return; // duplicate begin — ignore, first one is authoritative
        }
        long now = Util.getMillis();
        if (now > pending.beginDeadline) {
            reject(pending, "begin_too_late");
            return;
        }
        if (payload.uncompressedSize() < 1 || payload.uncompressedSize() > config.maxUncompressedBytes()) {
            reject(pending, "uncompressed_size");
            return;
        }
        Reassembler.Result result = Reassembler.begin(payload.assignmentId(), payload.totalFragments(),
                payload.compressedSize(), payload.contentHash(), config.maxUploadBytes);
        if (!result.isOk()) {
            reject(pending, result.error());
            return;
        }
        pending.reassembler = result.reassembler();
        pending.declaredUncompressedSize = payload.uncompressedSize();
        pending.phase = Phase.UPLOADING;
    }

    public void handleFragment(ServerPlayer player, UploadFragmentPayload payload) {
        Pending pending = byId.get(payload.assignmentId());
        if (pending == null || !player.getUUID().equals(pending.assignee)
                || pending.phase != Phase.UPLOADING) {
            return; // released/unknown — drop silently, the client was already told
        }
        Reassembler.State state = pending.reassembler.accept(payload.index(), payload.bytes());
        if (state == Reassembler.State.FAILED) {
            reject(pending, pending.reassembler.failureReason());
        } else if (state == Reassembler.State.COMPLETE) {
            finishUpload(pending);
        }
    }

    private void finishUpload(Pending pending) {
        if (Util.getMillis() > pending.finishDeadline) {
            reject(pending, "timeout");
            return;
        }
        Compression.InflateResult inflated =
                Compression.inflate(pending.reassembler.takeData(), pending.declaredUncompressedSize);
        if (!inflated.isOk()) {
            reject(pending, inflated.error());
            return;
        }
        CompoundTag tag;
        try {
            tag = NbtIo.read(new DataInputStream(new ByteArrayInputStream(inflated.data())),
                    NbtAccounter.create(NBT_HEAP_CAP));
        } catch (Exception e) {
            reject(pending, "nbt_parse: " + e.getClass().getSimpleName());
            return;
        }
        int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        UploadValidator.Result validated =
                UploadValidator.validateAndRebuild(pending.level, pending.pos, tag, dataVersion);
        if (!validated.isOk()) {
            reject(pending, validated.error());
            return;
        }
        if (config.verifySampleRate > 0
                && ThreadLocalRandom.current().nextDouble() < config.verifySampleRate) {
            startVerification(pending, validated.tag());
            return;
        }
        commitUpload(pending, validated.tag());
    }

    private void commitUpload(Pending pending, CompoundTag tag) {
        if (pending.session != null) {
            pending.session.committed.incrementAndGet();
        }
        settle(pending, Optional.of(tag), "", true);
    }

    // ---------------------------------------------------------------- verification sampler

    /**
     * Parks the validated upload and re-generates the chunk in the server's own
     * shadow harness. Match → commit the upload; mismatch → commit the server's
     * version and revoke the uploader; sampler trouble → commit the upload
     * (sampling must never reduce availability).
     */
    private void startVerification(Pending pending, CompoundTag candidate) {
        pending.verifyingCandidate = candidate;
        pending.phase = Phase.VERIFYING;
        sampled.incrementAndGet();
        if (verifier == null) {
            verifier = new UploadVerifier(matchedPresetId, server.overworld().getSeed(),
                    server.getWorldGenSettings().options().generateStructures());
        }
        byte[] uploadHash = NbtCanonicalizer.chunkHash(candidate);
        Identifier dimension = pending.level.dimension().identifier();
        verifier.verify(dimension, pending.pos, uploadHash, (verdict, serverTag) ->
                server.execute(() -> finishVerification(pending, verdict, serverTag)));
    }

    private void finishVerification(Pending pending, UploadVerifier.Verdict verdict, CompoundTag serverTag) {
        if (pending.settled || pending.phase != Phase.VERIFYING) {
            return;
        }
        switch (verdict) {
            case MATCH -> {
                if (config.debugLogging) {
                    LOGGER.info("[chunkcourier] sample verified: {} {} matches server generation",
                            pending.level.dimension().identifier(), pending.pos);
                }
                commitUpload(pending, pending.verifyingCandidate);
            }
            case MISMATCH -> {
                sampleMismatches.incrementAndGet();
                String who = pending.session != null ? pending.session.playerName : "?";
                LOGGER.warn("[chunkcourier] VERIFICATION MISMATCH: {} uploaded wrong terrain for {} {} — "
                                + "revoking their delegation and committing the server version",
                        who, pending.level.dimension().identifier(), pending.pos);
                if (pending.assignee != null) {
                    revoke(pending.assignee, "verification_mismatch");
                }
                settle(pending, Optional.of(serverTag), "verification_mismatch", true);
            }
            case UNAVAILABLE -> commitUpload(pending, pending.verifyingCandidate);
        }
    }

    /** Stops delegating to this client for the rest of the server run. */
    private void revoke(UUID uuid, String reason) {
        revoked.add(uuid);
        sessions.remove(uuid);
        anyMatched = !sessions.isEmpty();
        for (Pending other : List.copyOf(byId.values())) {
            if (uuid.equals(other.assignee) && !other.settled && other.phase != Phase.VERIFYING) {
                settle(other, Optional.empty(), reason, true);
            }
        }
    }

    private void reject(Pending pending, String reason) {
        rejectedTotal.incrementAndGet();
        if (pending.session != null) {
            pending.session.rejected.incrementAndGet();
        }
        LOGGER.warn("[chunkcourier] rejected upload for {} {} from {}: {}",
                pending.level.dimension().identifier(), pending.pos,
                pending.session != null ? pending.session.playerName : "?", reason);
        settle(pending, Optional.empty(), reason, true);
    }

    private void sendResult(ServerPlayer player, long assignmentId, boolean accepted, String reason) {
        if (ServerPlayNetworking.canSend(player, UploadResultPayload.TYPE)) {
            ServerPlayNetworking.send(player, new UploadResultPayload(assignmentId, accepted, reason));
        }
    }

    public void onDisconnect(UUID uuid) {
        sessions.remove(uuid);
        anyMatched = !sessions.isEmpty();
        for (Pending pending : List.copyOf(byId.values())) {
            // VERIFYING pendings already hold a complete, validated upload — the
            // uploader leaving doesn't invalidate it; verification settles them
            if (uuid.equals(pending.assignee) && pending.phase != Phase.VERIFYING) {
                settle(pending, Optional.empty(), "client_disconnected", false);
            }
        }
        // pending hellos from this player just rot until the hash completes; the
        // drain drops them because the player is gone
    }
}
