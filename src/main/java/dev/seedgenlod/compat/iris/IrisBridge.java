package dev.seedgenlod.compat.iris;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.seedgenlod.compat.common.ReflectLookup;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Core {@link MethodHandle} reflection bridge to Iris API, config, active pipeline,
 * render targets, and block material mappings.
 */
final class IrisBridge {
    private static final Object API_LOCK = new Object();
    private static volatile boolean apiLookupAttempted = false;
    private static volatile Object apiInstance = null;
    private static volatile MethodHandle isShaderPackInUseHandle = null;
    private static volatile MethodHandle isRenderingShadowPassHandle = null;

    private static final Object SHADER_CFG_LOCK = new Object();
    private static volatile boolean shaderCfgLookupAttempted = false;
    private static volatile MethodHandle irisGetConfigHandle = null;
    private static volatile MethodHandle irisAreShadersEnabledHandle = null;
    private static volatile MethodHandle irisGetShaderPackNameHandle = null;
    private static volatile MethodHandle irisIsPackInUseQuickHandle = null;
    private static volatile MethodHandle irisReloadHandle = null;

    private static final Object PIPELINE_LOCK = new Object();
    private static volatile boolean pipelineLookupAttempted = false;
    private static volatile MethodHandle getPipelineManagerHandle = null;
    private static volatile MethodHandle getPipelineNullableHandle = null;
    private static volatile Class<?> irisPipelineClass = null;
    private static volatile MethodHandle getShaderMapHandle = null;
    private static volatile MethodHandle getSunPathRotationHandle = null;
    private static volatile MethodHandle getShaderHandle = null;
    private static volatile Object keyTerrainCutout = null;
    private static volatile Object keyTerrainTranslucent = null;
    private static volatile Object keyShadowTerrainCutout = null;
    private static volatile MethodHandle renderTargetsGetter = null;
    private static volatile MethodHandle getDepthTextureHandle = null;
    private static volatile MethodHandle getNoTranslucentsDepthHandle = null;
    private static volatile MethodHandle getNoHandDepthHandle = null;
    private static volatile MethodHandle getDepthTextureIdHandle = null;
    private static volatile VertexFormat irisTerrainVertexFormat = null;
    private static volatile Object worldRenderingSettingsInstance = null;
    private static volatile MethodHandle getBlockStateIdsHandle = null;

    private IrisBridge() {
    }

    static boolean isShaderPackInUse() {
        ensureApiInit();
        Object instance = apiInstance;
        MethodHandle handle = isShaderPackInUseHandle;
        if (instance == null || handle == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(handle.invoke(instance));
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean areShadersConfiguredAndPresent() {
        if (isShaderPackInUse()) {
            return true;
        }
        ensureShaderConfigBridge();
        if (irisIsPackInUseQuickHandle != null) {
            try {
                if (Boolean.TRUE.equals(irisIsPackInUseQuickHandle.invoke())) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (irisGetConfigHandle != null && irisAreShadersEnabledHandle != null) {
            try {
                Object cfg = irisGetConfigHandle.invoke();
                if (cfg != null && Boolean.TRUE.equals(irisAreShadersEnabledHandle.invoke(cfg))) {
                    if (irisGetShaderPackNameHandle != null) {
                        Object optName = irisGetShaderPackNameHandle.invoke(cfg);
                        if (optName instanceof Optional<?> nameOpt && nameOpt.isPresent()) {
                            return !String.valueOf(nameOpt.get()).isBlank();
                        }
                        return false;
                    }
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    static boolean reloadShadersIfActive() {
        if (!areShadersConfiguredAndPresent()) {
            return false;
        }
        ensureShaderConfigBridge();
        MethodHandle handle = irisReloadHandle;
        if (handle == null) {
            return false;
        }
        try {
            handle.invoke();
            return true;
        } catch (Throwable t) {
            dev.seedgenlod.SeedgenLodMod.LOGGER.warn("Failed reloading Iris shaders after Seedgen LOD setting change", t);
            return false;
        }
    }

    static boolean isRenderingShadowPass() {
        ensureApiInit();
        Object instance = apiInstance;
        MethodHandle handle = isRenderingShadowPassHandle;
        if (instance == null || handle == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(handle.invoke(instance));
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Nullable
    static Object getActiveIrisPipeline() {
        ensurePipelineBridge();
        if (getPipelineManagerHandle == null || getPipelineNullableHandle == null || irisPipelineClass == null) {
            return null;
        }
        try {
            Object mgr = getPipelineManagerHandle.invoke();
            if (mgr == null) {
                return null;
            }
            Object pipeline = getPipelineNullableHandle.invoke(mgr);
            return irisPipelineClass.isInstance(pipeline) ? pipeline : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    static VertexFormat getTerrainVertexFormat() {
        ensurePipelineBridge();
        return irisTerrainVertexFormat;
    }

    @Nullable
    static Object getKeyTerrainCutout() {
        ensurePipelineBridge();
        return keyTerrainCutout;
    }

    @Nullable
    static Object getKeyTerrainTranslucent() {
        ensurePipelineBridge();
        return keyTerrainTranslucent;
    }

    @Nullable
    static Object getKeyShadowTerrainCutout() {
        ensurePipelineBridge();
        return keyShadowTerrainCutout;
    }

    @Nullable
    static ShaderInstance getPipelineShader(@Nullable Object shaderKey) {
        if (shaderKey == null) {
            return null;
        }
        Object pipeline = getActiveIrisPipeline();
        if (pipeline == null || getShaderMapHandle == null || getShaderHandle == null) {
            return null;
        }
        try {
            Object shaderMap = getShaderMapHandle.invoke(pipeline);
            if (shaderMap == null) {
                return null;
            }
            Object shader = getShaderHandle.invoke(shaderMap, shaderKey);
            return shader instanceof ShaderInstance si ? si : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static float getSunPathRotation() {
        Object pipeline = getActiveIrisPipeline();
        MethodHandle handle = getSunPathRotationHandle;
        if (pipeline == null || handle == null) {
            return 0.0f;
        }
        try {
            Object res = handle.invoke(pipeline);
            return res instanceof Float f ? f : 0.0f;
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    static int getBlockEntityId(Supplier<Block> blockSupplier) {
        ensurePipelineBridge();
        Object settings = worldRenderingSettingsInstance;
        MethodHandle handle = getBlockStateIdsHandle;
        if (settings == null || handle == null) {
            return -1;
        }
        try {
            Object rawMap = handle.invoke(settings);
            if (rawMap instanceof Object2IntMap<?> map) {
                @SuppressWarnings("unchecked")
                Object2IntMap<BlockState> stateIds = (Object2IntMap<BlockState>) map;
                return stateIds.getOrDefault(blockSupplier.get().defaultBlockState(), -1);
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    static int getDepthTextureId() {
        Object renderTargets = getRenderTargets();
        if (renderTargets == null || getDepthTextureHandle == null) {
            return 0;
        }
        try {
            Object res = getDepthTextureHandle.invoke(renderTargets);
            return res instanceof Integer i ? i : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    static int getNoTranslucentsDepthTextureId() {
        return getDepthObjectTextureId(getNoTranslucentsDepthHandle);
    }

    static int getNoHandDepthTextureId() {
        return getDepthObjectTextureId(getNoHandDepthHandle);
    }

    private static int getDepthObjectTextureId(@Nullable MethodHandle depthTexGetter) {
        Object renderTargets = getRenderTargets();
        if (renderTargets == null || depthTexGetter == null || getDepthTextureIdHandle == null) {
            return 0;
        }
        try {
            Object depthTex = depthTexGetter.invoke(renderTargets);
            if (depthTex == null) {
                return 0;
            }
            Object id = getDepthTextureIdHandle.invoke(depthTex);
            return id instanceof Integer i ? i : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    @Nullable
    private static Object getRenderTargets() {
        Object pipeline = getActiveIrisPipeline();
        if (pipeline == null || renderTargetsGetter == null) {
            return null;
        }
        try {
            return renderTargetsGetter.invoke(pipeline);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureApiInit() {
        if (apiLookupAttempted) {
            return;
        }
        synchronized (API_LOCK) {
            if (apiLookupAttempted) {
                return;
            }
            try {
                Class<?> irisApiClass = ReflectLookup.findClass("net.irisshaders.iris.api.v0.IrisApi");
                if (irisApiClass == null) {
                    return;
                }
                MethodHandle getInstance = ReflectLookup.findStatic(irisApiClass, "getInstance");
                MethodHandle inUse = ReflectLookup.findVirtual(irisApiClass, "isShaderPackInUse");
                MethodHandle shadow = ReflectLookup.findVirtual(irisApiClass, "isRenderingShadowPass");
                if (getInstance == null || inUse == null || shadow == null) {
                    return;
                }
                try {
                    apiInstance = getInstance.invoke();
                    isShaderPackInUseHandle = inUse;
                    isRenderingShadowPassHandle = shadow;
                } catch (Throwable ignored) {
                    apiInstance = null;
                    isShaderPackInUseHandle = null;
                    isRenderingShadowPassHandle = null;
                }
            } finally {
                apiLookupAttempted = true;
            }
        }
    }

    private static void ensureShaderConfigBridge() {
        if (shaderCfgLookupAttempted) {
            return;
        }
        synchronized (SHADER_CFG_LOCK) {
            if (shaderCfgLookupAttempted) {
                return;
            }
            try {
                Class<?> irisClass = ReflectLookup.findClass("net.irisshaders.iris.Iris");
                Class<?> cfgClass = ReflectLookup.findClass("net.irisshaders.iris.config.IrisConfig");
                if (irisClass == null || cfgClass == null) {
                    return;
                }
                irisGetConfigHandle = ReflectLookup.findStatic(irisClass, "getIrisConfig");
                irisIsPackInUseQuickHandle = ReflectLookup.findStatic(irisClass, "isPackInUseQuick");
                irisReloadHandle = ReflectLookup.findStatic(irisClass, "reload");
                irisAreShadersEnabledHandle = ReflectLookup.findVirtual(cfgClass, "areShadersEnabled");
                irisGetShaderPackNameHandle = ReflectLookup.findVirtual(cfgClass, "getShaderPackName");
            } finally {
                shaderCfgLookupAttempted = true;
            }
        }
    }

    private static void ensurePipelineBridge() {
        if (pipelineLookupAttempted) {
            return;
        }
        synchronized (PIPELINE_LOCK) {
            if (pipelineLookupAttempted) {
                return;
            }
            try {
                Class<?> irisClass = ReflectLookup.findClass("net.irisshaders.iris.Iris");
                Class<?> mgrClass = ReflectLookup.findClass("net.irisshaders.iris.pipeline.PipelineManager");
                Class<?> pipeClass = ReflectLookup.findClass("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
                Class<?> shaderMapClass = ReflectLookup.findClass("net.irisshaders.iris.pipeline.programs.ShaderMap");
                Class<?> shaderKeyClass = ReflectLookup.findClass("net.irisshaders.iris.pipeline.programs.ShaderKey");
                Class<?> rtClass = ReflectLookup.findClass("net.irisshaders.iris.targets.RenderTargets");
                Class<?> depthTexClass = ReflectLookup.findClass("net.irisshaders.iris.targets.DepthTexture");
                Class<?> formatsClass = ReflectLookup.findClass("net.irisshaders.iris.vertices.IrisVertexFormats");
                Class<?> wrsClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings");
                if (irisClass == null || mgrClass == null || pipeClass == null || shaderMapClass == null
                        || shaderKeyClass == null || rtClass == null || depthTexClass == null
                        || formatsClass == null || wrsClass == null) {
                    irisTerrainVertexFormat = null;
                    return;
                }

                MethodHandle getMgr = ReflectLookup.findStatic(irisClass, "getPipelineManager");
                MethodHandle getPipe = ReflectLookup.findVirtual(mgrClass, "getPipelineNullable");
                MethodHandle getMap = ReflectLookup.findVirtual(pipeClass, "getShaderMap");
                MethodHandle getSunRot = ReflectLookup.findVirtual(pipeClass, "getSunPathRotation");
                MethodHandle getShader = ReflectLookup.findVirtual(shaderMapClass, "getShader", shaderKeyClass);
                Object cutout = ReflectLookup.readEnum(shaderKeyClass, "TERRAIN_CUTOUT");
                Object translucent = ReflectLookup.readEnum(shaderKeyClass, "TERRAIN_TRANSLUCENT");
                Object shadowCutout = ReflectLookup.readEnum(shaderKeyClass, "SHADOW_TERRAIN_CUTOUT");
                MethodHandle rtGetter = ReflectLookup.findFieldGetter(pipeClass, "renderTargets");
                MethodHandle getDepthTex = ReflectLookup.findVirtual(rtClass, "getDepthTexture");
                MethodHandle getNoTransDepth = ReflectLookup.findVirtual(rtClass, "getDepthTextureNoTranslucents");
                MethodHandle getNoHandDepth = ReflectLookup.findVirtual(rtClass, "getDepthTextureNoHand");
                MethodHandle getGlId = ReflectLookup.findVirtual(depthTexClass, "getTextureId");
                Object terrainFmtObj = ReflectLookup.readStaticField(formatsClass, "TERRAIN");
                Object wrsInst = ReflectLookup.readStaticField(wrsClass, "INSTANCE");
                MethodHandle getBlockIds = ReflectLookup.findVirtual(wrsClass, "getBlockStateIds");

                if (!(terrainFmtObj instanceof VertexFormat terrainFmt) || getMgr == null || getPipe == null || getMap == null
                        || getShader == null || cutout == null || translucent == null || rtGetter == null
                        || getDepthTex == null || getNoTransDepth == null || getGlId == null || wrsInst == null
                        || getBlockIds == null) {
                    irisTerrainVertexFormat = null;
                    return;
                }

                getPipelineManagerHandle = getMgr;
                getPipelineNullableHandle = getPipe;
                irisPipelineClass = pipeClass;
                getShaderMapHandle = getMap;
                getSunPathRotationHandle = getSunRot;
                getShaderHandle = getShader;
                keyTerrainCutout = cutout;
                keyTerrainTranslucent = translucent;
                keyShadowTerrainCutout = shadowCutout;
                renderTargetsGetter = rtGetter;
                getDepthTextureHandle = getDepthTex;
                getNoTranslucentsDepthHandle = getNoTransDepth;
                getNoHandDepthHandle = getNoHandDepth;
                getDepthTextureIdHandle = getGlId;
                irisTerrainVertexFormat = terrainFmt;
                worldRenderingSettingsInstance = wrsInst;
                getBlockStateIdsHandle = getBlockIds;
            } finally {
                pipelineLookupAttempted = true;
            }
        }
    }
}

