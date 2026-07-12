package dev.bartoszzak.chunkcourier.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.bartoszzak.chunkcourier.server.DelegationManager;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The mod's single behavioral hook (DESIGN.md §4.1): wraps the
 * {@code this.readChunk(chunkPos)} call inside {@code ChunkMap.scheduleChunkLoad}.
 * An empty read means virgin terrain — the one delegation opportunity. The
 * wrap composes the IO future: present data passes through untouched; empty
 * data consults the delegation manager, which either declines instantly or
 * parks the load until a validated client upload commits (or the deadline
 * releases it to vanilla generation).
 *
 * <p>This call site runs on the worldgen mailbox, not the server thread; the
 * manager's offer path is thread-safe. The site is deliberately *not*
 * {@code readChunk} itself: {@code isExistingChunkFull} also calls it and
 * joins the future on the calling thread, which must never be delayed.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow
    @Final
    ServerLevel level;

    @WrapOperation(
            method = "scheduleChunkLoad",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkMap;readChunk(Lnet/minecraft/world/level/ChunkPos;)Ljava/util/concurrent/CompletableFuture;"
            )
    )
    private CompletableFuture<Optional<CompoundTag>> chunkcourier$offerVirginChunk(
            ChunkMap instance, ChunkPos pos, Operation<CompletableFuture<Optional<CompoundTag>>> original) {
        CompletableFuture<Optional<CompoundTag>> read = original.call(instance, pos);
        DelegationManager manager = DelegationManager.forLevel(this.level);
        if (manager == null) {
            return read;
        }
        return read.thenCompose(diskData -> diskData.isPresent()
                ? CompletableFuture.completedFuture(diskData)
                : manager.offerVirginChunk(this.level, pos));
    }
}
