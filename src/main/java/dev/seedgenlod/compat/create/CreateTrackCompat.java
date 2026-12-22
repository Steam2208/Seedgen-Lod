package dev.seedgenlod.compat.create;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.compat.common.ModCompat;
import dev.seedgenlod.compat.common.ReflectLookup;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Optional Create Track (straight TrackBlock + curved/sloped BezierConnection) 3D sub-voxel model builder.
 * Emits spaced 1/16-tall sleeper ties on the track centerline and two narrow 4/16-wide, 3/16-tall raised
 * steel rail beams on the outer gauge blocks so tracks look like 3D rails instead of flat slabs.
 */
public final class CreateTrackCompat implements ModCompat {
    public static final CreateTrackCompat INSTANCE = new CreateTrackCompat();
    private static final String TRACK_BE_CLASS = "com.simibubi.create.content.trains.track.TrackBlockEntity";
    private static final int TIE_COLOR_UNTEX = (LodSection.TAG_PARTIAL << 24) | 0x008A847C;
    private static final int RAIL_COLOR_UNTEX = (LodSection.TAG_PARTIAL << 24) | 0x005B4B3F;
    private static final int WHITE_PARTIAL = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
    private static final int RAIL_TINTED_PARTIAL = (LodSection.TAG_PARTIAL << 24) | 0x00B8B0A8;

    private static volatile boolean lookupAttempted = false;
    private static volatile Class<?> trackBeClass = null;
    private static volatile Method getConnectionsMethod = null;
    private static volatile Method getLengthMethod = null;
    private static volatile Method getPositionMethod = null;
    private static volatile Method isPrimaryMethod = null;
    private static volatile Field bePositionsField = null;
    private static volatile Method coupleGetFirstMethod = null;
    private static volatile Method coupleGetMethod = null;
    private static volatile Method getBakedSegmentsMethod = null;
    private static volatile Field segLengthField = null;
    private static volatile Field segTieTransformField = null;
    private static volatile Field segRailTransformsField = null;
    private static volatile Method poseMatrixMethod = null;
    private static volatile Method getMaterialMethod = null;
    private static volatile Method getModelHolderMethod = null;
    private static volatile Method holderTieMethod = null;
    private static volatile Method holderLeftMethod = null;
    private static volatile Method holderRightMethod = null;
    private static volatile Method partialGetMethod = null;
    private static volatile Method bakedModelGetQuadsMethod = null;
    private static volatile Method bakedQuadVerticesMethod = null;
    private static volatile Method bakedQuadIsShadeMethod = null;
    private static volatile Method isTiltedMethod = null;
    private static volatile Method getModelDataMethod = null;
    private static volatile Method mcGetInstanceMethod = null;
    private static volatile Method mcIsSameThreadMethod = null;
    private static volatile Method mcGetBlockRendererMethod = null;
    private static volatile Method getBlockModelMethod = null;
    private static volatile Method bakedModelGetQuadsWithDataMethod = null;
    private static volatile Object cutoutMippedRenderType = null;
    private static volatile boolean loggedTiltedInitError = false;
    private static volatile boolean loggedTiltedExtractError = false;

    private static final Matrix4f IDENTITY_MAT = new Matrix4f();
    private static final Map<Object, List<float[]>> PARTIAL_QUAD_CACHE = new IdentityHashMap<>();

    public record CurvedTrackData(Map<Long, int[]> sectionQuads, Set<Long> tiltedPositions) {
        public static final CurvedTrackData EMPTY =
                new CurvedTrackData(Collections.emptyMap(), Collections.emptySet());
    }

    public record TrackVoxel(int x, int y, int z, int color, long atlasUv, int subBox) {
    }

    private CreateTrackCompat() {
    }

    @Override
    public String modId() {
        return "create";
    }

    @Override
    public boolean isAvailable() {
        ensureInit();
        return trackBeClass != null;
    }

    @Override
    public void reset() {
        synchronized (PARTIAL_QUAD_CACHE) {
            PARTIAL_QUAD_CACHE.clear();
        }
    }

    private static boolean isClientDist() {
        try {
            return net.neoforged.fml.loading.FMLEnvironment.dist != null
                    && net.neoforged.fml.loading.FMLEnvironment.dist.isClient();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Map<Long, List<TrackVoxel>> extractTrackVoxels(LevelChunk chunk) {
        if (chunk == null) {
            return Collections.emptyMap();
        }

        long tieUv = 0L;
        long railUv = 0L;
        try {
            tieUv = BlockVisualResolver.resolveAtlasUv(Blocks.SMOOTH_STONE.defaultBlockState());
            railUv = BlockVisualResolver.resolveAtlasUv(Blocks.ANVIL.defaultBlockState());
        } catch (Throwable ignored) {
        }

        Map<Long, List<TrackVoxel>> byChunk = null;

        // 1. Scan straight / placed Create track blocks in sections (multi-block gauge spans 3 blocks wide)
        LevelChunkSection[] sections = chunk.getSections();
        int minSy = chunk.getMinSection();
        int baseWx = chunk.getPos().getMinBlockX();
        int baseWz = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection sec = sections[i];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            int baseWy = (minSy + i) << 4;
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        BlockState state = sec.getBlockState(lx, ly, lz);
                        if (state.isAir() || !BlockPalette.isRailOrTrack(state)) {
                            continue;
                        }
                        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                        if (key == null || !"create".equals(key.getNamespace()) || "fake_track".equals(key.getPath())) {
                            continue;
                        }
                        if (byChunk == null) {
                            byChunk = new HashMap<>();
                        }
                        emitStraightCreateTrack(
                                baseWx + lx, baseWy + ly, baseWz + lz,
                                readTrackShapeName(state),
                                tieUv, railUv, byChunk
                        );
                    }
                }
            }
        }

        // 2. Scan curved / sloped BezierConnections from TrackBlockEntity instances
        if (!chunk.getBlockEntities().isEmpty()) {
            ensureInit();
            Class<?> cls = trackBeClass;
            if (cls != null && getConnectionsMethod != null && getPositionMethod != null) {
                try {
                    for (var be : chunk.getBlockEntities().values()) {
                        if (!cls.isInstance(be)) {
                            continue;
                        }
                        Object connsObj = getConnectionsMethod.invoke(be);
                        if (!(connsObj instanceof Map<?, ?> conns) || conns.isEmpty()) {
                            continue;
                        }
                        for (Object conn : conns.values()) {
                            if (conn == null) {
                                continue;
                            }
                            double len = getLengthMethod != null
                                    ? ((Number) getLengthMethod.invoke(conn)).doubleValue()
                                    : 16.0;
                            int steps = Math.max(4, Math.min(240, (int) Math.ceil(len / 0.45)));
                            Vec3[] centers = new Vec3[steps + 1];
                            for (int s = 0; s <= steps; s++) {
                                double t = (double) s / (double) steps;
                                centers[s] = (Vec3) getPositionMethod.invoke(conn, t);
                            }
                            if (byChunk == null) {
                                byChunk = new HashMap<>();
                            }
                            rasterizeSamplesIntoMap(centers, tieUv, railUv, byChunk);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        return byChunk != null ? byChunk : Collections.emptyMap();
    }

    /**
     * Extracts exact 3D quads for Create BezierConnection curves using Create's own
     * TrackModelHolder PartialModels (tie, leftSegment, rightSegment) and SegmentAngles transforms,
     * plus tilted endpoint TrackBlockEntity models built from ModelData.
     */
    public static CurvedTrackData extractCurvedTrackData(LevelChunk chunk) {
        if (chunk == null || chunk.getBlockEntities().isEmpty()) {
            return CurvedTrackData.EMPTY;
        }
        ensureInit();
        Class<?> cls = trackBeClass;
        if (cls == null || getConnectionsMethod == null || getBakedSegmentsMethod == null
                || getMaterialMethod == null || partialGetMethod == null || bakedModelGetQuadsMethod == null) {
            return CurvedTrackData.EMPTY;
        }

        Map<Long, List<Integer>> sectionIntLists = null;
        Set<Long> tiltedPositions = null;
        BlockState airState = Blocks.AIR.defaultBlockState();
        Vector3f tmp0 = new Vector3f();
        Vector3f tmp1 = new Vector3f();
        Vector3f tmp2 = new Vector3f();
        Vector3f tmp3 = new Vector3f();

        try {
            for (var be : chunk.getBlockEntities().values()) {
                if (!cls.isInstance(be)) {
                    continue;
                }
                boolean allowClientTiltedExtract = isClientDist()
                        && chunk.getLevel() != null
                        && chunk.getLevel().isClientSide();
                if (allowClientTiltedExtract && isTiltedMethod != null && getModelDataMethod != null
                        && mcGetInstanceMethod != null && mcGetBlockRendererMethod != null
                        && getBlockModelMethod != null && bakedModelGetQuadsWithDataMethod != null) {
                    try {
                        if (Boolean.TRUE.equals(isTiltedMethod.invoke(be))) {
                            BlockPos bePos = be.getBlockPos();
                            BlockState beState = be.getBlockState();
                            Object mc = mcGetInstanceMethod.invoke(null);
                            boolean onClientThread = mc != null
                                    && (mcIsSameThreadMethod == null || Boolean.TRUE.equals(mcIsSameThreadMethod.invoke(mc)));
                            Object dispatcher = onClientThread ? mcGetBlockRendererMethod.invoke(mc) : null;
                            Object model = dispatcher != null ? getBlockModelMethod.invoke(dispatcher, beState) : null;
                            Object modelData = model != null ? getModelDataMethod.invoke(be) : null;
                            if (model != null && modelData != null) {
                                List<float[]> tiltedQuads = extractTiltedBlockQuads(model, beState, modelData, null);
                                if (tiltedQuads.isEmpty() && cutoutMippedRenderType != null) {
                                    tiltedQuads = extractTiltedBlockQuads(model, beState, modelData, cutoutMippedRenderType);
                                }
                                if (!tiltedQuads.isEmpty()) {
                                    if (tiltedPositions == null) {
                                        tiltedPositions = new HashSet<>();
                                    }
                                    tiltedPositions.add(bePos.asLong());
                                    if (sectionIntLists == null) {
                                        sectionIntLists = new HashMap<>();
                                    }
                                    emitTransformedQuads(
                                            tiltedQuads, IDENTITY_MAT,
                                            bePos.getX(), bePos.getY(), bePos.getZ(),
                                            tmp0, tmp1, tmp2, tmp3, sectionIntLists);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        if (!loggedTiltedExtractError) {
                            loggedTiltedExtractError = true;
                            SeedgenLodMod.LOGGER.warn("Failed to extract tilted Create TrackBlock model quads", t);
                        }
                    }
                }
                Object connsObj = getConnectionsMethod.invoke(be);
                if (!(connsObj instanceof Map<?, ?> conns) || conns.isEmpty()) {
                    continue;
                }
                for (Object conn : conns.values()) {
                    if (conn == null) {
                        continue;
                    }
                    if (isPrimaryMethod != null && !((Boolean) isPrimaryMethod.invoke(conn))) {
                        continue;
                    }
                    Object beCouple = bePositionsField.get(conn);
                    BlockPos origin = (BlockPos) coupleGetFirstMethod.invoke(beCouple);
                    Object segAngles = getBakedSegmentsMethod.invoke(conn);
                    if (origin == null || segAngles == null) {
                        continue;
                    }
                    int segLen = segLengthField.getInt(segAngles);
                    if (segLen <= 1) {
                        continue;
                    }
                    Object[] tiePoses = (Object[]) segTieTransformField.get(segAngles);
                    Object[] railCouples = (Object[]) segRailTransformsField.get(segAngles);

                    Object material = getMaterialMethod.invoke(conn);
                    Object modelHolder = getModelHolderMethod.invoke(material);
                    List<float[]> tieQuads = getPartialModelQuads(holderTieMethod.invoke(modelHolder), airState);
                    List<float[]> leftQuads = getPartialModelQuads(holderLeftMethod.invoke(modelHolder), airState);
                    List<float[]> rightQuads = getPartialModelQuads(holderRightMethod.invoke(modelHolder), airState);
                    if (tieQuads.isEmpty() && leftQuads.isEmpty() && rightQuads.isEmpty()) {
                        continue;
                    }

                    if (sectionIntLists == null) {
                        sectionIntLists = new HashMap<>();
                    }
                    int ox = origin.getX();
                    int oy = origin.getY();
                    int oz = origin.getZ();

                    for (int i = 1; i < segLen; i++) {
                        if (tiePoses[i] != null && !tieQuads.isEmpty()) {
                            Matrix4f mat = (Matrix4f) poseMatrixMethod.invoke(tiePoses[i]);
                            emitTransformedQuads(tieQuads, mat, ox, oy, oz, tmp0, tmp1, tmp2, tmp3, sectionIntLists);
                        }
                        if (railCouples[i] != null) {
                            Object leftPose = coupleGetMethod.invoke(railCouples[i], Boolean.TRUE);
                            Object rightPose = coupleGetMethod.invoke(railCouples[i], Boolean.FALSE);
                            if (leftPose != null && !leftQuads.isEmpty()) {
                                Matrix4f matL = (Matrix4f) poseMatrixMethod.invoke(leftPose);
                                emitTransformedQuads(leftQuads, matL, ox, oy, oz, tmp0, tmp1, tmp2, tmp3, sectionIntLists);
                            }
                            if (rightPose != null && !rightQuads.isEmpty()) {
                                Matrix4f matR = (Matrix4f) poseMatrixMethod.invoke(rightPose);
                                emitTransformedQuads(rightQuads, matR, ox, oy, oz, tmp0, tmp1, tmp2, tmp3, sectionIntLists);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("CreateTrackCompat extractCurvedTrackData failed", t);
        }

        if ((sectionIntLists == null || sectionIntLists.isEmpty())
                && (tiltedPositions == null || tiltedPositions.isEmpty())) {
            return CurvedTrackData.EMPTY;
        }
        Map<Long, int[]> result = Collections.emptyMap();
        if (sectionIntLists != null && !sectionIntLists.isEmpty()) {
            result = new HashMap<>(sectionIntLists.size());
            for (Map.Entry<Long, List<Integer>> entry : sectionIntLists.entrySet()) {
                List<Integer> list = entry.getValue();
                int[] arr = new int[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    arr[i] = list.get(i);
                }
                result.put(entry.getKey(), arr);
            }
        }
        return new CurvedTrackData(result, tiltedPositions != null ? tiltedPositions : Collections.emptySet());
    }

    public static Map<Long, int[]> extractCurvedTrackQuads(LevelChunk chunk) {
        return extractCurvedTrackData(chunk).sectionQuads();
    }

    private static List<float[]> extractTiltedBlockQuads(
            Object model,
            BlockState beState,
            Object modelData,
            Object renderType
    ) throws Exception {
        List<float[]> tiltedQuads = new ArrayList<>(16);
        RandomSource rand = RandomSource.create(42L);
        for (Direction d : Direction.values()) {
            extractRawQuadsIntoList(
                    bakedModelGetQuadsWithDataMethod.invoke(model, beState, d, rand, modelData, renderType),
                    tiltedQuads);
        }
        extractRawQuadsIntoList(
                bakedModelGetQuadsWithDataMethod.invoke(model, beState, null, rand, modelData, renderType),
                tiltedQuads);
        return tiltedQuads;
    }

    private static List<float[]> getPartialModelQuads(Object partialModel, BlockState airState) {
        if (partialModel == null) {
            return Collections.emptyList();
        }
        synchronized (PARTIAL_QUAD_CACHE) {
            List<float[]> cached = PARTIAL_QUAD_CACHE.get(partialModel);
            if (cached != null) {
                return cached;
            }
        }
        List<float[]> extracted = new ArrayList<>(16);
        try {
            Object bakedModel = partialGetMethod.invoke(partialModel);
            if (bakedModel != null) {
                RandomSource rand = RandomSource.create(42L);
                for (Direction d : Direction.values()) {
                    extractRawQuadsIntoList(bakedModelGetQuadsMethod.invoke(bakedModel, airState, d, rand), extracted);
                }
                extractRawQuadsIntoList(bakedModelGetQuadsMethod.invoke(bakedModel, airState, null, rand), extracted);
            }
        } catch (Throwable ignored) {
        }
        List<float[]> immutable = extracted.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(extracted);
        if (!immutable.isEmpty()) {
            synchronized (PARTIAL_QUAD_CACHE) {
                PARTIAL_QUAD_CACHE.putIfAbsent(partialModel, immutable);
            }
        }
        return immutable;
    }

    private static void extractRawQuadsIntoList(Object listObj, List<float[]> out) throws Exception {
        if (!(listObj instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        for (Object q : list) {
            if (q == null) {
                continue;
            }
            int[] v = (int[]) bakedQuadVerticesMethod.invoke(q);
            if (v == null || v.length < 32) {
                continue;
            }
            boolean isShade = bakedQuadIsShadeMethod == null || ((Boolean) bakedQuadIsShadeMethod.invoke(q));
            float[] data = new float[21];
            for (int i = 0; i < 4; i++) {
                data[i * 5] = Float.intBitsToFloat(v[i * 8]);
                data[i * 5 + 1] = Float.intBitsToFloat(v[i * 8 + 1]);
                data[i * 5 + 2] = Float.intBitsToFloat(v[i * 8 + 2]);
                data[i * 5 + 3] = Float.intBitsToFloat(v[i * 8 + 4]);
                data[i * 5 + 4] = Float.intBitsToFloat(v[i * 8 + 5]);
            }
            data[20] = isShade ? 1.0f : 0.0f;
            out.add(data);
        }
    }

    private static void emitTransformedQuads(
            List<float[]> modelQuads,
            Matrix4f mat,
            int originX,
            int originY,
            int originZ,
            Vector3f p0,
            Vector3f p1,
            Vector3f p2,
            Vector3f p3,
            Map<Long, List<Integer>> sectionIntLists
    ) {
        int[] packedTmp = new int[BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD];
        for (float[] q : modelQuads) {
            mat.transformPosition(q[0], q[1], q[2], p0);
            mat.transformPosition(q[5], q[6], q[7], p1);
            mat.transformPosition(q[10], q[11], q[12], p2);
            mat.transformPosition(q[15], q[16], q[17], p3);

            float wx0 = originX + p0.x, wy0 = originY + p0.y, wz0 = originZ + p0.z;
            float wx1 = originX + p1.x, wy1 = originY + p1.y, wz1 = originZ + p1.z;
            float wx2 = originX + p2.x, wy2 = originY + p2.y, wz2 = originZ + p2.z;
            float wx3 = originX + p3.x, wy3 = originY + p3.y, wz3 = originZ + p3.z;

            float cx = (wx0 + wx1 + wx2 + wx3) * 0.25f;
            float cy = (wy0 + wy1 + wy2 + wy3) * 0.25f;
            float cz = (wz0 + wz1 + wz2 + wz3) * 0.25f;

            int sx = Mth.floor(cx) >> 4;
            int sy = Mth.floor(cy) >> 4;
            int sz = Mth.floor(cz) >> 4;
            float baseX = sx * 16.0f;
            float baseY = sy * 16.0f;
            float baseZ = sz * 16.0f;

            float shade = 1.0f;
            if (q[20] > 0.5f) {
                float ax = wx1 - wx0, ay = wy1 - wy0, az = wz1 - wz0;
                float bx = wx2 - wx0, by = wy2 - wy0, bz = wz2 - wz0;
                float nx = ay * bz - az * by;
                float ny = az * bx - ax * bz;
                float nz = ax * by - ay * bx;
                if (nx * nx + ny * ny + nz * nz < 1e-10f) {
                    bx = wx3 - wx0; by = wy3 - wy0; bz = wz3 - wz0;
                    nx = ay * bz - az * by;
                    ny = az * bx - ax * bz;
                    nz = ax * by - ay * bx;
                }
                shade = BakedQuadTemplate.computeDirectionalShade(nx, ny, nz);
            }
            int vShade = Math.max(1, Math.min(255, Math.round(255.0f * shade)));
            int argb = 0xFF000000 | (vShade << 16) | (vShade << 8) | vShade;

            BakedQuadTemplate.packQuad(
                    packedTmp, 0,
                    wx0 - baseX, wy0 - baseY, wz0 - baseZ, q[3], q[4],
                    wx1 - baseX, wy1 - baseY, wz1 - baseZ, q[8], q[9],
                    wx2 - baseX, wy2 - baseY, wz2 - baseZ, q[13], q[14],
                    wx3 - baseX, wy3 - baseY, wz3 - baseZ, q[18], q[19],
                    argb, 0
            );

            long secKey = LodWorldPyramid.packKey(0, sx, sy, sz);
            List<Integer> dest = sectionIntLists.computeIfAbsent(secKey, k -> new ArrayList<>(256));
            for (int val : packedTmp) {
                dest.add(val);
            }
        }
    }

    private static String readTrackShapeName(BlockState state) {
        for (Property<?> prop : state.getProperties()) {
            if ("shape".equals(prop.getName())) {
                return String.valueOf(state.getValue(prop)).toLowerCase(Locale.ROOT);
            }
        }
        return "zo";
    }

    private static void emitStraightCreateTrack(
            int wx,
            int wy,
            int wz,
            String shape,
            long tieUv,
            long railUv,
            Map<Long, List<TrackVoxel>> byChunk
    ) {
        int tieColor = tieUv != 0L ? WHITE_PARTIAL : TIE_COLOR_UNTEX;
        int railColor = railUv != 0L ? RAIL_TINTED_PARTIAL : RAIL_COLOR_UNTEX;

        boolean alongX = shape.contains("x") || shape.endsWith("e") || shape.endsWith("w");
        boolean diag = shape.equals("pd") || shape.equals("nd");

        if (diag) {
            addVoxel(byChunk, wx, wy, wz, tieColor, tieUv, BlockVisualResolver.packSubBox(2, 0, 2, 14, 1, 14));
            if (shape.equals("pd")) {
                addVoxel(byChunk, wx - 1, wy, wz - 1, railColor, railUv, BlockVisualResolver.packSubBox(9, 0, 9, 15, 3, 15));
                addVoxel(byChunk, wx + 1, wy, wz + 1, railColor, railUv, BlockVisualResolver.packSubBox(1, 0, 1, 7, 3, 7));
            } else {
                addVoxel(byChunk, wx - 1, wy, wz + 1, railColor, railUv, BlockVisualResolver.packSubBox(9, 0, 1, 15, 3, 7));
                addVoxel(byChunk, wx + 1, wy, wz - 1, railColor, railUv, BlockVisualResolver.packSubBox(1, 0, 9, 7, 3, 15));
            }
        } else if (alongX) {
            // Tie bar across Z with 6/16 ballast gap along X; raised 4/16 steel rails at z-1 and z+1
            addVoxel(byChunk, wx, wy, wz, tieColor, tieUv, BlockVisualResolver.packSubBox(3, 0, 0, 13, 1, 16));
            addVoxel(byChunk, wx, wy, wz - 1, railColor, railUv, BlockVisualResolver.packSubBox(0, 0, 11, 16, 3, 15));
            addVoxel(byChunk, wx, wy, wz + 1, railColor, railUv, BlockVisualResolver.packSubBox(0, 0, 1, 16, 3, 5));
        } else {
            // Default along Z: tie bar across X with 6/16 ballast gap along Z; raised 4/16 steel rails at x-1 and x+1
            addVoxel(byChunk, wx, wy, wz, tieColor, tieUv, BlockVisualResolver.packSubBox(0, 0, 3, 16, 1, 13));
            addVoxel(byChunk, wx - 1, wy, wz, railColor, railUv, BlockVisualResolver.packSubBox(11, 0, 0, 15, 3, 16));
            addVoxel(byChunk, wx + 1, wy, wz, railColor, railUv, BlockVisualResolver.packSubBox(1, 0, 0, 5, 3, 16));
        }
    }

    public static void rasterizeSamplesIntoMap(Vec3[] centers, Map<Long, List<TrackVoxel>> byChunk) {
        rasterizeSamplesIntoMap(centers, 0L, 0L, byChunk);
    }

    /**
     * Converts sampled Bezier center points into spaced 1/16th sleeper ties + two 3/16th-tall narrow steel rails.
     */
    public static void rasterizeSamplesIntoMap(
            Vec3[] centers,
            long tieUv,
            long railUv,
            Map<Long, List<TrackVoxel>> byChunk
    ) {
        if (centers == null || centers.length < 2) {
            return;
        }
        int tieColor = tieUv != 0L ? WHITE_PARTIAL : TIE_COLOR_UNTEX;
        int railColor = railUv != 0L ? RAIL_TINTED_PARTIAL : RAIL_COLOR_UNTEX;

        for (int i = 0; i < centers.length; i++) {
            Vec3 p = centers[i];
            if (p == null) {
                continue;
            }
            Vec3 prev = centers[Math.max(0, i - 1)];
            Vec3 next = centers[Math.min(centers.length - 1, i + 1)];
            double dx = next.x - prev.x;
            double dz = next.z - prev.z;
            double horizLen = Math.hypot(dx, dz);
            double sx = horizLen > 1e-4 ? -dz / horizLen : 1.0;
            double sz = horizLen > 1e-4 ? dx / horizLen : 0.0;

            double adx = Math.abs(dx);
            double adz = Math.abs(dz);
            boolean mostlyX = adx > adz * 1.45;
            boolean mostlyZ = adz > adx * 1.45;

            int by = (int) Math.floor(p.y);
            int y0 = Math.max(0, Math.min(12, (int) Math.floor((p.y - by) * 16.0)));

            // 1. Center sleeper tie (height 1/16, spaced so ballast shows through between ties)
            int cbx = (int) Math.floor(p.x);
            int cbz = (int) Math.floor(p.z);
            int tieBox;
            if (mostlyX) {
                tieBox = BlockVisualResolver.packSubBox(3, y0, 0, 13, y0 + 1, 16);
            } else if (mostlyZ) {
                tieBox = BlockVisualResolver.packSubBox(0, y0, 3, 16, y0 + 1, 13);
            } else {
                tieBox = BlockVisualResolver.packSubBox(2, y0, 2, 14, y0 + 1, 14);
            }
            addVoxel(byChunk, cbx, by, cbz, tieColor, tieUv, tieBox);

            // 2. Left & right raised steel rails at ±0.80 blocks from centerline (narrow 4/16 width, 3/16 tall)
            double[] railOffsets = {-0.80, 0.80};
            for (double off : railOffsets) {
                double rxWorld = p.x + sx * off;
                double rzWorld = p.z + sz * off;
                int rbx = (int) Math.floor(rxWorld);
                int rbz = (int) Math.floor(rzWorld);
                int subX = Math.max(0, Math.min(12, (int) Math.round((rxWorld - rbx) * 16.0) - 2));
                int subZ = Math.max(0, Math.min(12, (int) Math.round((rzWorld - rbz) * 16.0) - 2));
                int railBox;
                if (mostlyX) {
                    railBox = BlockVisualResolver.packSubBox(0, y0, subZ, 16, y0 + 3, subZ + 4);
                } else if (mostlyZ) {
                    railBox = BlockVisualResolver.packSubBox(subX, y0, 0, subX + 4, y0 + 3, 16);
                } else {
                    int dSubX = Math.min(11, subX);
                    int dSubZ = Math.min(11, subZ);
                    railBox = BlockVisualResolver.packSubBox(dSubX, y0, dSubZ, dSubX + 5, y0 + 3, dSubZ + 5);
                }
                addVoxel(byChunk, rbx, by, rbz, railColor, railUv, railBox);
            }
        }
    }

    private static void addVoxel(
            Map<Long, List<TrackVoxel>> byChunk,
            int wx,
            int wy,
            int wz,
            int color,
            long uv,
            int subBox
    ) {
        if (subBox == 0) {
            return;
        }
        long cKey = ChunkPos.asLong(wx >> 4, wz >> 4);
        byChunk.computeIfAbsent(cKey, k -> new ArrayList<>())
                .add(new TrackVoxel(wx, wy, wz, color, uv, subBox));
    }

    private static void ensureInit() {
        if (lookupAttempted) {
            return;
        }
        synchronized (CreateTrackCompat.class) {
            if (lookupAttempted) {
                return;
            }
            try {
                Class<?> cls = ReflectLookup.findClass(TRACK_BE_CLASS);
                if (cls == null) {
                    trackBeClass = null;
                    return;
                }
                Method mConns = cls.getMethod("getConnections");
                Class<?> connCls = Class.forName("com.simibubi.create.content.trains.track.BezierConnection");
                Method mLen = connCls.getMethod("getLength");
                Method mPos = connCls.getMethod("getPosition", double.class);
                getConnectionsMethod = mConns;
                getLengthMethod = mLen;
                getPositionMethod = mPos;

                isPrimaryMethod = connCls.getMethod("isPrimary");
                bePositionsField = connCls.getField("bePositions");
                Class<?> coupleCls = Class.forName("net.createmod.catnip.data.Couple");
                coupleGetFirstMethod = coupleCls.getMethod("getFirst");
                coupleGetMethod = coupleCls.getMethod("get", boolean.class);
                getBakedSegmentsMethod = connCls.getMethod("getBakedSegments");
                Class<?> segCls = Class.forName("com.simibubi.create.content.trains.track.BezierConnection$SegmentAngles");
                segLengthField = segCls.getField("length");
                segTieTransformField = segCls.getField("tieTransform");
                segRailTransformsField = segCls.getField("railTransforms");
                Class<?> poseCls = Class.forName("com.mojang.blaze3d.vertex.PoseStack$Pose");
                poseMatrixMethod = poseCls.getMethod("pose");

                getMaterialMethod = connCls.getMethod("getMaterial");
                Class<?> matCls = Class.forName("com.simibubi.create.content.trains.track.TrackMaterial");
                getModelHolderMethod = matCls.getMethod("getModelHolder");
                Class<?> holderCls = Class.forName("com.simibubi.create.content.trains.track.TrackMaterial$TrackModelHolder");
                holderTieMethod = holderCls.getMethod("tie");
                holderLeftMethod = holderCls.getMethod("leftSegment");
                holderRightMethod = holderCls.getMethod("rightSegment");
                Class<?> partialCls = Class.forName("dev.engine_room.flywheel.lib.model.baked.PartialModel");
                partialGetMethod = partialCls.getMethod("get");

                if (isClientDist()) {
                    Class<?> bakedModelCls = Class.forName("net.minecraft.client.resources.model.BakedModel");
                    bakedModelGetQuadsMethod = bakedModelCls.getMethod("getQuads", BlockState.class, Direction.class, RandomSource.class);
                    Class<?> bakedQuadCls = Class.forName("net.minecraft.client.renderer.block.model.BakedQuad");
                    bakedQuadVerticesMethod = bakedQuadCls.getMethod("getVertices");
                    bakedQuadIsShadeMethod = bakedQuadCls.getMethod("isShade");

                    try {
                        isTiltedMethod = cls.getMethod("isTilted");
                        getModelDataMethod = cls.getMethod("getModelData");
                        Class<?> mcCls = Class.forName("net.minecraft.client.Minecraft");
                        mcGetInstanceMethod = mcCls.getMethod("getInstance");
                        mcIsSameThreadMethod = mcCls.getMethod("isSameThread");
                        mcGetBlockRendererMethod = mcCls.getMethod("getBlockRenderer");
                        Class<?> blockRendererCls = Class.forName("net.minecraft.client.renderer.block.BlockRenderDispatcher");
                        getBlockModelMethod = blockRendererCls.getMethod("getBlockModel", BlockState.class);
                        Class<?> modelDataCls = Class.forName("net.neoforged.neoforge.client.model.data.ModelData");
                        Class<?> renderTypeCls = Class.forName("net.minecraft.client.renderer.RenderType");
                        try {
                            cutoutMippedRenderType = renderTypeCls.getMethod("cutoutMipped").invoke(null);
                        } catch (Throwable ignored) {
                        }
                        Method mWithData;
                        try {
                            Class<?> bakedModelExtCls = Class.forName("net.neoforged.neoforge.client.extensions.IBakedModelExtension");
                            mWithData = bakedModelExtCls.getMethod(
                                    "getQuads", BlockState.class, Direction.class, RandomSource.class, modelDataCls, renderTypeCls);
                        } catch (Throwable ignored) {
                            mWithData = bakedModelCls.getMethod(
                                    "getQuads", BlockState.class, Direction.class, RandomSource.class, modelDataCls, renderTypeCls);
                        }
                        bakedModelGetQuadsWithDataMethod = mWithData;
                    } catch (Throwable t) {
                        if (!loggedTiltedInitError) {
                            loggedTiltedInitError = true;
                            SeedgenLodMod.LOGGER.warn("Failed to initialize Create tilted TrackModel reflection", t);
                        }
                    }
                }
                trackBeClass = cls;
            } catch (Throwable ignored) {
                trackBeClass = null;
            } finally {
                lookupAttempted = true;
            }
        }
    }
}
