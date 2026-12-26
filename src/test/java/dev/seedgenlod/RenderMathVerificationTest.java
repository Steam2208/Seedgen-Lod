package dev.seedgenlod;

import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.compat.iris.IrisLodRenderer;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.DepthRangeMath;
import dev.seedgenlod.render.common.LodViewMath;
import dev.seedgenlod.render.common.ProjectionMath;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.visual.BlockVisualResolver;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

final class RenderMathVerificationTest {

    @Test
    void snappedRingBoxesPartitionSpaceWithoutGapsOrOverlaps() {
        int[] halfExtents = LodViewMath.computeRingHalfExtents(12);
        assertEquals(7, halfExtents.length);
        int[] camPositions = {0, 7, -13, 19, -251, 513};
        for (int camX : camPositions) {
            for (int camZ : camPositions) {
                int[] minX = new int[7], minZ = new int[7], maxX = new int[7], maxZ = new int[7];
                for (int k = 0; k < 7; k++) {
                    int step = 16 << (k + 1);
                    assertEquals(0, halfExtents[k] % step, "Ring " + k + " must align with parent step " + step);
                    int sx = Math.floorDiv(camX, step) * step;
                    int sz = Math.floorDiv(camZ, step) * step;
                    minX[k] = sx - halfExtents[k];
                    minZ[k] = sz - halfExtents[k];
                    maxX[k] = sx + halfExtents[k];
                    maxZ[k] = sz + halfExtents[k];
                }
                int[] probeCoords = {
                        minX[0] - 16, minX[0] - 1, minX[0], minX[0] + 15,
                        maxX[0] - 16, maxX[0] - 1, maxX[0], maxX[0] + 16,
                        maxX[1] - 32, maxX[1] - 1, maxX[1], maxX[1] + 32,
                        maxX[2] - 64, maxX[2] - 1, maxX[2], maxX[2] + 64,
                        maxX[3] - 128, maxX[3] - 1, maxX[3], maxX[3] + 128,
                        maxX[4] - 256, maxX[4] - 1, maxX[4], maxX[4] + 256,
                        maxX[5] - 512, maxX[5] - 1, maxX[5], maxX[5] + 512,
                        maxX[6] - 1024, maxX[6] - 1, maxX[6], maxX[6] + 1024
                };
                for (int wx : probeCoords) {
                    for (int wz : probeCoords) {
                        int activeCount = 0;
                        for (int lod = 0; lod <= LodWorldPyramid.MAX_LOD_LEVEL; lod++) {
                            int cellSize = 16 << lod;
                            int ox = Math.floorDiv(wx, cellSize) * cellSize;
                            int oz = Math.floorDiv(wz, cellSize) * cellSize;
                            boolean inCurr = lod == 7 || (ox >= minX[lod] && ox < maxX[lod] && oz >= minZ[lod] && oz < maxZ[lod]);
                            boolean inPrev = lod > 0 && (ox >= minX[lod - 1] && ox < maxX[lod - 1] && oz >= minZ[lod - 1] && oz < maxZ[lod - 1]);
                            if (inCurr && !inPrev) {
                                activeCount++;
                            }
                        }
                        assertEquals(1, activeCount, "Expected exactly 1 active LOD at (" + wx + "," + wz + ")");
                    }
                }
            }
        }
    }

    @Test
    void extendProjectionDepthPreservesBobAndShakeTransforms() {
        float fov = (float) Math.toRadians(80.0);
        float aspect = 16.0f / 9.0f;
        Matrix4f bob = new Matrix4f()
                .translate(0.12f, -0.08f, 0.0f)
                .rotateZ((float) Math.toRadians(3.5))
                .rotateX((float) Math.toRadians(4.5));

        Matrix4f vanillaProj = new Matrix4f().setPerspective(fov, aspect, 0.05f, 768.0f).mul(bob);
        Matrix4f expectedExt = new Matrix4f().setPerspective(fov, aspect, 1.0f, 12288.0f).mul(bob);

        Matrix4f actualExt = new Matrix4f();
        ProjectionMath.extendProjectionDepth(vanillaProj, 1.0f, 12288.0f, actualExt);

        float[] expArr = new float[16];
        float[] actArr = new float[16];
        expectedExt.get(expArr);
        actualExt.get(actArr);
        for (int i = 0; i < 16; i++) {
            assertEquals(expArr[i], actArr[i], 1e-3f, "Matrix entry " + i);
        }

        // Verify XY NDC matches vanillaProj under bobbing/shake while extending depth beyond vanilla far plane
        Vector4f testPoint = new Vector4f(18.0f, -6.0f, -120.0f, 1.0f);
        Vector4f vanClip = new Vector4f(testPoint).mul(vanillaProj);
        Vector4f extClip = new Vector4f(testPoint).mul(actualExt);
        assertEquals(vanClip.x / vanClip.w, extClip.x / extClip.w, 1e-5f);
        assertEquals(vanClip.y / vanClip.w, extClip.y / extClip.w, 1e-5f);
    }

    @Test
    void irisDepthReprojectionPreservesMonotonicityAndStaysBelowSky() {
        float lodNear = 1.0f;
        float lodFar = 13107.2f;
        float lodHorizon = 8192.0f;
        float vanNear = 0.05f;
        float vanFar = DepthRangeMath.computeExtendedShaderDepthFar(448.0f, (int) lodHorizon, true);

        assertEquals(0.0f, DepthRangeMath.reprojectLodDepthToVanilla(0.0f, lodNear, lodFar, vanNear, vanFar, lodHorizon), 1e-6f);
        assertEquals(1.0f, DepthRangeMath.reprojectLodDepthToVanilla(1.0f, lodNear, lodFar, vanNear, vanFar, lodHorizon), 1e-6f);

        float[] distances = {64.0f, 112.0f, 350.0f, 640.0f, 1408.0f, 3072.0f, 6656.0f, 8192.0f};
        float prevReprojected = -1.0f;
        for (float d : distances) {
            float lodDepth = (lodFar * (d - lodNear)) / (d * (lodFar - lodNear));
            float reprojected = DepthRangeMath.reprojectLodDepthToVanilla(lodDepth, lodNear, lodFar, vanNear, vanFar, lodHorizon);
            assertEquals(true, reprojected > prevReprojected, "Non-monotonic at dist=" + d);
            assertEquals(true, reprojected > 0.0f && reprojected <= 0.999998f, "Sky collision at dist=" + d);
            if (d <= 3072.0f) {
                float exactVanDepth = (vanFar * (d - vanNear)) / (d * (vanFar - vanNear));
                assertEquals(exactVanDepth, reprojected, 1e-5f, "1:1 exact linear depth at dist=" + d);
            }
            if (d <= 1408.0f) {
                float linRecon = (vanNear * vanFar) / (vanFar - reprojected * (vanFar - vanNear));
                assertEquals(d, linRecon, 1.0f, "Cloud/fog distance must stay 1:1 at dist=" + d);
            }
            prevReprojected = reprojected;
        }

        // At typical 2048m LOD horizon (vanFar = 4096m), 100% of [0..2048m] stays 1:1 uncompressed.
        float vanFar2k = DepthRangeMath.computeExtendedShaderDepthFar(448.0f, 2048, true);
        float d2k = 2048.0f;
        float lodDepth2k = (4096.0f * (d2k - lodNear)) / (d2k * (4096.0f - lodNear));
        float repr2k = DepthRangeMath.reprojectLodDepthToVanilla(lodDepth2k, lodNear, 4096.0f, vanNear, vanFar2k, 2048.0f);
        float recon2k = (vanNear * vanFar2k) / (vanFar2k - repr2k * (vanFar2k - vanNear));
        assertEquals(d2k, recon2k, 5.0f);
    }

    @Test
    void irisCompatDegradesCleanlyWhenIrisAbsent() {
        assertEquals(false, IrisCompat.isUniversalGbufferSupported());
        assertEquals(null, IrisCompat.getTerrainCutoutShader());
        assertEquals(null, IrisCompat.getTerrainTranslucentShader());
        assertEquals(0, IrisCompat.getIrisDepthTextureId());
        assertEquals(0, IrisCompat.getIrisNoTranslucentsDepthTextureId());
        assertEquals(-1, IrisCompat.getWaterBlockEntityId());
    }

    @Test
    void irisEffectiveFarExtendsBorderFogToCompressedHorizon() {
        assertEquals(192, DepthRangeMath.computeEffectiveIrisFarBlocks(192, 8192, false));
        assertEquals(2048, DepthRangeMath.computeEffectiveIrisFarBlocks(192, 2048, true));
        assertEquals(6585, DepthRangeMath.computeEffectiveIrisFarBlocks(192, 8192, true));
        assertEquals(512, DepthRangeMath.computeEffectiveIrisFarBlocks(192, 512, true));
    }

    @Test
    void irisExtendedShaderDepthFarKeepsLinearMetersBeforeSkyCap() {
        assertEquals(448.0f, DepthRangeMath.computeExtendedShaderDepthFar(448.0f, 2048, false));
        assertEquals(4096.0f, DepthRangeMath.computeExtendedShaderDepthFar(448.0f, 2048, true));
        assertEquals(12288.0f, DepthRangeMath.computeExtendedShaderDepthFar(448.0f, 8192, true));
    }

    @Test
    void irisBufferCapacityDoublesOnOverflowAndRespectsMaxCap() {
        int initial = IrisLodRenderer.INITIAL_OPAQUE_QUADS;
        int limit = IrisLodRenderer.MAX_OPAQUE_QUADS_LIMIT;
        assertEquals(initial, DepthRangeMath.computeNextBufferCapacity(initial, initial - 1, limit));
        assertEquals(initial, DepthRangeMath.computeNextBufferCapacity(initial, initial, limit));
        assertEquals(initial * 2, DepthRangeMath.computeNextBufferCapacity(initial, initial + 1L, limit));
        assertEquals(limit, DepthRangeMath.computeNextBufferCapacity(initial, limit * 2L, limit));
    }

    @Test
    void fovRingScalingPreservesMonotonicAlignmentAndZoomsDetail() {
        assertEquals(1.0f, LodViewMath.computeFovRingScale(1.428148f), 1e-4f);
        float zoomScale = LodViewMath.computeFovRingScale(4.0f);
        assertEquals(true, zoomScale > 2.0f && zoomScale <= 2.5f);

        int[] zoomed = LodViewMath.computeRingHalfExtents(12, zoomScale);
        int[] wide = LodViewMath.computeRingHalfExtents(12, 0.85f);
        for (int k = 0; k < 7; k++) {
            int step = 16 << (k + 1);
            assertEquals(0, zoomed[k] % step, "Zoomed ring " + k + " must align to step " + step);
            assertEquals(0, wide[k] % step, "Wide ring " + k + " must align to step " + step);
            if (k > 0) {
                assertEquals(true, zoomed[k] >= wide[k], "Zoom must keep equal or larger ring detail");
                assertEquals(true, zoomed[k] > zoomed[k - 1], "Rings must grow strictly monotonically");
                assertEquals(true, wide[k] > wide[k - 1], "Wide rings must grow strictly monotonically");
            }
        }
    }

    @Test
    void hiZProjectionRejectsOccludedBehindMountainAndIsConservativeAtEdges() {
        org.joml.Matrix4f vp = new org.joml.Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 1.0f, 4096.0f)
                .lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);
        net.minecraft.world.phys.Vec3 cam = net.minecraft.world.phys.Vec3.ZERO;

        // Occluder depth at 100m away in [1..4096] projection
        float dOcc = 100.0f;
        float hiZAt100m = (4096.0f * (dOcc - 1.0f)) / (dOcc * (4096.0f - 1.0f));

        // Centered box far behind the 100m mountain ([300..316]m deep) -> must be occluded
        assertEquals(true, LodViewMath.isBoxOccludedByHiZSample(
                -8.0f, -8.0f, -316.0f, 8.0f, 8.0f, -300.0f, vp, cam, hiZAt100m));

        // Box in front of the 100m mountain ([40..56]m deep) -> must stay visible
        assertFalse(LodViewMath.isBoxOccludedByHiZSample(
                -8.0f, -8.0f, -56.0f, 8.0f, 8.0f, -40.0f, vp, cam, hiZAt100m));

        // Box past the left screen edge (half-width at 300m in 16:9 70deg FOV is ~373m) -> conservative visible
        assertFalse(LodViewMath.isBoxOccludedByHiZSample(
                -420.0f, -8.0f, -316.0f, -400.0f, 8.0f, -300.0f, vp, cam, hiZAt100m));
    }

    @Test
    void ringQueueBoundsFullyCoverRenderRingHalfExtents() {
        int[] render7 = LodViewMath.computeRingHalfExtents(7);
        assertEquals(160, render7[0]);
        int[] renderExtents = LodViewMath.computeRingHalfExtents(12);
        assertEquals(256, renderExtents[0]);
        assertEquals(384, renderExtents[1]);
        assertEquals(768, renderExtents[2]);
        assertEquals(1280, renderExtents[3]);
    }

    @Test
    void snappedRenderRingsAreAlwaysCoveredBySpiralQueueBounds() {
        for (int vanillaDist : new int[]{6, 10, 12, 16, 24, 32}) {
            int[] ext = LodViewMath.computeRingHalfExtents(vanillaDist);
            // Worst-case snapped camera grid (-parentStep+1 .. 0) plus moveDist < 4 chunk drift
            for (int camChunk = -130; camChunk <= 0; camChunk += 17) {
                int camBlock = camChunk * 16 + 15;
                for (int queueCenterOffset : new int[]{-3, 0, 3}) {
                    int qCenter = camChunk + queueCenterOffset;
                    for (int k = 0; k < 7; k++) {
                        int parentStep = 16 << (k + 1);
                        int snap = Math.floorDiv(camBlock, parentStep) * parentStep;
                        int ringMinX = snap - ext[k];
                        int ringMaxX = snap + ext[k];
                        int innerMinX = k == 0 ? Integer.MAX_VALUE : (Math.floorDiv(camBlock, 16 << k) * (16 << k) - ext[k - 1]);
                        int innerMaxX = k == 0 ? Integer.MIN_VALUE : (Math.floorDiv(camBlock, 16 << k) * (16 << k) + ext[k - 1]);
                        int scale = 1 << k;
                        int minSx = Math.floorDiv(ringMinX, 16 * scale);
                        int maxSx = Math.floorDiv(ringMaxX - 1, 16 * scale);
                        int minC = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMinChunks(k);
                        int maxC = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMaxChunks(k);
                        for (int sx = minSx; sx <= maxSx; sx++) {
                            int origX = sx * 16 * scale;
                            boolean drawnAtK = origX >= ringMinX && origX < ringMaxX
                                    && (k == 0 || origX < innerMinX || origX >= innerMaxX);
                            if (!drawnAtK) {
                                continue;
                            }
                            int sectionCenterChunkX = sx * scale + (scale >> 1);
                            int chunkDist = Math.abs(sectionCenterChunkX - qCenter);
                            assertEquals(true, chunkDist >= minC && chunkDist <= maxC,
                                    String.format("Ring %d section sx=%d (origX=%d, chunkDist=%d) falls outside [%d..%d] at VD=%d cam=%d qOff=%d",
                                            k, sx, origX, chunkDist, minC, maxC, vanillaDist, camChunk, queueCenterOffset));
                        }
                    }
                }
            }
        }
    }

    @Test
    void adaptiveLodNearPlaneImprovesDepthPrecisionWithoutNearClipping() {
        assertEquals(1.0f, LodViewMath.computeAdaptiveLodNearPlane(0.0f, 8192.0f), 1e-6f);
        assertEquals(1.0f, LodViewMath.computeAdaptiveLodNearPlane(32.0f, 8192.0f), 1e-6f);
        float horizonNear = LodViewMath.computeAdaptiveLodNearPlane(96.0f, 16384.0f);
        assertEquals(12.0f, horizonNear, 1e-6f, "Cutoff >= 96m on 16km horizon should boost nearPlane 12x safely");
        assertEquals(true, horizonNear < (96.0f - 16.0f) * 0.5f, "Adaptive nearPlane must never clip inner LOD0 vertices");
    }

    @Test
    void unifiedQuadTreeAtomicCutHasFullCoverageAndZeroOverlap() {
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        // Populate full hierarchy under root (7, 0, 0) [0..2048) x [0..2048), leaving ONE LOD0 child (0, 1, 1) not GPU-ready
        for (int level = 7; level >= 1; level--) {
            int count = 1 << (7 - level);
            for (int sz = 0; sz < count; sz++) {
                for (int sx = 0; sx < count; sx++) {
                    qt.setColumnGpuReady(level, sx, sz, true);
                }
            }
        }
        for (int sz = 0; sz < 128; sz++) {
            for (int sx = 0; sx < 128; sx++) {
                boolean ready = !(sx == 1 && sz == 1);
                qt.setColumnGpuReady(0, sx, sz, ready);
            }
        }

        qt.evaluateCut(16.0, 16.0, 4096.0f, 0.0f, dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS, null, null);
        // Because LOD0 (1, 1) is NOT ready, its parent LOD1 (0, 0) must stay drawn and its 3 ready siblings must stay hidden!
        assertEquals(true, qt.getNode(1, 0, 0).isCutDrawSelf());
        assertEquals(false, qt.getNode(0, 0, 0).isCutDrawSelf());
        assertEquals(false, qt.getNode(0, 1, 0).isCutDrawSelf());
        assertEquals(false, qt.getNode(0, 0, 1).isCutDrawSelf());

        // Now mark the 4th child ready and re-evaluate: LOD1 (0, 0) must flip off and all 4 LOD0 children must draw!
        qt.setColumnGpuReady(0, 1, 1, true);
        qt.evaluateCut(16.0, 16.0, 4096.0f, 0.0f, dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS, null, null);
        assertEquals(false, qt.getNode(1, 0, 0).isCutDrawSelf());
        assertEquals(true, qt.getNode(0, 0, 0).isCutDrawSelf());
        assertEquals(true, qt.getNode(0, 1, 0).isCutDrawSelf());
        assertEquals(true, qt.getNode(0, 0, 1).isCutDrawSelf());
        assertEquals(true, qt.getNode(0, 1, 1).isCutDrawSelf());

        // Mathematical Partition-of-Unity verification across all 128x128 unit chunk cells of root (7, 0, 0)
        int[][] coverageCount = new int[128][128];
        var active = qt.collectActiveCutColumns();
        for (int i = 0; i < active.size(); i++) {
            long ck = active.getLong(i);
            int l = LodWorldPyramid.unpackLevel(ck);
            int sx = LodWorldPyramid.unpackSx(ck);
            int sz = LodWorldPyramid.unpackSz(ck);
            if (sx < 0 || sz < 0) continue;
            int step = 1 << l;
            if (sx * step >= 128 || sz * step >= 128) continue;
            for (int dz = 0; dz < step; dz++) {
                for (int dx = 0; dx < step; dx++) {
                    coverageCount[sz * step + dz][sx * step + dx]++;
                }
            }
        }
        for (int z = 0; z < 128; z++) {
            for (int x = 0; x < 128; x++) {
                assertEquals(1, coverageCount[z][x], "Every chunk cell must be covered exactly once at (" + x + "," + z + ")");
            }
        }
    }

    @Test
    void quadTreeSseHysteresisAndZoomScaleCleanly() {
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        // Set (2, 5, 0) at x=[320..384) and all 4 of its LOD1 children GPU-ready (leaving coarse 3..7 unready so sibling gaps don't hold (2,5,0))
        qt.setColumnGpuReady(2, 5, 0, true); // x=[320..384)
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(1, 10 + dx, dz, true);
            }
        }
        // Check SSE zoom responsiveness: effectiveFocal scales proportionally with projM11
        float normalFocal = dev.seedgenlod.lod.LodQuadTree.computeEffectiveFocal(1.428148f);
        float zoomFocal = dev.seedgenlod.lod.LodQuadTree.computeEffectiveFocal(5.7f);
        assertEquals(true, zoomFocal > normalFocal * 3.0f);

        // Node (2, 5, 0) has minX=320, voxel=4. Place camera at x=-380 -> dist=700 -> SSE = 4 * 771.2 / 700 = 4.407
        // 4.407 lies strictly inside the hysteresis band [MERGE=4.2 .. SPLIT=5.8]!
        qt.evaluateCut(0.0, 32.0, 4096.0f, 0.0f, normalFocal, null, null); // close -> splits!
        assertEquals(false, qt.getNode(2, 5, 0).isCutDrawSelf());

        qt.evaluateCut(-380.0, 32.0, 4096.0f, 0.0f, normalFocal, null, null); // pulls into [4.2..5.8] -> stays split!
        assertEquals(false, qt.getNode(2, 5, 0).isCutDrawSelf(), "Hysteresis must hold split state across [merge..split]");

        qt.evaluateCut(-600.0, 32.0, 4096.0f, 0.0f, normalFocal, null, null); // far -> merges back!
        assertEquals(true, qt.getNode(2, 5, 0).isCutDrawSelf());

        qt.evaluateCut(-380.0, 32.0, 4096.0f, 0.0f, normalFocal, null, null); // enters [4.2..5.8] from merged -> stays merged!
        assertEquals(true, qt.getNode(2, 5, 0).isCutDrawSelf(), "Hysteresis must hold merged state across [merge..split]");
    }

    @Test
    void stage8AltitudeDegradeReducesFineLodUnderHighCamera() {
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        qt.setColumnGpuReady(3, 0, 0, true);
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(2, dx, dz, true);
                qt.setColumnGpuReady(1, dx, dz, true);
                qt.setColumnGpuReady(0, dx, dz, true);
            }
        }
        float baseFocal = dev.seedgenlod.lod.LodQuadTree.computeEffectiveFocal(1.428148f, 1080);

        // Low altitude directly over (8, 8): dy = 0 -> splits all the way down to LOD0!
        qt.evaluateCut(8.0, 90.0, 8.0, 4096.0f, 0.0f, baseFocal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, null, null, null);
        assertEquals(true, qt.getNode(0, 0, 0).isCutDrawSelf(), "Low flight must resolve LOD0 below player");

        // High stratosphere flight directly over (8, 8) looking downward: 3D distance + altitude bias merges up to LOD3
        double altAboveGround = 1036.0;
        float altFocal = dev.seedgenlod.lod.LodQuadTree.computeAltitudeEffectiveFocal(
                baseFocal, altAboveGround, -1.0f, 96.0, 0.35);
        assertEquals(true, altFocal < baseFocal * 0.65f);
        assertEquals(true, dev.seedgenlod.lod.LodQuadTree.computeMinAltitudeLod(altAboveGround, 96.0) >= 2);

        qt.evaluateCut(8.0, 1100.0, 8.0, 4096.0f, 0.0f, altFocal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, null, null, null);
        assertEquals(false, qt.getNode(0, 0, 0).isCutDrawSelf(), "High altitude must merge fine LOD0 under player");
        assertEquals(false, qt.getNode(1, 0, 0).isCutDrawSelf(), "High altitude must merge LOD1 under player");
        assertEquals(true, qt.getNode(3, 0, 0).isCutDrawSelf(), "High altitude should render coarse LOD3 beneath camera");
    }

    @Test
    void stage8SpyglassFocusTargetRefinesAndPinsDistantTerrain() {
        // 1. Global spyglass peripheral focal stays safe (~1150px) while local spyglass focal lifts > 7000px
        float globalSafeFocal = dev.seedgenlod.lod.LodQuadTree.computeZoomSafeGlobalFocal(14.28148f, 1080, true);
        float localSpyglassFocal = dev.seedgenlod.lod.LodQuadTree.computeFocusLocalFocal(14.28148f, 1080);
        assertEquals(true, globalSafeFocal <= 1150.0f + 1e-3f,
                "Global zoom focal must stay safely bounded when spyglass focus is active");
        assertEquals(true, localSpyglassFocal > 7000.0f,
                "Local spyglass focus scale must resolve distant 10x zoom detail cleanly");

        // 2. Raymarch detects distant terrain plateau along gaze, ignores sky, and requires dwell before LOD0 promotion
        dev.seedgenlod.lod.GazeFocusTracker tracker = new dev.seedgenlod.lod.GazeFocusTracker();
        dev.seedgenlod.lod.GazeFocusTracker.HeightSampler plateau = (wx, wz) -> 100;
        double[] skyHit = dev.seedgenlod.lod.GazeFocusTracker.raymarchTerrainPoint(
                0.0, 120.0, 0.0, 1.0f, 0.5f, 0.0f, 4096.0f, plateau);
        assertNull(skyHit, "Looking into sky should not produce a terrain focus point");

        var initialSweepFocus = tracker.update(true, true, 14.28148f,
                0.0, 120.0, 0.0, 1600.0f, -20.0f, 0.0f,
                4096.0f, 3, plateau, 1000L);
        assertEquals(true, initialSweepFocus.active());
        assertEquals(false, initialSweepFocus.allowLod0(), "Sweeping frame must not flood heavy LOD0 immediately");
        assertEquals(true, Math.abs(initialSweepFocus.x() - 1600.0) < 96.0, "Gaze raymarch must lock onto target distance (~1600m)");

        var settledFocus = tracker.update(true, true, 14.28148f,
                0.0, 120.0, 0.0, 1600.0f, -20.0f, 0.0f,
                4096.0f, 3, plateau, 1150L);
        assertEquals(true, settledFocus.allowLod0(), "Steady aim >= 80ms must unlock localized LOD0 detail");

        // 3. Quadtree keeps distant LOD2 merged at 1600m under normal view & outside focus, then splits ONLY focused spot
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        qt.setColumnGpuReady(2, 25, 0, true); // x=[1600..1664) (inside focus)
        qt.setColumnGpuReady(2, 25, 8, true); // x=[1600..1664), z=[512..576) (peripheral outside focus)
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(1, 50 + dx, dz, true);
                qt.setColumnGpuReady(1, 50 + dx, 16 + dz, true);
            }
        }
        float normalFocal = dev.seedgenlod.lod.LodQuadTree.computeEffectiveFocal(1.428148f, 1080);
        qt.evaluateCut(0.0, 120.0, 0.0, 4096.0f, 0.0f, normalFocal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, null,
                dev.seedgenlod.lod.LodQuadTree.FocusTarget.INACTIVE, null);
        assertEquals(true, qt.getNode(2, 25, 0).isCutDrawSelf(), "Distant LOD2 stays merged without zoom");

        qt.evaluateCut(0.0, 120.0, 0.0, 4096.0f, 0.0f, globalSafeFocal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, null,
                settledFocus, null);
        assertEquals(false, qt.getNode(2, 25, 0).isCutDrawSelf(), "Spyglass focus must split targeted LOD2 into LOD1/0");
        assertEquals(true, qt.getNode(2, 25, 8).isCutDrawSelf(), "Peripheral LOD2 outside focus radius must stay coarse to prevent lag");

        // 4. Eviction pins scoped distant LOD0 chunk while evicting unpinned far LOD0 chunks
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            dev.seedgenlod.lod.LodQuadTree evictQt = new dev.seedgenlod.lod.LodQuadTree();
            int[] voxels = new int[LodSection.VOLUME];
            java.util.Arrays.fill(voxels, 0xFF448833);

            LodSection scopedChild = pyramid.getOrCreateSection(0, 100, 4, 0);
            scopedChild.fillFromArray(voxels, new long[LodSection.VOLUME]);
            scopedChild.clearDirtyDisk();
            scopedChild.clearDirtyMesh();
            LodSection scopedParent = pyramid.getOrCreateSection(1, 50, 4, 0);
            scopedParent.fillFromArray(voxels, new long[LodSection.VOLUME]);
            scopedParent.markColumnRefined(1, 1);
            scopedParent.clearDirtyDisk();
            scopedParent.clearDirtyMesh();
            evictQt.setColumnGpuReady(1, 50, 0, true);

            LodSection farUnpinned = pyramid.getOrCreateSection(0, 0, 4, 100);
            farUnpinned.fillFromArray(voxels, new long[LodSection.VOLUME]);
            farUnpinned.clearDirtyDisk();
            farUnpinned.clearDirtyMesh();
            LodSection farParent = pyramid.getOrCreateSection(1, 0, 4, 50);
            farParent.fillFromArray(voxels, new long[LodSection.VOLUME]);
            farParent.markColumnRefined(1, 1);
            farParent.clearDirtyDisk();
            farParent.clearDirtyMesh();
            evictQt.setColumnGpuReady(1, 0, 50, true);

            var evicted = pyramid.evictDistantFineLods(
                    0, 0, 30, true, evictQt::isColumnGpuReady,
                    0.0, 96.0, 100, 0, 4);
            assertEquals(false, evicted.contains(LodWorldPyramid.packKey(0, 100, 0, 0)),
                    "Pinned spyglass chunk must NOT be evicted while in focus");
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, 0, 0, 100)),
                    "Unpinned distant chunk must still be evicted normally");
        }
    }

    @Test
    void stage8SpyglassRefinesWholeMonitorFrustumWithoutOffscreenWaste() {
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        // Node (2, 12, 0) at x=[768..832), z=[0..64) is right in front (+X) inside spyglass monitor cone;
        // Node (2, -13, 0) at x=[-832..-768) is behind the camera (-X, outside frustum)
        qt.setColumnGpuReady(2, 12, 0, true);
        qt.setColumnGpuReady(2, -13, 0, true);
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(1, 24 + dx, dz, true);
                qt.setColumnGpuReady(1, -26 + dx, dz, true);
            }
        }
        // Build camera frustum looking +X with 10x spyglass FOV
        org.joml.Matrix4f proj = new org.joml.Matrix4f().setPerspective((float) Math.toRadians(7.0), 16.0f / 9.0f, 1.0f, 4096.0f);
        org.joml.Matrix4f view = new org.joml.Matrix4f().setLookAt(0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f);
        org.joml.Matrix4f vp = new org.joml.Matrix4f(proj).mul(view);
        org.joml.Vector4f[] planes = new org.joml.Vector4f[]{
                new org.joml.Vector4f(vp.m03() + vp.m00(), vp.m13() + vp.m10(), vp.m23() + vp.m20(), vp.m33() + vp.m30()),
                new org.joml.Vector4f(vp.m03() - vp.m00(), vp.m13() - vp.m10(), vp.m23() - vp.m20(), vp.m33() - vp.m30()),
                new org.joml.Vector4f(vp.m03() + vp.m01(), vp.m13() + vp.m11(), vp.m23() + vp.m21(), vp.m33() + vp.m31()),
                new org.joml.Vector4f(vp.m03() - vp.m01(), vp.m13() - vp.m11(), vp.m23() - vp.m21(), vp.m33() - vp.m31()),
                new org.joml.Vector4f(vp.m03() + vp.m02(), vp.m13() + vp.m12(), vp.m23() + vp.m22(), vp.m33() + vp.m32()),
                new org.joml.Vector4f(vp.m03() - vp.m02(), vp.m13() - vp.m12(), vp.m23() - vp.m22(), vp.m33() - vp.m32())
        };
        for (var p : planes) {
            float l = (float) Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z);
            if (l > 1e-6f) p.mul(1.0f / l);
        }
        // Focus point is on left side of monitor (x=800, z=-40), while (12, 0) covers z=[0..64) across right half of monitor
        var focus = new dev.seedgenlod.lod.LodQuadTree.FocusTarget(
                true, 800.0, 64.0, -40.0, 1.0f, 0.0f, 0.0f, 10.0f, 48.0f, true);
        float safeGlobal = dev.seedgenlod.lod.LodQuadTree.computeZoomSafeGlobalFocal(14.28148f, 1080, true);
        qt.evaluateCut(0.0, 120.0, 0.0, 4096.0f, 0.0f, safeGlobal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, planes, focus, null);

        assertEquals(false, qt.getNode(2, 12, 0).isCutDrawSelf(),
                "Entire visible monitor frustum under spyglass must refine cleanly beyond crosshair dot");
        assertEquals(true, qt.getNode(2, -13, 0).isCutDrawSelf(),
                "Off-screen behind-camera LOD2 must stay coarse without wasting generation");
    }

    @Test
    void stage83SpyglassInnerConeAllowsLongRangeLod0WhileOuterFrustumStaysFastLod1() {
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        // Prepare full atomic 2x2 subtrees down from LOD2 -> LOD1 -> LOD0 at center (z=0..64) and outer (z=192..256)
        qt.setColumnGpuReady(2, 17, 0, true);
        qt.setColumnGpuReady(2, 17, 3, true);
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(1, 34 + dx, dz, true);
                qt.setColumnGpuReady(1, 34 + dx, 6 + dz, true);
            }
        }
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(0, 68 + dx, dz, true);
                qt.setColumnGpuReady(0, 68 + dx, 12 + dz, true);
            }
        }

        // Wider monitor frustum (~28 deg total FOV) covering both z=16 (center) and z=208 (outer ~10.7 deg off-axis)
        org.joml.Matrix4f proj = new org.joml.Matrix4f().setPerspective((float) Math.toRadians(28.0), 16.0f / 9.0f, 1.0f, 4096.0f);
        org.joml.Matrix4f view = new org.joml.Matrix4f().setLookAt(0.0f, 64.0f, 16.0f, 1.0f, 64.0f, 16.0f, 0.0f, 1.0f, 0.0f);
        org.joml.Matrix4f vp = new org.joml.Matrix4f(proj).mul(view);
        org.joml.Vector4f[] planes = new org.joml.Vector4f[]{
                new org.joml.Vector4f(vp.m03() + vp.m00(), vp.m13() + vp.m10(), vp.m23() + vp.m20(), vp.m33() + vp.m30()),
                new org.joml.Vector4f(vp.m03() - vp.m00(), vp.m13() - vp.m10(), vp.m23() - vp.m20(), vp.m33() - vp.m30()),
                new org.joml.Vector4f(vp.m03() + vp.m01(), vp.m13() + vp.m11(), vp.m23() + vp.m21(), vp.m33() + vp.m31()),
                new org.joml.Vector4f(vp.m03() - vp.m01(), vp.m13() - vp.m11(), vp.m23() - vp.m21(), vp.m33() - vp.m31()),
                new org.joml.Vector4f(vp.m03() + vp.m02(), vp.m13() + vp.m12(), vp.m23() + vp.m22(), vp.m33() + vp.m32()),
                new org.joml.Vector4f(vp.m03() - vp.m02(), vp.m13() - vp.m12(), vp.m23() - vp.m22(), vp.m33() - vp.m32())
        };
        for (var p : planes) {
            float l = (float) Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z);
            if (l > 1e-6f) p.mul(1.0f / l);
        }

        var focus = new dev.seedgenlod.lod.LodQuadTree.FocusTarget(
                true, 1104.0, 64.0, 16.0, 1.0f, 0.0f, 0.0f, 12.0f, 48.0f, true);
        float safeGlobal = dev.seedgenlod.lod.LodQuadTree.computeZoomSafeGlobalFocal(14.28148f, 1080, true);
        qt.evaluateCut(0.0, 64.0, 16.0, 4096.0f, 0.0f, safeGlobal,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE, planes, focus, null);

        assertEquals(false, qt.getNode(1, 34, 0).isCutDrawSelf(),
                "Center inner cone at ~1100m must split past LOD1 down to LOD0");
        assertEquals(true, qt.getNode(0, 68, 0).isCutDrawSelf(),
                "Center inner cone LOD0 child must actively draw");
        assertEquals(true, qt.getNode(1, 34, 6).isCutDrawSelf(),
                "Outer monitor frustum >900m outside center cone must stay crisp at LOD1 without slow LOD0 flood");
        assertEquals(false, qt.getNode(0, 68, 12).isCutDrawSelf(),
                "Outer monitor frustum >900m must NOT trigger LOD0 draws");

        dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 128);
        queue.setSpyglassPriorityMode(true);
        long demandNode = LodWorldPyramid.packKey(0, 68, 0, 1);
        queue.enqueueDemandPriority(demandNode);
        long[] batch = new long[8];
        int count = queue.pollBatch(batch, batch.length);
        assertEquals(1, count, "Active spyglass demand must not dilute worker slots with background spiral work");
        assertEquals(demandNode, batch[0]);
    }

    @Test
    void spyglassUndergroundAimAndLod1CutProtection() {
        dev.seedgenlod.lod.GazeFocusTracker tracker = new dev.seedgenlod.lod.GazeFocusTracker();
        dev.seedgenlod.lod.LodQuadTree.FocusTarget target = tracker.update(
                true, true, 12.0f,
                8.0, -20.0, 8.0,
                0.0f, 0.6f, 1.0f,
                1024.0f, 3,
                (wx, wz) -> 90,
                10_000L, true
        );
        assertEquals(true, target.active(), "Underground spyglass looking up at cave roof must retain active FocusTarget");
        assertEquals(true, target.y() > -20.0, "Underground FocusTarget Y must aim along look ray");

        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        for (int level = 7; level >= 1; level--) {
            int count = 1 << (7 - level);
            for (int sz = 0; sz < count; sz++) {
                for (int sx = 0; sx < count; sx++) {
                    qt.setColumnGpuReady(level, sx, sz, true);
                }
            }
        }
        qt.setColumnGpuReady(0, 20, 0, true);
        qt.setColumnGpuReady(0, 21, 0, true);
        qt.setColumnGpuReady(0, 20, 1, true);
        qt.setColumnGpuReady(0, 21, 1, true);

        qt.evaluateCut(
                8.0, -20.0, 8.0, 1024.0f, 64.0f, 960.0f,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE,
                null, target, 208.0f, null
        );
        var lod1Node = qt.getNode(1, 10, 0);
        var lod0Child = qt.getNode(0, 20, 0);
        assertNotNull(lod1Node);
        assertNotNull(lod0Child);
        assertEquals(true, lod1Node.isCutDrawSelf(),
                "Distant cave LOD1 must remain drawn under spyglass when LOD0 is restricted to 14-chunk radius");
        assertEquals(false, lod0Child.isCutDrawSelf(),
                "Distant LOD0 beyond 208m underground limit must stay suppressed");
    }

    @Test
    void vanillaChunkCoverageSuppressesLoadedChunksAndSplitsPartialBorderNodes() {
        dev.seedgenlod.lod.VanillaChunkCoverage coverage = new dev.seedgenlod.lod.VanillaChunkCoverage();
        coverage.reset(-32, -32);
        // Mark chunks x in [-2..0], z in [-2..1] as loaded & ready in vanilla; chunk (1, 0) and (1, 1) are unloaded!
        for (int cz = -2; cz <= 1; cz++) {
            for (int cx = -2; cx <= 0; cx++) {
                coverage.setChunkCovered(cx, cz);
            }
        }
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.FULL, coverage.classify(0, 0, 0));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.NONE, coverage.classify(0, 1, 0));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.FULL, coverage.classify(1, -1, -1));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.PARTIAL, coverage.classify(1, 0, 0));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.PARTIAL, coverage.classify(2, 0, 0));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.PARTIAL, coverage.classify(7, 0, 0));

        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        // Prepare coarse LOD1 (-1, 0) (fully inside vanilla) and LOD1 (0, 0) (straddling border: x=0 covered, x=1 unloaded),
        // plus ONLY the two unloaded LOD0 children (1, 0) and (1, 1); leave covered (0, 0) and (0, 1) NOT gpuReady!
        qt.setColumnGpuReady(1, -1, 0, true);
        qt.setColumnGpuReady(1, 0, 0, true);
        qt.setColumnGpuReady(0, 1, 0, true);
        qt.setColumnGpuReady(0, 1, 1, true);

        // Even with vanillaCutoffBlocks=0 (e.g. underground or high altitude) and low focal,
        // fully covered LOD1 (-1,0) must suppress, and PARTIAL LOD1 (0,0) must split without blocking on covered LOD0 (0,0)/(0,1)!
        qt.evaluateCut(
                8.0, 220.0, 8.0, 2048.0f, 0.0f, 250.0f,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE,
                null, null, 208.0f, coverage, null
        );

        assertEquals(false, qt.getNode(1, -1, 0).isCutDrawSelf(),
                "Fully covered vanilla LOD1 must be suppressed");
        assertEquals(false, qt.getNode(1, 0, 0).isCutDrawSelf(),
                "Partial border LOD1 must split instead of projecting coarse pillars into loaded chunks");
        assertEquals(false, qt.getNode(0, 0, 0) != null && qt.getNode(0, 0, 0).isCutDrawSelf(),
                "Covered vanilla LOD0 (0,0) must never draw");
        assertEquals(true, qt.getNode(0, 1, 0).isCutDrawSelf(),
                "Unloaded border LOD0 (1,0) must remain drawn");
        assertEquals(true, qt.getNode(0, 1, 1).isCutDrawSelf(),
                "Unloaded border LOD0 (1,1) must remain drawn");
    }

    @Test
    void sectionSlotAllocatorReusesEvictedSlotsWithoutUnboundedGrowth() {
        var alloc = new dev.seedgenlod.render.common.LodGpuArena.SectionSlotAllocator();
        int[] initial = new int[100];
        for (int i = 0; i < 100; i++) {
            initial[i] = alloc.allocate();
        }
        assertEquals(100, alloc.highWaterCount());
        assertEquals(100, alloc.activeSlotCount());

        for (int i = 0; i < 50; i++) {
            alloc.release(initial[i]);
        }
        assertEquals(50, alloc.activeSlotCount());

        for (int i = 0; i < 50; i++) {
            int reused = alloc.allocate();
            assertEquals(true, reused < 100, "Released slot index must be reused instead of growing SSBO high-water mark");
        }
        assertEquals(100, alloc.highWaterCount(),
                "High-water sectionCount must stay bounded at peak concurrent slots across travel evictions");
        assertEquals(100, alloc.activeSlotCount());

        alloc.clear();
        assertEquals(0, alloc.highWaterCount());
        assertEquals(0, alloc.activeSlotCount());
    }

    @Test
    void shadowPassDistanceBoundsToOrthoHalfPlaneAndConfigCap() {
        org.joml.Matrix4f ortho192 = new org.joml.Matrix4f().ortho(-192.0f, 192.0f, -192.0f, 192.0f, -512.0f, 512.0f);
        float maxDist192 = dev.seedgenlod.render.vanilla.LodRenderer.computeShadowPassMaxDistance(ortho192, 8192.0f);
        assertEquals(192.0f * 1.42f, maxDist192, 0.5f);

        org.joml.Matrix4f ortho128 = new org.joml.Matrix4f().ortho(-128.0f, 128.0f, -128.0f, 128.0f, -512.0f, 512.0f);
        assertEquals(128.0f * 1.42f,
                dev.seedgenlod.render.vanilla.LodRenderer.computeShadowPassMaxDistance(ortho128, 8192.0f), 0.5f);

        // Smaller user LOD horizon must clamp shadow distance too
        assertEquals(96.0f,
                dev.seedgenlod.render.vanilla.LodRenderer.computeShadowPassMaxDistance(ortho192, 96.0f), 0.01f);

        assertEquals(true, dev.seedgenlod.Config.NEAR_LOD_SHADOWS.getDefault());
        assertEquals(true, dev.seedgenlod.Config.DEBUG_F3_OVERLAY.getDefault());
    }

    @Test
    void clientChunkLightReadinessHonorsLightEngineWithoutServerIsLightCorrect() {
        net.minecraft.world.level.chunk.LightChunkGetter chunkGetter = new net.minecraft.world.level.chunk.LightChunkGetter() {
            @Override
            public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(int x, int z) {
                return null;
            }

            @Override
            public net.minecraft.world.level.BlockGetter getLevel() {
                return net.minecraft.world.level.EmptyBlockGetter.INSTANCE;
            }
        };
        var lightEngine = new net.minecraft.world.level.lighting.LevelLightEngine(chunkGetter, true, true);
        var pos = new net.minecraft.world.level.ChunkPos(3, -5);

        assertEquals(false, LodRenderer.isClientChunkLightReady(false, lightEngine, pos),
                "Unlit client chunk with serverLightCorrect=false must not be ready before applyLightData");
        lightEngine.setLightEnabled(pos, true);
        assertEquals(true, LodRenderer.isClientChunkLightReady(false, lightEngine, pos),
                "Client chunk after ClientPacketListener applyLightData (setLightEnabled) must be ready even when LevelChunk.isLightCorrect() is false");
        assertEquals(true, LodRenderer.isClientChunkLightReady(true, lightEngine, new net.minecraft.world.level.ChunkPos(99, 99)),
                "Chunk with serverLightCorrect=true must always be treated as ready");
        assertEquals(true, LodRenderer.isClientChunkLightReady(false, null, new net.minecraft.world.level.ChunkPos(99, 99)),
                "Null lightEngine fallback must treat loaded chunk as ready");

        // Origeon high-altitude surface (e.g. surfY=434, section Y=27) with unlit deep section 0
        var highPos = new net.minecraft.world.level.ChunkPos(7, 1);
        lightEngine.setLightEnabled(highPos, true);
        assertEquals(true, LodRenderer.isClientChunkLightReady(false, lightEngine, highPos, 27),
                "High-elevation surface section light check must succeed");
        // High Origeon surface near ground must NOT trip caveVerticalFallback even though 434 - (-64) = 498 > 164
        assertEquals(false, LodRenderer.computeCaveVerticalFallback(12, 2.0, false, 434.0, 432),
                "Standing on high surface (altAboveGround=2m) must keep vanilla coverage suppression active");
        assertEquals(true, LodRenderer.computeCaveVerticalFallback(12, 240.0, false, 674.0, 434),
                "Flying far above surface (>164m) must allow vertical fallback");
        assertEquals(true, LodRenderer.computeCaveVerticalFallback(12, 0.0, true, 120.0, 434),
                "Deep underground far below surface must allow vertical fallback");
    }

    @Test
    void chunkColumnVanillaRenderRangeRespects3DCylindricalAndDepthFarLimits() {
        double maxHoriz = 168.0; // (12 - 1.5) * 16
        double maxVert = 168.0;
        double depthFar = 752.0;

        // Ground-level camera directly above chunk (0, 0) with terrain Y in [60, 72] -> inside range
        assertEquals(true, dev.seedgenlod.render.common.LodViewMath.isChunkColumnInVanillaRenderRange(
                8.0, 90.0, 8.0, 0, 0, 60, 72, maxHoriz, maxVert, depthFar));

        // High-altitude flight (Y = 300) above flat terrain [60, 72] -> dy = 228 > 168 -> outside range (LODs must fill!)
        assertEquals(false, dev.seedgenlod.render.common.LodViewMath.isChunkColumnInVanillaRenderRange(
                8.0, 300.0, 8.0, 0, 0, 60, 72, maxHoriz, maxVert, depthFar));

        // High-altitude camera (Y = 300) near tall mountain [63, 210] -> dy = 90 <= 168 -> mountain stays covered
        assertEquals(true, dev.seedgenlod.render.common.LodViewMath.isChunkColumnInVanillaRenderRange(
                8.0, 300.0, 8.0, 2, 0, 63, 210, maxHoriz, maxVert, depthFar));

        // Exceeds depthFar in 3D even when horiz and vert individually are below large limits
        assertEquals(false, dev.seedgenlod.render.common.LodViewMath.isChunkColumnInVanillaRenderRange(
                0.0, 300.0, 0.0, 10, 10, 60, 64, 500.0, 500.0, 250.0));
    }

    @Test
    void sectionVerticalRangeMatchesSodiumCullBoundsAtRenderDistance6() {
        double safeVert = (6 - 1.5) * 16.0; // 72m safely inside Sodium's 96m |dy| < renderDist cube
        // Ground section sy=7 [112..127] seen from camY=128 -> inside range
        assertEquals(true, LodRenderer.isSectionWithinVerticalRange(128.0, 7, safeVert));
        // Same ground section seen from high altitude camY=250 -> dy=123 > 72 -> must NOT mask out LOD0
        assertEquals(false, LodRenderer.isSectionWithinVerticalRange(250.0, 7, safeVert));
        // Floating island section sy=21 [336..351] seen from camY=190 -> dy=146 > 72 -> Sodium culls it
        assertEquals(false, LodRenderer.isSectionWithinVerticalRange(190.0, 21, safeVert));
        // Upper edge sy=11 [176..191] within range from camY=250 -> dy=59 <= 72
        assertEquals(true, LodRenderer.isSectionWithinVerticalRange(250.0, 11, safeVert));
        // Boundary check: camera inside section -> dy=0
        assertEquals(true, LodRenderer.isSectionWithinVerticalRange(120.0, 7, safeVert));
    }

    @Test
    void shadowFrustumPlanesPreserveOrthoSideBoundsWithoutClippingSunwardNearLods() {
        // Complementary/Sildur's Iris default: halfPlane=192, near=-100.05, far=156.0
        Matrix4f shadowProj = new Matrix4f().setOrthoSymmetric(384.0f, 384.0f, -100.05f, 156.0f);
        Vector4f[] planes = new Vector4f[6];
        for (int i = 0; i < 6; i++) {
            planes[i] = new Vector4f();
        }
        LodRenderer.extractShadowFrustumPlanes(shadowProj, planes);

        // Sunward LOD0 pine tree at z = +130m (beyond -nearPlane = 100.05m) inside ±192m light column must NOT be culled
        assertEquals(true, isPointInPlanes(planes, 0.0f, 0.0f, 130.0f));
        assertEquals(true, isPointInPlanes(planes, 180.0f, -180.0f, 220.0f));
        assertEquals(true, isPointInPlanes(planes, 0.0f, 0.0f, -220.0f));

        // Sections outside the ±192m orthographic side planes must still be culled
        assertEquals(false, isPointInPlanes(planes, 220.0f, 0.0f, 0.0f));
        assertEquals(false, isPointInPlanes(planes, -220.0f, 0.0f, 0.0f));
        assertEquals(false, isPointInPlanes(planes, 0.0f, 220.0f, 0.0f));
        assertEquals(false, isPointInPlanes(planes, 0.0f, -220.0f, 0.0f));
    }

    private static boolean isPointInPlanes(Vector4f[] planes, float x, float y, float z) {
        for (Vector4f p : planes) {
            if (p.x * x + p.y * y + p.z * z + p.w < 0.0f) {
                return false;
            }
        }
        return true;
    }

    @Test
    void lodDetailPresetsScaleSseThresholdsEvictionAndSpiralRingsMonotonically() {
        var presets = dev.seedgenlod.lod.LodDetailPreset.values();
        assertEquals(1.0f, dev.seedgenlod.lod.LodDetailPreset.MEDIUM.distanceScale(), 1e-6f);
        assertEquals(dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(), 1e-5f);
        assertEquals(dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(), 1e-5f);
        assertEquals(320.0f, dev.seedgenlod.lod.LodQuadTree.computeNaturalLod0DistBlocks(
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold()), 1e-4f);

        for (int i = 0; i < presets.length; i++) {
            var p = presets[i];
            assertEquals(true, p.splitSseThreshold() > p.mergeSseThreshold(),
                    "Preset " + p + " must preserve split > merge SSE hysteresis");
            if (i > 0) {
                var prev = presets[i - 1];
                assertEquals(true, p.distanceScale() > prev.distanceScale());
                assertEquals(true, p.splitSseThreshold() < prev.splitSseThreshold());
                assertEquals(true, dev.seedgenlod.lod.LodQuadTree.computeNaturalLod0DistBlocks(p.splitSseThreshold())
                        > dev.seedgenlod.lod.LodQuadTree.computeNaturalLod0DistBlocks(prev.splitSseThreshold()));
            }
        }

        // Default MEDIUM keep radii and spiral limits match baseline constants
        int[] medKeep = LodWorldPyramid.computeFineKeepRadii(30, 0.0, 96.0, 1.0f);
        assertEquals(36, medKeep[0]);
        assertEquals(60, medKeep[1]);
        assertEquals(112, medKeep[2]);
        assertEquals(192, medKeep[3]);

        int[] ultraKeep = LodWorldPyramid.computeFineKeepRadii(30, 0.0, 96.0,
                dev.seedgenlod.lod.LodDetailPreset.ULTRA.distanceScale());
        for (int lvl = 0; lvl < 4; lvl++) {
            assertEquals(true, ultraKeep[lvl] > medKeep[lvl], "ULTRA keep radius must exceed MEDIUM at level " + lvl);
        }

        int medRing0 = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMaxChunks(0, 1.0f);
        int ultraRing0 = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMaxChunks(
                0, dev.seedgenlod.lod.LodDetailPreset.ULTRA.distanceScale());
        int lowRing0 = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMaxChunks(
                0, dev.seedgenlod.lod.LodDetailPreset.VERY_LOW.distanceScale());
        assertEquals(24, medRing0);
        assertEquals(48, ultraRing0);
        assertEquals(true, lowRing0 < medRing0);

        // Verify LodQuadTree actually splits a 360m-away LOD1 column into LOD0 under ULTRA but keeps LOD1 under MEDIUM
        var qt = new dev.seedgenlod.lod.LodQuadTree();
        for (int l = 7; l >= 1; l--) {
            int sx = Math.floorDiv(23, 1 << l);
            qt.setColumnGpuReady(l, sx, 0, true);
        }
        // Populate all 4 children of LOD1 (sx=11, sz=0) -> LOD0 (22..23, 0..1), located at x = 352..384m
        int lod1Sx = 11;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                qt.setColumnGpuReady(0, lod1Sx * 2 + dx, dz, true);
            }
        }
        // Also populate sibling LOD1..LOD6 nodes along the path so top-down split reaches LOD1 (11, 0)
        for (int l = 6; l >= 1; l--) {
            int psx = Math.floorDiv(lod1Sx, 1 << (l - 1));
            int parentSx = Math.floorDiv(psx, 2);
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    qt.setColumnGpuReady(l, parentSx * 2 + dx, dz, true);
                }
            }
        }

        float focal = dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS;
        qt.evaluateCut(0.0, 64.0, 8.0, 2048.0f, 0.0f, focal,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, null, null);
        assertFalse(qt.isColumnCutDraw(LodWorldPyramid.packKey(0, 22, 0, 0)),
                "At 352m under MEDIUM preset, LOD0 should stay merged into LOD1");

        qt.evaluateCut(0.0, 64.0, 8.0, 2048.0f, 0.0f, focal,
                dev.seedgenlod.lod.LodDetailPreset.ULTRA.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.ULTRA.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, null, null);
        assertEquals(true, qt.isColumnCutDraw(LodWorldPyramid.packKey(0, 22, 0, 0)),
                "At 352m under ULTRA preset (2.0x), LOD1 must split down to LOD0");
    }

    @Test
    void meshWorkerClearQueueRejectsStaleEpochAndQuiescesActiveWorkers() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            var worker = new dev.seedgenlod.render.common.LodMeshWorker(pyramid);
            try {
                var meshStarted = new java.util.concurrent.CountDownLatch(1);
                var releaseMesh = new java.util.concurrent.CountDownLatch(1);
                worker.setModelQuadSupport(blockId -> {
                    meshStarted.countDown();
                    try {
                        releaseMesh.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return null;
                }, null);

                int[] colors = new int[LodSection.VOLUME];
                long[] uvs = new long[LodSection.VOLUME];
                int[] subBoxes = new int[LodSection.VOLUME];
                int[] blockIds = new int[LodSection.VOLUME];
                colors[0] = (LodSection.TAG_PARTIAL << 24) | 0x448833;
                subBoxes[0] = BlockVisualResolver.packSubBox(0, 0, 0, 16, 8, 16);
                blockIds[0] = 1;

                LodSection sec1 = pyramid.getOrCreateSection(0, 0, 4, 0);
                sec1.fillFromArray(colors, uvs, subBoxes, blockIds);
                pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 0, 4, 0));

                long epochBefore = worker.getWorldEpoch();
                worker.scheduleDirtySections();
                assertEquals(true, meshStarted.await(5, java.util.concurrent.TimeUnit.SECONDS),
                        "Mesher thread must enter active meshing before clearQueue()");

                // Clear queue while worker is actively meshing sec1; stale result must never reach readyMeshes
                worker.clearQueue();
                assertEquals(epochBefore + 1L, worker.getWorldEpoch());
                releaseMesh.countDown();

                long waitDeadline = System.nanoTime() + 5_000_000_000L;
                while ((worker.getInFlightCount() > 0 || worker.getActiveWorkerCount() > 0)
                        && System.nanoTime() < waitDeadline) {
                    Thread.sleep(5);
                }
                assertEquals(0, worker.getActiveWorkerCount());
                assertEquals(0, worker.getInFlightCount());
                assertEquals(0, worker.getReadyMeshCount(),
                        "Stale-epoch mesh completed after clearQueue() must be discarded");

                // Now verify clearQueueAndQuiesce waits for an active worker before returning
                var started2 = new java.util.concurrent.CountDownLatch(1);
                var finished2 = new java.util.concurrent.atomic.AtomicBoolean(false);
                worker.setModelQuadSupport(blockId -> {
                    started2.countDown();
                    try {
                        Thread.sleep(80);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    finished2.set(true);
                    return null;
                }, null);

                LodSection sec2 = pyramid.getOrCreateSection(0, 1, 4, 0);
                sec2.fillFromArray(colors, uvs, subBoxes, blockIds);
                pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 1, 4, 0));
                worker.scheduleDirtySections();
                assertEquals(true, started2.await(5, java.util.concurrent.TimeUnit.SECONDS));

                assertEquals(true, worker.clearQueueAndQuiesce(5000L),
                        "clearQueueAndQuiesce must return true once active worker completes");
                assertEquals(true, finished2.get(),
                        "clearQueueAndQuiesce must wait until active worker finishes before returning");
                assertEquals(0, worker.getActiveWorkerCount());
                assertEquals(0, worker.getReadyMeshCount(),
                        "Stale-epoch mesh must not remain in readyMeshes after quiesce");
            } finally {
                worker.shutdown();
            }
        }
    }

    @Test
    void configDoubleSliderSnapsWithoutIeee754Noise() {
        for (int i = 0; i <= 30; i++) {
            double raw = i * 0.05;
            double snapped = dev.seedgenlod.client.ui.SeedgenConfigScreen.snapDoubleToStep(raw, 0.0, 1.5, 0.05);
            String expected = new java.math.BigDecimal("0.05").multiply(java.math.BigDecimal.valueOf(i)).stripTrailingZeros().toPlainString();
            String actual = java.math.BigDecimal.valueOf(snapped).stripTrailingZeros().toPlainString();
            assertEquals(expected, actual, "Step " + i + " must round cleanly without IEEE-754 drift");
        }
        assertEquals(0.0, dev.seedgenlod.client.ui.SeedgenConfigScreen.snapDoubleToStep(-0.5, 0.0, 1.5, 0.05));
        assertEquals(1.5, dev.seedgenlod.client.ui.SeedgenConfigScreen.snapDoubleToStep(2.0, 0.0, 1.5, 0.05));
    }

    @Test
    void quadTreeAndGazeFocusUseDynamicWorldYBoundsAndLongRangeDistance() {
        // 1. LodQuadTree rootSpan scales dynamically past the legacy hardcoded cap of 8 (>16 km horizon)
        assertEquals(17, dev.seedgenlod.lod.LodQuadTree.computeRootSpan(32768.0f));
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        qt.evaluateCut(
                0.0, 64.0, 0.0, 24576.0f, 0.0f,
                dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_SPLIT_SSE,
                dev.seedgenlod.lod.LodQuadTree.DEFAULT_MERGE_SSE,
                null, null, Float.POSITIVE_INFINITY, null,
                -512, 1024, null
        );
        // Root (7, 10, 0) spans x=[20480..22528), well beyond 8*2048=16384 blocks
        var farRoot = qt.getNode(7, 10, 0);
        assertNotNull(farRoot, "Quadtree must create LOD7 roots dynamically beyond 8-root span");
        assertEquals(-512, farRoot.getMinSurfaceY(), "Default node minSurfaceY must match dynamic worldMinY");
        assertEquals(1024, farRoot.getMaxSurfaceY(), "Default node maxSurfaceY must match dynamic worldMaxY");

        // 2. GazeFocusTracker raymarch exceeds 8192m when maxDistBlocks is larger and honors dynamic minWorldY
        dev.seedgenlod.lod.GazeFocusTracker.HeightSampler deepValley = (wx, wz) -> -200;
        double[] farHit = dev.seedgenlod.lod.GazeFocusTracker.raymarchTerrainPoint(
                0.0, 200.0, 0.0,
                12000.0f, -400.0f, 0.0f,
                16384.0f, -512, deepValley
        );
        assertNotNull(farHit, "Raymarch must reach distant deep terrain beyond 8192m and below Y=-64");
        assertEquals(true, farHit[0] > 9000.0 && farHit[0] <= 16384.0, "Hit X must lie beyond 8192m: " + farHit[0]);
        assertEquals(-200.0, farHit[1], 1e-6);

        // 3. Underground GazeFocusTracker normalizes look vector and clamps to dynamic [minWorldY, maxWorldY]
        dev.seedgenlod.lod.GazeFocusTracker tracker = new dev.seedgenlod.lod.GazeFocusTracker();
        var deepTarget = tracker.update(
                true, true, 12.0f,
                0.0, -300.0, 0.0,
                0.0f, -10.0f, 10.0f, // unnormalized diagonal
                1024.0f, 3, deepValley, 20_000L, true, -512, 1024
        );
        assertEquals(true, deepTarget.active());
        double expectedDist = 160.0;
        double expectedOffset = expectedDist / Math.sqrt(2.0);
        assertEquals(-300.0 - expectedOffset, deepTarget.y(), 1.0,
                "Underground focus must normalize look vector and allow Y below legacy -60 clamp");
        assertEquals(expectedOffset, deepTarget.z(), 1.0,
                "Underground focus Z must use normalized look vector");
        double lookMag = Math.sqrt(
                deepTarget.lookX() * deepTarget.lookX()
                        + deepTarget.lookY() * deepTarget.lookY()
                        + deepTarget.lookZ() * deepTarget.lookZ());
        assertEquals(1.0, lookMag, 1e-4, "FocusTarget look vector must be normalized");
    }

    @Test
    void dhOriginYDeepHeightmapAndWideVanillaCoverageHaveNoHardcodedCaps() {
        // 1. DhCompatPipeline.computeDhOriginY stays <= -512 for vanilla and scales down aligned to 16 for deep worlds
        assertEquals(-512, dev.seedgenlod.compat.dh.DhCompatPipeline.computeDhOriginY(-64));
        assertEquals(-512, dev.seedgenlod.compat.dh.DhCompatPipeline.computeDhOriginY(0));
        int deepOrigin = dev.seedgenlod.compat.dh.DhCompatPipeline.computeDhOriginY(-1024);
        assertEquals(true, deepOrigin <= -1024 - 64 && Math.floorMod(deepOrigin, 16) == 0,
                "Deep world dhOriginY must sit safely below minBuildHeight and stay 16-aligned: " + deepOrigin);

        // 2. LodWorldPyramid.extractColumnHeightmap256 preserves valid surfaces below Y=-1500
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int[] voxelsTop = new int[LodSection.VOLUME];
            int[] voxelsBot = new int[LodSection.VOLUME];
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x808080;
            voxelsTop[LodSection.index(0, 5, 0)] = stone; // sy = -100 -> y = -1600 + 5 + 1 = -1594
            voxelsBot[LodSection.index(0, 10, 0)] = stone; // sy = -120 -> y = -1920 + 10 + 1 = -1909
            pyramid.getOrCreateSection(0, 0, -100, 0).fillFromArray(voxelsTop, new long[LodSection.VOLUME]);
            pyramid.getOrCreateSection(0, 0, -120, 0).fillFromArray(voxelsBot, new long[LodSection.VOLUME]);

            float[] hm = new float[256];
            assertEquals(true, pyramid.extractColumnHeightmap256(0, 0, 0, hm));
            assertEquals(-1594.0f, hm[0], 1e-4f,
                    "Higher section below -1500 must NOT be overwritten by deeper section");
            assertEquals(Float.NEGATIVE_INFINITY, hm[1]);
        }

        // 3. VanillaChunkCoverage dynamically expands CPU grid for renderDistance >= 32 while keeping 128-word GPU mask
        dev.seedgenlod.lod.VanillaChunkCoverage cov = new dev.seedgenlod.lod.VanillaChunkCoverage();
        cov.resetCentered(10, -10, 32);
        assertEquals(128, cov.getCoverageGridChunks(), "renderDistance=32 must expand CPU coverage grid to 128x128");
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.WORD_COUNT, cov.getMaskWords().length);
        assertEquals(10 - 32, cov.getOriginChunkX());
        assertEquals(-10 - 32, cov.getOriginChunkZ());

        // Far chunk at offset +32 is tracked on CPU (quadtree), inner chunk at offset +5 is tracked on both CPU and GPU
        cov.setChunkCovered(10 + 32, -10);
        cov.setChunkCovered(10 + 5, -10);
        assertEquals(true, cov.isChunkCovered(10 + 32, -10));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.FULL, cov.classify(0, 10 + 32, -10));
        assertEquals(dev.seedgenlod.lod.VanillaChunkCoverage.State.PARTIAL, cov.classify(1, (10 + 32) >> 1, (-10) >> 1));
        int innerBit = (32 << 6) | (32 + 5);
        assertEquals(true, (cov.getMaskWords()[innerBit >>> 5] & (1 << (innerBit & 31))) != 0,
                "Inner 64x64 GPU mask must remain populated alongside expanded CPU coverage");
    }

    @Test
    void vanillaExactDepthReprojectionOccludesBehindCloudsAndPreservesCloserClouds() {
        float lodNear = 16.0f;
        float lodFar = 8192.0f;
        float vanNear = 0.05f;
        float vanFar = 768.0f;

        // Sky pixel must stay 1.0 (discard)
        assertEquals(1.0f, dev.seedgenlod.render.common.DepthRangeMath.reprojectLodDepthExactToVanilla(
                1.0f, lodNear, lodFar, vanNear, vanFar), 1e-6f);

        // Near LOD cliff at 150m must reproject 1:1 to vanilla depth of 150m
        float distCliff = 150.0f;
        float lodDepthCliff = 1.0f - (lodNear * (lodFar - distCliff)) / (distCliff * (lodFar - lodNear));
        float reprojectedCliff = dev.seedgenlod.render.common.DepthRangeMath.reprojectLodDepthExactToVanilla(
                lodDepthCliff, lodNear, lodFar, vanNear, vanFar);
        float expectedVanCliff = 1.0f - (vanNear * (vanFar - distCliff)) / (distCliff * (vanFar - vanNear));
        assertEquals(expectedVanCliff, reprojectedCliff, 1e-5f,
                "LOD cliff inside vanilla far plane must reproject 1:1 into vanilla depth");

        float cloudBehind = 1.0f - (vanNear * (vanFar - 250.0f)) / (250.0f * (vanFar - vanNear));
        float cloudInFront = 1.0f - (vanNear * (vanFar - 90.0f)) / (90.0f * (vanFar - vanNear));
        assertEquals(true, reprojectedCliff < cloudBehind,
                "LOD cliff at 150m must have smaller depth than cloud behind it at 250m");
        assertEquals(true, reprojectedCliff > cloudInFront,
                "Cloud in front at 90m must have smaller depth than LOD cliff at 150m");

        // Distant LOD mountain at 1200m (beyond vanilla far plane 768m) must return 1.0 (discard)
        // so closer vanilla clouds at 300m render cleanly in front of the mountain
        float distMountain = 1200.0f;
        float lodDepthMountain = 1.0f - (lodNear * (lodFar - distMountain)) / (distMountain * (lodFar - lodNear));
        float reprojectedMountain = dev.seedgenlod.render.common.DepthRangeMath.reprojectLodDepthExactToVanilla(
                lodDepthMountain, lodNear, lodFar, vanNear, vanFar);
        assertEquals(1.0f, reprojectedMountain, 1e-6f,
                "LOD mountain beyond vanilla far plane must not write compressed depth in front of vanilla clouds");
    }

    @Test
    void lowerGapVerticalCutoffSplitsFloatingIslandFromUnrenderedGround() {
        // No unrendered lower layer -> disabled
        assertEquals(0.0f, LodViewMath.resolveLowerGapVerticalCutoff(false, 20.0f, 160.0f, 164.0f), 1e-6f);
        assertEquals(0.0f, LodViewMath.resolveLowerGapVerticalCutoff(true, 20.0f, 160.0f, 0.0f), 1e-6f);
        assertEquals(0.0f, LodViewMath.resolveLowerGapVerticalCutoff(true, 20.0f, 160.0f, Float.NaN), 1e-6f);

        // Camera near floating island (upper extent 40m), lower ground unrendered at 180m, safeVertDist 164m -> midpoint 110m
        float midCutoff = LodViewMath.resolveLowerGapVerticalCutoff(true, 40.0f, 180.0f, 164.0f);
        assertEquals(110.0f, midCutoff, 1e-4f);
        assertEquals(true, midCutoff > 40.0f && midCutoff < 180.0f,
                "Cutoff must sit strictly between floating island and lower ground");

        // Midpoint clamped to safeVanillaVertDist when gap exceeds vanilla vertical range
        assertEquals(164.0f, LodViewMath.resolveLowerGapVerticalCutoff(true, 100.0f, 300.0f, 164.0f), 1e-4f);

        // Very narrow gap / overlapping bounds falls back to safeVanillaVertDist
        assertEquals(164.0f, LodViewMath.resolveLowerGapVerticalCutoff(true, 80.0f, 84.0f, 164.0f), 1e-4f);

        // Very close gap still respects minimum 24m floor
        assertEquals(24.0f, LodViewMath.resolveLowerGapVerticalCutoff(true, 5.0f, 20.0f, 100.0f), 1e-4f);

        // VanillaChunkCoverage stores, sanitizes, and resets verticalCutoffBlocks
        dev.seedgenlod.lod.VanillaChunkCoverage cov = new dev.seedgenlod.lod.VanillaChunkCoverage();
        cov.setVerticalCutoffBlocks(96.0f);
        assertEquals(96.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(-10.0f);
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(Float.NaN);
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(Float.POSITIVE_INFINITY);
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(112.0f);
        cov.resetCentered(0, 0, 12);
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(112.0f);
        cov.reset(0, 0);
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
        cov.setVerticalCutoffBlocks(112.0f);
        cov.clear();
        assertEquals(0.0f, cov.getVerticalCutoffBlocks(), 1e-6f);
    }

    @Test
    void lodSectionMeshRevisionTracksMutationsAndSkipsCompaction() {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00777777;
        try (LodSection sec = new LodSection(0, 0, 4, 0)) {
            assertEquals(0L, sec.getMeshRevision(), "Initial meshRevision must be 0");
            assertEquals(0L, sec.getRevision(), "Disk revision must remain untouched");

            sec.set(1, 1, 1, stone, 1L);
            long rev1 = sec.getMeshRevision();
            assertEquals(true, rev1 > 0L, "Voxel write must bump meshRevision");
            assertEquals(0L, sec.getRevision(), "Voxel write must not mutate disk revision");

            assertFalse(sec.clearDirtyMeshIfUnchanged(0L), "Stale revision must not clear dirtyMesh");
            assertEquals(true, sec.isDirtyMesh(), "dirtyMesh must remain true on stale clear attempt");
            assertEquals(true, sec.clearDirtyMeshIfUnchanged(rev1), "Matching revision must clear dirtyMesh");
            assertFalse(sec.isDirtyMesh(), "dirtyMesh must clear when revision matches");

            sec.restoreDirtyMesh();
            assertEquals(true, sec.isDirtyMesh(), "restoreDirtyMesh must set dirtyMesh");
            assertEquals(rev1, sec.getMeshRevision(), "restoreDirtyMesh must not bump meshRevision");

            sec.clearDirtyMesh();
            sec.commitDenseToSvdag();
            assertEquals(rev1, sec.getMeshRevision(), "Internal SVDAG compaction must not bump meshRevision");
            assertFalse(sec.isDirtyMesh(), "Internal SVDAG compaction must not flip dirtyMesh");

            sec.clear();
            long rev2 = sec.getMeshRevision();
            assertEquals(true, rev2 > rev1, "clear() must bump meshRevision");

            sec.markDirtyMesh();
            long rev3 = sec.getMeshRevision();
            assertEquals(true, rev3 > rev2, "markDirtyMesh() must bump meshRevision");
        }
    }

    @Test
    void viewConeFromZoomAndContainsNodeGeometry() {
        // Normal FOV / zero look vector returns INACTIVE
        assertFalse(dev.seedgenlod.lod.GazeFocusTracker.ViewCone.fromZoom(
                0, 80, 0, 0, 0, 1, 1.43f, 16f / 9f, 1080, false, true).isActive());
        assertFalse(dev.seedgenlod.lod.GazeFocusTracker.ViewCone.fromZoom(
                0, 80, 0, 0, 0, 0, 14.3f, 16f / 9f, 1080, true, true).isActive());

        // Scoping enforces active cone even with unzoomed projM11
        dev.seedgenlod.lod.GazeFocusTracker.ViewCone cone = dev.seedgenlod.lod.GazeFocusTracker.ViewCone.fromZoom(
                0, 80, 0, 1, 0, 0, 1.43f, 16f / 9f, 1080, true, false);
        assertEquals(true, cone.isActive());
        assertFalse(cone.allowLod0());
        assertEquals(true, cone.containsNode(900, 60, -16, 932, 100, 16), "On-axis node must be inside cone");
        assertEquals(true, cone.containsNode(-10, 60, -10, 10, 100, 10), "Node enclosing origin must be inside cone");
        assertFalse(cone.containsNode(-932, 60, -16, -900, 100, 16), "Behind-camera node must be outside cone");
        assertFalse(cone.containsNode(500, 60, 800, 532, 100, 832), "Far off-axis node must be outside cone");

        // Sky miss keeps activeCone with allowLod0 = false
        dev.seedgenlod.lod.GazeFocusTracker tracker = new dev.seedgenlod.lod.GazeFocusTracker();
        dev.seedgenlod.lod.LodQuadTree.FocusTarget target = tracker.update(
                true, true, 14.3f, 0, 80, 0, 0, 1, 0, 2000f, 3, (wx, wz) -> 64, 100L, false, -64, 512);
        assertFalse(target.active(), "Sky miss must still return inactive FocusTarget");
        assertEquals(true, tracker.getActiveCone().isActive(), "Active zoom cone must persist on sky miss");
        assertFalse(tracker.getActiveCone().allowLod0(), "Sky miss cone must keep allowLod0 disabled");
        tracker.clear();
        assertFalse(tracker.getActiveCone().isActive(), "clear() must reset activeCone");
    }

    @Test
    void computeConeFocalBoostFalloffAndCap() {
        dev.seedgenlod.lod.GazeFocusTracker.ViewCone cone = dev.seedgenlod.lod.GazeFocusTracker.ViewCone.fromZoom(
                0, 80, 0, 1, 0, 0, 14.28148f, 16f / 9f, 1080, true, true);
        float baseFocal = 770.0f;
        float axial = dev.seedgenlod.lod.LodQuadTree.computeConeFocalBoost(
                500, 60, -16, 532, 100, 16, baseFocal, cone);
        float offAxisEdge = dev.seedgenlod.lod.LodQuadTree.computeConeFocalBoost(
                500, 60, 60, 532, 100, 92, baseFocal, cone);
        float outside = dev.seedgenlod.lod.LodQuadTree.computeConeFocalBoost(
                500, 60, 800, 532, 100, 832, baseFocal, cone);
        float farAxial = dev.seedgenlod.lod.LodQuadTree.computeConeFocalBoost(
                4000, 60, -16, 4032, 100, 16, baseFocal, cone);

        assertEquals(true, axial > offAxisEdge, "Axial cone boost must exceed edge boost");
        assertEquals(true, offAxisEdge >= baseFocal, "Edge cone boost must stay >= baseFocal");
        assertEquals(baseFocal, outside, 1e-4f, "Outside cone must return exact baseFocal");
        assertEquals(true, axial > farAxial, "Distance attenuation past 1200m must taper boost");
        assertEquals(true, axial <= dev.seedgenlod.lod.LodQuadTree.MAX_FOCUS_LOCAL_FOCAL_PIXELS,
                "Cone boost must never exceed MAX_FOCUS_LOCAL_FOCAL_PIXELS");
    }

    @Test
    void coarseBandsScaleWithoutOverflowAndCapToKeyBits() {
        assertEquals(14, dev.seedgenlod.lod.CoarseBands.DEFAULT_SECTIONS_ACROSS_BAND);
        assertEquals(15, dev.seedgenlod.lod.CoarseBands.MAX_KEY_LEVEL);
        assertEquals(16, dev.seedgenlod.lod.CoarseBands.VOXELS_PER_SECTION);

        // sectionBlocks(0..15) stays exact in long and clamps outside [0, 15]
        assertEquals(16L, dev.seedgenlod.lod.CoarseBands.sectionBlocks(-5));
        for (int level = 0; level <= dev.seedgenlod.lod.CoarseBands.MAX_KEY_LEVEL; level++) {
            assertEquals(16L << level, dev.seedgenlod.lod.CoarseBands.sectionBlocks(level));
        }
        assertEquals(524_288L, dev.seedgenlod.lod.CoarseBands.sectionBlocks(99));

        // levelForDistance handles exact powers of 2, clamps, and guards NaN/Inf/<=0
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.levelForDistance(0.0, 256.0, 0, 15));
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.levelForDistance(-100.0, 256.0, 0, 15));
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.levelForDistance(Double.NaN, 256.0, 0, 15));
        assertEquals(15, dev.seedgenlod.lod.CoarseBands.levelForDistance(Double.POSITIVE_INFINITY, 256.0, 0, 15));
        assertEquals(2, dev.seedgenlod.lod.CoarseBands.levelForDistance(100.0, 0.0, 2, 12));
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.levelForDistance(256.0, 256.0, 0, 15));
        assertEquals(1, dev.seedgenlod.lod.CoarseBands.levelForDistance(512.0, 256.0, 0, 15));
        assertEquals(3, dev.seedgenlod.lod.CoarseBands.levelForDistance(2048.0, 256.0, 0, 15));
        assertEquals(6, dev.seedgenlod.lod.CoarseBands.levelForDistance(100_000.0, 256.0, 0, 6));
        assertEquals(4, dev.seedgenlod.lod.CoarseBands.levelForDistance(512.0, 256.0, 4, 10));

        // computeBandRanges covers 100,000+ block horizon monotonically without gaps
        double[][] bands = dev.seedgenlod.lod.CoarseBands.computeBandRanges(1024.0, 120_000.0, 4, 10, 14);
        assertEquals(true, bands.length > 0);
        assertEquals(1024.0, bands[0][0], 1e-6);
        assertEquals(120_000.0, bands[bands.length - 1][1], 1e-6);
        double expectedCursor = 1024.0;
        int bandLevel = 4;
        for (double[] band : bands) {
            assertEquals(expectedCursor, band[0], 1e-6, "Bands must have zero gaps or overlaps");
            assertEquals(true, band[1] > band[0], "Band width must be strictly positive");
            double maxWidth = 14.0 * dev.seedgenlod.lod.CoarseBands.sectionBlocks(bandLevel);
            assertEquals(true, (band[1] - band[0]) <= maxWidth + 1e-6,
                    "Band width must not exceed sectionsAcrossBand * sectionBlocks(level)");
            expectedCursor = band[1];
            if (bandLevel < 10) {
                bandLevel++;
            }
        }

        // Degenerate band inputs produce empty array
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.computeBandRanges(500.0, 500.0, 4, 8, 14).length);
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.computeBandRanges(600.0, 500.0, 4, 8, 14).length);
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.computeBandRanges(Double.NaN, 500.0, 4, 8, 14).length);

        // computeBandRanges repeats lastBandLevel cleanly when horizon exceeds single ladder pass
        double[][] repeated = dev.seedgenlod.lod.CoarseBands.computeBandRanges(0.0, 50_000.0, 4, 5, 14);
        assertEquals(0.0, repeated[0][0], 1e-6);
        assertEquals(50_000.0, repeated[repeated.length - 1][1], 1e-6);
        double maxL5Width = 14.0 * dev.seedgenlod.lod.CoarseBands.sectionBlocks(5);
        for (int i = 0; i < repeated.length; i++) {
            assertEquals(true, repeated[i][1] > repeated[i][0]);
            if (i > 0) {
                assertEquals(repeated[i - 1][1], repeated[i][0], 1e-6);
            }
            assertEquals(true, (repeated[i][1] - repeated[i][0]) <= maxL5Width + 1e-6);
        }

        // computeVerticalLayers handles dynamic Y bounds without overflow
        assertEquals(24, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(-64, 320, 0));
        assertEquals(12, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(-64, 320, 1));
        assertEquals(1, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(-64, 320, 5));
        assertEquals(64, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(0, 1024, 0));
        assertEquals(128, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(-512, 1536, 0));
        assertEquals(268_435_456, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(Integer.MIN_VALUE, Integer.MAX_VALUE, 0));
        assertEquals(8192, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(Integer.MIN_VALUE, Integer.MAX_VALUE, 15));
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(320, 320, 0));
        assertEquals(0, dev.seedgenlod.lod.CoarseBands.computeVerticalLayers(320, -64, 0));
    }

    @Test
    void coarseBandsShadowCutoffAndFarFogFade() {
        // Shadows stop beyond shadowMaxDistBlocks (e.g. never render shadows at 100k blocks)
        assertEquals(true, dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(0.0, 1024.0));
        assertEquals(true, dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(512.0, 1024.0));
        assertEquals(true, dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(1024.0, 1024.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(1024.1, 1024.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(100_000.0, 1024.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(10.0, 0.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(10.0, -50.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(10.0, Double.NaN));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(10.0, Double.POSITIVE_INFINITY));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(Double.NaN, 1024.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(-1.0, 1024.0));
        assertFalse(dev.seedgenlod.lod.CoarseBands.shouldRenderShadows(Double.POSITIVE_INFINITY, 1024.0));

        // computeFarFogFactor smoothstep ramps 0 -> 0.5 -> 1 over [fogStart, fogEnd]
        double fogStart = 40_000.0;
        double fogEnd = 100_000.0;
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(0.0, fogStart, fogEnd), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(fogStart, fogStart, fogEnd), 1e-6f);
        assertEquals(0.15625f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(55_000.0, fogStart, fogEnd), 1e-6f);
        assertEquals(0.5f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(70_000.0, fogStart, fogEnd), 1e-6f);
        assertEquals(0.84375f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(85_000.0, fogStart, fogEnd), 1e-6f);
        assertEquals(1.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(fogEnd, fogStart, fogEnd), 1e-6f);
        assertEquals(1.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(150_000.0, fogStart, fogEnd), 1e-6f);

        // Edge / degenerate / NaN / Infinity guards
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(999.0, 1000.0, 1000.0), 1e-6f);
        assertEquals(1.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(1000.0, 1000.0, 1000.0), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(400.0, 1000.0, 500.0), 1e-6f);
        assertEquals(1.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(500.0, 1000.0, 500.0), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(Double.NaN, fogStart, fogEnd), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(50_000.0, Double.NaN, fogEnd), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(50_000.0, fogStart, Double.NaN), 1e-6f);
        assertEquals(0.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(Double.NEGATIVE_INFINITY, fogStart, fogEnd), 1e-6f);
        assertEquals(1.0f, dev.seedgenlod.lod.CoarseBands.computeFarFogFactor(Double.POSITIVE_INFINITY, fogStart, fogEnd), 1e-6f);
    }

    @Test
    void expandedQuadArenaMemoryAccountingAndVramGuardWorkAccurately() {
        // 8M opaque @ 28B stride + 262k water @ 28B + 8M EBO (24B/quad) + 64B draw SSBO
        long expected8mDh = 8_388_608L * 4L * 28L
                + 262_144L * 4L * 28L
                + 8_388_608L * 6L * 4L
                + dev.seedgenlod.render.common.ExpandedQuadArena.DRAW_BUFFER_BYTES;
        assertEquals(expected8mDh,
                dev.seedgenlod.render.common.ExpandedQuadArena.computeAllocatedBytes(8_388_608, 262_144, 8_388_608, 28));

        // 1M opaque + 262k water @ 52B Iris terrain stride
        long expected1mIris = 1_048_576L * 4L * 52L
                + 262_144L * 4L * 52L
                + 1_048_576L * 6L * 4L
                + dev.seedgenlod.render.common.ExpandedQuadArena.DRAW_BUFFER_BYTES;
        assertEquals(expected1mIris,
                dev.seedgenlod.render.common.ExpandedQuadArena.computeAllocatedBytes(1_048_576, 262_144, 1_048_576, 52));

        // Unknown driver VRAM (<= 0) always permits growth up to static cap
        long mb = 1024L * 1024L;
        assertEquals(true, dev.seedgenlod.render.common.ExpandedQuadArena.canAffordExpansion(256L * mb, 512L * mb, -1L));
        assertEquals(true, dev.seedgenlod.render.common.ExpandedQuadArena.canAffordExpansion(256L * mb, 512L * mb, 0L));

        // Must preserve at least 50% of currently free VRAM
        assertEquals(true, dev.seedgenlod.render.common.ExpandedQuadArena.canAffordExpansion(256L * mb, 512L * mb, 512L * mb));
        assertFalse(dev.seedgenlod.render.common.ExpandedQuadArena.canAffordExpansion(256L * mb, 768L * mb, 800L * mb));
        // Non-growing checks are always allowed
        assertEquals(true, dev.seedgenlod.render.common.ExpandedQuadArena.canAffordExpansion(512L * mb, 512L * mb, 1L * mb));
    }

    @Test
    void lodMemoryBudgetAccountsForExpandedArenaWithoutFeedbackLoop() {
        long mb = 1024L * 1024L;
        assertEquals(1.25, dev.seedgenlod.lod.LodMemoryBudget.DEFAULT_EXPANDED_MULTIPLIER, 1e-6);

        // Unknown VRAM remains unbounded
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                -1L, 256L * mb, 512L * mb, 16_384L, 4.0, true).isUnbounded());

        // Total VRAM pool stays strictly invariant when ExpandedQuadArena grows and free VRAM drops equally
        var beforeExpand = dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                2560L * mb, 300L * mb, 560L * mb, 16_384L, 4.0, true);
        var afterExpand = dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                2000L * mb, 300L * mb, 1120L * mb, 16_384L, 4.0, true);
        assertEquals(beforeExpand.geometryCapacityBytes(), afterExpand.geometryCapacityBytes());
        assertEquals(true, afterExpand.maxSections() < beforeExpand.maxSections(),
                "Growing ExpandedQuadArena must reduce remaining resident section budget honestly");
        assertEquals(true, afterExpand.maxSections() >= 1 && afterExpand.maxActiveLeaves() >= 1);

        // Extreme expanded usage never deadlocks budget to 0 sections or 0 leaves
        var extreme = dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                64L * mb, 64L * mb, 2048L * mb, 16_384L, 4.0, true);
        assertFalse(extreme.isUnbounded());
        assertEquals(true, extreme.maxSections() >= 1);
        assertEquals(true, extreme.maxActiveLeaves() >= 1);
    }

    @Test
    void relativeHiZBiasAndVanillaToDhDepthReprojectionPreservePrecision() {
        // Mirror cull.comp relative bias: clamp((1.0 - occDepth) * 0.015, 2e-6, 4e-4)
        float dhNear = 1.0f, dhFar = 11878.4f;
        float[] occDists = {200.0f, 500.0f, 1000.0f, 1500.0f, 2000.0f, 4000.0f};
        for (float d : occDists) {
            float occ = (dhFar * (d - dhNear)) / (d * (dhFar - dhNear));
            float behind = (dhFar * ((d + 64.0f) - dhNear)) / ((d + 64.0f) * (dhFar - dhNear));
            float relBias = Math.max(0.000002f, Math.min(0.0004f, (1.0f - occ) * 0.015f));
            assertEquals(true, behind > occ + relBias,
                    "At near=1.0, +64m behind occluder at " + d + "m must pass relative Hi-Z bias");
        }
        // Sky (1.0) must never occlude anything <= 1.0
        float skyBias = Math.max(0.000002f, Math.min(0.0004f, (1.0f - 1.0f) * 0.015f));
        assertFalse(1.0f > 1.0f + skyBias);

        // Mirror hiz_downsample.comp reprojectVanillaDepthToDh
        float vanNear = 0.05f, vanFar = 384.0f;
        float prevDh = 0.0f;
        for (float dist : new float[]{16.0f, 32.0f, 64.0f, 96.0f, 160.0f}) {
            float vanD = (vanFar * (dist - vanNear)) / (dist * (vanFar - vanNear));
            float linZ = (vanNear * vanFar) / Math.max(1e-6f, vanFar - vanD * (vanFar - vanNear));
            float safeZ = Math.min(dhFar, linZ * 1.01f);
            float dhD = (dhFar * (safeZ - dhNear)) / (safeZ * (dhFar - dhNear));
            assertEquals(true, dhD > prevDh && dhD < 1.0f,
                    "Reprojected vanilla depth must be monotonic and below sky at " + dist + "m");
            prevDh = dhD;
        }
    }

    @Test
    void quadTreeDemandPrioritizesNearSpawnBandOverFarHorizonRoots() {
        var qt = new dev.seedgenlod.lod.LodQuadTree();
        float focal = dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS;
        // Player at (112, 433, 0) with 512-chunk (8192m) horizon
        qt.evaluateCut(
                112.0, 433.0, 0.0,
                512.0f * 16.0f, 0.0f, focal,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, null, -64, 512, null
        );
        long[] demand = qt.getLatestDemandKeys();
        assertEquals(true, demand.length > 0);
        // On an empty quadtree, the first demands must be the near LOD7 roots abutting (112, 0), NOT 6km horizon roots
        long firstKey = demand[0];
        int lvl = LodWorldPyramid.unpackLevel(firstKey);
        int sx = LodWorldPyramid.unpackSx(firstKey);
        int sz = LodWorldPyramid.unpackSz(firstKey);
        double size = 16.0 * (1 << lvl);
        double dx = Math.max(0.0, Math.max(sx * size - 112.0, 112.0 - (sx + 1) * size));
        double dz = Math.max(0.0, Math.max(sz * size - 0.0, 0.0 - (sz + 1) * size));
        double aabbDist = Math.hypot(dx, dz);
        assertEquals(true, aabbDist <= 512.0,
                "First quadtree demand must target <=512m near-player band, got L=" + lvl + " aabbDist=" + aabbDist);

        // Once the 4 spawn LOD7 corners and local LOD6(0,0) complete (with LOD6(1,1) and 6km horizon LOD7s still missing),
        // the near band must queue LOD6 unlockers + prefetched LOD5(0,0) ahead of every far >512m horizon LOD7 root.
        qt.setColumnGpuReady(7, 0, 0, true);
        qt.setColumnGpuReady(7, -1, 0, true);
        qt.setColumnGpuReady(7, 0, -1, true);
        qt.setColumnGpuReady(7, -1, -1, true);
        qt.setColumnGpuReady(6, 0, 0, true);
        qt.evaluateCut(
                112.0, 433.0, 0.0,
                512.0f * 16.0f, 0.0f, focal,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, null, -64, 512, null
        );
        long[] waterfallDemand = qt.getLatestDemandKeys();
        long nearLod5Key = LodWorldPyramid.packKey(5, 0, 0, 0);
        int nearLod5Idx = -1;
        int firstFarLod7Idx = Integer.MAX_VALUE;
        for (int i = 0; i < waterfallDemand.length; i++) {
            long k = waterfallDemand[i];
            int kLvl = LodWorldPyramid.unpackLevel(k);
            int kSx = LodWorldPyramid.unpackSx(k);
            int kSz = LodWorldPyramid.unpackSz(k);
            if (k == nearLod5Key && nearLod5Idx < 0) {
                nearLod5Idx = i;
            }
            double kSize = 16.0 * (1 << kLvl);
            double kDx = Math.max(0.0, Math.max(kSx * kSize - 112.0, 112.0 - (kSx + 1) * kSize));
            double kDz = Math.max(0.0, Math.max(kSz * kSize - 0.0, 0.0 - (kSz + 1) * kSize));
            if (kLvl == 7 && Math.hypot(kDx, kDz) > 512.0 && firstFarLod7Idx == Integer.MAX_VALUE) {
                firstFarLod7Idx = i;
            }
        }
        assertEquals(true, nearLod5Idx >= 0 && nearLod5Idx < firstFarLod7Idx,
                "Near LOD5(0,0) (idx=" + nearLod5Idx + ") must be demanded before far LOD7 roots (idx=" + firstFarLod7Idx + ")");
    }

    @Test
    void partialQuadrantSplitImmediatelyUncoversNearFineLodsWithoutWaitingForDistantSiblings() {
        var qt = new dev.seedgenlod.lod.LodQuadTree();
        float focal = dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS;
        // Only quadrant 0 chain (LOD7(0,0) -> LOD6(0,0) -> LOD5(0,0) -> LOD4(0,0)) is GPU-ready;
        // distant siblings (1,0), (0,1), (1,1) at every coarse level are NOT ready yet!
        qt.setColumnGpuReady(7, 0, 0, true);
        qt.setColumnGpuReady(6, 0, 0, true);
        qt.setColumnGpuReady(5, 0, 0, true);
        qt.setColumnGpuReady(4, 0, 0, true);

        java.util.Map<Long, Integer> pushedMasks = new java.util.HashMap<>();
        qt.evaluateCut(
                112.0, 433.0, 16.0,
                512.0f * 16.0f, 0.0f, focal,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, null, -64, 512,
                (dev.seedgenlod.lod.LodQuadTree.MaskedCutDrawConsumer)
                        (colKey, cutDraw, suppressedQuadMask) -> pushedMasks.put(colKey, cutDraw ? suppressedQuadMask : -1)
        );

        var lod7 = qt.getNode(7, 0, 0);
        var lod6 = qt.getNode(6, 0, 0);
        var lod5 = qt.getNode(5, 0, 0);
        var lod4 = qt.getNode(4, 0, 0);
        assertEquals(true, lod7.isCutDrawSelf() && lod7.getSuppressedQuadMask() == 0b0001,
                "LOD7(0,0) must suppress quadrant 0 while keeping uncovered quadrants 1..3 drawn");
        assertEquals(true, lod6.isCutDrawSelf() && lod6.getSuppressedQuadMask() == 0b0001,
                "LOD6(0,0) must suppress quadrant 0 while keeping quadrants 1..3 drawn");
        assertEquals(true, lod5.isCutDrawSelf() && lod5.getSuppressedQuadMask() == 0b0001,
                "LOD5(0,0) must suppress quadrant 0 while keeping quadrants 1..3 drawn");
        assertEquals(true, lod4.isCutDrawSelf() && lod4.getSuppressedQuadMask() == 0,
                "LOD4(0,0) over spawn must render immediately instead of being hidden behind LOD7/LOD6/LOD5");
        assertEquals(0b0001, pushedMasks.get(LodWorldPyramid.packKey(7, 0, 0, 0)));
        assertEquals(0, pushedMasks.get(LodWorldPyramid.packKey(4, 0, 0, 0)));
    }

    @Test
    void lod1AndLod2PartialVanillaBorderMasksCoveredQuadrantsWithoutWaitingForUnreadySiblings() {
        var coverage = new dev.seedgenlod.lod.VanillaChunkCoverage();
        coverage.reset(-32, -32);
        // Mark chunks (0, 0) and (1, 0) as covered by vanilla; (0, 1) and (1, 1) are outside vanilla.
        coverage.setChunkCovered(0, 0);
        coverage.setChunkCovered(1, 0);

        var qt = new dev.seedgenlod.lod.LodQuadTree();
        qt.setColumnGpuReady(1, 0, 0, true);
        // Only child (0, 1) is ready; child (1, 1) is still generating.
        qt.setColumnGpuReady(0, 0, 1, true);

        qt.evaluateCut(
                8.0, 64.0, 8.0,
                2048.0f, 0.0f, dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS,
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold(),
                dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold(),
                null, null, Float.POSITIVE_INFINITY, coverage, -64, 320, null
        );

        var lod1 = qt.getNode(1, 0, 0);
        assertNotNull(lod1);
        assertEquals(true, lod1.isCutDrawSelf(),
                "Partial vanilla-border LOD1 must render uncovered quadrant (1,1) until sibling finishes");
        assertEquals(0b0111, lod1.getSuppressedQuadMask(),
                "Partial vanilla-border LOD1 must mask out vanilla-covered (0,0)/(1,0) and ready (0,1) quadrants");
        assertEquals(true, qt.getNode(0, 0, 1).isCutDrawSelf(),
                "Ready non-vanilla child (0,1) must draw immediately");
    }

    @Test
    void suppressSubtreeClearsActiveGrandchildrenUnderUnreadyNonSplitIntermediateNode() {
        var qt = new dev.seedgenlod.lod.LodQuadTree();
        float focal = dev.seedgenlod.lod.LodQuadTree.REFERENCE_FOCAL_PIXELS;
        float splitSse = dev.seedgenlod.lod.LodDetailPreset.MEDIUM.splitSseThreshold();
        float mergeSse = dev.seedgenlod.lod.LodDetailPreset.MEDIUM.mergeSseThreshold();

        // Build LOD3(0,0) -> unready LOD2(0,0) -> 4 ready LOD1 children covering quadrant 0 of LOD3
        qt.setColumnGpuReady(3, 0, 0, true);
        qt.setColumnGpuReady(1, 0, 0, true);
        qt.setColumnGpuReady(1, 1, 0, true);
        qt.setColumnGpuReady(1, 0, 1, true);
        qt.setColumnGpuReady(1, 1, 1, true);

        java.util.Map<Long, Boolean> pushedDraw = new java.util.HashMap<>();
        // First evaluate close enough that LOD2 wantsSplit=true (or LOD3 partial-splits into LOD2):
        // Camera far enough that LOD2(0,0) has wantsSplit == false while LOD3 partial-splits into covered LOD2 subtree
        qt.evaluateCut(
                220.0, 64.0, 220.0,
                4096.0f, 0.0f, focal, splitSse, mergeSse,
                null, null, Float.POSITIVE_INFINITY, null, -64, 320,
                (colKey, cutDraw) -> pushedDraw.put(colKey, cutDraw)
        );
        // Move camera far away so LOD3 merges to Atomic Tree Cut and calls suppressSubtree(LOD2)
        qt.evaluateCut(
                2000.0, 64.0, 2000.0,
                4096.0f, 0.0f, focal, splitSse, mergeSse,
                null, null, Float.POSITIVE_INFINITY, null, -64, 320,
                (colKey, cutDraw) -> pushedDraw.put(colKey, cutDraw)
        );

        assertEquals(true, qt.getNode(3, 0, 0).isCutDrawSelf());
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long childKey = LodWorldPyramid.packKey(1, dx, 0, dz);
                assertEquals(false, qt.getNode(1, dx, dz).isCutDrawSelf(),
                        "LOD1(" + dx + "," + dz + ") must be suppressed when LOD3 merges, even through unready LOD2");
                assertEquals(Boolean.FALSE, pushedDraw.getOrDefault(childKey, Boolean.FALSE),
                        "GPU cutDraw state for LOD1(" + dx + "," + dz + ") must be pushed false");
            }
        }
    }

    @Test
    void expandedQuadArenaComputesDynamicVramCeilingAndSafelyHandlesUninitializedShrink() {
        long mb = 1024L * 1024L;
        int hardMax = dev.seedgenlod.render.common.ExpandedQuadArena.MAX_OPAQUE_QUADS_LIMIT;
        // Unknown driver VRAM preserves hard limit
        assertEquals(hardMax, dev.seedgenlod.render.common.ExpandedQuadArena.computeEffectiveQuadLimit(
                1_048_576, hardMax, -1L, 52, true));
        // Tight free VRAM (256 MB) caps growth so WDDM never spills multi-GB vertex buffers to system RAM
        int tightLimit = dev.seedgenlod.render.common.ExpandedQuadArena.computeEffectiveQuadLimit(
                1_048_576, hardMax, 256L * mb, 52, true);
        assertEquals(true, tightLimit >= 1_048_576 && tightLimit < 2_097_152,
                "256 MB free VRAM must keep opaque quad ceiling below 2M quads, got " + tightLimit);
        // Uninitialized arena shrink is a safe no-op
        var arena = new dev.seedgenlod.render.common.ExpandedQuadArena();
        arena.shrinkToInitialCapacity();
        assertEquals(0L, arena.getAllocatedMemoryBytes());
    }

    @Test
    void flightCutoffTrackerExpandsOverlapMarginAndSpeedsRefreshUnderFastFlight() {
        // Walking / stationary speeds keep base 1.5-chunk margin and 50 ms refresh
        assertEquals(0.0f, dev.seedgenlod.render.common.FlightCutoffTracker.computeFlightMarginChunks(5.5, 12), 1e-6f);
        assertEquals(10.5, dev.seedgenlod.render.common.FlightCutoffTracker.computeEffectiveSafeRadiusChunks(5.5, 12), 1e-6);
        assertEquals(50_000_000L, dev.seedgenlod.render.common.FlightCutoffTracker.computeRefreshIntervalNs(5.5));
        assertEquals(8.0, dev.seedgenlod.render.common.FlightCutoffTracker.computeMovedRefreshThresholdBlocks(5.5), 1e-6);

        // Fast elytra flight pulls safe radius inward dynamically, scales with renderDistance, and drops refresh latency
        float margin12 = dev.seedgenlod.render.common.FlightCutoffTracker.computeFlightMarginChunks(45.0, 12);
        float margin32 = dev.seedgenlod.render.common.FlightCutoffTracker.computeFlightMarginChunks(90.0, 32);
        assertEquals(true, margin12 > 1.0f && margin12 <= 4.875f,
                "Fast flight at RD=12 must add >1 chunk overlap without starving local vanilla chunk: " + margin12);
        assertEquals(true, margin32 > margin12,
                "Higher render distance and speed must scale dynamic margin without fixed cap: " + margin32);
        assertEquals(true,
                dev.seedgenlod.render.common.FlightCutoffTracker.computeEffectiveSafeRadiusChunks(45.0, 12) >= 1.25);
        assertEquals(true,
                dev.seedgenlod.render.common.FlightCutoffTracker.computeRefreshIntervalNs(45.0) < 20_000_000L);
        assertEquals(true,
                dev.seedgenlod.render.common.FlightCutoffTracker.computeMovedRefreshThresholdBlocks(45.0) <= 4.0);

        // Tracker EMA ramps up smoothly during flight, widens neighbor ring, and resets on teleport
        var tracker = new dev.seedgenlod.render.common.FlightCutoffTracker();
        long t = 1_000_000_000L;
        tracker.update(0.0, 120.0, 0.0, t);
        for (int i = 1; i <= 15; i++) {
            t += 50_000_000L; // 20 Hz, 40 blocks/s
            tracker.update(i * 2.0, 120.0, 0.0, t);
        }
        assertEquals(true, tracker.getSmoothedHorizontalSpeedBps() > 30.0);
        assertEquals(2, tracker.computeNeighborCoverRing(12));

        // Teleport > 512 blocks resets smoothed flight velocity
        t += 50_000_000L;
        tracker.update(10_000.0, 120.0, 10_000.0, t);
        assertEquals(0.0, tracker.getSmoothedHorizontalSpeedBps(), 1e-6);
        assertEquals(1, tracker.computeNeighborCoverRing(12));
    }

    @Test
    void renderCompatibilityTogglesDefaultEnabledAndHealStaysInsideEvictionKeepRadii() {
        assertEquals(true, dev.seedgenlod.Config.ENABLE_HIZ_CULLING.getDefault());
        assertEquals(true, dev.seedgenlod.Config.USE_INDIRECT_COUNT.getDefault());

        float[] scales = {0.35f, 1.0f, 2.0f};
        double[] altitudes = {0.0, 220.0, 600.0};
        for (float scale : scales) {
            int lod0Keep = dev.seedgenlod.worldgen.scheduling.SeedgenManager.computeLod0KeepChunks(12, scale);
            for (double alt : altitudes) {
                int[] keepRadii = dev.seedgenlod.lod.LodWorldPyramid.computeFineKeepRadii(
                        lod0Keep, alt, 96.0, scale);
                for (int level = 0; level <= 3; level++) {
                    int s = 1 << level;
                    int healSec = dev.seedgenlod.worldgen.scheduling.SeedgenManager.computeHealRadiusSections(
                            level, 12, 512, alt, 96.0, scale);
                    int maxCenterChunkDist = healSec * s + (s >> 1);
                    assertEquals(true, maxCenterChunkDist <= keepRadii[level],
                            "Heal radius at level=" + level + " alt=" + alt + " scale=" + scale
                                    + " (" + maxCenterChunkDist + ") must stay inside eviction keepRadius=" + keepRadii[level]);
                }
            }
        }
    }

}
