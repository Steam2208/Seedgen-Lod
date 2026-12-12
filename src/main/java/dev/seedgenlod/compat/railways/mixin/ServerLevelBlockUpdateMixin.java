package dev.seedgenlod.compat.railways.mixin;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.railways.RailwayCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Watches ServerLevel.onBlockStateChange so railways, bridges, tunnels, and stations
 * constructed lazily on the server thread (including outside client view distance via
 * InfiniteRailwaysChunkLoader) re-ingest into LOD0 after settling.
 * Self-disables immediately when railway mods are absent.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelBlockUpdateMixin {
    @Inject(method = "onBlockStateChange", at = @At("TAIL"))
    private void seedgenlod$onServerBlockStateChange(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        if (CompatFlags.hasAnyRailwayMod() && oldState != newState) {
            RailwayCompat.markServerBlockChanged((ServerLevel) (Object) this, pos.getX(), pos.getZ());
        }
    }
}

