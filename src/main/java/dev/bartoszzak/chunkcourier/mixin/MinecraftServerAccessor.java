package dev.bartoszzak.chunkcourier.mixin;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

/**
 * Lets the client-side shadow harness register its manually built
 * {@code ServerLevel}s in the (private) levels map of its never-started
 * server, so vanilla lookups like {@code overworld()} and {@code getLevel}
 * work during generation. No behavior change; pure field access.
 */
@Mixin(MinecraftServer.class)
public interface MinecraftServerAccessor {
    @Accessor("levels")
    Map<ResourceKey<Level>, ServerLevel> chunkcourier$getLevels();
}
