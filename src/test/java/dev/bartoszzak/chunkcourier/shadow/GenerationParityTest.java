package dev.bartoszzak.chunkcourier.shadow;

import dev.bartoszzak.chunkcourier.hash.NbtCanonicalizer;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline parity acceptance test: two completely independent shadow
 * harnesses — separate registry
 * loads, separate storage — generate the same area from the same seed, and
 * every canonicalized chunk hash must match. This exercises the exact
 * generation + serialization + canonicalization path production clients use.
 *
 * <p>Heavy (full vanilla datapack loads plus real worldgen), so it is opt-in:
 * {@code ./gradlew test -Pchunkcourier.heavyTests=true}
 */
@EnabledIfSystemProperty(named = "chunkcourier.heavyTests", matches = "true")
class GenerationParityTest {
    private static final long SEED = 6021977L;
    private static final String PRESET = "minecraft:normal";
    /** 5×5 target chunks; the generation cone pulls a wider area per target. */
    private static final int RADIUS = 2;

    @BeforeAll
    static void bootstrapGame() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // Fabric's registry-sync defers the registry freeze+validate out of
        // Bootstrap.bootStrap (so mods can still register); in production the
        // game-entry mixins call the real BuiltInRegistries.bootStrap after mod
        // init. fabric-loader-junit never reaches that hook, so without this
        // call the registries stay unfrozen and the 26.2 freeze-time tag
        // validation fails inside WorldLoader.load ("Unbound tags in registry").
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
    }

    @Test
    void independentHarnessesProduceIdenticalChunks(@TempDir Path dirA, @TempDir Path dirB,
                                                    @TempDir Path dirC) throws Exception {
        Map<String, byte[]> presetHashesA;
        Map<Long, byte[]> chunksA = new HashMap<>();
        ShadowWorldHarness harnessA = new ShadowWorldHarness(dirA, "parity-a");
        try {
            presetHashesA = harnessA.computePresetHashes();
            harnessA.build(PRESET, SEED, true);
            collectArea(harnessA, chunksA);
        } finally {
            harnessA.close();
        }

        Map<String, byte[]> presetHashesB;
        Map<Long, byte[]> chunksB = new HashMap<>();
        ShadowWorldHarness harnessB = new ShadowWorldHarness(dirB, "parity-b");
        try {
            presetHashesB = harnessB.computePresetHashes();
            harnessB.build(PRESET, SEED, true);
            collectArea(harnessB, chunksB);
        } finally {
            harnessB.close();
        }

        // the handshake gate itself must be deterministic across loads
        assertEquals(presetHashesA.keySet(), presetHashesB.keySet());
        for (String preset : presetHashesA.keySet()) {
            assertArrayEquals(presetHashesA.get(preset), presetHashesB.get(preset),
                    "generation-stack hash diverged for " + preset);
        }

        assertEquals(chunksA.keySet(), chunksB.keySet());
        for (Map.Entry<Long, byte[]> entry : chunksA.entrySet()) {
            ChunkPos pos = ChunkPos.unpack(entry.getKey());
            assertArrayEquals(entry.getValue(), chunksB.get(entry.getKey()),
                    () -> "chunk " + pos + " diverged: " + HexFormat.of().formatHex(entry.getValue())
                            + " vs " + HexFormat.of().formatHex(chunksB.get(entry.getKey())));
        }

        // vacuousness guard: a different seed must actually change the terrain hash
        ShadowWorldHarness harnessC = new ShadowWorldHarness(dirC, "parity-c");
        try {
            harnessC.build(PRESET, SEED + 1, true);
            ServerLevel level = overworld(harnessC);
            ChunkAccess chunk = harnessC.generateToFeatures(level, 0, 0);
            byte[] differentSeedHash = NbtCanonicalizer.chunkHash(SerializableChunkData.copyOf(level, chunk).write());
            assertFalse(java.util.Arrays.equals(chunksA.get(ChunkPos.pack(0, 0)), differentSeedHash),
                    "different seed produced an identical chunk hash — canonicalization is vacuous");
        } finally {
            harnessC.close();
        }
    }

    private static ServerLevel overworld(ShadowWorldHarness harness) {
        return harness.level(Identifier.withDefaultNamespace("overworld"));
    }

    private static void collectArea(ShadowWorldHarness harness, Map<Long, byte[]> out) {
        long start = System.nanoTime();
        ServerLevel level = overworld(harness);
        for (int x = -RADIUS; x <= RADIUS; x++) {
            for (int z = -RADIUS; z <= RADIUS; z++) {
                ChunkAccess chunk = harness.generateToFeatures(level, x, z);
                assertTrue(chunk.getPersistedStatus().isOrAfter(net.minecraft.world.level.chunk.status.ChunkStatus.FEATURES),
                        "chunk did not reach FEATURES: " + chunk.getPersistedStatus());
                CompoundTag tag = SerializableChunkData.copyOf(level, chunk).write();
                assertRealTerrain(tag, x, z);
                out.put(ChunkPos.pack(x, z), NbtCanonicalizer.chunkHash(tag));
            }
        }
        harness.maintenance();
        System.out.printf("[parity] generated %d chunks to FEATURES in %d ms; hash(0,0)=%s%n",
                out.size(), (System.nanoTime() - start) / 1_000_000,
                HexFormat.of().formatHex(out.get(ChunkPos.pack(0, 0))).substring(0, 16));
    }

    /** Guards against vacuous passes: a FEATURES chunk must contain actual varied terrain. */
    private static void assertRealTerrain(CompoundTag tag, int x, int z) {
        ListTag sections = tag.getListOrEmpty("sections");
        int count = 0;
        for (Tag element : sections) {
            CompoundTag section = (CompoundTag) element;
            if (section.get("block_states") instanceof CompoundTag states) {
                count += states.getListOrEmpty("palette").size();
            }
        }
        final int paletteEntries = count;
        assertTrue(sections.size() >= 20 && paletteEntries > 10,
                () -> "chunk [" + x + ", " + z + "] looks empty: " + sections.size()
                        + " sections, " + paletteEntries + " total palette entries");
    }
}
