package dev.seedgenlod.compat.iris;

import dev.seedgenlod.compat.common.ReflectLookup;

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.Optional;

/**
 * Queries and caches shaderpack TAA / TAAU render-scale options from the active Iris pipeline.
 */
final class IrisTaaState {
    private static final Object TAA_LOOKUP_LOCK = new Object();
    private static volatile boolean taaLookupAttempted = false;
    private static volatile MethodHandle getCurrentPackHandle = null;
    private static volatile MethodHandle getShaderPackOptionsHandle = null;
    private static volatile MethodHandle getOptionSetHandle = null;
    private static volatile MethodHandle getOptionValuesHandle = null;
    private static volatile MethodHandle getBooleanOptionsHandle = null;
    private static volatile MethodHandle getStringOptionsHandle = null;
    private static volatile MethodHandle getBooleanValueOrDefaultHandle = null;
    private static volatile MethodHandle getStringValueOrDefaultHandle = null;
    private static volatile Object cachedTaaPipeline = null;
    private static volatile float cachedTaaScale = 1.0f;

    private IrisTaaState() {
    }

    static float getActiveTaaRenderScale() {
        if (!IrisBridge.isShaderPackInUse()) {
            return 1.0f;
        }
        Object pipeline = IrisBridge.getActiveIrisPipeline();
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

    static void reset() {
        cachedTaaPipeline = null;
        cachedTaaScale = 1.0f;
    }

    private static float queryActiveTaaRenderScale() {
        ensureTaaOptionBridge();
        if (getCurrentPackHandle == null || getShaderPackOptionsHandle == null
                || getOptionSetHandle == null || getOptionValuesHandle == null
                || getBooleanOptionsHandle == null || getStringOptionsHandle == null
                || getBooleanValueOrDefaultHandle == null || getStringValueOrDefaultHandle == null) {
            return 1.0f;
        }
        try {
            Object optPack = getCurrentPackHandle.invoke();
            if (!(optPack instanceof Optional<?> opt) || opt.isEmpty()) {
                return 1.0f;
            }
            Object spOpts = getShaderPackOptionsHandle.invoke(opt.get());
            if (spOpts == null) {
                return 1.0f;
            }
            Object optSet = getOptionSetHandle.invoke(spOpts);
            Object optVals = getOptionValuesHandle.invoke(spOpts);
            if (optSet == null || optVals == null) {
                return 1.0f;
            }
            @SuppressWarnings("unchecked")
            Map<String, ?> boolOpts = (Map<String, ?>) getBooleanOptionsHandle.invoke(optSet);
            @SuppressWarnings("unchecked")
            Map<String, ?> strOpts = (Map<String, ?>) getStringOptionsHandle.invoke(optSet);
            if (boolOpts == null || strOpts == null || !boolOpts.containsKey("TAA") || !boolOpts.containsKey("TAAU")) {
                return 1.0f;
            }
            boolean taa = Boolean.TRUE.equals(getBooleanValueOrDefaultHandle.invoke(optVals, "TAA"));
            boolean taau = Boolean.TRUE.equals(getBooleanValueOrDefaultHandle.invoke(optVals, "TAAU"));
            if (!taa || !taau || !strOpts.containsKey("TAAU_RENDER_SCALE")) {
                return 1.0f;
            }
            Object raw = getStringValueOrDefaultHandle.invoke(optVals, "TAAU_RENDER_SCALE");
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

    private static void ensureTaaOptionBridge() {
        if (taaLookupAttempted) {
            return;
        }
        synchronized (TAA_LOOKUP_LOCK) {
            if (taaLookupAttempted) {
                return;
            }
            try {
                Class<?> irisClass = ReflectLookup.findClass("net.irisshaders.iris.Iris");
                Class<?> spClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.ShaderPack");
                Class<?> spoClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.option.ShaderPackOptions");
                Class<?> osClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.option.OptionSet");
                Class<?> ovClass = ReflectLookup.findClass("net.irisshaders.iris.shaderpack.option.values.OptionValues");
                if (irisClass == null || spClass == null || spoClass == null || osClass == null || ovClass == null) {
                    return;
                }
                getCurrentPackHandle = ReflectLookup.findStatic(irisClass, "getCurrentPack");
                getShaderPackOptionsHandle = ReflectLookup.findVirtual(spClass, "getShaderPackOptions");
                getOptionSetHandle = ReflectLookup.findVirtual(spoClass, "getOptionSet");
                getOptionValuesHandle = ReflectLookup.findVirtual(spoClass, "getOptionValues");
                getBooleanOptionsHandle = ReflectLookup.findVirtual(osClass, "getBooleanOptions");
                getStringOptionsHandle = ReflectLookup.findVirtual(osClass, "getStringOptions");
                getBooleanValueOrDefaultHandle = ReflectLookup.findVirtual(ovClass, "getBooleanValueOrDefault", String.class);
                getStringValueOrDefaultHandle = ReflectLookup.findVirtual(ovClass, "getStringValueOrDefault", String.class);
            } finally {
                taaLookupAttempted = true;
            }
        }
    }
}

