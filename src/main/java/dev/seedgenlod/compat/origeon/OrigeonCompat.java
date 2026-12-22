package dev.seedgenlod.compat.origeon;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;
import dev.seedgenlod.visual.BlockPalette;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.RandomState;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optional Origeon integration via {@link MethodHandle} without compile-time dependencies.
 * Queries Origeon's live {@code WorldModel.sampleCached(wx, wz)} for native volcanic/era
 * surfaces, highland water & lava lakes ({@code Sample.water}/{@code Sample.lava}),
 * terraces ({@code Terraces.lodGround}), and 3D aquifer spans ({@code Sample.spans} via
 * {@code OrigeonAquifer.spanState}) across LOD0..LOD7.
 */
public final class OrigeonCompat implements ModCompat {
    public static final String MOD_ID = "origeon";

    private static final String MODEL_HOLDER_CLASS = "dev.origeon.world.ModelHolder";
    private static final String WORLD_MODEL_CLASS = "dev.origeon.core.WorldModel";
    private static final String SAMPLE_CLASS = "dev.origeon.core.Sample";
    private static final String AQUIFER_CLASS = "dev.origeon.world.OrigeonAquifer";
    private static final String TERRACES_CLASS = "dev.origeon.world.Terraces";

    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    private static volatile boolean lookupAttempted = false;
    private static volatile boolean lookupReady = false;
    private static volatile Class<?> modelHolderCls;
    private static volatile MethodHandle mhGetModel;
    private static volatile MethodHandle mhIsNether;
    private static volatile MethodHandle mhSampleCached;
    private static volatile MethodHandle mhModelBiome;
    private static volatile MethodHandle mhSpanState;
    private static volatile MethodHandle mhTerraceGround;
    private static volatile MethodHandle mhSampleWater;
    private static volatile MethodHandle mhSampleLava;
    private static volatile MethodHandle mhSampleTerrace;
    private static volatile MethodHandle mhSampleSpans;
    private static volatile MethodHandle mhSampleSpanLo;
    private static volatile MethodHandle mhSampleSpanHi;
    private static volatile MethodHandle mhSampleSpanKind;

    private final Object worldModel;
    private final BlockPalette palette;

    private final int basaltId;
    private final int smoothBasaltId;
    private final int blackstoneId;
    private final int tuffId;
    private final int calciteId;
    private final int magmaId;
    private final int lavaId;
    private final int snowBlockId;
    private final int packedIceId;
    private final int gravelId;
    private final int sandId;
    private final int redSandId;
    private final int terracottaId;
    private final int podzolId;
    private final int coarseDirtId;
    private final int mudId;
    private final int mossId;
    private final int dirtId;
    private final int stoneId;

    /**
     * Zero-allocation reusable probe filled by {@link #sampleColumn}.
     */
    public static final class ColumnProbe {
        public int fluidTopY;
        public boolean isLava;
        public int overrideTopBlockId;
        public int overrideSubBlockId;
        public boolean isTerraceOverride;
        public int spanCount;
        public int[] spanLo;
        public int[] spanHi;
        public byte[] spanKind;

        public void reset() {
            this.fluidTopY = Integer.MIN_VALUE;
            this.isLava = false;
            this.overrideTopBlockId = -1;
            this.overrideSubBlockId = -1;
            this.isTerraceOverride = false;
            this.spanCount = 0;
            this.spanLo = null;
            this.spanHi = null;
            this.spanKind = null;
        }
    }

    private OrigeonCompat(Object worldModel, BlockPalette palette) {
        this.worldModel = worldModel;
        this.palette = palette;
        this.basaltId = palette.toInternalId(Blocks.BASALT.defaultBlockState());
        this.smoothBasaltId = palette.toInternalId(Blocks.SMOOTH_BASALT.defaultBlockState());
        this.blackstoneId = palette.toInternalId(Blocks.BLACKSTONE.defaultBlockState());
        this.tuffId = palette.toInternalId(Blocks.TUFF.defaultBlockState());
        this.calciteId = palette.toInternalId(Blocks.CALCITE.defaultBlockState());
        this.magmaId = palette.toInternalId(Blocks.MAGMA_BLOCK.defaultBlockState());
        this.lavaId = palette.toInternalId(Blocks.LAVA.defaultBlockState());
        this.snowBlockId = palette.toInternalId(Blocks.SNOW_BLOCK.defaultBlockState());
        this.packedIceId = palette.toInternalId(Blocks.PACKED_ICE.defaultBlockState());
        this.gravelId = palette.toInternalId(Blocks.GRAVEL.defaultBlockState());
        this.sandId = palette.toInternalId(Blocks.SAND.defaultBlockState());
        this.redSandId = palette.toInternalId(Blocks.RED_SAND.defaultBlockState());
        this.terracottaId = palette.toInternalId(Blocks.TERRACOTTA.defaultBlockState());
        this.podzolId = palette.toInternalId(Blocks.PODZOL.defaultBlockState());
        this.coarseDirtId = palette.toInternalId(Blocks.COARSE_DIRT.defaultBlockState());
        this.mudId = palette.toInternalId(Blocks.MUD.defaultBlockState());
        this.mossId = palette.toInternalId(Blocks.MOSS_BLOCK.defaultBlockState());
        this.dirtId = palette.toInternalId(Blocks.DIRT.defaultBlockState());
        this.stoneId = palette.toInternalId(Blocks.STONE.defaultBlockState());
    }

    @Nullable
    public static OrigeonCompat tryCreate(@Nullable RandomState randomState, @Nullable BlockPalette palette) {
        if (!CompatFlags.HAS_ORIGEON || randomState == null || palette == null || !ensureLookup()) {
            return null;
        }
        if (!modelHolderCls.isInstance(randomState)) {
            return null;
        }
        try {
            Object model = mhGetModel.invoke(randomState);
            if (model == null) {
                return null;
            }
            boolean isNether = mhIsNether != null && (Boolean) mhIsNether.invoke(randomState);
            if (isNether) {
                return null;
            }
            SeedgenLodMod.LOGGER.info("OrigeonCompat bound to active Overworld WorldModel");
            return new OrigeonCompat(model, palette);
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_ERRORS, 3, "OrigeonCompat bind failed: {}", t.toString());
            return null;
        }
    }

    @Override
    public String modId() {
        return MOD_ID;
    }

    @Override
    public boolean isAvailable() {
        return CompatFlags.HAS_ORIGEON && lookupReady && worldModel != null;
    }

    public int getLavaId() {
        return lavaId;
    }

    /**
     * Samples Origeon's {@code WorldModel} at {@code (wx, wz)} into {@code out}.
     * Populates highland water/lava level, terrace ground, volcanic/era macro soil blocks,
     * and any 3D aquifer spans (basalt columns, magma, lava, glaciers, arches, waterfalls).
     */
    public boolean sampleColumn(int wx, int wz, int surfaceY, boolean includeMacroSoil, ColumnProbe out) {
        out.reset();
        if (!isAvailable()) {
            return false;
        }
        try {
            Object sample = mhSampleCached.invoke(worldModel, wx, wz);
            if (sample == null) {
                return false;
            }

            int waterExcl = (Integer) mhSampleWater.invoke(sample);
            if (waterExcl != Integer.MIN_VALUE && waterExcl > surfaceY) {
                out.fluidTopY = waterExcl - 1;
                out.isLava = (Boolean) mhSampleLava.invoke(sample);
            }

            byte terrace = (Byte) mhSampleTerrace.invoke(sample);
            if (terrace != 0 && mhTerraceGround != null) {
                Object groundObj = mhTerraceGround.invoke(sample);
                if (groundObj instanceof BlockState bs && !bs.isAir()) {
                    int tid = palette.toInternalId(bs);
                    if (tid != BlockPalette.AIR_ID) {
                        out.overrideTopBlockId = tid;
                        out.overrideSubBlockId = dirtId;
                        out.isTerraceOverride = true;
                    }
                }
            }

            if (includeMacroSoil && out.overrideTopBlockId < 0) {
                Object biomeObj = mhModelBiome.invoke(worldModel, sample);
                if (biomeObj instanceof Enum<?> biomeEnum) {
                    resolveMacroBiomeSoil(biomeEnum.name(), wx, wz, out);
                }
            }

            int spans = (Integer) mhSampleSpans.invoke(sample);
            if (spans > 0) {
                out.spanCount = spans;
                out.spanLo = (int[]) mhSampleSpanLo.invoke(sample);
                out.spanHi = (int[]) mhSampleSpanHi.invoke(sample);
                out.spanKind = (byte[]) mhSampleSpanKind.invoke(sample);
            }
            return true;
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_ERRORS, 3,
                    "OrigeonCompat sampleColumn failed at ({}, {}): {}", wx, wz, t.toString());
            return false;
        }
    }

    /**
     * Resolves an Origeon {@code Sample.spans} entry block ID at world {@code y} using
     * {@code OrigeonAquifer.spanState(kind, y, hi)}.
     */
    public int resolveSpanBlockId(byte kind, int y, int hi) {
        if (!isAvailable() || mhSpanState == null) {
            return BlockPalette.AIR_ID;
        }
        try {
            Object stObj = mhSpanState.invoke(kind, y, hi);
            if (stObj instanceof BlockState bs && !bs.isAir()) {
                return palette.toInternalId(bs);
            }
            return BlockPalette.AIR_ID;
        } catch (Throwable t) {
            ReflectLookup.warnThrottled(LOGGED_ERRORS, 3,
                    "OrigeonCompat spanState failed (kind={}, y={}): {}", kind, y, t.toString());
            return BlockPalette.AIR_ID;
        }
    }

    private void resolveMacroBiomeSoil(String biomeName, int wx, int wz, ColumnProbe out) {
        int mix = mixHash(wx, wz);
        switch (biomeName) {
            case "VOLCANIC_SLOPES" -> {
                out.overrideTopBlockId = (mix < 35) ? blackstoneId : (mix < 75 ? basaltId : tuffId);
                out.overrideSubBlockId = basaltId;
            }
            case "VOLCANIC_CALDERA" -> {
                out.overrideTopBlockId = (mix < 55) ? blackstoneId : (mix < 85 ? basaltId : tuffId);
                out.overrideSubBlockId = blackstoneId;
            }
            case "VOLCANIC_ASHLANDS", "BASALT_COAST" -> {
                out.overrideTopBlockId = (mix < 70) ? basaltId : smoothBasaltId;
                out.overrideSubBlockId = basaltId;
            }
            case "VOLCANIC_SNOW" -> {
                out.overrideTopBlockId = (mix < 18) ? blackstoneId : snowBlockId;
                out.overrideSubBlockId = tuffId;
            }
            case "ARCHEAN_WASTES" -> {
                out.overrideTopBlockId = (mix < 48) ? blackstoneId : (mix < 80 ? basaltId : smoothBasaltId);
                out.overrideSubBlockId = blackstoneId;
            }
            case "ARCHEAN_LAVA_FIELDS" -> {
                out.overrideTopBlockId = (mix < 20) ? magmaId : (mix < 60 ? blackstoneId : basaltId);
                out.overrideSubBlockId = blackstoneId;
            }
            case "GEYSER_BASIN" -> {
                out.overrideTopBlockId = (mix < 48) ? calciteId : (mix < 80 ? smoothBasaltId : tuffId);
                out.overrideSubBlockId = smoothBasaltId;
            }
            case "PROTEROZOIC_ICE" -> {
                out.overrideTopBlockId = snowBlockId;
                out.overrideSubBlockId = packedIceId;
            }
            case "PROTEROZOIC_FLATS" -> {
                out.overrideTopBlockId = (mix < 22) ? gravelId : terracottaId;
                out.overrideSubBlockId = terracottaId;
            }
            case "PALEOZOIC_SWAMP" -> {
                out.overrideTopBlockId = (mix < 45) ? mudId : (mix < 70 ? mossId : -1);
                out.overrideSubBlockId = mudId;
            }
            case "PALEOZOIC_REDBEDS" -> {
                out.overrideTopBlockId = (mix < 65) ? redSandId : coarseDirtId;
                out.overrideSubBlockId = terracottaId;
            }
            case "PALEOZOIC_FOREST", "MESOZOIC_CONIFER_FOREST",
                 "OLD_GROWTH_PINE_TAIGA", "OLD_GROWTH_SPRUCE_TAIGA" -> {
                out.overrideTopBlockId = (mix < 40) ? podzolId : (mix < 60 ? coarseDirtId : -1);
                out.overrideSubBlockId = dirtId;
            }
            case "SCRUB_MOUNTAINS" -> {
                out.overrideTopBlockId = (mix < 45) ? coarseDirtId : (mix < 65 ? sandId : -1);
                out.overrideSubBlockId = stoneId;
            }
            default -> {
                // Leave -1 so standard MacroSurfaceClassifier handles vanilla/standard biomes
            }
        }
    }

    private static int mixHash(int wx, int wz) {
        long h = (wx * 341873128712L) ^ (wz * 132897987541L);
        h = (h ^ (h >>> 30)) * 0xbf58476d1ce4e5b9L;
        h ^= (h >>> 27);
        return (int) Math.floorMod(h, 100);
    }

    private static boolean ensureLookup() {
        if (lookupAttempted) {
            return lookupReady;
        }
        synchronized (OrigeonCompat.class) {
            if (lookupAttempted) {
                return lookupReady;
            }
            try {
                Class<?> holderCls = ReflectLookup.findClass(MODEL_HOLDER_CLASS);
                Class<?> modelCls = ReflectLookup.findClass(WORLD_MODEL_CLASS);
                Class<?> sampleCls = ReflectLookup.findClass(SAMPLE_CLASS);
                Class<?> aquiferCls = ReflectLookup.findClass(AQUIFER_CLASS);
                Class<?> terracesCls = ReflectLookup.findClass(TERRACES_CLASS);
                if (holderCls == null || modelCls == null || sampleCls == null) {
                    lookupReady = false;
                    return false;
                }
                MethodHandle hGetModel = ReflectLookup.findVirtual(holderCls, "origeon$model");
                MethodHandle hIsNether = ReflectLookup.findVirtual(holderCls, "origeon$nether");
                MethodHandle hSampleCached = ReflectLookup.findVirtual(modelCls, "sampleCached", int.class, int.class);
                MethodHandle hModelBiome = ReflectLookup.findVirtual(modelCls, "biome", sampleCls);
                MethodHandle hWater = ReflectLookup.findFieldGetter(sampleCls, "water");
                MethodHandle hLava = ReflectLookup.findFieldGetter(sampleCls, "lava");
                MethodHandle hTerrace = ReflectLookup.findFieldGetter(sampleCls, "terrace");
                MethodHandle hSpans = ReflectLookup.findFieldGetter(sampleCls, "spans");
                MethodHandle hSpanLo = ReflectLookup.findFieldGetter(sampleCls, "spanLo");
                MethodHandle hSpanHi = ReflectLookup.findFieldGetter(sampleCls, "spanHi");
                MethodHandle hSpanKind = ReflectLookup.findFieldGetter(sampleCls, "spanKind");

                if (hGetModel == null || hSampleCached == null || hModelBiome == null
                        || hWater == null || hLava == null || hTerrace == null
                        || hSpans == null || hSpanLo == null || hSpanHi == null || hSpanKind == null) {
                    lookupReady = false;
                    return false;
                }

                MethodHandle hSpanState = aquiferCls != null
                        ? ReflectLookup.findStatic(aquiferCls, "spanState", byte.class, int.class, int.class)
                        : null;
                MethodHandle hTerraceGround = terracesCls != null
                        ? ReflectLookup.findStatic(terracesCls, "lodGround", sampleCls)
                        : null;

                modelHolderCls = holderCls;
                mhGetModel = hGetModel;
                mhIsNether = hIsNether;
                mhSampleCached = hSampleCached;
                mhModelBiome = hModelBiome;
                mhSpanState = hSpanState;
                mhTerraceGround = hTerraceGround;
                mhSampleWater = hWater;
                mhSampleLava = hLava;
                mhSampleTerrace = hTerrace;
                mhSampleSpans = hSpans;
                mhSampleSpanLo = hSpanLo;
                mhSampleSpanHi = hSpanHi;
                mhSampleSpanKind = hSpanKind;
                lookupReady = true;
                return true;
            } finally {
                lookupAttempted = true;
            }
        }
    }
}

