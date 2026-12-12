package dev.seedgenlod.compat.iris;

import com.mojang.blaze3d.vertex.VertexFormat;
import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Optional;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Optional zero-dependency bridge to Iris shader pack state and active G-buffer shaders.
 * Falls back cleanly whenever Iris is absent, no shader pack is active, or a pack fails to expose terrain shaders.
 */
public final class IrisCompat {
    public static final int EXPECTED_TERRAIN_VERTEX_STRIDE = 52;

    private static volatile boolean lookupAttempted = false;
    private static volatile Object apiInstance = null;
    private static volatile Method isShaderPackInUseMethod = null;
    private static volatile Method isRenderingShadowPassMethod = null;

    private static volatile boolean pipelineLookupAttempted = false;
    private static volatile Method getPipelineManagerMethod = null;
    private static volatile Method getPipelineNullableMethod = null;
    private static volatile Class<?> irisPipelineClass = null;
    private static volatile Method getShaderMapMethod = null;
    private static volatile Method getSunPathRotationMethod = null;
    private static volatile Method getShaderMethod = null;
    private static volatile Object keyTerrainCutout = null;
    private static volatile Object keyTerrainTranslucent = null;
    private static volatile Field renderTargetsField = null;
    private static volatile Method getDepthTextureMethod = null;
    private static volatile Method getNoTranslucentsDepthMethod = null;
    private static volatile Method getNoHandDepthMethod = null;
    private static volatile Method getDepthTextureIdMethod = null;
    private static volatile VertexFormat irisTerrainVertexFormat = null;
    private static volatile Object worldRenderingSettingsInstance = null;
    private static volatile Method getBlockStateIdsMethod = null;

    private static volatile boolean sodiumShadowBridgeAttempted = false;
    private static volatile boolean sodiumShadowWarned = false;
    private static volatile Object uniformFreqPerFrame = null;
    private static volatile Method dynUniform1iMethod = null;
    private static volatile Method dynUniform1fDoubleMethod = null;
    private static volatile Method dynUniform2fMethod = null;
    private static volatile Method dynUniform3fMethod = null;
    private static volatile Method samplerAddDynamicMethod = null;

    private static volatile boolean taaLookupAttempted = false;
    private static volatile Method getCurrentPackMethod = null;
    private static volatile Method getShaderPackOptionsMethod = null;
    private static volatile Method getOptionSetMethod = null;
    private static volatile Method getOptionValuesMethod = null;
    private static volatile Method getBooleanOptionsMethod = null;
    private static volatile Method getStringOptionsMethod = null;
    private static volatile Method getBooleanValueOrDefaultMethod = null;
    private static volatile Method getStringValueOrDefaultMethod = null;
    private static volatile Object cachedTaaPipeline = null;
    private static volatile float cachedTaaScale = 1.0f;
    private static volatile WeakReference<Object> lastCompositePipelineRef = new WeakReference<>(null);
    private static volatile boolean shaderCfgLookupAttempted = false;
    private static volatile Method irisGetConfigMethod = null;
    private static volatile Method irisAreShadersEnabledMethod = null;
    private static volatile Method irisGetShaderPackNameMethod = null;
    private static volatile Method irisIsPackInUseQuickMethod = null;

    private IrisCompat() {
    }

    public static boolean isShaderPackInUse() {
        ensureInit();
        Object instance = apiInstance;
        Method method = isShaderPackInUseMethod;
        if (instance == null || method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(instance));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Works even during Iris {@code StandardMacros} / {@code DHCompat} construction before
     * {@code PipelineManager.getPipelineNullable()} is published.
     */
    public static boolean areShadersConfiguredAndPresent() {
        if (isShaderPackInUse()) {
            return true;
        }
        ensureShaderConfigBridge();
        if (irisIsPackInUseQuickMethod != null) {
            try {
                if (Boolean.TRUE.equals(irisIsPackInUseQuickMethod.invoke(null))) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (irisGetConfigMethod != null && irisAreShadersEnabledMethod != null) {
            try {
                Object cfg = irisGetConfigMethod.invoke(null);
                if (cfg != null && Boolean.TRUE.equals(irisAreShadersEnabledMethod.invoke(cfg))) {
                    if (irisGetShaderPackNameMethod != null) {
                        Object optName = irisGetShaderPackNameMethod.invoke(cfg);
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

    private static void ensureShaderConfigBridge() {
        if (shaderCfgLookupAttempted) {
            return;
        }
        shaderCfgLookupAttempted = true;
        try {
            Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
            irisGetConfigMethod = irisClass.getMethod("getIrisConfig");
            irisIsPackInUseQuickMethod = irisClass.getMethod("isPackInUseQuick");
            Class<?> cfgClass = Class.forName("net.irisshaders.iris.config.IrisConfig");
            irisAreShadersEnabledMethod = cfgClass.getMethod("areShadersEnabled");
            irisGetShaderPackNameMethod = cfgClass.getMethod("getShaderPackName");
        } catch (Throwable ignored) {
        }
    }

    public static boolean isRenderingShadowPass() {
        ensureInit();
        Object instance = apiInstance;
        Method method = isRenderingShadowPassMethod;
        if (instance == null || method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(instance));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isUniversalGbufferSupported() {
        if (!isShaderPackInUse()) {
            return false;
        }
        ensurePipelineBridge();
        if (irisTerrainVertexFormat == null || irisTerrainVertexFormat.getVertexSize() != EXPECTED_TERRAIN_VERTEX_STRIDE) {
            return false;
        }
        return getActiveIrisPipeline() != null && getTerrainCutoutShader() != null;
    }

    @Nullable
    public static ShaderInstance getTerrainCutoutShader() {
        return getPipelineShader(keyTerrainCutout);
    }

    @Nullable
    public static ShaderInstance getTerrainTranslucentShader() {
        ShaderInstance water = getPipelineShader(keyTerrainTranslucent);
        return water != null ? water : getTerrainCutoutShader();
    }

    @Nullable
    public static VertexFormat getTerrainVertexFormat() {
        ensurePipelineBridge();
        return irisTerrainVertexFormat;
    }

    public static float getSunPathRotation() {
        Object pipeline = getActiveIrisPipeline();
        Method method = getSunPathRotationMethod;
        if (pipeline == null || method == null) {
            return 0.0f;
        }
        try {
            Object res = method.invoke(pipeline);
            return res instanceof Float f ? f : 0.0f;
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    public static int getWaterBlockEntityId() {
        return getBlockEntityId(() -> Blocks.WATER);
    }

    public static int getLavaBlockEntityId() {
        return getBlockEntityId(() -> Blocks.LAVA);
    }

    public static int getEmissiveBlockEntityId() {
        return getBlockEntityId(() -> Blocks.GLOWSTONE);
    }

    private static int getBlockEntityId(Supplier<net.minecraft.world.level.block.Block> blockSupplier) {
        ensurePipelineBridge();
        Object settings = worldRenderingSettingsInstance;
        Method method = getBlockStateIdsMethod;
        if (settings == null || method == null) {
            return -1;
        }
        try {
            Object rawMap = method.invoke(settings);
            if (rawMap instanceof Object2IntMap<?> map) {
                @SuppressWarnings("unchecked")
                Object2IntMap<BlockState> stateIds = (Object2IntMap<BlockState>) map;
                return stateIds.getOrDefault(blockSupplier.get().defaultBlockState(), -1);
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    public static int getIrisDepthTextureId() {
        Object renderTargets = getRenderTargets();
        if (renderTargets == null || getDepthTextureMethod == null) {
            return 0;
        }
        try {
            Object res = getDepthTextureMethod.invoke(renderTargets);
            return res instanceof Integer i ? i : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int getIrisNoTranslucentsDepthTextureId() {
        Object renderTargets = getRenderTargets();
        if (renderTargets == null || getNoTranslucentsDepthMethod == null || getDepthTextureIdMethod == null) {
            return 0;
        }
        try {
            Object depthTex = getNoTranslucentsDepthMethod.invoke(renderTargets);
            if (depthTex == null) {
                return 0;
            }
            Object id = getDepthTextureIdMethod.invoke(depthTex);
            return id instanceof Integer i ? i : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int getIrisNoHandDepthTextureId() {
        Object renderTargets = getRenderTargets();
        if (renderTargets == null || getNoHandDepthMethod == null || getDepthTextureIdMethod == null) {
            return 0;
        }
        try {
            Object depthTex = getNoHandDepthMethod.invoke(renderTargets);
            if (depthTex == null) {
                return 0;
            }
            Object id = getDepthTextureIdMethod.invoke(depthTex);
            return id instanceof Integer i ? i : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    @Nullable
    private static ShaderInstance getPipelineShader(@Nullable Object shaderKey) {
        if (shaderKey == null) {
            return null;
        }
        Object pipeline = getActiveIrisPipeline();
        if (pipeline == null || getShaderMapMethod == null || getShaderMethod == null) {
            return null;
        }
        try {
            Object shaderMap = getShaderMapMethod.invoke(pipeline);
            if (shaderMap == null) {
                return null;
            }
            Object shader = getShaderMethod.invoke(shaderMap, shaderKey);
            return shader instanceof ShaderInstance si ? si : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Object getRenderTargets() {
        Object pipeline = getActiveIrisPipeline();
        if (pipeline == null || renderTargetsField == null) {
            return null;
        }
        try {
            return renderTargetsField.get(pipeline);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Object getActiveIrisPipeline() {
        ensurePipelineBridge();
        if (getPipelineManagerMethod == null || getPipelineNullableMethod == null || irisPipelineClass == null) {
            return null;
        }
        try {
            Object mgr = getPipelineManagerMethod.invoke(null);
            if (mgr == null) {
                return null;
            }
            Object pipeline = getPipelineNullableMethod.invoke(mgr);
            return irisPipelineClass.isInstance(pipeline) ? pipeline : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureInit() {
        if (lookupAttempted) {
            return;
        }
        lookupAttempted = true;
        try {
            Class<?> irisApiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            Method getInstance = irisApiClass.getMethod("getInstance");
            Object instance = getInstance.invoke(null);
            Method inUse = irisApiClass.getMethod("isShaderPackInUse");
            Method shadow = irisApiClass.getMethod("isRenderingShadowPass");
            apiInstance = instance;
            isShaderPackInUseMethod = inUse;
            isRenderingShadowPassMethod = shadow;
        } catch (Throwable ignored) {
            apiInstance = null;
            isShaderPackInUseMethod = null;
            isRenderingShadowPassMethod = null;
        }
    }

    public static float getActiveTaaRenderScale() {
        if (!isShaderPackInUse()) {
            return 1.0f;
        }
        Object pipeline = getActiveIrisPipeline();
        if (pipeline != null && pipeline == cachedTaaPipeline) {
            return cachedTaaScale;
        }
        float scale = queryActiveTaaRenderScale();
        if (pipeline != null) {
            cachedTaaPipeline = pipeline;
            cachedTaaScale = scale;
        }
        return scale;
    }

    private static float queryActiveTaaRenderScale() {
        ensureTaaOptionBridge();
        if (getCurrentPackMethod == null || getShaderPackOptionsMethod == null
                || getOptionSetMethod == null || getOptionValuesMethod == null
                || getBooleanOptionsMethod == null || getStringOptionsMethod == null
                || getBooleanValueOrDefaultMethod == null || getStringValueOrDefaultMethod == null) {
            return 1.0f;
        }
        try {
            Object optPack = getCurrentPackMethod.invoke(null);
            if (!(optPack instanceof Optional<?> opt) || opt.isEmpty()) {
                return 1.0f;
            }
            Object spOpts = getShaderPackOptionsMethod.invoke(opt.get());
            if (spOpts == null) {
                return 1.0f;
            }
            Object optSet = getOptionSetMethod.invoke(spOpts);
            Object optVals = getOptionValuesMethod.invoke(spOpts);
            if (optSet == null || optVals == null) {
                return 1.0f;
            }
            @SuppressWarnings("unchecked")
            Map<String, ?> boolOpts = (Map<String, ?>) getBooleanOptionsMethod.invoke(optSet);
            @SuppressWarnings("unchecked")
            Map<String, ?> strOpts = (Map<String, ?>) getStringOptionsMethod.invoke(optSet);
            if (boolOpts == null || strOpts == null) {
                return 1.0f;
            }
            if (!boolOpts.containsKey("TAA") || !boolOpts.containsKey("TAAU")) {
                return 1.0f;
            }
            boolean taa = Boolean.TRUE.equals(getBooleanValueOrDefaultMethod.invoke(optVals, "TAA"));
            boolean taau = Boolean.TRUE.equals(getBooleanValueOrDefaultMethod.invoke(optVals, "TAAU"));
            if (!taa || !taau || !strOpts.containsKey("TAAU_RENDER_SCALE")) {
                return 1.0f;
            }
            Object raw = getStringValueOrDefaultMethod.invoke(optVals, "TAAU_RENDER_SCALE");
            if (raw instanceof String s) {
                float parsed = Float.parseFloat(s.trim());
                if (Float.isFinite(parsed) && parsed > 0.20f && parsed <= 1.0f) {
                    return parsed;
                }
            }
        } catch (Throwable ignored) {
        }
        return 1.0f;
    }

    public static void registerSeedgenShadowUniforms(@Nullable Object uniformHolder) {
        if (uniformHolder == null) {
            return;
        }
        ensureSodiumShadowBridge();
        if (uniformFreqPerFrame == null || dynUniform1iMethod == null || dynUniform1fDoubleMethod == null
                || dynUniform2fMethod == null || dynUniform3fMethod == null) {
            return;
        }
        try {
            // Register via UniformHolder(..., PER_FRAME, ...) rather than DynamicUniformHolder(..., null)
            // because ProgramUniforms$Builder.addDynamicUniform rejects a null ValueUpdateNotifier.
            dynUniform1iMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenShadowEnabled",
                    (IntSupplier) IrisSodiumShadowPatcher::getShadowEnabledInt);
            dynUniform1iMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenSubtleVertexTint",
                    (IntSupplier) IrisSodiumShadowPatcher::getSubtleVertexTintInt);
            dynUniform3fMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenCamPos",
                    (Supplier<?>) IrisSodiumShadowPatcher::getCamPos);
            dynUniform2fMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenNearOrigin",
                    (Supplier<?>) IrisSodiumShadowPatcher::getNearOrigin);
            dynUniform2fMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenFarOrigin",
                    (Supplier<?>) IrisSodiumShadowPatcher::getFarOrigin);
            dynUniform1fDoubleMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenNearSpan",
                    (DoubleSupplier) IrisSodiumShadowPatcher::getNearSpan);
            dynUniform1fDoubleMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenFarSpan",
                    (DoubleSupplier) IrisSodiumShadowPatcher::getFarSpan);
            dynUniform1fDoubleMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenTaaScale",
                    (DoubleSupplier) IrisSodiumShadowPatcher::getTaaRenderScale);
            dynUniform1fDoubleMethod.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenCaveFactor",
                    (DoubleSupplier) IrisSodiumShadowPatcher::getCaveFactor);
        } catch (Throwable t) {
            if (!sodiumShadowWarned) {
                sodiumShadowWarned = true;
                SeedgenLodMod.LOGGER.warn("Failed registering Iris sun shadow uniforms", t);
            }
        }
    }

    public static void onCompositeSamplerSetup(
            @Nullable Object samplerHolder,
            boolean isShadowPass,
            @Nullable Object pipeline
    ) {
        if (pipeline != null && lastCompositePipelineRef.get() != pipeline) {
            lastCompositePipelineRef = new WeakReference<>(pipeline);
            IrisSodiumShadowPatcher.resetPipelineHooks();
        }
        if (!isShadowPass) {
            registerSeedgenShadowSamplers(samplerHolder);
        }
    }

    public static void registerSeedgenShadowSamplers(@Nullable Object samplerHolder) {
        if (samplerHolder == null) {
            return;
        }
        ensureSodiumShadowBridge();
        if (samplerAddDynamicMethod == null) {
            return;
        }
        try {
            samplerAddDynamicMethod.invoke(samplerHolder,
                    (IntSupplier) IrisSodiumShadowPatcher::getVisNearTexId, new String[]{"u_SeedgenShadowNear"});
            samplerAddDynamicMethod.invoke(samplerHolder,
                    (IntSupplier) IrisSodiumShadowPatcher::getVisFarTexId, new String[]{"u_SeedgenShadowFar"});
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void ensureSodiumShadowBridge() {
        if (sodiumShadowBridgeAttempted) {
            return;
        }
        sodiumShadowBridgeAttempted = true;
        try {
            Class<?> uniformHolderClass = Class.forName("net.irisshaders.iris.gl.uniform.UniformHolder");
            Class<Enum> freqClass = (Class<Enum>) Class.forName("net.irisshaders.iris.gl.uniform.UniformUpdateFrequency");
            uniformFreqPerFrame = Enum.valueOf(freqClass, "PER_FRAME");
            dynUniform1iMethod = uniformHolderClass.getMethod("uniform1i", freqClass, String.class, IntSupplier.class);
            dynUniform1fDoubleMethod = uniformHolderClass.getMethod("uniform1f", freqClass, String.class, DoubleSupplier.class);
            dynUniform2fMethod = uniformHolderClass.getMethod("uniform2f", freqClass, String.class, Supplier.class);
            dynUniform3fMethod = uniformHolderClass.getMethod("uniform3f", freqClass, String.class, Supplier.class);

            Class<?> samplerHolderClass = Class.forName("net.irisshaders.iris.gl.sampler.SamplerHolder");
            samplerAddDynamicMethod = samplerHolderClass.getMethod("addDynamicSampler", IntSupplier.class, String[].class);
        } catch (Throwable t) {
            uniformFreqPerFrame = null;
            dynUniform1iMethod = null;
            dynUniform1fDoubleMethod = null;
            dynUniform2fMethod = null;
            dynUniform3fMethod = null;
            samplerAddDynamicMethod = null;
            if (!sodiumShadowWarned) {
                sodiumShadowWarned = true;
                SeedgenLodMod.LOGGER.warn("Failed resolving Iris uniform/sampler bridge for sun shadows", t);
            }
        }
    }

    private static void ensureTaaOptionBridge() {
        if (taaLookupAttempted) {
            return;
        }
        taaLookupAttempted = true;
        try {
            Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
            getCurrentPackMethod = irisClass.getMethod("getCurrentPack");
            Class<?> spClass = Class.forName("net.irisshaders.iris.shaderpack.ShaderPack");
            getShaderPackOptionsMethod = spClass.getMethod("getShaderPackOptions");
            Class<?> spoClass = Class.forName("net.irisshaders.iris.shaderpack.option.ShaderPackOptions");
            getOptionSetMethod = spoClass.getMethod("getOptionSet");
            getOptionValuesMethod = spoClass.getMethod("getOptionValues");
            Class<?> osClass = Class.forName("net.irisshaders.iris.shaderpack.option.OptionSet");
            getBooleanOptionsMethod = osClass.getMethod("getBooleanOptions");
            getStringOptionsMethod = osClass.getMethod("getStringOptions");
            Class<?> ovClass = Class.forName("net.irisshaders.iris.shaderpack.option.values.OptionValues");
            getBooleanValueOrDefaultMethod = ovClass.getMethod("getBooleanValueOrDefault", String.class);
            getStringValueOrDefaultMethod = ovClass.getMethod("getStringValueOrDefault", String.class);
        } catch (Throwable ignored) {
            getCurrentPackMethod = null;
        }
    }

    private static void ensurePipelineBridge() {
        if (pipelineLookupAttempted) {
            return;
        }
        pipelineLookupAttempted = true;
        try {
            Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
            Method getMgr = irisClass.getMethod("getPipelineManager");
            Class<?> mgrClass = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
            Method getPipe = mgrClass.getMethod("getPipelineNullable");
            Class<?> pipeClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            Method getMap = pipeClass.getMethod("getShaderMap");
            Method getSunRot = null;
            try {
                getSunRot = pipeClass.getMethod("getSunPathRotation");
            } catch (Throwable ignored) {
            }

            Class<?> shaderMapClass = Class.forName("net.irisshaders.iris.pipeline.programs.ShaderMap");
            Class<?> shaderKeyClass = Class.forName("net.irisshaders.iris.pipeline.programs.ShaderKey");
            Method getShader = shaderMapClass.getMethod("getShader", shaderKeyClass);
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object cutout = Enum.valueOf((Class<Enum>) shaderKeyClass, "TERRAIN_CUTOUT");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object translucent = Enum.valueOf((Class<Enum>) shaderKeyClass, "TERRAIN_TRANSLUCENT");

            Field rtField = pipeClass.getDeclaredField("renderTargets");
            rtField.setAccessible(true);
            Class<?> rtClass = Class.forName("net.irisshaders.iris.targets.RenderTargets");
            Method getDepthTex = rtClass.getMethod("getDepthTexture");
            Method getNoTransDepth = rtClass.getMethod("getDepthTextureNoTranslucents");
            Method getNoHandDepth = null;
            try {
                getNoHandDepth = rtClass.getMethod("getDepthTextureNoHand");
            } catch (Throwable ignored) {
            }
            Class<?> depthTexClass = Class.forName("net.irisshaders.iris.targets.DepthTexture");
            Method getGlId = depthTexClass.getMethod("getTextureId");

            Class<?> formatsClass = Class.forName("net.irisshaders.iris.vertices.IrisVertexFormats");
            VertexFormat terrainFmt = (VertexFormat) formatsClass.getField("TERRAIN").get(null);

            Class<?> wrsClass = Class.forName("net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings");
            Object wrsInst = wrsClass.getField("INSTANCE").get(null);
            Method getBlockIds = wrsClass.getMethod("getBlockStateIds");

            getPipelineManagerMethod = getMgr;
            getPipelineNullableMethod = getPipe;
            irisPipelineClass = pipeClass;
            getShaderMapMethod = getMap;
            getSunPathRotationMethod = getSunRot;
            getShaderMethod = getShader;
            keyTerrainCutout = cutout;
            keyTerrainTranslucent = translucent;
            renderTargetsField = rtField;
            getDepthTextureMethod = getDepthTex;
            getNoTranslucentsDepthMethod = getNoTransDepth;
            getNoHandDepthMethod = getNoHandDepth;
            getDepthTextureIdMethod = getGlId;
            irisTerrainVertexFormat = terrainFmt;
            worldRenderingSettingsInstance = wrsInst;
            getBlockStateIdsMethod = getBlockIds;
        } catch (Throwable ignored) {
            irisTerrainVertexFormat = null;
        }
    }
}

