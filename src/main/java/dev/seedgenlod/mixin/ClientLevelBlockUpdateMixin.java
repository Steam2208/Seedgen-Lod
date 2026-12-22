package dev.seedgenlod.mixin;

import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Watches client-side block mutations so dynamically built Railways Untold
 * tracks, bridges, stations, and embankments re-ingest into LOD0 after settling.
 * Self-disables immediately when railway mods are not loaded.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelBlockUpdateMixin {
    @Inject(method = "setBlocksDirty", at = @At("HEAD"))
    private void seedgenlod$onSetBlocksDirty(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        if (oldState != newState) {
            if (CompatFlags.hasAnyRailwayMod()) {
                DirtyChunkRefreshQueue.markBlockChanged(pos.getX(), pos.getZ());
            } else {
                DirtyChunkRefreshQueue.markVanillaBlockChanged(pos.getX(), pos.getZ());
            }
        }
    }
}

