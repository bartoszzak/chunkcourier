package dev.bartoszzak.chunkcourier.shadow;

import com.mojang.serialization.Lifecycle;
import dev.bartoszzak.chunkcourier.hash.GenStackHash;
import dev.bartoszzak.chunkcourier.mixin.MinecraftServerAccessor;
import net.minecraft.commands.Commands;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.WorldLoader;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.notifications.EmptyNotificationService;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelDataAndDimensions;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.PrimaryLevelData;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.world.level.storage.WorldData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The shadow-generation world (DESIGN.md §6): a never-started
 * {@link ShadowServer} plus manually built {@link ServerLevel}s, all owned by
 * the single gen-worker thread. Because {@code ServerChunkCache} captures its
 * constructor thread as the level's main thread, that worker thread can call
 * {@code getChunk(..., FEATURES, true)} and the request self-pumps to
 * completion — no tick loop, no extra threads, fully deterministic.
 *
 * <p>Every method here must be called on the gen-worker thread.
 */
public final class ShadowWorldHarness implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("chunkcourier");
    private static final List<ResourceKey<WorldPreset>> CANDIDATE_PRESETS =
            List.of(WorldPresets.NORMAL, WorldPresets.AMPLIFIED, WorldPresets.LARGE_BIOMES);

    private final Path shadowRoot;
    private final String worldId;
    private LevelStorageSource.LevelStorageAccess storageAccess;
    private WorldStem stem;
    private ShadowServer server;
    private final Map<Identifier, ServerLevel> levels = new HashMap<>();

    public ShadowWorldHarness(Path gameDir, String serverIdentity) {
        this.shadowRoot = gameDir.resolve("chunkcourier").resolve("shadow");
        this.worldId = sanitize(serverIdentity);
    }

    // ---------------------------------------------------------------- phase A: hash pass

    /**
     * Loads a throwaway registry stack (seed-independent) and computes the
     * generation-stack hash for every vanilla preset the client can offer.
     * Resources are closed again before returning; the real world is built
     * only after the server picks a preset.
     */
    public Map<String, byte[]> computePresetHashes() throws Exception {
        WorldStem hashStem = loadStem(WorldPresets.NORMAL, new WorldOptions(0L, true, false));
        try {
            RegistryAccess.Frozen access = hashStem.registries().compositeAccess();
            Registry<WorldPreset> presets = access.lookupOrThrow(Registries.WORLD_PRESET);
            Map<String, byte[]> hashes = new LinkedHashMap<>();
            for (ResourceKey<WorldPreset> key : CANDIDATE_PRESETS) {
                var holder = presets.get(key);
                if (holder.isEmpty()) {
                    continue;
                }
                WorldDimensions dimensions = holder.get().value().createWorldDimensions();
                hashes.put(key.identifier().toString(), GenStackHash.compute(access, dimensions.dimensions()));
            }
            return hashes;
        } finally {
            hashStem.close();
        }
    }

    // ---------------------------------------------------------------- phase B: real world

    /**
     * Builds the generation world for the matched preset with the server's
     * seed. The calling worker thread becomes the shadow levels' main thread.
     */
    public void build(String presetId, long seed, boolean generateStructures) throws Exception {
        ResourceKey<WorldPreset> preset = CANDIDATE_PRESETS.stream()
                .filter(key -> key.identifier().toString().equals(presetId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown preset " + presetId));

        Files.createDirectories(shadowRoot);
        LevelStorageSource source = LevelStorageSource.createDefault(shadowRoot);
        storageAccess = source.createAccess(worldId);

        PackRepository packRepository = ServerPacksSource.createVanillaTrustedRepository();
        stem = loadStem(preset, new WorldOptions(seed, generateStructures, false));

        server = new ShadowServer(Thread.currentThread(), storageAccess, packRepository, stem);
        server.setPlayerList(new PlayerList(server, server.registries(),
                new PlayerDataStorage(storageAccess, DataFixers.getDataFixer()),
                new EmptyNotificationService()) {
        });

        WorldData worldData = server.getWorldData();
        ServerLevelData overworldData = worldData.overworldData();
        Registry<LevelStem> stems = server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM);
        long biomeZoomSeed = BiomeManager.obfuscateSeed(server.getWorldGenSettings().options().seed());
        Map<ResourceKey<Level>, ServerLevel> serverLevels =
                ((MinecraftServerAccessor) (net.minecraft.server.MinecraftServer) server).chunkcourier$getLevels();

        for (var entry : stems.entrySet()) {
            ResourceKey<Level> levelKey = Registries.levelStemToLevel(entry.getKey());
            ServerLevelData levelData = levelKey == Level.OVERWORLD
                    ? overworldData
                    : new DerivedLevelData(worldData, overworldData);
            ServerLevel level = new ServerLevel(server, Util.backgroundExecutor(), storageAccess,
                    levelData, levelKey, entry.getValue(), false, biomeZoomSeed, List.of(), false);
            serverLevels.put(levelKey, level);
            levels.put(levelKey.identifier(), level);
            // front-load placement calculations (e.g. stronghold rings) so the
            // first assignment doesn't pay for them
            level.getChunkSource().getGeneratorState().ensureStructuresGenerated();
        }
        LOGGER.info("[chunkcourier] shadow world ready: preset {}, {} dimensions, storage {}",
                presetId, levels.size(), storageAccess.getLevelId());
    }

    private WorldStem loadStem(ResourceKey<WorldPreset> preset, WorldOptions options) throws Exception {
        PackRepository packRepository = ServerPacksSource.createVanillaTrustedRepository();
        LevelSettings settings = new LevelSettings("chunkcourier-shadow", GameType.SPECTATOR,
                LevelSettings.DifficultySettings.DEFAULT, false, WorldDataConfiguration.DEFAULT);
        WorldLoader.PackConfig packConfig =
                new WorldLoader.PackConfig(packRepository, WorldDataConfiguration.DEFAULT, false, false);
        WorldLoader.InitConfig initConfig = new WorldLoader.InitConfig(packConfig,
                Commands.CommandSelection.INTEGRATED, LevelBasedPermissionSet.GAMEMASTER);
        // gameExecutor = Runnable::run — the apply phase touches no client state,
        // so it may run inline on whichever background thread finishes loading
        CompletableFuture<WorldStem> future = WorldLoader.load(initConfig, context -> {
            WorldDimensions dimensions = context.datapackWorldgen()
                    .lookupOrThrow(Registries.WORLD_PRESET)
                    .getOrThrow(preset)
                    .value()
                    .createWorldDimensions();
            WorldDimensions.Complete complete =
                    dimensions.bake(context.datapackDimensions().lookupOrThrow(Registries.LEVEL_STEM));
            Lifecycle lifecycle = complete.lifecycle().add(context.datapackWorldgen().allRegistriesLifecycle());
            PrimaryLevelData levelData = new PrimaryLevelData(settings, complete.specialWorldProperty(), lifecycle);
            return new WorldLoader.DataLoadOutput<>(
                    new LevelDataAndDimensions.WorldDataAndGenSettings(levelData,
                            new WorldGenSettings(options, dimensions)),
                    complete.dimensionsRegistryAccess());
        }, WorldStem::new, Util.backgroundExecutor(), Runnable::run);
        return future.get(120, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- generation

    public boolean isBuilt() {
        return server != null;
    }

    public ServerLevel level(Identifier dimensionId) {
        return levels.get(dimensionId);
    }

    /** Generates (or loads from the shadow cache) the chunk at FEATURES status. */
    public ChunkAccess generateToFeatures(ServerLevel level, int chunkX, int chunkZ) {
        return level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FEATURES, true);
    }

    /**
     * Purges expired tickets and unloads far chunks, bounding shadow-world
     * memory. Unloaded chunks land in the shadow region files and are reloaded
     * from disk if a later assignment needs them — an intra-session cache.
     */
    public void maintenance() {
        for (ServerLevel level : levels.values()) {
            level.getChunkSource().tick(() -> true, false);
        }
    }

    // ---------------------------------------------------------------- teardown

    @Override
    public void close() {
        for (ServerLevel level : levels.values()) {
            try {
                // Level.close() already closes the chunk source (final save +
                // region/light workers). Closing the chunk source ourselves first
                // would make the second flush join a task handed to the
                // already-closed IO worker, which never completes — a hang.
                level.close();
            } catch (IOException e) {
                LOGGER.warn("[chunkcourier] closing shadow level: {}", e.toString());
            }
        }
        levels.clear();
        if (stem != null) {
            stem.close();
            stem = null;
        }
        if (storageAccess != null) {
            try {
                storageAccess.close();
            } catch (IOException e) {
                LOGGER.warn("[chunkcourier] closing shadow storage: {}", e.toString());
            }
            storageAccess = null;
        }
        server = null;
        deleteRecursively(shadowRoot.resolve(worldId));
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOGGER.warn("[chunkcourier] could not delete shadow world {}: {}", root, e.toString());
        }
    }

    private static String sanitize(String identity) {
        StringBuilder out = new StringBuilder(identity.length());
        for (int i = 0; i < identity.length(); i++) {
            char c = identity.charAt(i);
            out.append(Character.isLetterOrDigit(c) || c == '-' || c == '.' ? c : '_');
        }
        String cleaned = out.toString();
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned.isEmpty() ? "unknown" : cleaned;
    }
}
