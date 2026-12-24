package dev.seedgenlod.bake;

import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runtime sampler for custom KarstCaves generators (e.g. Terra-Alpina) allowing zero-Chunk
 * 3D cavern sampling, formation overlays, and climate forest cover queries across LOD0..LOD3.
 */
final class KarstCavesSampler {
    private static final Object EMPTY_PLAN_SENTINEL = new Object();

    private final Object karstCaves;
    private final MethodHandle planHandle;
    private final MethodHandle edgeColumnHandle;
    private final MethodHandle planIsEmptyHandle;
    @Nullable private final Object karstFormations;
    @Nullable private final MethodHandle formationsForChunkHandle;
    @Nullable private final MethodHandle formationXHandle;
    @Nullable private final MethodHandle formationZHandle;
    @Nullable private final MethodHandle formationLowHandle;
    @Nullable private final MethodHandle formationHighHandle;
    @Nullable private final MethodHandle formationRadiusHandle;
    @Nullable private final MethodHandle formationPartAtHandle;
    @Nullable private final Object climateEngine;
    @Nullable private final MethodHandle forestCoverHandle;
    @Nullable private final MethodHandle snowLineHandle;

    KarstCavesSampler(
            Object karstCaves,
            MethodHandle planHandle,
            MethodHandle edgeColumnHandle,
            MethodHandle planIsEmptyHandle,
            @Nullable Object karstFormations,
            @Nullable MethodHandle formationsForChunkHandle,
            @Nullable MethodHandle formationXHandle,
            @Nullable MethodHandle formationZHandle,
            @Nullable MethodHandle formationLowHandle,
            @Nullable MethodHandle formationHighHandle,
            @Nullable MethodHandle formationRadiusHandle,
            @Nullable MethodHandle formationPartAtHandle,
            @Nullable Object climateEngine,
            @Nullable MethodHandle forestCoverHandle,
            @Nullable MethodHandle snowLineHandle
    ) {
        this.karstCaves = karstCaves;
        this.planHandle = planHandle;
        this.edgeColumnHandle = edgeColumnHandle;
        this.planIsEmptyHandle = planIsEmptyHandle;
        this.karstFormations = karstFormations;
        this.formationsForChunkHandle = formationsForChunkHandle;
        this.formationXHandle = formationXHandle;
        this.formationZHandle = formationZHandle;
        this.formationLowHandle = formationLowHandle;
        this.formationHighHandle = formationHighHandle;
        this.formationRadiusHandle = formationRadiusHandle;
        this.formationPartAtHandle = formationPartAtHandle;
        this.climateEngine = climateEngine;
        this.forestCoverHandle = forestCoverHandle;
        this.snowLineHandle = snowLineHandle;
    }

    boolean hasFormations() {
        return karstFormations != null && formationsForChunkHandle != null && formationPartAtHandle != null;
    }

    boolean hasForestCover() {
        return climateEngine != null && forestCoverHandle != null;
    }

    double sampleForestCover(int wx, int wy, int wz) {
        if (climateEngine == null || forestCoverHandle == null) {
            return -1.0;
        }
        try {
            return (double) forestCoverHandle.invoke(climateEngine, wx, wz, wy);
        } catch (Throwable ignored) {
            return -1.0;
        }
    }

    double sampleSnowLine(int wx, int wz) {
        if (climateEngine == null || snowLineHandle == null) {
            return Double.NaN;
        }
        try {
            return (double) snowLineHandle.invoke(climateEngine, wx, wz);
        } catch (Throwable ignored) {
            return Double.NaN;
        }
    }

    void overlayFormations(
            int originWx,
            int originWz,
            int scaleXZ,
            int scaleY,
            int sampleOffset,
            int floorVY,
            int maxCaveVY,
            int[] colSealVY,
            byte[] cells,
            byte[] outFormationParts
    ) {
        if (!hasFormations()) {
            return;
        }
        int heightVY = maxCaveVY - floorVY + 1;
        int minCx = Math.floorDiv(originWx, 16);
        int minCz = Math.floorDiv(originWz, 16);
        int maxCx = Math.floorDiv(originWx + 16 * scaleXZ - 1, 16);
        int maxCz = Math.floorDiv(originWz + 16 * scaleXZ - 1, 16);
        Set<Object> unique = null;
        try {
            for (int cz = minCz; cz <= maxCz; cz++) {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) formationsForChunkHandle.invoke(karstFormations, cx, cz);
                    if (list != null && !list.isEmpty()) {
                        if (unique == null) {
                            unique = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        }
                        unique.addAll(list);
                    }
                }
            }
            if (unique == null || unique.isEmpty()) {
                return;
            }
            int maxWx = originWx + 16 * scaleXZ;
            int maxWz = originWz + 16 * scaleXZ;
            for (Object f : unique) {
                int fx = (int) formationXHandle.invoke(f);
                int fz = (int) formationZHandle.invoke(f);
                int radius = (int) formationRadiusHandle.invoke(f) + scaleXZ;
                if (fx + radius < originWx || fx - radius >= maxWx || fz + radius < originWz || fz - radius >= maxWz) {
                    continue;
                }
                int lowY = (int) formationLowHandle.invoke(f);
                int highY = (int) formationHighHandle.invoke(f);
                int vy0 = Math.max(floorVY + 1, Math.floorDiv(lowY, scaleY));
                int vy1 = Math.min(maxCaveVY, Math.floorDiv(highY, scaleY));
                if (vy0 > vy1) {
                    continue;
                }
                int lx0 = Math.max(0, Math.floorDiv(fx - radius - originWx, scaleXZ));
                int lx1 = Math.min(15, Math.floorDiv(fx + radius - originWx, scaleXZ));
                int lz0 = Math.max(0, Math.floorDiv(fz - radius - originWz, scaleXZ));
                int lz1 = Math.min(15, Math.floorDiv(fz + radius - originWz, scaleXZ));
                for (int lz = lz0; lz <= lz1; lz++) {
                    int wz = originWz + lz * scaleXZ + sampleOffset;
                    for (int lx = lx0; lx <= lx1; lx++) {
                        int wx = originWx + lx * scaleXZ + sampleOffset;
                        int gridIdx = (lz + 1) * 18 + (lx + 1);
                        int colMaxVY = Math.min(vy1, colSealVY[gridIdx] - 1);
                        int cellBase = gridIdx * heightVY;
                        for (int vy = vy0; vy <= colMaxVY; vy++) {
                            byte caveCell = cells[cellBase + (vy - floorVY)];
                            if (caveCell != 1 && caveCell != 2 && caveCell != 3 && caveCell != 4) {
                                continue;
                            }
                            int wy = vy * scaleY + (scaleY >> 1);
                            Object part = formationPartAtHandle.invoke(f, wx, wy, wz);
                            if (part != null) {
                                outFormationParts[cellBase + (vy - floorVY)] = encodeFormationPart(((Enum<?>) part).name());
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte encodeFormationPart(String name) {
        if (name.endsWith("_LIGHT") || "CAP_SPOT".equals(name) || "GLOW_VINE_TIP".equals(name) || "VOLCANIC_MAGMA".equals(name)) {
            return 12;
        }
        if (name.startsWith("STEM") || "BROWN_STEM_RIDGE".equals(name) || "CALCITE".equals(name) || "DRIPSTONE_CALCITE".equals(name)) {
            return 1;
        }
        if ("RED_CAP".equals(name) || "DARK_CAP".equals(name) || "RED_GILL".equals(name)) {
            return 2;
        }
        if ((name.startsWith("BROWN_CAP") && !"BROWN_CAP_MOSS".equals(name)) || "BROWN_GILL".equals(name)) {
            return 3;
        }
        if (name.startsWith("PURPLE_CAP") || name.startsWith("FUNGUS_")) {
            return 4;
        }
        if ("BROWN_CAP_MOSS".equals(name) || "ROOT_MOSS".equals(name) || "GLOW_VINE".equals(name) || "ROOT_HANG".equals(name)) {
            return 5;
        }
        if (name.contains("BARK") || name.contains("ROOT")) {
            return 6;
        }
        if ("CRYSTAL".equals(name) || "BUDDING_CRYSTAL".equals(name) || "CRYSTAL_BASE".equals(name)
                || "CRYSTAL_SHADE".equals(name) || "CRYSTAL_GLASS".equals(name)) {
            return 7;
        }
        if (name.startsWith("CRYSTAL_")) {
            return 8;
        }
        if (name.startsWith("DRIPSTONE_")) {
            return 9;
        }
        if (name.startsWith("BASALT_") || name.startsWith("VOLCANIC_")) {
            return 10;
        }
        if (name.startsWith("DESERT_")) {
            return 11;
        }
        return 1;
    }

    @Nullable
    private Object getOrLoadPlan(int chunkMinX, int chunkMinZ, Map<Long, Object> planCache) {
        long key = ChunkPos.asLong(chunkMinX >> 4, chunkMinZ >> 4);
        Object cached = planCache.get(key);
        if (cached != null) {
            return cached == EMPTY_PLAN_SENTINEL ? null : cached;
        }
        try {
            Object plan = planHandle.invoke(karstCaves, chunkMinX, chunkMinZ);
            if (plan == null || (boolean) planIsEmptyHandle.invoke(plan)) {
                planCache.put(key, EMPTY_PLAN_SENTINEL);
                return null;
            }
            planCache.put(key, plan);
            return plan;
        } catch (Throwable ignored) {
            planCache.put(key, EMPTY_PLAN_SENTINEL);
            return null;
        }
    }

    boolean hasAnyCaveNear(int minWx, int minWz, int spanBlocks, Map<Long, Object> planCache) {
        int cx0 = Math.floorDiv(minWx, 16);
        int cz0 = Math.floorDiv(minWz, 16);
        int cx1 = Math.floorDiv(minWx + spanBlocks - 1, 16);
        int cz1 = Math.floorDiv(minWz + spanBlocks - 1, 16);
        for (int cz = cz0; cz <= cz1; cz++) {
            int wz = cz << 4;
            for (int cx = cx0; cx <= cx1; cx++) {
                if (getOrLoadPlan(cx << 4, wz, planCache) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    void sampleColumn(int wx, int wz, int yMin, int yMax, byte[] outTypes, Map<Long, Object> planCache) {
        Object plan = getOrLoadPlan(wx & ~15, wz & ~15, planCache);
        if (plan == null) {
            return;
        }
        try {
            edgeColumnHandle.invoke(karstCaves, plan, wx, wz, yMin, yMax, outTypes);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Zero-allocation convenience wrapper that clears {@code scratchTypes}, samples {@code [yMin, yMax]},
     * and run-length encodes non-zero spans into {@code (outLo, outHiExcl, outType)}.
     */
    int sampleColumnSpans(
            int wx,
            int wz,
            int yMin,
            int yMax,
            int minThickness,
            byte[] scratchTypes,
            int[] outLo,
            int[] outHiExcl,
            byte[] outType,
            Map<Long, Object> planCache
    ) {
        if (yMax < yMin) {
            return 0;
        }
        int len = Math.min(yMax - yMin + 1, scratchTypes.length);
        if (len <= 0) {
            return 0;
        }
        int effectiveYMax = yMin + len - 1;
        Arrays.fill(scratchTypes, 0, len, (byte) 0);
        sampleColumn(wx, wz, yMin, effectiveYMax, scratchTypes, planCache);
        return extractColumnSpans(scratchTypes, yMin, effectiveYMax, minThickness, outLo, outHiExcl, outType);
    }

    /**
     * Run-length encodes consecutive identical non-zero cave bytes in {@code colTypes[y - yMin]}
     * for {@code y} in {@code [yMin, yMax]} into half-open vertical intervals {@code [outLo[k], outHiExcl[k])}
     * with type {@code outType[k]}.
     *
     * <p>Byte type conventions (matching {@code NoiseGraphCompiler} and {@code CoarseCaveCarver}):
     * {@code 0} = solid rock, {@code 1} = default cave air, {@code 2} = lush/moss cave air,
     * {@code 3} = crystal/dripstone cave air, {@code 4} = underground water, {@code 20} = underground lava.
     * Air-only runs ({@code 1}, {@code 2}, {@code 3}) thinner than {@code Math.max(1, minAirThickness)} are
     * skipped; water ({@code 4}), lava ({@code 20}), and any other non-zero non-air codes are always preserved.
     * Stops cleanly when output arrays reach capacity.
     */
    public static int extractColumnSpans(
            byte[] colTypes,
            int yMin,
            int yMax,
            int minAirThickness,
            int[] outLo,
            int[] outHiExcl,
            byte[] outType
    ) {
        if (yMax < yMin) {
            return 0;
        }
        int cap = Math.min(outLo.length, Math.min(outHiExcl.length, outType.length));
        int len = Math.min(yMax - yMin + 1, colTypes.length);
        if (cap <= 0 || len <= 0) {
            return 0;
        }
        int effectiveMinAir = Math.max(1, minAirThickness);
        int count = 0;
        int i = 0;
        while (i < len && count < cap) {
            byte t = colTypes[i];
            if (t == 0) {
                i++;
                continue;
            }
            int runStart = i;
            i++;
            while (i < len && colTypes[i] == t) {
                i++;
            }
            int thickness = i - runStart;
            if ((t == 1 || t == 2 || t == 3) && thickness < effectiveMinAir) {
                continue;
            }
            outLo[count] = yMin + runStart;
            outHiExcl[count] = yMin + i;
            outType[count] = t;
            count++;
        }
        return count;
    }
}

