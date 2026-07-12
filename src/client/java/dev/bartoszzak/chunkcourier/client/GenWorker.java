package dev.bartoszzak.chunkcourier.client;

import dev.bartoszzak.chunkcourier.shadow.ShadowWorldHarness;
import dev.bartoszzak.chunkcourier.hash.NbtCanonicalizer;
import dev.bartoszzak.chunkcourier.protocol.Compression;
import dev.bartoszzak.chunkcourier.protocol.Fragmenter;
import dev.bartoszzak.chunkcourier.protocol.Reassembler;
import dev.bartoszzak.chunkcourier.protocol.payload.AssignmentDeclinePayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadBeginPayload;
import dev.bartoszzak.chunkcourier.protocol.payload.UploadFragmentPayload;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The single generation worker (DESIGN.md §6): one daemon thread that owns the
 * shadow harness. Ordering on the executor guarantees the harness is built
 * before the first assignment runs and closed after the last one drains.
 * Nothing here ever runs on the render thread except the final packet sends,
 * which are hopped back so connection state is only touched where Fabric
 * expects it.
 */
final class GenWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");

    record Assignment(long id, String dimensionId, int chunkX, int chunkZ, long receivedAt) {
    }

    private final ClientCourierSession session;
    private final Minecraft minecraft = Minecraft.getInstance();
    private final ShadowWorldHarness harness;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ChunkCourier-GenWorker");
        thread.setDaemon(true);
        return thread;
    });
    /** Worker thread only. */
    private boolean buildFailed;

    GenWorker(ClientCourierSession session) {
        this.session = session;
        this.harness = new ShadowWorldHarness(minecraft.gameDirectory.toPath(), serverIdentity());
    }

    private String serverIdentity() {
        var server = minecraft.getCurrentServer();
        return server != null ? server.ip : "local";
    }

    // ------------------------------------------------------------ task submission (render thread)

    void submitHashPass() {
        executor.execute(() -> {
            try {
                long start = Util.getMillis();
                Map<String, byte[]> hashes = harness.computePresetHashes();
                LOGGER.info("[chunkcourier] preset hashes computed in {} ms", Util.getMillis() - start);
                minecraft.execute(() -> {
                    if (!session.closed) {
                        session.onHashesComputed(hashes);
                    }
                });
            } catch (Throwable t) {
                LOGGER.warn("[chunkcourier] hash pass failed; delegation disabled for this session", t);
            }
        });
    }

    void submitBuild(String presetId, long seed, boolean generateStructures) {
        executor.execute(() -> {
            if (session.closed) {
                return;
            }
            try {
                long start = Util.getMillis();
                harness.build(presetId, seed, generateStructures);
                LOGGER.info("[chunkcourier] shadow world built in {} ms", Util.getMillis() - start);
            } catch (Throwable t) {
                buildFailed = true;
                LOGGER.warn("[chunkcourier] shadow world build failed; assignments will be declined", t);
            }
        });
    }

    void submitAssignment(Assignment assignment) {
        executor.execute(() -> {
            session.queued.decrementAndGet();
            try {
                runAssignment(assignment);
            } catch (Throwable t) {
                // never let a generation failure escape the worker; the server
                // falls back the moment we decline (or when its deadline fires)
                LOGGER.warn("[chunkcourier] assignment {} failed client-side", assignment.id(), t);
                decline(assignment.id(), "internal_error");
            }
        });
    }

    void declineFromRenderThread(long assignmentId, String reason) {
        sendPayloads(List.of(new AssignmentDeclinePayload(assignmentId, reason)));
    }

    void shutdownAsync() {
        executor.execute(() -> {
            try {
                harness.close();
            } catch (Throwable t) {
                LOGGER.warn("[chunkcourier] shadow world teardown failed", t);
            }
        });
        executor.shutdown();
    }

    // ------------------------------------------------------------ worker thread

    private void runAssignment(Assignment assignment) {
        if (session.closed || session.canceled.remove(assignment.id())) {
            return; // server already released it; no packet needed
        }
        if (buildFailed || !harness.isBuilt()) {
            decline(assignment.id(), "shadow_world_unavailable");
            return;
        }
        long age = Util.getMillis() - assignment.receivedAt();
        if (age > session.uploadTimeoutMs) {
            decline(assignment.id(), "expired_in_queue");
            return;
        }
        Identifier dimensionId = Identifier.tryParse(assignment.dimensionId());
        ServerLevel level = dimensionId != null ? harness.level(dimensionId) : null;
        if (level == null) {
            decline(assignment.id(), "unknown_dimension");
            return;
        }

        long start = Util.getMillis();
        ChunkAccess chunk = harness.generateToFeatures(level, assignment.chunkX(), assignment.chunkZ());
        CompoundTag tag = SerializableChunkData.copyOf(level, chunk).write();
        // trim everything the server would strip or recompute anyway
        // (entities, heightmaps, lighting, tick queues — DESIGN.md §4.4/§8)
        NbtCanonicalizer.stripNonCanonical(tag);

        byte[] raw = toBytes(tag);
        byte[] compressed = Compression.deflate(raw);
        byte[] contentHash = Reassembler.sha256(compressed);
        List<byte[]> fragments = Fragmenter.split(compressed, Fragmenter.FRAGMENT_SIZE);

        if (session.closed || session.canceled.remove(assignment.id())) {
            return; // released while we were generating
        }
        CustomPacketPayload[] packets = new CustomPacketPayload[1 + fragments.size()];
        packets[0] = new UploadBeginPayload(assignment.id(), fragments.size(), compressed.length,
                raw.length, contentHash);
        for (int i = 0; i < fragments.size(); i++) {
            packets[i + 1] = new UploadFragmentPayload(assignment.id(), i, fragments.get(i));
        }
        sendPayloads(List.of(packets));
        session.countUpload();
        if (session.debug()) {
            LOGGER.info("[chunkcourier] generated {} {} in {} ms ({} bytes deflated to {})",
                    assignment.dimensionId(), "[" + assignment.chunkX() + ", " + assignment.chunkZ() + "]",
                    Util.getMillis() - start, raw.length, compressed.length);
        }
        harness.maintenance();
    }

    private void decline(long assignmentId, String reason) {
        sendPayloads(List.of(new AssignmentDeclinePayload(assignmentId, reason)));
    }

    private byte[] toBytes(CompoundTag tag) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(256 * 1024);
            NbtIo.write(tag, new DataOutputStream(bytes));
            return bytes.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e); // in-memory stream cannot throw
        }
    }

    /** Hops to the render thread; connection may be gone by then, so re-check. */
    private void sendPayloads(List<CustomPacketPayload> payloads) {
        minecraft.execute(() -> {
            if (session.closed || minecraft.getConnection() == null) {
                return;
            }
            for (CustomPacketPayload payload : payloads) {
                if (!ClientPlayNetworking.canSend(payload.type())) {
                    return;
                }
                ClientPlayNetworking.send(payload);
            }
        });
    }
}
