package dev.seedgenlod.render.common;

import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.lod.LodSection;

import javax.annotation.Nullable;
import java.util.Arrays;

/**
 * Clean-room 6-direction Greedy Mesher for 16x16x16 LOD sections.
 * Packs each merged quad into 4 ints (16 bytes, uvec4):
 *   word0: x(4) | y(4) | z(4) | w-1(4) | h-1(4) | faceDir(3) | lodLevel(3)
 *   word1: ARGB tint/color (32-bit)
 *   word2: u0(16) | v0(16)
 *   word3: du(16) | dv(16)
 */
public final class LodGreedyMesher {
    public static final int FACE_POS_X = 0;
    public static final int FACE_NEG_X = 1;
    public static final int FACE_POS_Y = 2;
    public static final int FACE_NEG_Y = 3;
    public static final int FACE_POS_Z = 4;
    public static final int FACE_NEG_Z = 5;

    private static final int SIZE = LodSection.SIZE;

    private static final class MesherScratch {
        final int[] maskColor = new int[SIZE * SIZE];
        final long[] maskUv = new long[SIZE * SIZE];
        final byte[] maskAtten = new byte[SIZE * SIZE];
        final int[] maskSubBox = new int[SIZE * SIZE];
        final int[] secColors = new int[LodSection.VOLUME];
        final long[] secUvs = new long[LodSection.VOLUME];
        final int[] secSubBoxes = new int[LodSection.VOLUME];
        final int[] secBlockIds = new int[LodSection.VOLUME];
        final int[][] planeStorage = new int[6][SIZE * SIZE];
        final int[][] activePlanes = new int[6][];
        final int[] unrefinedBorderMasks = new int[6];
        final byte[][] blPlaneStorage = new byte[6][SIZE * SIZE];
        final byte[][] activeBlPlanes = new byte[6][];
        final byte[][] slPlaneStorage = new byte[6][SIZE * SIZE];
        final byte[][] activeSlPlanes = new byte[6][];
        final byte[] blockLight = new byte[LodSection.VOLUME];
        final byte[] skyLight = new byte[LodSection.VOLUME];
        final short[] bfsQueue = new short[LodSection.VOLUME];
        final boolean[] bfsInQueue = new boolean[LodSection.VOLUME];
        final QuadOut out = new QuadOut();
        final ModelQuadOut modelOut = new ModelQuadOut();

        void reset() {
            out.reset();
            modelOut.reset();
            Arrays.fill(activePlanes, null);
            Arrays.fill(unrefinedBorderMasks, 0);
            Arrays.fill(activeBlPlanes, null);
            Arrays.fill(activeSlPlanes, null);
        }
    }

    private static final ThreadLocal<MesherScratch> SCRATCH = ThreadLocal.withInitial(MesherScratch::new);

    private LodGreedyMesher() {
    }

    public interface ModelQuadProvider {
        @Nullable
        BakedQuadTemplate getQuads(int blockId);
    }

    public static SectionMeshData mesh(LodSection section) {
        return mesh(section, null, null);
    }

    public static SectionMeshData mesh(LodSection section, LodSection[] neighbors) {
        return mesh(section, neighbors, null);
    }

    public static SectionMeshData mesh(
            LodSection section,
            LodSection[] neighbors,
            @Nullable ModelQuadProvider modelProvider
    ) {
        return mesh(section, neighbors, modelProvider, null);
    }

    public static SectionMeshData mesh(
            LodSection section,
            LodSection[] neighbors,
            @Nullable ModelQuadProvider modelProvider,
            @Nullable long[] caveCoveredMask
    ) {
        return mesh(section, neighbors, modelProvider, caveCoveredMask, 0L);
    }

    public static SectionMeshData mesh(
            LodSection section,
            LodSection[] neighbors,
            @Nullable ModelQuadProvider modelProvider,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask
    ) {
        return mesh(section, neighbors, modelProvider, caveCoveredMask, neighborBorderCaveMask, null);
    }

    public static SectionMeshData mesh(
            LodSection section,
            LodSection[] neighbors,
            @Nullable ModelQuadProvider modelProvider,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask,
            @Nullable byte[] topSkyLightBorder
    ) {
        if (section.isEmpty()) {
            return new SectionMeshData(
                    section.lodLevel, section.sx, section.sy, section.sz,
                    new int[0], new int[0], 0, null, 0
            );
        }

        MesherScratch scratch = SCRATCH.get();
        scratch.reset();

        int[][] neighborPlanes = extractNeighborPlanes(neighbors, scratch);
        byte[][] neighborBlockLightPlanes = extractNeighborBlockLightPlanes(neighbors, scratch);
        byte[][] neighborSkyLightPlanes = extractNeighborSkyLightPlanes(neighbors, topSkyLightBorder, scratch);
        int[] maskColor = scratch.maskColor;
        long[] maskUv = scratch.maskUv;
        byte[] maskAtten = scratch.maskAtten;
        int[] maskSubBox = scratch.maskSubBox;
        int[] secColors = scratch.secColors;
        long[] secUvs = scratch.secUvs;
        int[] secSubBoxes = scratch.secSubBoxes;
        int[] secBlockIds = scratch.secBlockIds;
        QuadOut out = scratch.out;
        ModelQuadOut modelOut = scratch.modelOut;

        int lodLevel = section.lodLevel;
        boolean hasSubBoxes;
        boolean hasBlockIds;
        int[] curveQuads;
        synchronized (section) {
            hasSubBoxes = section.hasSubBoxes();
            hasBlockIds = (lodLevel == 0) && section.hasBlockIds();
            curveQuads = lodLevel == 0 ? section.getCurveModelQuads() : null;
            section.extractToScratch(
                    secColors,
                    secUvs,
                    hasSubBoxes ? secSubBoxes : null,
                    hasBlockIds ? secBlockIds : null
            );
        }

        boolean hasThin = false;
        boolean hasSlab = false;
        boolean hasPartial = false;
        boolean hasCross = false;
        boolean hasWater = false;
        boolean sectionHasCaveOpaque = false;
        boolean hasEmissive = false;
        boolean allowSubPasses = (lodLevel <= 1);
        for (int i = 0; i < LodSection.VOLUME; i++) {
            int c = secColors[i];
            if (c == 0 || c == LodSection.SOLID_INTERIOR_SENTINEL) {
                continue;
            }
            int rawTag = (c >>> 24) & 0xFF;
            if (LodSection.isEmissiveTag(rawTag)) {
                hasEmissive = true;
            }
            int tag = LodSection.baseShapeTag(rawTag);
            if (rawTag == LodSection.TAG_CAVE_OPAQUE) sectionHasCaveOpaque = true;
            else if (allowSubPasses && tag == LodSection.TAG_THIN) hasThin = true;
            else if (allowSubPasses && tag == LodSection.TAG_SLAB) hasSlab = true;
            else if (lodLevel == 0 && tag == LodSection.TAG_PARTIAL) hasPartial = true;
            else if (lodLevel == 0 && tag == LodSection.TAG_CROSS) hasCross = true;
            else if (tag == LodSection.TAG_WATER) hasWater = true;
        }

        byte[] sectionSkyLight = null;
        if (section.hasSkyLights()) {
            section.extractSkyLightsToScratch(scratch.skyLight);
            sectionSkyLight = scratch.skyLight;
        }

        byte[] sectionBlockLight = null;
        boolean hasBakedBlockLight = section.hasBlockLights();
        if (hasBakedBlockLight) {
            section.extractBlockLightsToScratch(scratch.blockLight);
            sectionBlockLight = scratch.blockLight;
        }
        if (hasEmissive || hasAnyNeighborEmissive(neighborPlanes) || neighborBlockLightPlanes != null) {
            computeSectionBlockLight(
                    lodLevel, secColors, neighborPlanes, neighborBlockLightPlanes,
                    scratch.blockLight, scratch.bfsQueue, scratch.bfsInQueue, !hasBakedBlockLight);
            sectionBlockLight = scratch.blockLight;
        }

        // Pass 1: Standard full cubes (solid opaque >= 0xF0 except water)
        meshBoxPass(lodLevel, secColors, secUvs, null, neighborPlanes, scratch.unrefinedBorderMasks, 0, 0,
                sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask,
                sectionSkyLight, neighborSkyLightPlanes,
                sectionBlockLight, neighborBlockLightPlanes, maskColor, maskUv, maskAtten, maskSubBox, out);

        // Pass 2: Thin layers (0.125), half slabs (0.5), and 1/16th partial / exact BakedQuad models in lod0
        if (hasThin) {
            meshBoxPass(lodLevel, secColors, secUvs, null, neighborPlanes, scratch.unrefinedBorderMasks, LodSection.TAG_THIN, 1,
                    sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask,
                    sectionSkyLight, neighborSkyLightPlanes,
                    sectionBlockLight, neighborBlockLightPlanes, maskColor, maskUv, maskAtten, maskSubBox, out);
        }
        if (hasSlab) {
            meshBoxPass(lodLevel, secColors, secUvs, null, neighborPlanes, scratch.unrefinedBorderMasks, LodSection.TAG_SLAB, 2,
                    sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask,
                    sectionSkyLight, neighborSkyLightPlanes,
                    sectionBlockLight, neighborBlockLightPlanes, maskColor, maskUv, maskAtten, maskSubBox, out);
        }
        if (hasPartial && lodLevel == 0) {
            emitPartialBoxQuads(secColors, secUvs, secSubBoxes, secBlockIds, hasBlockIds, neighborPlanes,
                    sectionHasCaveOpaque, caveCoveredMask, sectionSkyLight, sectionBlockLight,
                    out, modelProvider, modelOut);
        }
        if (lodLevel == 0 && curveQuads != null && curveQuads.length >= BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD) {
            modelOut.appendRawQuads(curveQuads);
        }

        // Pass 3: Crossed diagonal planes (grass, flowers, saplings, ferns) in lod0 only
        if (hasCross && lodLevel == 0) {
            emitCrossQuads(lodLevel, secColors, secUvs, neighborPlanes, sectionHasCaveOpaque,
                    caveCoveredMask, sectionSkyLight, sectionBlockLight, out);
        }

        // Pass 4: Translucent water surface LAST so riverbed below renders first inside each section
        if (hasWater) {
            meshBoxPass(lodLevel, secColors, secUvs, hasSubBoxes ? secSubBoxes : null, neighborPlanes,
                    scratch.unrefinedBorderMasks, LodSection.TAG_WATER, 0,
                    sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask,
                    sectionSkyLight, neighborSkyLightPlanes,
                    null, null, maskColor, maskUv, maskAtten, maskSubBox, out);
        }

        return new SectionMeshData(
                lodLevel, section.sx, section.sy, section.sz,
                out.toTrimmedArray(), out.toTrimmedSubBoxes(), out.len / 4,
                modelOut.toTrimmedArray(), modelOut.quadCount()
        );
    }

    @Nullable
    private static int[][] extractNeighborPlanes(@Nullable LodSection[] neighbors, MesherScratch scratch) {
        if (neighbors == null) {
            return null;
        }
        int[][] planes = scratch.activePlanes;
        int[] unrefinedMasks = scratch.unrefinedBorderMasks;
        for (int face = 0; face < 6; face++) {
            LodSection adj = face < neighbors.length ? neighbors[face] : null;
            if (adj == null || adj.isEmpty()) {
                planes[face] = null;
                unrefinedMasks[face] = 0;
                continue;
            }
            int[] plane = scratch.planeStorage[face];
            adj.extractBoundarySlice(face, plane);
            planes[face] = plane;
            int uMask = 0;
            if (adj.lodLevel >= 1 && face != FACE_POS_Y && face != FACE_NEG_Y) {
                int rc = adj.getRefinedColCount();
                if (rc > 0 && rc < 256) {
                    synchronized (adj) {
                        for (int u = 0; u < SIZE; u++) {
                            int ax = (face == FACE_POS_X) ? 0 : (face == FACE_NEG_X ? SIZE - 1 : u);
                            int az = (face == FACE_POS_Z) ? 0 : (face == FACE_NEG_Z ? SIZE - 1 : u);
                            if (!adj.isColumnRefined(ax, az)) {
                                uMask |= (1 << u);
                            }
                        }
                    }
                }
            }
            unrefinedMasks[face] = uMask;
        }
        return planes;
    }

    @Nullable
    private static byte[][] extractNeighborBlockLightPlanes(@Nullable LodSection[] neighbors, MesherScratch scratch) {
        if (neighbors == null) {
            return null;
        }
        byte[][] planes = scratch.activeBlPlanes;
        boolean any = false;
        for (int face = 0; face < 6; face++) {
            LodSection adj = face < neighbors.length ? neighbors[face] : null;
            if (adj == null || !adj.hasBlockLights()) {
                planes[face] = null;
                continue;
            }
            byte[] plane = scratch.blPlaneStorage[face];
            adj.extractBlockLightBoundarySlice(face, plane);
            planes[face] = plane;
            any = true;
        }
        return any ? planes : null;
    }

    @Nullable
    private static byte[][] extractNeighborSkyLightPlanes(
            @Nullable LodSection[] neighbors,
            @Nullable byte[] topSkyLightBorder,
            MesherScratch scratch
    ) {
        if (neighbors == null && topSkyLightBorder == null) {
            return null;
        }
        byte[][] planes = scratch.activeSlPlanes;
        boolean any = false;
        for (int face = 0; face < 6; face++) {
            LodSection adj = (neighbors != null && face < neighbors.length) ? neighbors[face] : null;
            if (adj != null && !adj.isEmpty() && adj.hasSkyLights()) {
                byte[] plane = scratch.slPlaneStorage[face];
                adj.extractSkyLightBoundarySlice(face, plane);
                planes[face] = plane;
                any = true;
            } else if (face == FACE_POS_Y && topSkyLightBorder != null) {
                byte[] plane = scratch.slPlaneStorage[face];
                System.arraycopy(topSkyLightBorder, 0, plane, 0, SIZE * SIZE);
                planes[face] = plane;
                any = true;
            } else {
                planes[face] = null;
            }
        }
        return any ? planes : null;
    }

    private static void meshBoxPass(
            int lodLevel,
            int[] secColors,
            long[] secUvs,
            @Nullable int[] secSubBoxes,
            int[][] neighborPlanes,
            int[] unrefinedBorderMasks,
            int targetTag,
            int shapeId,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask,
            @Nullable byte[] sectionSkyLight,
            @Nullable byte[][] neighborSkyLightPlanes,
            @Nullable byte[] sectionBlockLight,
            @Nullable byte[][] neighborBlockLightPlanes,
            int[] maskColor,
            long[] maskUv,
            byte[] maskAtten,
            int[] maskSubBox,
            QuadOut out
    ) {
        int shapeBits = (shapeId & 0x3) << 26;
        boolean trackWaterSubBoxes = (targetTag == LodSection.TAG_WATER && secSubBoxes != null);
        for (int face = 0; face < 6; face++) {
            if (targetTag == LodSection.TAG_WATER && face == FACE_NEG_Y) {
                // Skip water undersides; horizontal sides seal genuine height steps against known air neighbors
                continue;
            }
            boolean capVerticalMerge = shapeId != 0 && face != FACE_POS_Y && face != FACE_NEG_Y;
            int[] adjPlane = neighborPlanes != null ? neighborPlanes[face] : null;
            int unrefinedMask = (neighborPlanes != null && unrefinedBorderMasks != null) ? unrefinedBorderMasks[face] : 0;
            int boundarySlice = (face == FACE_POS_X || face == FACE_POS_Y || face == FACE_POS_Z) ? (SIZE - 1) : 0;
            for (int slice = 0; slice < SIZE; slice++) {
                if (slice == boundarySlice && adjPlane == null
                        && targetTag == LodSection.TAG_WATER && face != FACE_POS_Y) {
                    // Missing same-LOD neighbor across an outer LOD ring edge: suppress curtain into adjacent LOD
                    continue;
                }
                Arrays.fill(maskColor, 0);
                Arrays.fill(maskUv, 0L);
                Arrays.fill(maskAtten, (byte) 0);
                if (trackWaterSubBoxes) {
                    Arrays.fill(maskSubBox, 0);
                }

                for (int v = 0; v < SIZE; v++) {
                    for (int u = 0; u < SIZE; u++) {
                        int x = mapX(face, slice, u, v);
                        int y = mapY(face, slice, u, v);
                        int z = mapZ(face, slice, u, v);

                        int idx = LodSection.index(x, y, z);
                        int color = secColors[idx];
                        if (color == 0) {
                            continue;
                        }
                        int rawColor = color;
                        if (color == LodSection.SOLID_INTERIOR_SENTINEL) {
                            if (targetTag != 0 || shapeId != 0 || slice == boundarySlice || lodLevel > 0) {
                                continue;
                            }
                            // Materialize sentinel as stone if overhang ever left an interior LOD0 face exposed
                            color = 0xFF7D7D7D;
                        }
                        int tag = (color >>> 24) & 0xFF;
                        int baseTag = LodSection.baseShapeTag(tag);
                        if (targetTag == 0) {
                            if (baseTag == LodSection.TAG_CROSS
                                    || baseTag == LodSection.TAG_WATER
                                    || (lodLevel <= 1 && (baseTag == LodSection.TAG_THIN || baseTag == LodSection.TAG_SLAB))
                                    || (lodLevel == 0 && baseTag == LodSection.TAG_PARTIAL)) {
                                continue;
                            }
                        } else if (baseTag != targetTag) {
                            continue;
                        }

                        int neighbor = 0;
                        if (slice == boundarySlice) {
                            if (adjPlane != null) {
                                int adjColor = adjPlane[v * SIZE + u];
                                if (adjColor == 0
                                        && targetTag == LodSection.TAG_WATER
                                        && face != FACE_POS_Y
                                        && (unrefinedMask & (1 << u)) != 0) {
                                    // Unrefined coarse neighbor column across LOD boundary: suppress false water curtain
                                    continue;
                                }
                                int effTag = (rawColor == LodSection.SOLID_INTERIOR_SENTINEL)
                                        ? (sectionHasCaveOpaque ? LodSection.TAG_CAVE_OPAQUE : LodSection.TAG_OPAQUE)
                                        : tag;
                                boolean keepSurfaceSkirt = rawColor != LodSection.SOLID_INTERIOR_SENTINEL
                                        && targetTag == 0
                                        && shapeId == 0
                                        && face != FACE_POS_Y
                                        && face != FACE_NEG_Y
                                        && adjColor != 0
                                        && (hasAirWithin3Above(secColors, adjPlane, neighborPlanes[FACE_POS_Y], x, y, z, u, v)
                                                || ((effTag == LodSection.TAG_CAVE_OPAQUE || sectionHasCaveOpaque
                                                        || ((adjColor >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE)
                                                        && (hasAirWithin3Below(secColors, adjPlane, neighborPlanes[FACE_NEG_Y], x, y, z, u, v)
                                                                || hasAirAdjacentLateral(secColors, adjPlane, face, slice, u, v))));
                                neighbor = keepSurfaceSkirt ? 0 : adjColor;
                            }
                        } else {
                            int nx = x + normalX(face);
                            int ny = y + normalY(face);
                            int nz = z + normalZ(face);
                            neighbor = secColors[LodSection.index(nx, ny, nz)];
                        }

                        if (isFaceVisible(color, neighbor, shapeId, targetTag, face)) {
                            int mIdx = v * SIZE + u;
                            int caveAtten = computeFaceSkyAttenuation(
                                    lodLevel, secColors, neighborPlanes, sectionSkyLight, neighborSkyLightPlanes,
                                    face, x, y, z, rawColor, shapeId,
                                    sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask);
                            int resolvedColor = (rawColor == LodSection.SOLID_INTERIOR_SENTINEL && caveAtten >= 14)
                                    ? ((LodSection.TAG_CAVE_OPAQUE << 24) | 0x626266)
                                    : color;
                            if (sectionBlockLight != null && !LodSection.isEmissiveTag((resolvedColor >>> 24) & 0xFF)) {
                                int faceBl = sampleFaceBlockLight(
                                        lodLevel, secColors, neighborPlanes, neighborBlockLightPlanes,
                                        sectionBlockLight, x, y, z, face, slice, boundarySlice, u, v);
                                int bl = (targetTag != 0)
                                        ? Math.max(sectionBlockLight[idx] & 0xFF, faceBl)
                                        : faceBl;
                                if (bl > 0) {
                                    int clampedBl = Math.max(1, Math.min(14, bl));
                                    resolvedColor = ((0xE0 | clampedBl) << 24) | (resolvedColor & 0x00FFFFFF);
                                }
                            }
                            maskColor[mIdx] = resolvedColor;
                            maskUv[mIdx] = secUvs[idx];
                            int waterAtten = (targetTag == 0) ? computeWaterAttenuationAbove(secColors, neighborPlanes, x, y, z) : 0;
                            int combinedAtten = Math.max(caveAtten, waterAtten);
                            if (((resolvedColor >>> 24) & 0xFF) == LodSection.TAG_FOLIAGE_OPAQUE) {
                                combinedAtten = (combinedAtten >= 12) ? 14 : (combinedAtten & ~0x3);
                            }
                            maskAtten[mIdx] = (byte) combinedAtten;
                            if (trackWaterSubBoxes) {
                                int sb = secSubBoxes[idx];
                                maskSubBox[mIdx] = LodSection.isWaterTopSubBox(sb) ? sb : 0;
                            }
                        }
                    }
                }

                for (int v = 0; v < SIZE; v++) {
                    for (int u = 0; u < SIZE; ) {
                        int mIdx = v * SIZE + u;
                        int color = maskColor[mIdx];
                        if (color == 0) {
                            u++;
                            continue;
                        }
                        long uv = maskUv[mIdx];
                        byte atten = maskAtten[mIdx];
                        int subBox = trackWaterSubBoxes ? maskSubBox[mIdx] : 0;

                        int w = 1;
                        int uLimit = (lodLevel >= 1 && u < 8) ? 8 : SIZE;
                        while (u + w < uLimit
                                && maskColor[v * SIZE + (u + w)] == color
                                && maskUv[v * SIZE + (u + w)] == uv
                                && maskAtten[v * SIZE + (u + w)] == atten
                                && (!trackWaterSubBoxes || maskSubBox[v * SIZE + (u + w)] == subBox)) {
                            w++;
                        }

                        int h = 1;
                        int vLimit = (lodLevel >= 1 && (face == FACE_POS_Y || face == FACE_NEG_Y) && v < 8) ? 8 : SIZE;
                        if (!capVerticalMerge) {
                            outer:
                            while (v + h < vLimit) {
                                for (int k = 0; k < w; k++) {
                                    int checkIdx = (v + h) * SIZE + (u + k);
                                    if (maskColor[checkIdx] != color
                                            || maskUv[checkIdx] != uv
                                            || maskAtten[checkIdx] != atten
                                            || (trackWaterSubBoxes && maskSubBox[checkIdx] != subBox)) {
                                        break outer;
                                    }
                                }
                                h++;
                            }
                        }

                        for (int dy = 0; dy < h; dy++) {
                            for (int dx = 0; dx < w; dx++) {
                                int clearIdx = (v + dy) * SIZE + (u + dx);
                                maskColor[clearIdx] = 0;
                                maskUv[clearIdx] = 0L;
                                maskAtten[clearIdx] = 0;
                                if (trackWaterSubBoxes) {
                                    maskSubBox[clearIdx] = 0;
                                }
                            }
                        }

                        int qx = mapX(face, slice, u, v);
                        int qy = mapY(face, slice, u, v);
                        int qz = mapZ(face, slice, u, v);

                        int word0 = (qx & 0xF)
                                | ((qy & 0xF) << 4)
                                | ((qz & 0xF) << 8)
                                | (((w - 1) & 0xF) << 12)
                                | (((h - 1) & 0xF) << 16)
                                | ((face & 0x7) << 20)
                                | ((lodLevel & 0x7) << 23)
                                | shapeBits
                                | ((atten & 0xF) << 28);

                        out.emit(word0, color, uv, subBox);
                        u += w;
                    }
                }
            }
        }
    }

    private static void emitPartialBoxQuads(
            int[] secColors,
            long[] secUvs,
            int[] secSubBoxes,
            int[] secBlockIds,
            boolean hasBlockIdsFlag,
            int[][] neighborPlanes,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            @Nullable byte[] sectionSkyLight,
            @Nullable byte[] sectionBlockLight,
            QuadOut out,
            @Nullable ModelQuadProvider modelProvider,
            ModelQuadOut modelOut
    ) {
        int shapeBits = 3 << 26;
        boolean hasBlockIds = hasBlockIdsFlag && modelProvider != null;
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    int idx = LodSection.index(x, y, z);
                    int color = secColors[idx];
                    if (LodSection.baseShapeTag((color >>> 24) & 0xFF) != LodSection.TAG_PARTIAL) {
                        continue;
                    }
                    int selfBlockLight = (sectionBlockLight != null) ? (sectionBlockLight[idx] & 0xFF) : 0;
                    if (hasBlockIds) {
                        int blockId = secBlockIds[idx];
                        if (blockId != 0) {
                            BakedQuadTemplate tmpl = modelProvider.getQuads(blockId);
                            if (tmpl != null) {
                                emitTemplateQuads(secColors, neighborPlanes, x, y, z, color, selfBlockLight, tmpl,
                                        sectionHasCaveOpaque, caveCoveredMask, sectionSkyLight, modelOut);
                                if (tmpl.skipPartialSubBox()) {
                                    continue;
                                }
                            }
                        }
                    }
                    long uv = secUvs[idx];
                    int subBox = secSubBoxes[idx];
                    if (subBox == 0) {
                        // Safe default full 1x1x1 bounds if legacy cell lacked packed bounds
                        subBox = (15 << 4) | (15 << 12) | (15 << 20);
                    }
                    int partialCaveAtten = computeFaceSkyAttenuation(
                            secColors, neighborPlanes, sectionSkyLight, null,
                            -1, x, y, z, color, 3,
                            sectionHasCaveOpaque, caveCoveredMask, 0L);
                    int partialAtten = Math.max(partialCaveAtten,
                            computeWaterAttenuationAbove(secColors, neighborPlanes, x, y, z));
                    int emittedColor = color;
                    if (selfBlockLight > 0 && !LodSection.isEmissiveTag((color >>> 24) & 0xFF)) {
                        int clampedBl = Math.max(1, Math.min(14, selfBlockLight));
                        emittedColor = ((0xE0 | clampedBl) << 24) | (color & 0x00FFFFFF);
                    }
                    int base = (x & 0xF) | ((y & 0xF) << 4) | ((z & 0xF) << 8) | shapeBits | ((partialAtten & 0xF) << 28);
                    for (int face = 0; face < 6; face++) {
                        int neighbor = readNeighborColor(secColors, neighborPlanes, x, y, z, face);
                        if (neighbor == 0 || !isFullCubeOpaqueTag((neighbor >>> 24) & 0xFF)) {
                            out.emit(base | ((face & 0x7) << 20), emittedColor, uv, subBox);
                        }
                    }
                }
            }
        }
    }

    private static void emitTemplateQuads(
            int[] secColors,
            int[][] neighborPlanes,
            int lx,
            int ly,
            int lz,
            int voxelColor,
            int blockLight,
            BakedQuadTemplate tmpl,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            @Nullable byte[] sectionSkyLight,
            ModelQuadOut modelOut
    ) {
        int qCount = tmpl.quadCount();
        if (qCount == 0) {
            return;
        }
        float[] c = tmpl.coords20();
        byte[] cull = tmpl.cullFaces();
        byte[] shades = tmpl.shadeBytes();
        byte[] tinted = tmpl.tintedFlags();
        int tintR = (voxelColor >>> 16) & 0xFF;
        int tintG = (voxelColor >>> 8) & 0xFF;
        int tintB = voxelColor & 0xFF;
        int clampedBl = Math.max(0, Math.min(15, blockLight));
        int modelFlags = ((computeFaceSkyAttenuation(
                secColors, neighborPlanes, sectionSkyLight, null,
                -1, lx, ly, lz, voxelColor, 3, sectionHasCaveOpaque, caveCoveredMask, 0L) & 0xF) << 8)
                | (clampedBl & 0xF);
        if (LodSection.isEmissiveTag((voxelColor >>> 24) & 0xFF)) {
            modelFlags |= 0x1000 | 0xF;
        }

        for (int q = 0; q < qCount; q++) {
            int cf = cull[q];
            if (cf >= 0 && cf < 6) {
                int nei = readNeighborColor(secColors, neighborPlanes, lx, ly, lz, cf);
                if (nei != 0 && isFullCubeOpaqueTag((nei >>> 24) & 0xFF)) {
                    continue;
                }
            }
            float shade = (shades[q] & 0xFF) / 255.0f;
            int rgb;
            if (tinted[q] != 0) {
                int r = Math.min(255, Math.round(tintR * shade));
                int g = Math.min(255, Math.round(tintG * shade));
                int b = Math.min(255, Math.round(tintB * shade));
                rgb = 0xFF000000 | (r << 16) | (g << 8) | b;
            } else {
                int v = Math.min(255, Math.round(255.0f * shade));
                rgb = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
            int b = q * BakedQuadTemplate.FLOATS_PER_QUAD;
            modelOut.emitQuad(
                    lx + c[b], ly + c[b + 1], lz + c[b + 2], c[b + 3], c[b + 4],
                    lx + c[b + 5], ly + c[b + 6], lz + c[b + 7], c[b + 8], c[b + 9],
                    lx + c[b + 10], ly + c[b + 11], lz + c[b + 12], c[b + 13], c[b + 14],
                    lx + c[b + 15], ly + c[b + 16], lz + c[b + 17], c[b + 18], c[b + 19],
                    rgb, modelFlags
            );
        }
    }

    private static boolean hasAnyNeighborEmissive(@Nullable int[][] neighborPlanes) {
        if (neighborPlanes == null) {
            return false;
        }
        for (int face = 0; face < 6; face++) {
            int[] plane = neighborPlanes[face];
            if (plane == null) {
                continue;
            }
            for (int i = 0; i < plane.length; i++) {
                int c = plane[i];
                if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL && LodSection.isEmissiveTag((c >>> 24) & 0xFF)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isLightBlockingCube(int c) {
        if (c == 0) {
            return false;
        }
        if (c == LodSection.SOLID_INTERIOR_SENTINEL) {
            return true;
        }
        int tag = (c >>> 24) & 0xFF;
        return LodSection.isLightBlockingOpaqueTag(tag);
    }

    private static void computeSectionBlockLight(
            int lodLevel,
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            @Nullable byte[][] neighborBlockLightPlanes,
            byte[] blockLight,
            short[] queue,
            boolean[] inQueue,
            boolean clearFirst
    ) {
        if (clearFirst) {
            Arrays.fill(blockLight, (byte) 0);
        }
        Arrays.fill(inQueue, false);
        int head = 0;
        int tail = 0;
        int queuedCount = 0;
        final int mask = LodSection.VOLUME - 1;
        int step = Math.min(8, 1 << Math.min(3, lodLevel));

        if (!clearFirst) {
            for (int i = 0; i < LodSection.VOLUME; i++) {
                if ((blockLight[i] & 0xFF) > step && !isLightBlockingCube(secColors[i])) {
                    inQueue[i] = true;
                    queue[tail] = (short) i;
                    tail = (tail + 1) & mask;
                    queuedCount++;
                }
            }
        }

        for (int i = 0; i < LodSection.VOLUME; i++) {
            int c = secColors[i];
            if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL && LodSection.isEmissiveTag((c >>> 24) & 0xFF)) {
                if ((blockLight[i] & 0xFF) < 15) {
                    blockLight[i] = 15;
                    if (!inQueue[i]) {
                        inQueue[i] = true;
                        queue[tail] = (short) i;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
        }

        if (neighborBlockLightPlanes != null && step < 15) {
            for (int face = 0; face < 6; face++) {
                byte[] blPlane = neighborBlockLightPlanes[face];
                if (blPlane == null) {
                    continue;
                }
                int slice = (face == FACE_POS_X || face == FACE_POS_Y || face == FACE_POS_Z) ? (SIZE - 1) : 0;
                for (int v = 0; v < SIZE; v++) {
                    int row = v * SIZE;
                    for (int u = 0; u < SIZE; u++) {
                        int nbl = blPlane[row + u] & 0xFF;
                        if (nbl <= step) {
                            continue;
                        }
                        int boundaryLight = nbl - step;
                        int x = mapX(face, slice, u, v);
                        int y = mapY(face, slice, u, v);
                        int z = mapZ(face, slice, u, v);
                        int idx = LodSection.index(x, y, z);
                        if (!isLightBlockingCube(secColors[idx]) && (blockLight[idx] & 0xFF) < boundaryLight) {
                            blockLight[idx] = (byte) boundaryLight;
                            if (!inQueue[idx]) {
                                inQueue[idx] = true;
                                queue[tail] = (short) idx;
                                tail = (tail + 1) & mask;
                                queuedCount++;
                            }
                        }
                    }
                }
            }
        }

        if (neighborPlanes != null && step < 15) {
            int boundaryLight = Math.max(1, 15 - step);
            for (int face = 0; face < 6; face++) {
                int[] plane = neighborPlanes[face];
                if (plane == null) {
                    continue;
                }
                int slice = (face == FACE_POS_X || face == FACE_POS_Y || face == FACE_POS_Z) ? (SIZE - 1) : 0;
                for (int v = 0; v < SIZE; v++) {
                    for (int u = 0; u < SIZE; u++) {
                        int nc = plane[v * SIZE + u];
                        if (nc == 0 || nc == LodSection.SOLID_INTERIOR_SENTINEL || !LodSection.isEmissiveTag((nc >>> 24) & 0xFF)) {
                            continue;
                        }
                        int x = mapX(face, slice, u, v);
                        int y = mapY(face, slice, u, v);
                        int z = mapZ(face, slice, u, v);
                        int idx = LodSection.index(x, y, z);
                        if (!isLightBlockingCube(secColors[idx]) && (blockLight[idx] & 0xFF) < boundaryLight) {
                            blockLight[idx] = (byte) boundaryLight;
                            if (!inQueue[idx]) {
                                inQueue[idx] = true;
                                queue[tail] = (short) idx;
                                tail = (tail + 1) & mask;
                                queuedCount++;
                            }
                        }
                    }
                }
            }
        }

        while (queuedCount > 0) {
            int idx = queue[head] & 0xFFFF;
            head = (head + 1) & mask;
            queuedCount--;
            inQueue[idx] = false;
            int cur = blockLight[idx] & 0xFF;
            if (cur <= step) {
                continue;
            }
            int nextL = cur - step;
            int x = idx & 0xF;
            int z = (idx >> 4) & 0xF;
            int y = (idx >> 8) & 0xF;

            if (x + 1 < SIZE) {
                int ni = idx + 1;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
            if (x - 1 >= 0) {
                int ni = idx - 1;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
            if (z + 1 < SIZE) {
                int ni = idx + 16;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
            if (z - 1 >= 0) {
                int ni = idx - 16;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
            if (y + 1 < SIZE) {
                int ni = idx + 256;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
            if (y - 1 >= 0) {
                int ni = idx - 256;
                if ((blockLight[ni] & 0xFF) < nextL && !isLightBlockingCube(secColors[ni])) {
                    blockLight[ni] = (byte) nextL;
                    if (!inQueue[ni]) {
                        inQueue[ni] = true;
                        queue[tail] = (short) ni;
                        tail = (tail + 1) & mask;
                        queuedCount++;
                    }
                }
            }
        }
    }

    private static int sampleFaceBlockLight(
            int lodLevel,
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            @Nullable byte[][] neighborBlockLightPlanes,
            byte[] blockLight,
            int x,
            int y,
            int z,
            int face,
            int slice,
            int boundarySlice,
            int u,
            int v
    ) {
        int selfBl = blockLight[LodSection.index(x, y, z)] & 0xFF;
        if (slice != boundarySlice) {
            int nx = x + normalX(face);
            int ny = y + normalY(face);
            int nz = z + normalZ(face);
            return Math.max(selfBl, blockLight[LodSection.index(nx, ny, nz)] & 0xFF);
        }
        int step = Math.min(8, 1 << Math.min(3, lodLevel));
        if (neighborBlockLightPlanes != null && neighborBlockLightPlanes[face] != null) {
            int adjBl = neighborBlockLightPlanes[face][v * SIZE + u] & 0xFF;
            if (adjBl > 0) {
                return Math.max(selfBl, adjBl);
            }
        }
        if (neighborPlanes != null && neighborPlanes[face] != null) {
            int adj = neighborPlanes[face][v * SIZE + u];
            if (adj != 0 && adj != LodSection.SOLID_INTERIOR_SENTINEL && LodSection.isEmissiveTag((adj >>> 24) & 0xFF)) {
                return Math.max(selfBl, Math.max(1, 15 - step));
            }
        }
        int best = 0;
        int[][] deltas = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : deltas) {
            int nu = u + d[0];
            int nv = v + d[1];
            if (nu < 0 || nu >= SIZE || nv < 0 || nv >= SIZE) {
                continue;
            }
            int sx = mapX(face, slice, nu, nv);
            int sy = mapY(face, slice, nu, nv);
            int sz = mapZ(face, slice, nu, nv);
            int idx = LodSection.index(sx, sy, sz);
            int c = secColors[idx];
            if (!isLightBlockingCube(c) || (c != LodSection.SOLID_INTERIOR_SENTINEL && LodSection.isEmissiveTag((c >>> 24) & 0xFF))) {
                best = Math.max(best, blockLight[idx] & 0xFF);
            }
        }
        return Math.max(selfBl, Math.max(0, best - step));
    }

    private static int readNeighborColor(int[] secColors, int[][] neighborPlanes, int x, int y, int z, int face) {
        int nx = x + normalX(face);
        int ny = y + normalY(face);
        int nz = z + normalZ(face);
        if (nx >= 0 && nx < SIZE && ny >= 0 && ny < SIZE && nz >= 0 && nz < SIZE) {
            return secColors[LodSection.index(nx, ny, nz)];
        }
        if (neighborPlanes != null && neighborPlanes[face] != null) {
            int u = (face == FACE_POS_X || face == FACE_NEG_X) ? z : x;
            int v = (face == FACE_POS_Y || face == FACE_NEG_Y) ? z : y;
            return neighborPlanes[face][v * SIZE + u];
        }
        return 0;
    }

    private static void emitCrossQuads(
            int lodLevel,
            int[] secColors,
            long[] secUvs,
            @Nullable int[][] neighborPlanes,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            @Nullable byte[] sectionSkyLight,
            @Nullable byte[] sectionBlockLight,
            QuadOut out
    ) {
        int lodBits = (lodLevel & 0x7) << 23;
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) {
                    int idx = LodSection.index(x, y, z);
                    int color = secColors[idx];
                    if (LodSection.baseShapeTag((color >>> 24) & 0xFF) != LodSection.TAG_CROSS) {
                        continue;
                    }
                    long uv = secUvs[idx];
                    int caveAtten = computeFaceSkyAttenuation(
                            secColors, neighborPlanes, sectionSkyLight, null,
                            -1, x, y, z, color, 0, sectionHasCaveOpaque, caveCoveredMask, 0L);
                    int emittedColor = color;
                    if (sectionBlockLight != null && !LodSection.isEmissiveTag((color >>> 24) & 0xFF)) {
                        int bl = sectionBlockLight[idx] & 0xFF;
                        if (bl > 0) {
                            int clampedBl = Math.max(1, Math.min(14, bl));
                            emittedColor = ((0xE0 | clampedBl) << 24) | (color & 0x00FFFFFF);
                        }
                    }
                    int base = (x & 0xF) | ((y & 0xF) << 4) | ((z & 0xF) << 8)
                            | lodBits | ((caveAtten & 0xF) << 28);
                    out.emit(base | (6 << 20), emittedColor, uv, 0);
                    out.emit(base | (1 << 12) | (6 << 20), emittedColor, uv, 0);
                    out.emit(base | (7 << 20), emittedColor, uv, 0);
                    out.emit(base | (1 << 12) | (7 << 20), emittedColor, uv, 0);
                }
            }
        }
    }

    private static int skyLightToAtten(int skyLight) {
        return Math.max(0, Math.min(14, 15 - skyLight));
    }

    private static int sampleBestAdjacentOpenSkyLight(
            int[] secColors,
            byte[] sectionSkyLight,
            int x,
            int y,
            int z
    ) {
        int best = 0;
        if (x + 1 < SIZE && !isLightBlockingCube(secColors[LodSection.index(x + 1, y, z)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x + 1, y, z)] & 0xFF);
        }
        if (x - 1 >= 0 && !isLightBlockingCube(secColors[LodSection.index(x - 1, y, z)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x - 1, y, z)] & 0xFF);
        }
        if (y + 1 < SIZE && !isLightBlockingCube(secColors[LodSection.index(x, y + 1, z)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x, y + 1, z)] & 0xFF);
        }
        if (y - 1 >= 0 && !isLightBlockingCube(secColors[LodSection.index(x, y - 1, z)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x, y - 1, z)] & 0xFF);
        }
        if (z + 1 < SIZE && !isLightBlockingCube(secColors[LodSection.index(x, y, z + 1)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x, y, z + 1)] & 0xFF);
        }
        if (z - 1 >= 0 && !isLightBlockingCube(secColors[LodSection.index(x, y, z - 1)])) {
            best = Math.max(best, sectionSkyLight[LodSection.index(x, y, z - 1)] & 0xFF);
        }
        return best;
    }

    private static int computeFaceSkyAttenuation(
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            @Nullable byte[] sectionSkyLight,
            @Nullable byte[][] neighborSkyLightPlanes,
            int face,
            int x,
            int y,
            int z,
            int rawSelfColor,
            int shapeId,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask
    ) {
        return computeFaceSkyAttenuation(
                0, secColors, neighborPlanes, sectionSkyLight, neighborSkyLightPlanes,
                face, x, y, z, rawSelfColor, shapeId,
                sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask);
    }

    private static int computeFaceSkyAttenuation(
            int lodLevel,
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            @Nullable byte[] sectionSkyLight,
            @Nullable byte[][] neighborSkyLightPlanes,
            int face,
            int x,
            int y,
            int z,
            int rawSelfColor,
            int shapeId,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask
    ) {
        if (sectionSkyLight == null) {
            return computeCaveAttenuation(
                    lodLevel, secColors, neighborPlanes, face, x, y, z, rawSelfColor,
                    sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask);
        }
        if (face < 0) {
            int sl = sectionSkyLight[LodSection.index(x, y, z)] & 0xFF;
            if (sl == 0 && isLightBlockingCube(rawSelfColor)) {
                sl = sampleBestAdjacentOpenSkyLight(secColors, sectionSkyLight, x, y, z);
            }
            return skyLightToAtten(sl);
        }
        int selfSl = sectionSkyLight[LodSection.index(x, y, z)] & 0xFF;
        int nx = x + normalX(face);
        int ny = y + normalY(face);
        int nz = z + normalZ(face);
        if (nx >= 0 && nx < SIZE && ny >= 0 && ny < SIZE && nz >= 0 && nz < SIZE) {
            int nIdx = LodSection.index(nx, ny, nz);
            int neiSl = sectionSkyLight[nIdx] & 0xFF;
            if (shapeId != 0) {
                return skyLightToAtten(Math.max(selfSl, neiSl));
            }
            if (isLightBlockingCube(secColors[nIdx])) {
                int adjSl = sampleBestAdjacentOpenSkyLight(secColors, sectionSkyLight, x, y, z);
                return skyLightToAtten(Math.max(selfSl, adjSl));
            }
            if (lodLevel >= 2 && neiSl == 0) {
                return computeCaveAttenuation(
                        lodLevel, secColors, neighborPlanes, face, x, y, z, rawSelfColor,
                        sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask);
            }
            return skyLightToAtten(neiSl);
        }
        int u = (face == FACE_POS_X || face == FACE_NEG_X) ? z : x;
        int v = (face == FACE_POS_Y || face == FACE_NEG_Y) ? z : y;
        int adjColor = (neighborPlanes != null && neighborPlanes[face] != null)
                ? neighborPlanes[face][v * SIZE + u] : 0;
        boolean neighborBlocked = adjColor != 0 && isLightBlockingCube(adjColor);
        if (!neighborBlocked && neighborSkyLightPlanes != null && neighborSkyLightPlanes[face] != null) {
            int neiSl = neighborSkyLightPlanes[face][v * SIZE + u] & 0xFF;
            if (lodLevel < 2 || neiSl > 0) {
                return skyLightToAtten(shapeId != 0 ? Math.max(selfSl, neiSl) : neiSl);
            }
        }
        if (face == FACE_POS_Y && !neighborBlocked) {
            int col = (z << 4) | x;
            boolean colCovered = caveCoveredMask != null && (caveCoveredMask[col >>> 6] & (1L << (col & 63))) != 0L;
            return colCovered ? 14 : 0;
        }
        int slice = (face == FACE_POS_X || face == FACE_POS_Y || face == FACE_POS_Z) ? (SIZE - 1) : 0;
        int best = (shapeId != 0) ? selfSl : 0;
        int[][] deltas = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : deltas) {
            int nu = u + d[0];
            int nv = v + d[1];
            if (nu < 0 || nu >= SIZE || nv < 0 || nv >= SIZE) {
                continue;
            }
            int sx = mapX(face, slice, nu, nv);
            int sy = mapY(face, slice, nu, nv);
            int sz = mapZ(face, slice, nu, nv);
            int sIdx = LodSection.index(sx, sy, sz);
            if (!isLightBlockingCube(secColors[sIdx])) {
                int sl = sectionSkyLight[sIdx] & 0xFF;
                if (sl > best) {
                    best = sl;
                }
            }
        }
        if (best > 0) {
            return skyLightToAtten(best);
        }
        if (y == SIZE - 1 && face != FACE_NEG_Y) {
            if (neighborSkyLightPlanes != null && neighborSkyLightPlanes[FACE_POS_Y] != null) {
                return skyLightToAtten(neighborSkyLightPlanes[FACE_POS_Y][z * SIZE + x] & 0xFF);
            }
            if (neighborPlanes == null || neighborPlanes[FACE_POS_Y] == null) {
                int col = (z << 4) | x;
                boolean colCovered = caveCoveredMask != null && (caveCoveredMask[col >>> 6] & (1L << (col & 63))) != 0L;
                return colCovered ? 14 : 0;
            }
        }
        return computeCaveAttenuation(
                lodLevel, secColors, neighborPlanes, face, x, y, z, rawSelfColor,
                sectionHasCaveOpaque, caveCoveredMask, neighborBorderCaveMask);
    }

    private static int computeCaveAttenuation(
            int lodLevel,
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            int face,
            int x,
            int y,
            int z,
            int selfColor,
            boolean sectionHasCaveOpaque,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask
    ) {
        int selfTag = (selfColor >>> 24) & 0xFF;
        boolean isSentinel = (selfColor == LodSection.SOLID_INTERIOR_SENTINEL);
        int col = (z << 4) | x;
        boolean colCovered = caveCoveredMask != null && (caveCoveredMask[col >>> 6] & (1L << (col & 63))) != 0L;

        if (face == FACE_POS_Y && !colCovered) {
            boolean blockedAbove = false;
            for (int ny = y + 1; ny < SIZE; ny++) {
                int c = secColors[LodSection.index(x, ny, z)];
                if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                    blockedAbove = true;
                    break;
                }
            }
            if (!blockedAbove && neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
                int c = neighborPlanes[FACE_POS_Y][z * SIZE + x];
                if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                    blockedAbove = true;
                }
            }
            if (!blockedAbove) {
                return 0;
            }
        }

        if ((face == FACE_POS_X || face == FACE_NEG_X || face == FACE_POS_Z || face == FACE_NEG_Z)
                && isSideFacingOpenSky(lodLevel, face, x, y, z, selfTag, colCovered,
                        secColors, neighborPlanes, caveCoveredMask, neighborBorderCaveMask)) {
            return 0;
        }

        if (selfTag == LodSection.TAG_CAVE_OPAQUE && !isSentinel) {
            return 14;
        }
        if (colCovered) {
            return 14;
        }
        if (LodSection.isTerrainOrWoodOpaqueTag(selfTag) && !isSentinel) {
            int solidAbove = 0;
            for (int ny = y + 1; ny < SIZE; ny++) {
                int c = secColors[LodSection.index(x, ny, z)];
                if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                    if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                        return 14;
                    }
                    solidAbove++;
                }
            }
            if (neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
                int c = neighborPlanes[FACE_POS_Y][z * SIZE + x];
                if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                    if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                        return 14;
                    }
                    solidAbove += 2;
                }
            }
            if (sectionHasCaveOpaque && ((face == FACE_NEG_Y && solidAbove >= 1)
                    || (face != FACE_POS_Y && solidAbove >= 2)
                    || solidAbove >= 4)) {
                return 14;
            }
            return 0;
        }
        for (int f = 0; f < 6; f++) {
            int nc = readNeighborColor(secColors, neighborPlanes, x, y, z, f);
            if (nc != 0 && nc != LodSection.SOLID_INTERIOR_SENTINEL
                    && ((nc >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                return 14;
            }
        }
        boolean sawOpaqueBelow = false;
        for (int ny = y - 1; ny >= 0; ny--) {
            int c = secColors[LodSection.index(x, ny, z)];
            if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                    return 14;
                }
                sawOpaqueBelow = true;
                break;
            }
        }
        if (!sawOpaqueBelow && neighborPlanes != null && neighborPlanes[FACE_NEG_Y] != null) {
            int c = neighborPlanes[FACE_NEG_Y][z * SIZE + x];
            if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                    return 14;
                }
                sawOpaqueBelow = true;
            }
        }
        boolean sawOpaqueAbove = false;
        for (int ny = y + 1; ny < SIZE; ny++) {
            int c = secColors[LodSection.index(x, ny, z)];
            if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                    return 14;
                }
                sawOpaqueAbove = true;
                break;
            }
        }
        if (!sawOpaqueAbove && neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
            int c = neighborPlanes[FACE_POS_Y][z * SIZE + x];
            if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                if (c != LodSection.SOLID_INTERIOR_SENTINEL && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                    return 14;
                }
                sawOpaqueAbove = true;
            }
        }
        if (sectionHasCaveOpaque && sawOpaqueAbove && ((face != FACE_POS_Y && !isSentinel) || (face == FACE_NEG_Y && isSentinel))) {
            return 14;
        }
        if (!sawOpaqueBelow && !sawOpaqueAbove && (isSentinel
                || selfTag == LodSection.TAG_CROSS
                || selfTag == LodSection.TAG_PARTIAL
                || selfTag == LodSection.TAG_THIN
                || selfTag == LodSection.TAG_SLAB)) {
            int x0 = Math.max(0, x - 2), x1 = Math.min(SIZE - 1, x + 2);
            int z0 = Math.max(0, z - 2), z1 = Math.min(SIZE - 1, z + 2);
            for (int ny = 0; ny < SIZE; ny++) {
                int yOff = ny << 8;
                for (int nz = z0; nz <= z1; nz++) {
                    int row = yOff | (nz << 4);
                    for (int nx = x0; nx <= x1; nx++) {
                        int c = secColors[row | nx];
                        if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                                && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                            return 14;
                        }
                    }
                }
            }
            if (neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
                int[] posPlane = neighborPlanes[FACE_POS_Y];
                for (int nz = z0; nz <= z1; nz++) {
                    int row = nz * SIZE;
                    for (int nx = x0; nx <= x1; nx++) {
                        int c = posPlane[row | nx];
                        if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                                && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                            return 14;
                        }
                    }
                }
            }
            if (neighborPlanes != null && neighborPlanes[FACE_NEG_Y] != null) {
                int[] negPlane = neighborPlanes[FACE_NEG_Y];
                for (int nz = z0; nz <= z1; nz++) {
                    int row = nz * SIZE;
                    for (int nx = x0; nx <= x1; nx++) {
                        int c = negPlane[row | nx];
                        if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                                && ((c >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                            return 14;
                        }
                    }
                }
            }
            // Do NOT blindly darken sunlit open-sky cross/partial blocks (> 2 blocks from any cave voxel
            // and with neither overhead roof nor solid ceiling) just because another part of the 16x16x16
            // section has an overhang or cave pocket.
        }
        return 0;
    }

    private static boolean isSideFacingOpenSky(
            int lodLevel,
            int face,
            int x,
            int y,
            int z,
            int selfTag,
            boolean colCovered,
            int[] secColors,
            @Nullable int[][] neighborPlanes,
            @Nullable long[] caveCoveredMask,
            long neighborBorderCaveMask
    ) {
        int nx = x + normalX(face);
        int nz = z + normalZ(face);
        if (nx >= 0 && nx < SIZE && nz >= 0 && nz < SIZE) {
            int ncol = (nz << 4) | nx;
            if (caveCoveredMask != null && (caveCoveredMask[ncol >>> 6] & (1L << (ncol & 63))) != 0L) {
                return false;
            }
            if (neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
                int cAbove = neighborPlanes[FACE_POS_Y][nz * SIZE + nx];
                if (cAbove != 0 && LodSection.isLightBlockingOpaqueTag((cAbove >>> 24) & 0xFF)) {
                    return false;
                }
            }
            for (int ny = y + 1; ny < SIZE; ny++) {
                int c = secColors[LodSection.index(nx, ny, nz)];
                if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                    return false;
                }
            }
            return true;
        }
        int dir = switch (face) {
            case FACE_POS_X -> 0;
            case FACE_NEG_X -> 1;
            case FACE_POS_Z -> 2;
            case FACE_NEG_Z -> 3;
            default -> -1;
        };
        int u = (face == FACE_POS_X || face == FACE_NEG_X) ? z : x;
        if (dir >= 0 && ((neighborBorderCaveMask >>> (dir * 16 + u)) & 1L) != 0L) {
            return false;
        }
        int[] adjPlane = neighborPlanes != null ? neighborPlanes[face] : null;
        if (adjPlane == null) {
            // Coarse LOD2..7 walls with missing neighbor columns are ungenerated horizon edges,
            // never enclosed underground cave walls — keep them lit instead of solid black bands.
            return lodLevel >= 2 || (selfTag != LodSection.TAG_CAVE_OPAQUE && !colCovered);
        }
        if (lodLevel >= 2) {
            // Coarse cliffs next to taller sunlit hills must not darken unless neighbor actually has a cave ceiling.
            return !colCovered;
        }
        for (int ny = y + 1; ny < SIZE; ny++) {
            int c = adjPlane[ny * SIZE + u];
            if (c != 0 && LodSection.isLightBlockingOpaqueTag((c >>> 24) & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isFullCubeOpaqueTag(int tag) {
        return LodSection.isSolidOpaqueTag(tag);
    }

    private static boolean isFaceVisible(int currentColor, int neighborColor, int shapeId, int targetTag, int face) {
        if (neighborColor == 0) {
            return true;
        }
        int neiTag = (neighborColor >>> 24) & 0xFF;
        if (targetTag == LodSection.TAG_WATER) {
            if (face == FACE_NEG_Y) {
                return neighborColor == 0; // Only emit underside if floating in pure air, never coplanar with riverbed
            }
            return neiTag != LodSection.TAG_WATER && !isFullCubeOpaqueTag(neiTag);
        }
        if (shapeId == 0) {
            int curAlpha = (currentColor >>> 24) & 0xFF;
            return curAlpha >= 0xF0 && !isFullCubeOpaqueTag(neiTag);
        }
        if (face == FACE_POS_Y || face == FACE_NEG_Y) {
            return !isFullCubeOpaqueTag(neiTag);
        }
        return !isFullCubeOpaqueTag(neiTag) && neiTag != targetTag;
    }

    private static final class QuadOut {
        int[] data = new int[2048];
        int[] subBoxes = new int[512];
        int len = 0;
        boolean anySubBox = false;

        void reset() {
            len = 0;
            anySubBox = false;
        }

        void emit(int word0, int color, long uv, int subBox) {
            if (len + 4 > data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            int quadIdx = len >>> 2;
            if (quadIdx >= subBoxes.length) {
                subBoxes = Arrays.copyOf(subBoxes, subBoxes.length * 2);
            }
            subBoxes[quadIdx] = subBox;
            if (subBox != 0) {
                anySubBox = true;
            }
            data[len++] = word0;
            data[len++] = color;
            data[len++] = (int) (uv & 0xFFFFFFFFL);
            data[len++] = (int) ((uv >>> 32) & 0xFFFFFFFFL);
        }

        int[] toTrimmedArray() {
            return Arrays.copyOf(data, len);
        }

        @Nullable
        int[] toTrimmedSubBoxes() {
            return anySubBox ? Arrays.copyOf(subBoxes, len >>> 2) : null;
        }
    }

    private static final class ModelQuadOut {
        int[] data = new int[0];
        int len = 0;

        void reset() {
            len = 0;
        }

        void emitQuad(
                float x0, float y0, float z0, float u0, float v0,
                float x1, float y1, float z1, float u1, float v1,
                float x2, float y2, float z2, float u2, float v2,
                float x3, float y3, float z3, float u3, float v3,
                int argbColor,
                int flags
        ) {
            ensureExtra(BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD);
            BakedQuadTemplate.packQuad(
                    data, len,
                    x0, y0, z0, u0, v0,
                    x1, y1, z1, u1, v1,
                    x2, y2, z2, u2, v2,
                    x3, y3, z3, u3, v3,
                    argbColor, flags
            );
            len += BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD;
        }

        void appendRawQuads(@Nullable int[] raw) {
            if (raw == null || raw.length < BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD) {
                return;
            }
            int aligned = (raw.length / BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD)
                    * BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD;
            if (aligned <= 0) {
                return;
            }
            ensureExtra(aligned);
            System.arraycopy(raw, 0, data, len, aligned);
            len += aligned;
        }

        private void ensureExtra(int needed) {
            if (data.length == 0) {
                data = new int[Math.max(BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD * 16, needed)];
                return;
            }
            if (len + needed > data.length) {
                int next = data.length * 2;
                while (len + needed > next) {
                    next *= 2;
                }
                data = Arrays.copyOf(data, next);
            }
        }

        int quadCount() {
            return len / BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD;
        }

        @Nullable
        int[] toTrimmedArray() {
            return len == 0 ? null : Arrays.copyOf(data, len);
        }
    }

    private static int computeWaterAttenuationAbove(
            int[] secColors,
            @javax.annotation.Nullable int[][] neighborPlanes,
            int x,
            int y,
            int z
    ) {
        int waterCount = 0;
        boolean hitTopWithWater = (y == SIZE - 1);
        for (int ny = y + 1; ny < SIZE; ny++) {
            int c = secColors[LodSection.index(x, ny, z)];
            int tag = (c >>> 24) & 0xFF;
            if (tag == LodSection.TAG_WATER) {
                waterCount++;
                if (waterCount >= 7) {
                    return 14;
                }
                hitTopWithWater = (ny == SIZE - 1);
            } else {
                hitTopWithWater = false;
                break;
            }
        }
        if (hitTopWithWater && neighborPlanes != null && neighborPlanes[FACE_POS_Y] != null) {
            int topC = neighborPlanes[FACE_POS_Y][z * SIZE + x];
            if (((topC >>> 24) & 0xFF) == LodSection.TAG_WATER) {
                waterCount += 6;
            }
        }
        return Math.min(14, waterCount * 2);
    }

    private static boolean hasAirWithin3Above(
            int[] secColors,
            int[] adjPlane,
            @javax.annotation.Nullable int[] posYPlane,
            int x,
            int y,
            int z,
            int u,
            int v
    ) {
        for (int dy = 1; dy <= 3; dy++) {
            int ny = y + dy;
            if (ny < SIZE) {
                int c = secColors[LodSection.index(x, ny, z)];
                int a = adjPlane[ny * SIZE + u];
                if (c == 0 || a == 0
                        || !isFullCubeOpaqueTag((c >>> 24) & 0xFF)
                        || !isFullCubeOpaqueTag((a >>> 24) & 0xFF)) {
                    return true;
                }
            } else if (dy == 1) {
                int p = posYPlane != null ? posYPlane[z * SIZE + x] : 0;
                if (p == 0 || !isFullCubeOpaqueTag((p >>> 24) & 0xFF)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAirWithin3Below(
            int[] secColors,
            int[] adjPlane,
            @javax.annotation.Nullable int[] negYPlane,
            int x,
            int y,
            int z,
            int u,
            int v
    ) {
        for (int dy = 1; dy <= 3; dy++) {
            int ny = y - dy;
            if (ny >= 0) {
                int c = secColors[LodSection.index(x, ny, z)];
                int a = adjPlane[ny * SIZE + u];
                if (c == 0 || a == 0
                        || !isFullCubeOpaqueTag((c >>> 24) & 0xFF)
                        || !isFullCubeOpaqueTag((a >>> 24) & 0xFF)) {
                    return true;
                }
            } else if (dy == 1) {
                int p = negYPlane != null ? negYPlane[z * SIZE + x] : 0;
                if (p == 0 || !isFullCubeOpaqueTag((p >>> 24) & 0xFF)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAirAdjacentLateral(
            int[] secColors,
            int[] adjPlane,
            int face,
            int slice,
            int u,
            int v
    ) {
        for (int du = -1; du <= 1; du += 2) {
            int nu = u + du;
            if (nu < 0 || nu >= SIZE) {
                continue;
            }
            int nx = mapX(face, slice, nu, v);
            int ny = mapY(face, slice, nu, v);
            int nz = mapZ(face, slice, nu, v);
            int c = secColors[LodSection.index(nx, ny, nz)];
            int a = adjPlane[v * SIZE + nu];
            if (c == 0 || a == 0
                    || !isFullCubeOpaqueTag((c >>> 24) & 0xFF)
                    || !isFullCubeOpaqueTag((a >>> 24) & 0xFF)) {
                return true;
            }
        }
        return false;
    }

    private static int normalX(int face) {
        return face == FACE_POS_X ? 1 : (face == FACE_NEG_X ? -1 : 0);
    }

    private static int normalY(int face) {
        return face == FACE_POS_Y ? 1 : (face == FACE_NEG_Y ? -1 : 0);
    }

    private static int normalZ(int face) {
        return face == FACE_POS_Z ? 1 : (face == FACE_NEG_Z ? -1 : 0);
    }

    private static int mapX(int face, int slice, int u, int v) {
        return switch (face) {
            case FACE_POS_X, FACE_NEG_X -> slice;
            case FACE_POS_Y, FACE_NEG_Y, FACE_POS_Z, FACE_NEG_Z -> u;
            default -> 0;
        };
    }

    private static int mapY(int face, int slice, int u, int v) {
        return switch (face) {
            case FACE_POS_Y, FACE_NEG_Y -> slice;
            case FACE_POS_X, FACE_NEG_X, FACE_POS_Z, FACE_NEG_Z -> v;
            default -> 0;
        };
    }

    private static int mapZ(int face, int slice, int u, int v) {
        return switch (face) {
            case FACE_POS_Z, FACE_NEG_Z -> slice;
            case FACE_POS_X, FACE_NEG_X -> u;
            case FACE_POS_Y, FACE_NEG_Y -> v;
            default -> 0;
        };
    }

    public record SectionMeshData(
            int lodLevel,
            int sx,
            int sy,
            int sz,
            int[] packedQuads,
            int[] packedSubBoxes,
            int quadCount,
            @Nullable int[] packedModelQuads,
            int modelQuadCount
    ) {
        public SectionMeshData(int lodLevel, int sx, int sy, int sz, int[] packedQuads, int quadCount) {
            this(lodLevel, sx, sy, sz, packedQuads, null, quadCount, null, 0);
        }

        public SectionMeshData(
                int lodLevel,
                int sx,
                int sy,
                int sz,
                int[] packedQuads,
                int[] packedSubBoxes,
                int quadCount
        ) {
            this(lodLevel, sx, sy, sz, packedQuads, packedSubBoxes, quadCount, null, 0);
        }
    }
}
