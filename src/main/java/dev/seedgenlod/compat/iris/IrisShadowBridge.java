package dev.seedgenlod.compat.iris;

import dev.seedgenlod.compat.common.ReflectLookup;
import dev.seedgenlod.render.shadow.ShadowResources;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Registers Seedgen clipmap sun-shadow uniforms and dynamic samplers on Iris's
 * Sodium G-buffer and deferred/composite pipelines.
 */
final class IrisShadowBridge {
    private static final Object SHADOW_BRIDGE_LOCK = new Object();
    private static volatile boolean sodiumShadowBridgeAttempted = false;
    private static final AtomicBoolean SODIUM_SHADOW_WARNED = new AtomicBoolean(false);
    private static volatile Object uniformFreqPerFrame = null;
    private static volatile MethodHandle dynUniform1iHandle = null;
    private static volatile MethodHandle dynUniform1fDoubleHandle = null;
    private static volatile MethodHandle dynUniform2fHandle = null;
    private static volatile MethodHandle dynUniform3fHandle = null;
    private static volatile MethodHandle samplerAddDynamicHandle = null;
    private static volatile WeakReference<Object> lastCompositePipelineRef = new WeakReference<>(null);

    private IrisShadowBridge() {
    }

    static void registerSeedgenShadowUniforms(@Nullable Object uniformHolder) {
        if (uniformHolder == null) {
            return;
        }
        ensureSodiumShadowBridge();
        if (uniformFreqPerFrame == null || dynUniform1iHandle == null || dynUniform1fDoubleHandle == null
                || dynUniform2fHandle == null || dynUniform3fHandle == null) {
            return;
        }
        try {
            // Register via UniformHolder(..., PER_FRAME, ...) rather than DynamicUniformHolder(..., null)
            // because ProgramUniforms$Builder.addDynamicUniform rejects a null ValueUpdateNotifier.
            dynUniform1iHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenShadowEnabled",
                    (IntSupplier) ShadowResources::getShadowEnabledInt);
            dynUniform1iHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenSubtleVertexTint",
                    (IntSupplier) IrisSodiumShadowPatcher::getSubtleVertexTintInt);
            dynUniform3fHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenCamPos",
                    (Supplier<?>) ShadowResources::getCamPos);
            dynUniform2fHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenNearOrigin",
                    (Supplier<?>) ShadowResources::getNearOrigin);
            dynUniform2fHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenFarOrigin",
                    (Supplier<?>) ShadowResources::getFarOrigin);
            dynUniform1fDoubleHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenNearSpan",
                    (DoubleSupplier) ShadowResources::getNearSpan);
            dynUniform1fDoubleHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenFarSpan",
                    (DoubleSupplier) ShadowResources::getFarSpan);
            dynUniform1fDoubleHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenTaaScale",
                    (DoubleSupplier) ShadowResources::getTaaRenderScale);
            dynUniform1fDoubleHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenCaveFactor",
                    (DoubleSupplier) ShadowResources::getCaveFactor);
            dynUniform1iHandle.invoke(uniformHolder, uniformFreqPerFrame, "u_SeedgenNearLodShadows",
                    (IntSupplier) ShadowResources::getNearLodShadowsInt);
        } catch (Throwable t) {
            ReflectLookup.warnOnce(SODIUM_SHADOW_WARNED, "Failed registering Iris sun shadow uniforms", t);
        }
    }

    static void onPipelineConstructStart() {
        lastCompositePipelineRef = new WeakReference<>(null);
        IrisSodiumShadowPatcher.resetPipelineHooks();
    }

    static void onCompositeSamplerSetup(
            @Nullable Object samplerHolder,
            boolean isFullsize,
            @Nullable Object pipeline
    ) {
        if (pipeline != null && lastCompositePipelineRef.get() != pipeline) {
            lastCompositePipelineRef = new WeakReference<>(pipeline);
        }
        if (isFullsize) {
            registerSeedgenShadowSamplers(samplerHolder);
        }
    }

    static void registerSeedgenShadowSamplers(@Nullable Object samplerHolder) {
        if (samplerHolder == null) {
            return;
        }
        ensureSodiumShadowBridge();
        if (samplerAddDynamicHandle == null) {
            return;
        }
        try {
            samplerAddDynamicHandle.invoke(samplerHolder,
                    (IntSupplier) ShadowResources::getVisNearTexId, new String[]{"u_SeedgenShadowNear"});
            samplerAddDynamicHandle.invoke(samplerHolder,
                    (IntSupplier) ShadowResources::getVisFarTexId, new String[]{"u_SeedgenShadowFar"});
        } catch (Throwable t) {
            ReflectLookup.warnOnce(SODIUM_SHADOW_WARNED, "Failed registering Iris sun shadow samplers", t);
        }
    }

    static void reset() {
        lastCompositePipelineRef = new WeakReference<>(null);
    }

    private static void ensureSodiumShadowBridge() {
        if (sodiumShadowBridgeAttempted) {
            return;
        }
        synchronized (SHADOW_BRIDGE_LOCK) {
            if (sodiumShadowBridgeAttempted) {
                return;
            }
            try {
                Class<?> uniformHolderClass = ReflectLookup.findClass("net.irisshaders.iris.gl.uniform.UniformHolder");
                Class<?> freqClass = ReflectLookup.findClass("net.irisshaders.iris.gl.uniform.UniformUpdateFrequency");
                Class<?> samplerHolderClass = ReflectLookup.findClass("net.irisshaders.iris.gl.sampler.SamplerHolder");
                if (uniformHolderClass == null || freqClass == null || samplerHolderClass == null) {
                    return;
                }

                Object perFrame = ReflectLookup.readEnum(freqClass, "PER_FRAME");
                MethodHandle u1i = ReflectLookup.findVirtual(uniformHolderClass, "uniform1i", freqClass, String.class, IntSupplier.class);
                MethodHandle u1f = ReflectLookup.findVirtual(uniformHolderClass, "uniform1f", freqClass, String.class, DoubleSupplier.class);
                MethodHandle u2f = ReflectLookup.findVirtual(uniformHolderClass, "uniform2f", freqClass, String.class, Supplier.class);
                MethodHandle u3f = ReflectLookup.findVirtual(uniformHolderClass, "uniform3f", freqClass, String.class, Supplier.class);
                MethodHandle addSampler = ReflectLookup.findVirtual(samplerHolderClass, "addDynamicSampler", IntSupplier.class, String[].class);

                if (perFrame == null || u1i == null || u1f == null || u2f == null || u3f == null || addSampler == null) {
                    ReflectLookup.warnOnce(SODIUM_SHADOW_WARNED, "Failed resolving Iris uniform/sampler bridge for sun shadows",
                            new IllegalStateException("Missing Iris uniform/sampler method handles"));
                    return;
                }

                uniformFreqPerFrame = perFrame;
                dynUniform1iHandle = u1i;
                dynUniform1fDoubleHandle = u1f;
                dynUniform2fHandle = u2f;
                dynUniform3fHandle = u3f;
                samplerAddDynamicHandle = addSampler;
            } finally {
                sodiumShadowBridgeAttempted = true;
            }
        }
    }
}

