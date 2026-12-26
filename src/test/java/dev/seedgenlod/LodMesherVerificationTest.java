package dev.seedgenlod;

import dev.seedgenlod.compat.reterraforged.ReTerraForgedCompat;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodGreedyMesher;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockVisualResolver;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;


final class LodMesherVerificationTest {

    @Test
    void greedyMesherCullsSharedBoundaryFacesWithNeighbors() {
        LodSection secA = new LodSection(0, 0, 0, 0);
        LodSection secB = new LodSection(0, 1, 0, 0);
        LodSection secAbove = new LodSection(0, 0, 1, 0);
        int opaqueWater = 0xFF3F76E4;
        for (int z = 0; z < 16; z++) {
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    secA.set(x, y, z, opaqueWater, 100L);
                    secB.set(x, y, z, opaqueWater, 100L);
                    secAbove.set(x, y, z, opaqueWater, 100L);
                }
            }
        }
        LodGreedyMesher.SectionMeshData isolated = LodGreedyMesher.mesh(secA);
        assertEquals(6, isolated.quadCount());

        // Deep underground/underwater (capped above): shared +X and +Y faces are completely culled
        LodSection[] cappedNeighbors = new LodSection[6];
        cappedNeighbors[LodGreedyMesher.FACE_POS_X] = secB;
        cappedNeighbors[LodGreedyMesher.FACE_POS_Y] = secAbove;
        LodGreedyMesher.SectionMeshData deepCulled = LodGreedyMesher.mesh(secA, cappedNeighbors);
        assertEquals(4, deepCulled.quadCount());

        // Surface section (no block above): keeps 3-block top skirt on +X to prevent LOD ring seams, culls bottom 13
        LodSection[] surfaceNeighbors = new LodSection[6];
        surfaceNeighbors[LodGreedyMesher.FACE_POS_X] = secB;
        LodGreedyMesher.SectionMeshData surfaceCulled = LodGreedyMesher.mesh(secA, surfaceNeighbors);
        assertEquals(6, surfaceCulled.quadCount());
    }

    @Test
    void greedyMesherKeepsSolidTopFaceUnderSnowLayerAndCrossPlants() {
        LodSection sec = new LodSection(0, 0, 4, 0);
        int opaqueGrass = (LodSection.TAG_OPAQUE << 24) | 0x0064B245;
        int snowSlab = (LodSection.TAG_THIN << 24) | 0x00FFFFFF;
        int crossGrass = (LodSection.TAG_CROSS << 24) | 0x0064B245;

        sec.set(4, 5, 4, opaqueGrass, 10L);
        sec.set(4, 6, 4, snowSlab, 20L);
        sec.set(8, 5, 8, opaqueGrass, 10L);
        sec.set(8, 6, 8, crossGrass, 30L);

        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, null);
        boolean sawTopAt4 = false;
        boolean sawTopAt8 = false;
        int[] quads = mesh.packedQuads();
        for (int i = 0; i < quads.length; i += 4) {
            int w0 = quads[i];
            int qx = w0 & 0xF;
            int qy = (w0 >>> 4) & 0xF;
            int qz = (w0 >>> 8) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            int shape = (w0 >>> 26) & 0x3;
            if (shape == 0 && face == LodGreedyMesher.FACE_POS_Y && qy == 5) {
                if (qx == 4 && qz == 4) sawTopAt4 = true;
                if (qx == 8 && qz == 8) sawTopAt8 = true;
            }
        }
        assertFalse(!sawTopAt4, "Grass block under snow layer lost its top face");
        assertFalse(!sawTopAt8, "Grass block under cross plant lost its top face");
    }

    @Test
    void greedyMesherTranslucentWaterKeepsRiverbedAndHidesInternalWaterFaces() {
        LodSection sec = new LodSection(0, 0, 3, 0);
        int sandBed = (LodSection.TAG_OPAQUE << 24) | 0x00DBD3A0;
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;

        sec.set(6, 4, 6, sandBed, 10L);
        sec.set(6, 5, 6, water, 20L);
        sec.set(6, 6, 6, water, 20L);

        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, null);
        int riverbedTopIdx = -1;
        int waterTopIdx = -1;
        boolean sawWaterTopAtY5 = false;

        int[] quads = mesh.packedQuads();
        for (int q = 0; q < mesh.quadCount(); q++) {
            int i = q * 4;
            int w0 = quads[i];
            int color = quads[i + 1];
            int qx = w0 & 0xF;
            int qy = (w0 >>> 4) & 0xF;
            int qz = (w0 >>> 8) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            int tag = (color >>> 24) & 0xFF;

            if (qx == 6 && qz == 6 && face == LodGreedyMesher.FACE_POS_Y) {
                if (qy == 4 && tag == LodSection.TAG_OPAQUE) {
                    riverbedTopIdx = q;
                } else if (qy == 5 && tag == LodSection.TAG_WATER) {
                    sawWaterTopAtY5 = true;
                } else if (qy == 6 && tag == LodSection.TAG_WATER) {
                    waterTopIdx = q;
                }
            }
        }
        assertFalse(riverbedTopIdx < 0, "Riverbed top face under translucent water must be visible");
        assertFalse(sawWaterTopAtY5, "Internal water-to-water top face must be culled");
        assertFalse(waterTopIdx < 0, "Exposed water surface must be emitted");
        assertFalse(waterTopIdx <= riverbedTopIdx, "Water pass must emit after opaque riverbed pass");

        // Water directly above a cross plant / partial slab must NOT emit a coplanar -Y bottom face
        LodSection partialBedSec = new LodSection(0, 0, 3, 0);
        partialBedSec.set(2, 4, 2, (LodSection.TAG_SLAB << 24) | 0x00888888, 10L);
        partialBedSec.set(2, 5, 2, water, 20L);
        LodGreedyMesher.SectionMeshData partialMesh = LodGreedyMesher.mesh(partialBedSec, null);
        int[] pq = partialMesh.packedQuads();
        for (int q = 0; q < partialMesh.quadCount(); q++) {
            int i = q * 4;
            int face = (pq[i] >>> 20) & 0x7;
            int qy = (pq[i] >>> 4) & 0xF;
            int tag = (pq[i + 1] >>> 24) & 0xFF;
            if (qy == 5 && tag == LodSection.TAG_WATER && face == LodGreedyMesher.FACE_NEG_Y) {
                fail("Water above non-air slab must not emit coplanar -Y bottom face");
            }
        }
        assertFalse(ReTerraForgedCompat.isPresent(), "ReTerraForged compat must stay disabled when mod is absent");
    }

    @Test
    void partialSubBoxPackingAndGreedyMesherShape3() {
        int lanternBox = BlockVisualResolver.packSubBox(5, 0, 5, 11, 9, 11);
        assertNotEquals(0, lanternBox);
        assertEquals(5, lanternBox & 0xF);
        assertEquals(10, (lanternBox >>> 4) & 0xF);
        assertEquals(0, (lanternBox >>> 8) & 0xF);
        assertEquals(8, (lanternBox >>> 12) & 0xF);
        assertEquals(5, (lanternBox >>> 16) & 0xF);
        assertEquals(10, (lanternBox >>> 20) & 0xF);
        assertEquals(0, BlockVisualResolver.packSubBox(0, 0, 0, 16, 16, 16));

        LodSection sec = new LodSection(0, 0, 4, 0);
        int lanternColor = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
        sec.set(3, 7, 3, lanternColor, 99L, lanternBox);

        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, null);
        assertEquals(6, mesh.quadCount());
        int[] quads = mesh.packedQuads();
        int[] subBoxes = mesh.packedSubBoxes();
        for (int q = 0; q < mesh.quadCount(); q++) {
            int shape = (quads[q * 4] >>> 26) & 0x3;
            assertEquals(3, shape);
            assertEquals(lanternBox, subBoxes[q]);
        }
    }

    @Test
    void bakedQuadTemplateMesherEmitsModelQuadsAndCurveQuadsAndSkipsSubBox() {
        LodSection sec = new LodSection(0, 0, 4, 0);
        int railColor = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
        int trackBlockId = 777;
        sec.set(3, 2, 5, railColor, 0L, BlockVisualResolver.packSubBox(0, 0, 0, 16, 1, 16), trackBlockId);

        int[] curveQuad = new int[BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD];
        BakedQuadTemplate.packQuad(
                curveQuad, 0,
                1.0f, 3.0f, 1.0f, 0.1f, 0.2f,
                2.0f, 3.0f, 1.0f, 0.3f, 0.2f,
                2.0f, 3.2f, 2.0f, 0.3f, 0.4f,
                1.0f, 3.2f, 2.0f, 0.1f, 0.4f,
                0xFFFFFFFF, 0
        );
        sec.setCurveModelQuads(curveQuad);

        float[] tmplCoords = new float[] {
                -0.5f, 0.1f, 0.0f, 0.25f, 0.50f,
                 1.5f, 0.1f, 0.0f, 0.75f, 0.50f,
                 1.5f, 0.1f, 1.0f, 0.75f, 0.75f,
                -0.5f, 0.1f, 1.0f, 0.25f, 0.75f
        };
        BakedQuadTemplate trackTmpl = new BakedQuadTemplate(
                tmplCoords,
                new byte[] { -1 },
                new byte[] { (byte) 255 },
                new byte[] { 0 },
                true
        );

        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, null,
                id -> id == trackBlockId ? trackTmpl : null);

        assertEquals(0, mesh.quadCount(), "Exact BakedQuad model with skipPartialSubBox must suppress coarse sub-box");
        assertEquals(2, mesh.modelQuadCount(), "Should emit 1 translated template quad + 1 Bezier curve quad");
        assertNotNull(mesh.packedModelQuads());
        assertEquals(3.0f + (-0.5f), Float.intBitsToFloat(mesh.packedModelQuads()[0]), 1e-5f);
        assertEquals(2.0f + 0.1f, Float.intBitsToFloat(mesh.packedModelQuads()[1]), 1e-5f);
        assertEquals(0.25f, Float.intBitsToFloat(mesh.packedModelQuads()[3]), 1e-5f);
        assertEquals(0.50f, Float.intBitsToFloat(mesh.packedModelQuads()[16]), 1e-5f);

        LodGreedyMesher.SectionMeshData fallbackMesh = LodGreedyMesher.mesh(sec, null, null);
        assertEquals(6, fallbackMesh.quadCount(), "Without client model provider, voxel must fall back to sub-box");
        assertEquals(1, fallbackMesh.modelQuadCount(), "Curve quads still emit on curve section");
    }

    @Test
    void waterBorderSkipsUnloadedRingWallsAndAttenuatesSubmergedSkyLight() {
        LodSection sec = new LodSection(1, 0, 3, 0);
        int stoneBed = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        int grassDry = (LodSection.TAG_OPAQUE << 24) | 0x0055AA44;
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;

        // Dry column at (4, 8, 4), deep submerged column at (15, 2, 8) touching section +X border
        sec.set(4, 8, 4, grassDry, 10L);
        sec.set(15, 2, 8, stoneBed, 10L);
        for (int y = 3; y <= 14; y++) {
            sec.set(15, y, 8, water, 20L);
        }

        LodGreedyMesher.SectionMeshData missingNeighborMesh = LodGreedyMesher.mesh(sec, null);
        int dryTopAtten = -1;
        int submergedTopAtten = -1;
        boolean sawBoundaryWaterWall = false;
        int[] q = missingNeighborMesh.packedQuads();
        for (int i = 0; i < missingNeighborMesh.quadCount(); i++) {
            int w0 = q[i * 4];
            int color = q[i * 4 + 1];
            int qx = w0 & 0xF;
            int qy = (w0 >>> 4) & 0xF;
            int qz = (w0 >>> 8) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            int atten = (w0 >>> 28) & 0xF;
            int tag = (color >>> 24) & 0xFF;

            if (tag == LodSection.TAG_OPAQUE && face == LodGreedyMesher.FACE_POS_Y) {
                if (qx == 4 && qy == 8 && qz == 4) dryTopAtten = atten;
                if (qx == 15 && qy == 2 && qz == 8) submergedTopAtten = atten;
            }
            if (tag == LodSection.TAG_WATER && qx == 15 && qz == 8 && face == LodGreedyMesher.FACE_POS_X) {
                sawBoundaryWaterWall = true;
            }
        }
        assertEquals(0, dryTopAtten, "Dry surface must retain full sky light (atten=0)");
        assertEquals(14, submergedTopAtten, "Deep submerged ocean bed must attenuate sky light");
        assertFalse(sawBoundaryWaterWall, "Unloaded ring/section border must not emit side water curtain");
    }

    @Test
    void doubleTallCrossPlantsEmitCrossQuadsWithoutCullingGroundOrPromotingToCoarseCubes() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            LodSection sec0 = pyramid.getOrCreateSection(0, 0, 4, 0);
            int grassBlock = (LodSection.TAG_OPAQUE << 24) | 0x00589C3C;
            int tallGrass = (LodSection.TAG_CROSS << 24) | 0x00589C3C;
            sec0.set(4, 2, 4, grassBlock, 0x0001000100010001L);
            sec0.set(4, 3, 4, tallGrass, 0x0002000200020002L); // lower half
            sec0.set(4, 4, 4, tallGrass, 0x0003000300030003L); // upper half

            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec0, null);
            int crossQuads = 0;
            boolean groundTopEmitted = false;
            int[] q = mesh.packedQuads();
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF;
                int qy = (w0 >>> 4) & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                if (face >= 6) {
                    crossQuads++;
                } else if (qx == 4 && qy == 2 && qz == 4 && face == LodGreedyMesher.FACE_POS_Y) {
                    groundTopEmitted = true;
                }
            }
            assertEquals(8, crossQuads, "2 stacked cross-plant halves must emit 8 diagonal cross quads (4 per voxel)");
            assertEquals(true, groundTopEmitted, "Cross plants must not cull the grass_block top face below them");

            // Verify upward downsampling does not turn double-tall cross plants into coarse opaque cubes
            LodSection col = pyramid.getOrCreateSection(0, 0, 4, 0);
            int upperColor = LodSection.TAG_CROSS << 24 | 0x00589C3C;
            col.set(0, 1, 0, upperColor, 1L);
            col.set(0, 2, 0, upperColor, 1L);
            // Directly invoke ingest chunk path equivalent via downsample check through pyramid propagateUpward
            var propMethod = java.util.Arrays.stream(LodWorldPyramid.class.getDeclaredMethods())
                    .filter(m -> m.getName().equals("propagateUpward"))
                    .findFirst().orElseThrow();
            propMethod.setAccessible(true);
            try {
                propMethod.invoke(pyramid, 0, 0, 4, 0, sec0);
            } catch (Exception e) {
                fail(e);
            }
            LodSection lod1 = pyramid.getSection(1, 0, 2, 0);
            assertNotNull(lod1);
            assertEquals(0, lod1.get(2, 3, 2), "Cross plant in LOD1 sy=2 must not become a coarse opaque block");
        }
    }

    @Test
    void sheerMountainCliffsStaySunlitWithoutCaveBorderShadowBleed() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Solid mountain spire column at x=14..15 across sy=81..82 (Y ~ 1300),
            // plus a small cave voxel far inside at x=4, y=2 (must NOT darken the exterior cliff wall at x=15!)
            LodSection secLower = pyramid.getOrCreateSection(0, 0, 81, 0);
            LodSection secUpper = pyramid.getOrCreateSection(0, 0, 82, 0);
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
            for (int y = 0; y < 16; y++) {
                for (int x = 12; x <= 15; x++) {
                    secLower.set(x, y, 8, stone, 10L);
                    secUpper.set(x, y, 8, stone, 10L);
                }
            }
            secLower.set(4, 2, 8, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);

            long[] coverMask = pyramid.computeCaveCoveredColumnMask(0, 0, 81, 0);
            LodSection[] neighbors = new LodSection[6];
            neighbors[LodGreedyMesher.FACE_POS_Y] = secUpper;
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(secLower, neighbors, null, coverMask);

            boolean checkedCliffFace = false;
            int[] q = mesh.packedQuads();
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                int atten = (w0 >>> 28) & 0xF;
                if (qx == 15 && qz == 8 && face == LodGreedyMesher.FACE_POS_X) {
                    assertEquals(0, atten, "Sunlit sheer mountain cliff wall must keep skyAtten=0");
                    checkedCliffFace = true;
                }
            }
            assertEquals(true, checkedCliffFace, "Must emit exposed cliff wall quad at x=15");
        }
    }

    @Test
    void lod2AndCoarserMergeThinAndSlabDirectlyIntoFullCubePass() {
        LodSection lod2 = new LodSection(2, 0, 2, 0);
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        int snowThin = (LodSection.TAG_THIN << 24) | 0x00FFFFFF;
        int slab = (LodSection.TAG_SLAB << 24) | 0x00AAAAAA;
        lod2.set(3, 4, 3, stone, 10L);
        lod2.set(3, 5, 3, snowThin, 20L);
        lod2.set(4, 5, 3, slab, 30L);

        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(lod2);
        boolean foundMergedTop = false;
        for (int q = 0; q < mesh.quadCount(); q++) {
            int w0 = mesh.packedQuads()[q * 4];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int shape = (w0 >>> 26) & 0x3;
            int face = (w0 >>> 20) & 0x7;
            assertEquals(0, shape, "LOD2+ must merge thin/slab into fast full-cube pass instead of micro-sliver passes");
            if (qx == 3 && qy == 5 && qz == 3 && face == LodGreedyMesher.FACE_POS_Y) {
                foundMergedTop = true;
            }
        }
        assertEquals(true, foundMergedTop, "LOD2 thin snow layer must still render its top face in full-cube pass");
    }

    @Test
    void treeCanopyAndTrunkKeepSoftVanillaSkyLightWithoutCaveBlackening() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int grass = (LodSection.TAG_OPAQUE << 24) | 0x005C8D3E;
            int log = (LodSection.TAG_OPAQUE << 24) | 0x006E5538;
            int leaves = (LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x003F7A28;
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
            int caveFloor = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555;

            int[] sec4Colors = new int[LodSection.VOLUME];
            long[] sec4Uvs = new long[LodSection.VOLUME];
            // Ground at y=4, enclosed stone cavern at y=0..3 under thick stone roof at y=3..4 (x=1..3, z=1..3)
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sec4Colors[LodSection.index(x, 4, z)] = grass;
                    sec4Uvs[LodSection.index(x, 4, z)] = 10L;
                }
            }
            for (int z = 1; z <= 3; z++) {
                for (int x = 1; x <= 3; x++) {
                    sec4Colors[LodSection.index(x, 0, z)] = caveFloor;
                    sec4Uvs[LodSection.index(x, 0, z)] = 10L;
                    sec4Colors[LodSection.index(x, 3, z)] = stone;
                    sec4Uvs[LodSection.index(x, 3, z)] = 10L;
                }
            }
            for (int z = 1; z <= 3; z++) {
                sec4Colors[LodSection.index(1, 1, z)] = stone;
                sec4Colors[LodSection.index(1, 2, z)] = stone;
                sec4Colors[LodSection.index(3, 1, z)] = stone;
                sec4Colors[LodSection.index(3, 2, z)] = stone;
            }
            for (int x = 1; x <= 3; x++) {
                sec4Colors[LodSection.index(x, 1, 1)] = stone;
                sec4Colors[LodSection.index(x, 2, 1)] = stone;
                sec4Colors[LodSection.index(x, 1, 3)] = stone;
                sec4Colors[LodSection.index(x, 2, 3)] = stone;
            }

            // Birch/oak tree centered at (8, 5..14, 8): 5-block tall trunk + 5-block thick foliage canopy
            for (int y = 5; y <= 9; y++) {
                sec4Colors[LodSection.index(8, y, 8)] = log;
                sec4Uvs[LodSection.index(8, y, 8)] = 20L;
            }
            for (int y = 9; y <= 13; y++) {
                for (int z = 6; z <= 10; z++) {
                    for (int x = 6; x <= 10; x++) {
                        if (x == 8 && z == 8 && y == 9) continue;
                        sec4Colors[LodSection.index(x, y, z)] = leaves;
                        sec4Uvs[LodSection.index(x, y, z)] = 30L;
                    }
                }
            }

            var colorMap = new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<int[]>();
            colorMap.put(4, sec4Colors);
            var skyMap = dev.seedgenlod.lod.LodSkyLightSolver.solveColumnSkyLight(colorMap, 4, 4);
            byte[] solvedSky = skyMap.get(4);
            assertNotNull(solvedSky);

            // Air under canopy next to trunk must keep soft vanilla skylight (not 0), deep cavern must be 0
            int skyNextToTrunk = solvedSky[LodSection.index(7, 6, 8)] & 0xFF;
            int skyInsideCave = solvedSky[LodSection.index(2, 1, 2)] & 0xFF;
            assertEquals(true, skyNextToTrunk >= 9 && skyNextToTrunk <= 14,
                    "Air under tree canopy must keep soft vanilla skylight (9..14), got " + skyNextToTrunk);
            assertEquals(0, skyInsideCave, "Enclosed underground cavern must stay skyLight=0");

            LodSection sec4 = pyramid.getOrCreateSection(0, 0, 4, 0);
            sec4.fillFromArray(sec4Colors, sec4Uvs);
            sec4.setSkyLightGrid(solvedSky);

            assertNull(pyramid.computeCaveCoveredColumnMask(0, 0, 4, 0),
                    "Foliage canopy (TAG_FOLIAGE_OPAQUE) must NOT trigger caveCoveredColumnMask");

            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec4);
            boolean checkedTrunk = false;
            boolean checkedGroundUnderTree = false;
            boolean checkedCave = false;
            int[] q = mesh.packedQuads();
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
                int w = ((w0 >>> 12) & 0xF) + 1;
                int h = ((w0 >>> 16) & 0xF) + 1;
                int face = (w0 >>> 20) & 0x7;
                int atten = (w0 >>> 28) & 0xF;

                if (qx == 8 && qz == 8 && qy <= 6 && qy + h > 6 && face != LodGreedyMesher.FACE_POS_Y && face != LodGreedyMesher.FACE_NEG_Y) {
                    assertEquals(true, atten <= 6, "Tree trunk under canopy must have soft shade (atten <= 6), got " + atten);
                    checkedTrunk = true;
                }
                if (face == LodGreedyMesher.FACE_POS_Y && qy == 4 && qx <= 7 && qx + w > 7 && qz <= 8 && qz + h > 8) {
                    assertEquals(true, atten <= 6, "Grass under tree canopy must not turn cave-black, got " + atten);
                    checkedGroundUnderTree = true;
                }
                if (face == LodGreedyMesher.FACE_POS_Y && qy == 0 && qx <= 2 && qx + w > 2 && qz <= 2 && qz + h > 2) {
                    assertEquals(14, atten, "Enclosed cave floor must remain dark (skyAtten=14)");
                    checkedCave = true;
                }
            }
            assertEquals(true, checkedTrunk && checkedGroundUnderTree && checkedCave,
                    "Must verify trunk shade, ground shade under canopy, and dark enclosed cave");
        }
    }

    @Test
    void coarseWaterPreservesExactLakeElevationAcrossLodPropagationAndMeshing() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // LOD0 section at (0, 6, 0) covers Y = 96..111:
            // sand lakebed at wy = 103 (ly = 7), shallow 1-block lake water at wy = 104 (ly = 8 -> surface 105),
            // and a neighbor water step at wy = 105 (ly = 9 -> surface 106) so we also verify separate merge heights.
            LodSection sec0 = pyramid.getOrCreateSection(0, 0, 6, 0);
            int sand = (LodSection.TAG_OPAQUE << 24) | 0x00D8CB9A;
            int water = (LodSection.TAG_WATER << 24) | 0x002E64B8;
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    int bedIdx = LodSection.index(x, 7, z);
                    colors[bedIdx] = sand;
                    uvs[bedIdx] = 10L;
                    int watIdx = LodSection.index(x, 8, z);
                    colors[watIdx] = water;
                    uvs[watIdx] = 20L;
                }
            }
            for (int z = 0; z < 2; z++) {
                for (int x = 4; x < 6; x++) {
                    int bedIdx = LodSection.index(x, 7, z);
                    colors[bedIdx] = sand;
                    uvs[bedIdx] = 10L;
                    for (int y = 8; y <= 9; y++) {
                        int watIdx = LodSection.index(x, y, z);
                        colors[watIdx] = water;
                        uvs[watIdx] = 20L;
                    }
                }
            }
            sec0.fillFromArray(colors, uvs);
            var propMethod = java.util.Arrays.stream(LodWorldPyramid.class.getDeclaredMethods())
                    .filter(m -> m.getName().equals("propagateUpward"))
                    .findFirst().orElseThrow();
            propMethod.setAccessible(true);
            try {
                propMethod.invoke(pyramid, 0, 0, 6, 0, sec0);
            } catch (Exception e) {
                fail(e);
            }

            // Check LOD1 (scaleY=2, sy=3 -> Y=96..127, local y=4 covers 104..105)
            LodSection lod1 = pyramid.getSection(1, 0, 3, 0);
            assertNotNull(lod1);
            int l1Lake = lod1.get(0, 4, 0);
            assertEquals(LodSection.TAG_WATER, (l1Lake >>> 24) & 0xFF,
                    "1-block-deep lake at y=104 over sand at y=103 must stay TAG_WATER in LOD1");
            int l1LakeSub = lod1.getSubBox(0, 4, 0);
            assertEquals(true, LodSection.isWaterTopSubBox(l1LakeSub));
            assertEquals(1, LodSection.decodeWaterTopBlocks(l1LakeSub, 2),
                    "LOD1 lake voxel [104..106) must record exact surface at +1 -> 105");
            assertEquals(0, lod1.getSubBox(2, 4, 0),
                    "LOD1 water reaching wy=105 (top=106) fills full coarse voxel -> subBox=0");

            // Check LOD2 (scaleY=4, sy=1 -> Y=64..127, local y=10 covers 104..107)
            LodSection lod2 = pyramid.getSection(2, 0, 1, 0);
            assertNotNull(lod2);
            int l2Lake = lod2.get(0, 10, 0);
            assertEquals(LodSection.TAG_WATER, (l2Lake >>> 24) & 0xFF,
                    "Shallow elevated lake must remain TAG_WATER after propagation to LOD2");
            assertEquals(1, LodSection.decodeWaterTopBlocks(lod2.getSubBox(0, 10, 0), 4),
                    "LOD2 lake voxel [104..108) must preserve exact surface +1 -> 105");

            // Check greedy meshing splits distinct water heights, skips outer-border curtains & undersides,
            // and seals internal height steps against known air neighbors.
            LodGreedyMesher.SectionMeshData lod1Mesh = LodGreedyMesher.mesh(lod1);
            int flatLakeTopQuads = 0;
            int stepWaterTopQuads = 0;
            int stepSideQuads = 0;
            int[] q = lod1Mesh.packedQuads();
            int[] sb = lod1Mesh.packedSubBoxes();
            assertNotNull(sb);
            for (int i = 0; i < lod1Mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                int tag = (q[i * 4 + 1] >>> 24) & 0xFF;
                if (tag == LodSection.TAG_WATER) {
                    assertNotEquals(LodGreedyMesher.FACE_NEG_Y, face,
                            "Water must never emit bottom/underside faces");
                    if (face == LodGreedyMesher.FACE_NEG_X) {
                        assertNotEquals(0, qx, "Outer missing-neighbor border must suppress water curtains");
                    }
                    if (face == LodGreedyMesher.FACE_NEG_Z) {
                        assertNotEquals(0, qz, "Outer missing-neighbor border must suppress water curtains");
                    }
                    if (face == LodGreedyMesher.FACE_POS_Y) {
                        if (sb[i] == LodSection.encodeWaterTopSubBox(1, 2)) {
                            flatLakeTopQuads++;
                        } else if (sb[i] == 0) {
                            stepWaterTopQuads++;
                        }
                    } else {
                        stepSideQuads++;
                    }
                }
            }
            assertEquals(1, flatLakeTopQuads, "2x2 lake sheet at y=105 must greedy-merge into 1 quad with WATER subBox");
            assertEquals(1, stepWaterTopQuads, "Adjacent y=106 water must stay in a separate quad");
            assertEquals(true, stepSideQuads > 0, "Internal water height steps against known air must seal without black gaps");
        }
    }

    @Test
    void flatWaterSurroundedBySameLevelWaterAndShoreEmitsOnlyTopFacesAcrossLods() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int water = (LodSection.TAG_WATER << 24) | 0x002E64B8;
            int sand = (LodSection.TAG_OPAQUE << 24) | 0x00D8CB9A;
            int[] centerC = new int[LodSection.VOLUME];
            long[] centerU = new long[LodSection.VOLUME];
            int[] centerSb = new int[LodSection.VOLUME];
            int[] eastC = new int[LodSection.VOLUME];
            long[] eastU = new long[LodSection.VOLUME];
            int[] eastSb = new int[LodSection.VOLUME];

            int seaSub = LodSection.encodeSurfaceWaterTopSubBox(62, 15, 4, 63); // LOD2 y=15 covers [60..63]
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int bed = LodSection.index(x, 14, z);
                    centerC[bed] = sand; centerU[bed] = 10L;
                    eastC[bed] = sand; eastU[bed] = 10L;
                    int idx = LodSection.index(x, 15, z);
                    if (x == 0 || z == 0 || z == 15) {
                        centerC[idx] = sand; centerU[idx] = 10L;
                    } else {
                        centerC[idx] = water; centerU[idx] = 20L; centerSb[idx] = seaSub;
                    }
                    eastC[idx] = water; eastU[idx] = 20L; eastSb[idx] = seaSub;
                }
            }
            LodSection center = pyramid.getOrCreateSection(2, 0, 0, 0);
            center.fillFromArray(centerC, centerU, centerSb, null);
            LodSection east = pyramid.getOrCreateSection(2, 1, 0, 0);
            east.fillFromArray(eastC, eastU, eastSb, null);

            LodSection[] neighbors = new LodSection[6];
            neighbors[LodGreedyMesher.FACE_POS_X] = east;
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(center, neighbors);
            int waterTops = 0;
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = mesh.packedQuads()[i * 4];
                int face = (w0 >>> 20) & 0x7;
                int tag = (mesh.packedQuads()[i * 4 + 1] >>> 24) & 0xFF;
                if (tag == LodSection.TAG_WATER) {
                    assertEquals(LodGreedyMesher.FACE_POS_Y, face,
                            "Flat water bounded by same-height water and opaque shores must emit only +Y top surfaces");
                    assertEquals(seaSub, mesh.packedSubBoxes()[i]);
                    waterTops++;
                }
            }
            assertEquals(true, waterTops >= 1);
        }
    }

    @Test
    void buriedSentinelNeverEmitsSectionBoundaryOrCoarseWalls() {
        // LOD0 section with buried SOLID_INTERIOR_SENTINEL on x=15 border facing a non-empty neighbor
        // whose x=0 border is empty (e.g. sparse seedgen cave section): must emit zero flat boundary walls.
        LodSection sec = new LodSection(0, 0, -2, 0);
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        Arrays.fill(colors, LodSection.SOLID_INTERIOR_SENTINEL);
        sec.fillFromArray(colors, uvs, null, null);

        LodSection sparseNeighbor = new LodSection(0, 1, -2, 0);
        sparseNeighbor.set(8, 8, 8, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);
        LodSection[] neighbors = new LodSection[6];
        neighbors[LodGreedyMesher.FACE_POS_X] = sparseNeighbor;

        LodGreedyMesher.SectionMeshData lod0Mesh = LodGreedyMesher.mesh(sec, neighbors);
        assertEquals(0, lod0Mesh.quadCount(),
                "SOLID_INTERIOR_SENTINEL must never emit flat section-boundary planes even when adjPlane != null");

        // LOD1 section where half the section is SOLID_INTERIOR_SENTINEL and the other half is culled empty (0):
        LodSection lod1 = new LodSection(1, 0, -1, 0);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 8; x++) {
                    lod1.set(x, y, z, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
                }
            }
        }
        LodGreedyMesher.SectionMeshData lod1Mesh = LodGreedyMesher.mesh(lod1, null);
        assertEquals(0, lod1Mesh.quadCount(),
                "Coarse LOD1+ SOLID_INTERIOR_SENTINEL must never materialize internal walls next to culled quadrants");
    }

    @Test
    void plainOpaqueMeshOmitsSubBoxArrayAndPreservesQuads() {
        try (LodSection sec = new LodSection(0, 0, 4, 0)) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    sec.set(x, 0, z, stone, 10L);
                }
            }
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, null);
            assertEquals(6, mesh.quadCount());
            assertNull(mesh.packedSubBoxes(), "Plain opaque full-cube sections should omit all-zero packedSubBoxes array");
        }
    }

    @Test
    void coarseOuterSideWallWithMissingNeighborIsNotPitchBlack() {
        int caveStone = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x007A7A7A;
        try (LodSection lod7 = new LodSection(7, 0, 0, 0);
             LodSection lod0 = new LodSection(0, 0, 0, 0)) {
            lod7.set(0, 2, 0, caveStone, 0L);
            lod0.set(0, 2, 0, caveStone, 0L);

            LodGreedyMesher.SectionMeshData coarseMesh = LodGreedyMesher.mesh(lod7, null);
            boolean sawLitCoarseSide = false;
            int[] cq = coarseMesh.packedQuads();
            for (int i = 0; i < coarseMesh.quadCount(); i++) {
                int w0 = cq[i * 4];
                int face = (w0 >>> 20) & 0x7;
                int atten = (w0 >>> 28) & 0xF;
                if (face == LodGreedyMesher.FACE_NEG_X) {
                    assertEquals(0, atten, "Coarse LOD7 outer side face with missing neighbor must not be darkened to cave black");
                    sawLitCoarseSide = true;
                }
            }
            assertEquals(true, sawLitCoarseSide);

            LodGreedyMesher.SectionMeshData fineMesh = LodGreedyMesher.mesh(lod0, null);
            int[] fq = fineMesh.packedQuads();
            for (int i = 0; i < fineMesh.quadCount(); i++) {
                int w0 = fq[i * 4];
                int face = (w0 >>> 20) & 0x7;
                int atten = (w0 >>> 28) & 0xF;
                if (face == LodGreedyMesher.FACE_NEG_X) {
                    assertEquals(14, atten, "LOD0 cave voxel with missing neighbor preserves cave attenuation");
                }
            }
        }
    }

    @Test
    void coarseSectionWithZeroSkyLightNextToAirOrWaterRemainsLitWithoutCaveRoof() {
        int caveStone = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00808080;
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;
        try (LodSection lod7 = new LodSection(7, 0, 0, 0)) {
            lod7.set(8, 2, 8, caveStone, 0L);
            lod7.set(9, 2, 8, water, 0L);
            // Force a skyLight grid containing 0 in surrounding air & water (from propagation/cleared cells)
            lod7.setSkyLightGrid(new byte[LodSection.VOLUME]);

            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(lod7, null);
            int[] q = mesh.packedQuads();
            boolean sawLitSideToAir = false;
            boolean sawLitSideToWater = false;
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF;
                int face = (w0 >>> 20) & 0x7;
                int atten = (w0 >>> 28) & 0xF;
                if (qx == 8 && face == LodGreedyMesher.FACE_NEG_X) {
                    assertEquals(0, atten, "Coarse LOD2..7 side facing air with stale skyLight=0 must stay lit when open above");
                    sawLitSideToAir = true;
                }
                if (qx == 8 && face == LodGreedyMesher.FACE_POS_X) {
                    assertEquals(0, atten, "Coarse LOD2..7 side facing water with stale skyLight=0 must stay lit when open above");
                    sawLitSideToWater = true;
                }
            }
            assertEquals(true, sawLitSideToAir);
            assertEquals(true, sawLitSideToWater);
        }
    }

    @Test
    void coarseGreedyMesherRespectsQuadrantMidpointForPerQuadrantSuppression() {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        try (LodSection lod7 = new LodSection(7, 0, 0, 0)) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    lod7.set(x, 3, z, stone, 1L);
                }
            }
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(lod7, null);
            int[] q = mesh.packedQuads();
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int qx = w0 & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int w = ((w0 >>> 12) & 0xF) + 1;
                int h = ((w0 >>> 16) & 0xF) + 1;
                int face = (w0 >>> 20) & 0x7;
                if (face == LodGreedyMesher.FACE_POS_Y || face == LodGreedyMesher.FACE_NEG_Y) {
                    if (qx < 8) assertEquals(true, qx + w <= 8, "Top/bottom coarse quad must not cross x=8");
                    if (qz < 8) assertEquals(true, qz + h <= 8, "Top/bottom coarse quad must not cross z=8");
                } else if (face == LodGreedyMesher.FACE_POS_X || face == LodGreedyMesher.FACE_NEG_X) {
                    if (qz < 8) assertEquals(true, qz + w <= 8, "X-side coarse quad must not cross z=8");
                } else if (face == LodGreedyMesher.FACE_POS_Z || face == LodGreedyMesher.FACE_NEG_Z) {
                    if (qx < 8) assertEquals(true, qx + w <= 8, "Z-side coarse quad must not cross x=8");
                }
            }
        }
    }

    @Test
    void waterBorderSuppressesSideCurtainsIntoUnrefinedNeighborColumns() {
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        try (LodSection sec = new LodSection(1, 0, 3, 0);
             LodSection adjPartial = new LodSection(1, 1, 3, 0)) {
            for (int z = 0; z < 16; z++) {
                sec.set(15, 4, z, water, 20L);
            }
            // Neighbor section is only partially propagated in far quadrant (x=8, z=8), leaving (x=0, z=0..7) unrefined
            adjPartial.set(8, 4, 8, stone, 10L);
            adjPartial.markColumnRefined(8, 8);
            // Explicitly refine (0, 12) with air so refined side-air still emits a wall while unrefined (0, 0..7) does not
            adjPartial.markColumnRefined(0, 12);

            LodSection[] neighbors = new LodSection[6];
            neighbors[LodGreedyMesher.FACE_POS_X] = adjPartial;
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, neighbors);

            int[] q = mesh.packedQuads();
            boolean sawRefinedAirCurtain = false;
            boolean sawUnrefinedCurtain = false;
            for (int i = 0; i < mesh.quadCount(); i++) {
                int w0 = q[i * 4];
                int color = q[i * 4 + 1];
                int qx = w0 & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int w = ((w0 >>> 12) & 0xF) + 1;
                int face = (w0 >>> 20) & 0x7;
                int tag = (color >>> 24) & 0xFF;
                if (tag == LodSection.TAG_WATER && face == LodGreedyMesher.FACE_POS_X && qx == 15) {
                    if (qz < 8) sawUnrefinedCurtain = true;
                    if (qz <= 12 && qz + w > 12) sawRefinedAirCurtain = true;
                }
            }
            assertFalse(sawUnrefinedCurtain, "Unrefined coarse neighbor quadrant must not trigger boundary water curtains");
            assertEquals(true, sawRefinedAirCurtain, "Refined empty neighbor column must still emit water side wall");
        }
    }

}
