package dev.seedgenlod.compat.iris;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.level.block.Blocks;

import javax.annotation.Nullable;

/**
 * Exposes Iris active G-buffer shaders, vertex formats, depth texture bindings,
 * sun-path metadata, and shaderpack block-entity material IDs.
 */
final class IrisTextureAccess {
    private IrisTextureAccess() {
    }

    static boolean isUniversalGbufferSupported() {
        if (!IrisBridge.isShaderPackInUse()) {
            return false;
        }
        VertexFormat format = IrisBridge.getTerrainVertexFormat();
        if (format == null || format.getVertexSize() != IrisCompat.EXPECTED_TERRAIN_VERTEX_STRIDE) {
            return false;
        }
        return IrisBridge.getActiveIrisPipeline() != null && getTerrainCutoutShader() != null;
    }

    @Nullable
    static ShaderInstance getTerrainCutoutShader() {
        return IrisBridge.getPipelineShader(IrisBridge.getKeyTerrainCutout());
    }

    @Nullable
    static ShaderInstance getShadowTerrainCutoutShader() {
        return IrisBridge.getPipelineShader(IrisBridge.getKeyShadowTerrainCutout());
    }

    @Nullable
    static ShaderInstance getTerrainTranslucentShader() {
        ShaderInstance water = IrisBridge.getPipelineShader(IrisBridge.getKeyTerrainTranslucent());
        return water != null ? water : getTerrainCutoutShader();
    }

    @Nullable
    static VertexFormat getTerrainVertexFormat() {
        return IrisBridge.getTerrainVertexFormat();
    }

    static float getSunPathRotation() {
        return IrisBridge.getSunPathRotation();
    }

    static int getWaterBlockEntityId() {
        return IrisBridge.getBlockEntityId(() -> Blocks.WATER);
    }

    static int getLavaBlockEntityId() {
        return IrisBridge.getBlockEntityId(() -> Blocks.LAVA);
    }

    static int getEmissiveBlockEntityId() {
        return IrisBridge.getBlockEntityId(() -> Blocks.GLOWSTONE);
    }

    static int getFoliageBlockEntityId() {
        return IrisBridge.getBlockEntityId(() -> Blocks.SHORT_GRASS);
    }

    static int getIrisDepthTextureId() {
        return IrisBridge.getDepthTextureId();
    }

    static int getIrisNoTranslucentsDepthTextureId() {
        return IrisBridge.getNoTranslucentsDepthTextureId();
    }

    static int getIrisNoHandDepthTextureId() {
        return IrisBridge.getNoHandDepthTextureId();
    }
}

