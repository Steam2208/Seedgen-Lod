package dev.seedgenlod;

import dev.seedgenlod.lod.LodDetailPreset;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Client-side configuration for Seedgen LOD.
 */
public final class Config {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue LOD_DISTANCE_CHUNKS = BUILDER
            .comment("Maximum LOD render distance in chunks.")
            .defineInRange("lodDistanceChunks", 512, 32, 32768);

    public static final ModConfigSpec.EnumValue<LodDetailPreset> LOD_DETAIL_QUALITY = BUILDER
            .comment("Preset controlling LOD detail dropoff distance (how wide each LOD ring stays before stepping down).")
            .defineEnum("lodDetailQuality", LodDetailPreset.MEDIUM);

    public static final ModConfigSpec.BooleanValue SEEDGEN_ENABLED = BUILDER
            .comment("Enable client-side seed-based terrain generation for unloaded LODs.")
            .define("seedgenEnabled", true);

    public static final ModConfigSpec.IntValue GENERATION_THREADS = BUILDER
            .comment("Number of background worker threads for seed-based LOD generation (0 = auto).")
            .defineInRange("generationThreads", 0, 0, 64);

    public static final ModConfigSpec.BooleanValue PUSH_VANILLA_FOG = BUILDER
            .comment("Push vanilla terrain fog out to the LOD render distance boundary.")
            .define("pushVanillaFog", true);

    public static final ModConfigSpec.BooleanValue FAST_SURFACE_MODE = BUILDER
            .comment("Use ultra-fast heightmap approximation for distant rings (disable for unified 1:1 Voxy-style mipping).")
            .define("fastSurfaceMode", false);

    public static final ModConfigSpec.BooleanValue RENDER_SMALL_PLANTS = BUILDER
            .comment("Render small non-block plants (short grass, flowers) as voxels in LODs.")
            .define("renderSmallPlants", true);

    public static final ModConfigSpec.BooleanValue DEBUG_HUD_OVERLAY = BUILDER
            .comment("Show compact diagnostic HUD overlay (FPS, ms/chunk, VRAM/off-heap, target LOD N).")
            .define("debugHudOverlay", true);

    public static final ModConfigSpec.BooleanValue SHARE_GENERATION_WITH_SERVER = BUILDER
            .comment("Allow uploading locally generated seed LOD sections to compatible servers.")
            .define("shareGenerationWithServer", true);

    public static final ModConfigSpec.BooleanValue USE_AUTONOMOUS_ENGINE = BUILDER
            .comment("Use fast primitive N-Sized Worldgen + Surface Shell + Zero-Lock trees engine (Overworld).")
            .define("useAutonomousEngine", true);

    public static final ModConfigSpec.IntValue VANILLA_BORDER_DITHER_BLOCKS = BUILDER
            .comment("Width in blocks for Bayer dither smoothing around vanilla cutoff transitions (0 = disabled).")
            .defineInRange("vanillaBorderDitherBlocks", 16, 0, 64);

    public static final ModConfigSpec.IntValue ALTITUDE_DEGRADE_THRESHOLD = BUILDER
            .comment("Height in blocks above ground after which LODs directly underneath start degrading smoothly (Stage 8.1).")
            .defineInRange("altitudeDegradeThreshold", 96, 32, 1024);

    public static final ModConfigSpec.DoubleValue ALTITUDE_BIAS_STRENGTH = BUILDER
            .comment("Additional SSE bias when looking down from high altitude to save VRAM/generation (0.0 = pure 3D geometry only).")
            .defineInRange("altitudeBiasStrength", 0.35, 0.0, 1.5);

    public static final ModConfigSpec.BooleanValue SPYGLASS_FOCUS_REFINEMENT = BUILDER
            .comment("Refines distant terrain down to LOD0/1 around the crosshair target when zooming with a spyglass (Stage 8.2).")
            .define("spyglassFocusRefinement", true);

    public static final ModConfigSpec.IntValue SPYGLASS_FOCUS_RADIUS_CHUNKS = BUILDER
            .comment("Radius in chunks around the scoped focus point protected from eviction and targeted for fine LOD0/1.")
            .defineInRange("spyglassFocusRadiusChunks", 3, 1, 6);

    public static final ModConfigSpec.BooleanValue ENABLE_LOD_CAVES = BUILDER
            .comment("Generate colossal underground cave cavity shells (4x8x4 sparse trilinear extraction, Stage 8.6).")
            .define("enableLodCaves", true);

    public static final ModConfigSpec.BooleanValue VIEW_CONE_CPU_SCHEDULING = BUILDER
            .comment("Prioritize camera view-cone LOD generation beyond a 96m 360-degree safety ring (Stage 8.6).")
            .define("viewConeCpuScheduling", true);

    public static final ModConfigSpec.BooleanValue TERRAIN_SUN_SHADOWS = BUILDER
            .comment("Compute GPU toroidal heightfield long-range mountain sun shadows across 1..8km (Stage 8.7).")
            .define("terrainSunShadows", true);

    public static final ModConfigSpec.BooleanValue NEAR_LOD_SHADOWS = BUILDER
            .comment("Render near-ring LODs up to the shaderpack's shadowDistance into shadowtex0 for seamless vanilla-to-LOD shadows.")
            .define("nearLodShadows", true);

    public static final ModConfigSpec.BooleanValue DEBUG_F3_OVERLAY = BUILDER
            .comment("Append [seedgenlod] diagnostic lines to the F3 debug screen.")
            .define("debugF3Overlay", true);

    public static final ModConfigSpec.BooleanValue ENABLE_HIZ_CULLING = BUILDER
            .comment("Use previous-frame Hi-Z occlusion culling in compute shader (disable to diagnose driver/occlusion flicker).")
            .define("enableHiZCulling", true);

    public static final ModConfigSpec.BooleanValue USE_INDIRECT_COUNT = BUILDER
            .comment("Use OpenGL 4.6 glMultiDrawArraysIndirectCount in vanilla LOD pipeline (disable to use GL 4.3 glMultiDrawArraysIndirect fallback).")
            .define("useIndirectCount", true);

    public static final ModConfigSpec SPEC = BUILDER.build();

    public static LodDetailPreset getActiveDetailPreset() {
        if (!SPEC.isLoaded()) {
            return LodDetailPreset.MEDIUM;
        }
        LodDetailPreset preset = LOD_DETAIL_QUALITY.get();
        return preset != null ? preset : LodDetailPreset.MEDIUM;
    }

    private Config() {
    }
}

