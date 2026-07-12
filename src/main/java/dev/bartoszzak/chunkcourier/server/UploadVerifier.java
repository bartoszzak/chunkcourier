package dev.bartoszzak.chunkcourier.server;

import dev.bartoszzak.chunkcourier.hash.NbtCanonicalizer;
import dev.bartoszzak.chunkcourier.shadow.ShadowWorldHarness;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;

/**
 * Verification sampler backend: the *server's own* shadow harness
 * (the identical class the client uses) on a dedicated thread. A sampled
 * upload is re-generated here and compared by canonical hash before commit;
 * a mismatch means the client's terrain is wrong even though it was
 * structurally valid — the caller then commits the server-generated version
 * and revokes the offender. See the verification sampler section in DESIGN.md.
 *
 * <p>Sampling must never reduce availability: if this harness cannot be
 * built, or verification errors out, the caller is told to proceed with the
 * (already fully validated) upload rather than punish anyone.
 */
final class UploadVerifier {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");

    enum Verdict {
        /** Hashes match — commit the upload. */
        MATCH,
        /** Hashes differ — commit the server tag, revoke the client. */
        MISMATCH,
        /** Sampler unavailable/broken — commit the upload, nothing proven. */
        UNAVAILABLE
    }

    record Result(Verdict verdict, CompoundTag serverTag) {
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ChunkCourier-Verifier");
        thread.setDaemon(true);
        return thread;
    });
    private final ShadowWorldHarness harness;
    private final String presetId;
    private final long seed;
    private final boolean generateStructures;
    /** Verifier thread only. */
    private boolean buildAttempted;
    private boolean broken;

    UploadVerifier(String presetId, long seed, boolean generateStructures) {
        this.presetId = presetId;
        this.seed = seed;
        this.generateStructures = generateStructures;
        this.harness = new ShadowWorldHarness(FabricLoader.getInstance().getGameDir(), "verifier");
    }

    /**
     * Verifies asynchronously; {@code onDone} receives the result on the
     * verifier thread — the caller is responsible for hopping back to the
     * server thread.
     */
    void verify(Identifier dimensionId, ChunkPos pos, byte[] expectedCanonicalHash,
                BiConsumer<Verdict, CompoundTag> onDone) {
        executor.execute(() -> {
            try {
                if (!ensureBuilt()) {
                    onDone.accept(Verdict.UNAVAILABLE, null);
                    return;
                }
                ServerLevel level = harness.level(dimensionId);
                if (level == null) {
                    onDone.accept(Verdict.UNAVAILABLE, null);
                    return;
                }
                ChunkAccess chunk = harness.generateToFeatures(level, pos.x(), pos.z());
                CompoundTag serverTag = SerializableChunkData.copyOf(level, chunk).write();
                NbtCanonicalizer.stripNonCanonical(serverTag);
                byte[] serverHash = NbtCanonicalizer.chunkHash(serverTag);
                harness.maintenance();
                if (Arrays.equals(serverHash, expectedCanonicalHash)) {
                    onDone.accept(Verdict.MATCH, null);
                } else {
                    onDone.accept(Verdict.MISMATCH, serverTag); // commit-ready, same as uploads
                }
            } catch (Throwable t) {
                LOGGER.warn("[chunkcourier] verifier failed for {} {}; treating as unavailable",
                        dimensionId, pos, t);
                broken = true;
                onDone.accept(Verdict.UNAVAILABLE, null);
            }
        });
    }

    private boolean ensureBuilt() {
        if (broken) {
            return false;
        }
        if (!buildAttempted) {
            buildAttempted = true;
            try {
                harness.build(presetId, seed, generateStructures);
                LOGGER.info("[chunkcourier] verification sampler ready (preset {})", presetId);
            } catch (Throwable t) {
                broken = true;
                LOGGER.warn("[chunkcourier] verifier shadow world failed to build; sampling disabled", t);
            }
        }
        return !broken;
    }

    void closeAsync() {
        executor.execute(() -> {
            try {
                harness.close();
            } catch (Throwable t) {
                LOGGER.warn("[chunkcourier] verifier teardown failed", t);
            }
        });
        executor.shutdown();
    }
}
