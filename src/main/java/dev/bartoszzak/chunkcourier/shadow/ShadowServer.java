package dev.bartoszzak.chunkcourier.shadow;

import net.minecraft.SystemReport;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.Services;
import net.minecraft.server.WorldStem;
import net.minecraft.server.level.progress.LevelLoadListener;
import net.minecraft.server.notifications.NotificationManager;
import net.minecraft.server.packs.repository.PackRepository;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.NameAndId;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.debugchart.LocalSampleLogger;
import net.minecraft.util.debugchart.SampleLogger;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelStorageSource;

import java.net.Proxy;
import java.util.Optional;

/**
 * A real {@link MinecraftServer} that is constructed but never started: no
 * thread, no tick loop, no network, no players. It exists because the vanilla
 * generation pipeline reaches for {@code level.getServer()} in many places
 * (structure templates, world data, registries); everything it serves is
 * initialized by the vanilla constructor from the {@link WorldStem}. The
 * worker thread that constructs it is passed as the "server thread", so
 * event-loop assertions treat the worker as the owner. {@code propagatesCrashes}
 * is false: a shadow-generation crash must never poison a co-hosted integrated
 * server. See DESIGN.md §6.
 */
public final class ShadowServer extends MinecraftServer {
    ShadowServer(Thread workerThread, LevelStorageSource.LevelStorageAccess storageAccess,
                 PackRepository packRepository, WorldStem worldStem) {
        super(workerThread, storageAccess, packRepository, worldStem,
                Optional.empty() /* game rules: defaults */, Proxy.NO_PROXY,
                DataFixers.getDataFixer(), new Services(null, null, null, null, null),
                NOOP_LOAD_LISTENER, false /* propagatesCrashes */, new NotificationManager());
    }

    static final LevelLoadListener NOOP_LOAD_LISTENER = new LevelLoadListener() {
        @Override
        public void start(Stage stage, int totalChunks) {
        }

        @Override
        public void update(Stage stage, int currentChunks, int totalChunks) {
        }

        @Override
        public void finish(Stage stage) {
        }

        @Override
        public void updateFocus(ResourceKey<Level> dimension, ChunkPos chunkPos) {
        }
    };

    @Override
    protected boolean initServer() {
        throw new UnsupportedOperationException("shadow server is never started");
    }

    @Override
    public LevelBasedPermissionSet operatorUserPermissions() {
        return LevelBasedPermissionSet.ALL;
    }

    @Override
    public PermissionSet getFunctionCompilationPermissions() {
        return PermissionSet.NO_PERMISSIONS;
    }

    @Override
    public boolean shouldRconBroadcast() {
        return false;
    }

    @Override
    protected SampleLogger getTickTimeLogger() {
        return new LocalSampleLogger(1);
    }

    @Override
    public boolean isTickTimeLoggingEnabled() {
        return false;
    }

    @Override
    public SystemReport fillServerSystemReport(SystemReport report) {
        return report;
    }

    @Override
    public boolean isDedicatedServer() {
        return false;
    }

    @Override
    public int getMaxPlayers() {
        return 0;
    }

    @Override
    public int getRateLimitPacketsPerSecond() {
        return 0;
    }

    @Override
    public int getCommandSpamThresholdSeconds() {
        return 0;
    }

    @Override
    public int getChatSpamThresholdSeconds() {
        return 0;
    }

    @Override
    public boolean useNativeTransport() {
        return false;
    }

    @Override
    public boolean isPublished() {
        return false;
    }

    @Override
    public boolean shouldInformAdmins() {
        return false;
    }

    @Override
    public boolean isSingleplayerOwner(NameAndId nameAndId) {
        return false;
    }
}
