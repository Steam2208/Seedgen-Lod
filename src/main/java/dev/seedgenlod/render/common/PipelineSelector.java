package dev.seedgenlod.render.common;

import java.util.function.BooleanSupplier;

/**
 * Selects which {@link LodRenderPipeline} owns the current frame based on runtime shader/compat flags.
 * Lives in {@code render.common} and uses injected predicates so it has zero dependencies on {@code compat/*}.
 */
public final class PipelineSelector {
    public enum Mode {
        VANILLA,
        DH_COMPAT,
        IRIS_GBUFFER,
        VANILLA_FALLBACK
    }

    public record Selection(Mode mode, LodRenderPipeline pipeline, boolean usesAfterCutoutStage) {
    }

    private final LodRenderPipeline vanillaPipeline;
    private final LodRenderPipeline irisPipeline;
    private final LodRenderPipeline dhPipeline;
    private final BooleanSupplier dhActive;
    private final BooleanSupplier irisUniversalSupported;

    public PipelineSelector(
            LodRenderPipeline vanillaPipeline,
            LodRenderPipeline irisPipeline,
            LodRenderPipeline dhPipeline,
            BooleanSupplier dhActive,
            BooleanSupplier irisUniversalSupported
    ) {
        this.vanillaPipeline = vanillaPipeline;
        this.irisPipeline = irisPipeline;
        this.dhPipeline = dhPipeline;
        this.dhActive = dhActive;
        this.irisUniversalSupported = irisUniversalSupported;
    }

    public Selection select(boolean shaderActive) {
        if (!shaderActive) {
            return new Selection(Mode.VANILLA, vanillaPipeline, false);
        }
        if (dhActive.getAsBoolean()) {
            return new Selection(Mode.DH_COMPAT, dhPipeline, true);
        }
        if (irisUniversalSupported.getAsBoolean()) {
            return new Selection(Mode.IRIS_GBUFFER, irisPipeline, true);
        }
        return new Selection(Mode.VANILLA_FALLBACK, vanillaPipeline, false);
    }
}

