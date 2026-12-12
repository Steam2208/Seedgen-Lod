package dev.seedgenlod;

import dev.seedgenlod.render.common.LodViewMath;

import dev.seedgenlod.render.common.DepthRangeMath;

import dev.seedgenlod.render.common.ProjectionMath;

import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedFingerprint;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BlockShapeKind;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.create.CreateTrackCompat;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.compat.reterraforged.ReTerraForgedCompat;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.lod.SvdagBrickPool;
import dev.seedgenlod.memory.OffHeapSlabArena;
import dev.seedgenlod.memory.OffHeapTracker;
import dev.seedgenlod.compat.iris.IrisLodRenderer;
import dev.seedgenlod.render.common.LodGreedyMesher;
import dev.seedgenlod.render.vanilla.LodRenderer;
import dev.seedgenlod.structure.BoxOctree;
import dev.seedgenlod.structure.TemplatePoolDeduplicator;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.decoration.DecorationFeatureSequence;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Isolated JUnit 5 verification suite for Seedgen PRNG determinism, LOD pyramid math,
 * off-heap tracker accounting, and common/client entrypoint isolation.
 */
final class SeedVerificationTest {

    @Test
    void blockShapeKindsAndAirIdContractHold() {
        assertEquals(0, BlockPalette.AIR_ID);
        assertEquals(BlockShapeKind.AIR, BlockShapeKind.fromCode(0));
        assertEquals(BlockShapeKind.FULL_CUBE, BlockShapeKind.fromCode(1));
        assertEquals(BlockShapeKind.CROSS_MODEL, BlockShapeKind.fromCode(2));
        assertEquals(BlockShapeKind.PARTIAL_BOX, BlockShapeKind.fromCode(3));
    }

    @Test
    void packKeyRoundTripsNegativeAndPositiveCoords() {
        int[][] samples = {
                {0, 0, 0, 0},
                {0, -1, -4, -1},
                {1, -512, 19, 1023},
                {4, -8192, -3, 8191}
        };
        for (int[] s : samples) {
            long key = LodWorldPyramid.packKey(s[0], s[1], s[2], s[3]);
            assertEquals(s[0], LodWorldPyramid.unpackLevel(key));
            assertEquals(s[1], LodWorldPyramid.unpackSx(key));
            assertEquals(s[2], LodWorldPyramid.unpackSy(key));
            assertEquals(s[3], LodWorldPyramid.unpackSz(key));
        }
    }

    @Test
    void raycastTargetIdentifiesActiveLodRingAndSection() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        // Place a solid block inside LOD0 sector (2, 4, 0) -> world X=[32..47], Y=[64..79], Z=[0..15]
        LodSection sec0 = pyramid.getOrCreateSection(0, 2, 4, 0);
        sec0.set(8, 5, 8, 0xFF44AA44, 0L);

        // Camera at (0, 69, 8) looking +X should hit LOD0 (N=1) at X=40 -> distance 40m
        LodWorldPyramid.RaycastTarget hit0 = pyramid.raycastTarget(0.0, 69.0, 8.0, 1.0, 0.0, 0.0, 0.0, 2000.0);
        assertNotNull(hit0);
        assertEquals(0, hit0.lodLevel());
        assertEquals(1, hit0.stepN());
        assertEquals(2, hit0.sx());
        assertEquals(4, hit0.sy());
        assertEquals(0, hit0.sz());

        // Far section in LOD2 (chebDist 896..2048, scaleXZ=4, scaleY=4 -> 64m/sec): sector (16, 1, 0) covers Y=[64..127]
        LodSection sec2 = pyramid.getOrCreateSection(2, 16, 1, 0);
        sec2.set(2, 1, 2, 0xFF338833, 0L);
        LodWorldPyramid.RaycastTarget hit2 = pyramid.raycastTarget(0.0, 69.0, 8.0, 1.0, 0.0, 0.0, 900.0, 2000.0);
        assertNotNull(hit2);
        assertEquals(2, hit2.lodLevel());
        assertEquals(4, hit2.stepN());
        assertEquals(16, hit2.sx());
        assertEquals(1, hit2.sy());
        assertEquals(0, hit2.sz());

        assertNull(pyramid.raycastTarget(0.0, 69.0, 8.0, -1.0, 0.0, 0.0, 0.0, 2000.0));
    }

    @Test
    void seedPrngMatchesVanillaDecorationAndCarverFormulas() {
        long worldSeed = 1234567890123L;

        WorldgenRandom a = new WorldgenRandom(new XoroshiroRandomSource(0L));
        WorldgenRandom b = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decoA = a.setDecorationSeed(worldSeed, -17 * 16, 42 * 16);
        long decoB = b.setDecorationSeed(worldSeed, -17 * 16, 42 * 16);
        assertEquals(decoA, decoB);

        a.setFeatureSeed(decoA, 3, 9);
        b.setFeatureSeed(decoB, 3, 9);
        assertEquals(a.nextInt(10000), b.nextInt(10000));
        assertEquals(a.nextLong(), b.nextLong());

        WorldgenRandom carverA = new WorldgenRandom(new LegacyRandomSource(0L));
        WorldgenRandom carverB = new WorldgenRandom(new LegacyRandomSource(0L));
        carverA.setLargeFeatureSeed(worldSeed, 128, -96);
        carverB.setLargeFeatureSeed(worldSeed, 128, -96);
        assertEquals(carverA.nextFloat(), carverB.nextFloat());
    }

    @Test
    void offHeapTrackerAccountingStaysNonNegative() {
        long baseline = OffHeapTracker.getAllocatedBytes();
        OffHeapTracker.recordAlloc(4096L);
        assertEquals(baseline + 4096L, OffHeapTracker.getAllocatedBytes());
        OffHeapTracker.recordFree(4096L);
        assertEquals(baseline, OffHeapTracker.getAllocatedBytes());
    }

    @Test
    void commonEntrypointHasZeroClientClassReferences() {
        for (Field f : SeedgenLodMod.class.getDeclaredFields()) {
            String typeName = f.getType().getName();
            assertFalse(typeName.startsWith("net.minecraft.client."), "Field leaks client class: " + typeName);
            assertFalse(typeName.startsWith("dev.seedgenlod.client."), "Field leaks client package: " + typeName);
        }
        for (Method m : SeedgenLodMod.class.getDeclaredMethods()) {
            assertFalse(m.getReturnType().getName().startsWith("net.minecraft.client."));
            assertFalse(m.getReturnType().getName().startsWith("dev.seedgenlod.client."));
        }
    }

    @Test
    void bakedCacheRoundTripsAndInvalidatesWhenModListChanges(@TempDir Path tempDir) throws Exception {
        BiomeColorMap originalBiomes = new BiomeColorMap(
                new String[]{"minecraft:plains", "terralith:lavender_forest"},
                new int[]{0xFF91BD59, 0xFF88AA55},
                new int[]{0xFF77AB2F, 0xFF669922},
                new int[]{0xFF3F76E4, 0xFF4488EE},
                new float[]{0.8f, 0.7f},
                new boolean[]{true, true}
        );

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            originalBiomes.writeTo(dos);
        }
        BiomeColorMap decodedBiomes = BiomeColorMap.readFrom(new DataInputStream(new ByteArrayInputStream(baos.toByteArray())));
        assertEquals(2, decodedBiomes.size());
        assertEquals(0xFF88AA55, decodedBiomes.getGrassColor(decodedBiomes.getBiomeId("terralith:lavender_forest")));

        BakedTemplate oakSample = BakedTemplate.fromBlocks(List.of(
                new int[]{0, 0, 0, 17},
                new int[]{0, 1, 0, 17},
                new int[]{-1, 2, 1, 18},
                new int[]{2, 4, -2, 18}
        ));
        assertEquals(-1, oakSample.minX);
        assertEquals(2, oakSample.maxX);
        assertEquals(4, oakSample.maxY);

        String fp1 = BakedFingerprint.computeWorldBakeHash(
                List.of("minecraft=1.21.1", "seedgenlod=0.1.0"),
                "palhash_abc",
                List.of("minecraft:plains", "terralith:lavender_forest"),
                List.of("minecraft:oak")
        );
        String fpAfterModAdded = BakedFingerprint.computeWorldBakeHash(
                List.of("minecraft=1.21.1", "seedgenlod=0.1.0", "biomesoplenty=19.0.0"),
                "palhash_abc",
                List.of("minecraft:plains", "terralith:lavender_forest"),
                List.of("minecraft:oak")
        );
        assertNotEquals(fp1, fpAfterModAdded);

        BakedCacheStorage storage = new BakedCacheStorage(tempDir);
        storage.saveWorldBake(new BakedCacheStorage.BakedWorldData(
                fp1,
                "palhash_abc",
                originalBiomes,
                Map.of("minecraft:oak", List.of(oakSample)),
                Map.of("minecraft:plains", List.of(new BakedCacheStorage.BiomeFeatureEntry("minecraft:oak", 1.5f)))
        ));

        BakedCacheStorage.BakedWorldData loaded = storage.loadWorldBake(fp1, "palhash_abc");
        assertNotNull(loaded);
        assertEquals(1, loaded.featureTemplates().get("minecraft:oak").size());
        assertEquals(4, loaded.featureTemplates().get("minecraft:oak").get(0).blockCount());

        // Mod list changed -> stale fingerprint misses cleanly, forcing re-bake
        assertNull(storage.loadWorldBake(fpAfterModAdded, "palhash_abc"));
    }

    @Test
    void compiledTerrainEvaluatorSkipsFinalDensityBelowSurfaceShell() {
        AtomicInteger finalDensityCalls = new AtomicInteger(0);
        NoiseGraphCompiler.DensitySampler prelim = (x, y, z) -> y <= 70 ? 1.0 : -1.0;
        NoiseGraphCompiler.DensitySampler finalFn = (x, y, z) -> {
            finalDensityCalls.incrementAndGet();
            return y <= 70 ? 1.0 : -1.0;
        };

        NoiseGraphCompiler.CompiledTerrainEvaluator eval = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                prelim, finalFn, null, null, null, -64, 319, 63, 1, 2
        );

        int surfaceY = eval.sampleSurfaceY(10, 10);
        assertEquals(70, surfaceY);

        finalDensityCalls.set(0);
        // Deep underground (y=10 < 70 - 16): must return solid stone ID (1) without touching finalDensity!
        assertEquals(1, eval.sampleShellVoxel(10, 10, 10, surfaceY));
        assertEquals(0, finalDensityCalls.get());

        // Inside surface shell (y=60 >= 70 - 16): evaluates finalDensity cleanly
        assertEquals(1, eval.sampleShellVoxel(10, 60, 10, surfaceY));
        assertEquals(1, finalDensityCalls.get());
    }

    @Test
    void boxOctreeDetectsOverlapAfterSubdivision() {
        BoxOctree octree = new BoxOctree(-256, -64, -256, 256, 320, 256);
        for (int i = 0; i < 20; i++) {
            int x = i * 16;
            octree.insert(x, 60, 0, x + 10, 70, 10);
        }
        assertFalse(octree.intersectsAny(350, 60, 0, 360, 70, 10));
        assertFalse(octree.intersectsAny(10, 60, 0, 16, 70, 10));
        // Overlaps box i=5 at [80..90, 60..70, 0..10]
        assertEquals(true, octree.intersectsAny(82, 62, 2, 88, 68, 8));
    }

    @Test
    void templatePoolDeduplicatesHighWeightFailedPiecesAndDetectsBlockedJigsaws() {
        BoxOctree octree = new BoxOctree(-128, -64, -128, 128, 256, 128);
        octree.insert(0, 64, 0, 10, 74, 10);

        BakedTemplate collidingTmpl = BakedTemplate.fromBlocks(List.of(
                new int[]{0, 0, 0, 1},
                new int[]{4, 4, 4, 1}
        ));
        BakedTemplate validTmpl = BakedTemplate.fromBlocks(List.of(
                new int[]{20, 0, 20, 1},
                new int[]{25, 6, 25, 1}
        ));

        List<TemplatePoolDeduplicator.PoolPiece> pool = List.of(
                new TemplatePoolDeduplicator.PoolPiece("village:heavy_colliding_house", 100, collidingTmpl),
                new TemplatePoolDeduplicator.PoolPiece("village:valid_house", 1, validTmpl)
        );

        AtomicInteger collidingAttempts = new AtomicInteger(0);
        AtomicInteger validAttempts = new AtomicInteger(0);
        var placed = TemplatePoolDeduplicator.tryPlaceDeduplicated(
                octree, pool, 2, 64, 2, 9999L,
                pieceId -> {
                    if (pieceId.equals("village:heavy_colliding_house")) collidingAttempts.incrementAndGet();
                    else validAttempts.incrementAndGet();
                }
        );

        assertNotNull(placed);
        assertEquals("village:valid_house", placed.piece().pieceId());
        // Weight=100 failing piece must be evaluated at most once!
        assertEquals(true, collidingAttempts.get() <= 1);
        assertEquals(1, validAttempts.get());

        // Blocked socket probe into [0..10, 64..74, 0..10]
        assertEquals(true, TemplatePoolDeduplicator.isJigsawSocketBlocked(octree, 5, 68, 10, 0, 0, -1));
        assertFalse(TemplatePoolDeduplicator.isJigsawSocketBlocked(octree, 5, 68, 10, 0, 0, 1));
    }

    @Test
    void zeroLockPrngIsOrderIndependentAcrossChunks() {
        long s = 424242L;
        long h1 = ZeroLockPrng.hashCoords(s, -12, 33, ZeroLockPrng.TREE_SALT);
        long h2 = ZeroLockPrng.hashCoords(s, 77, -5, ZeroLockPrng.TREE_SALT);
        assertNotEquals(h1, h2);
        assertEquals(h1, ZeroLockPrng.hashCoords(s, -12, 33, ZeroLockPrng.TREE_SALT));
    }

    @Test
    void shellVoxelWaterStopsBelowSeaLevel() {
        NoiseGraphCompiler.DensitySampler oceanFloor = (x, y, z) -> y <= 50 ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator eval = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                oceanFloor, oceanFloor, null, null, null, -64, 319, 63, 1, 2
        );
        int surfaceY = eval.sampleSurfaceY(0, 0);
        assertEquals(50, surfaceY);
        assertEquals(2, eval.sampleShellVoxel(0, 62, 0, surfaceY));
        assertEquals(BlockPalette.AIR_ID, eval.sampleShellVoxel(0, 63, 0, surfaceY));
    }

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
    void partialPropagateUpwardDoesNotEraseOrBlockCoarseColumns() {
        LodWorldPyramid pyramid = new LodWorldPyramid();

        // 1. Pre-populate coarse LOD2 (0, 4, 0) with grass ground at ly=0..3
        int coarseGrass = 0xFF64B245;
        int[] coarseColors = new int[LodSection.VOLUME];
        long[] coarseUvs = new long[LodSection.VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 4; y++) {
                    int idx = LodSection.index(x, y, z);
                    coarseColors[idx] = coarseGrass;
                    coarseUvs[idx] = 42L;
                }
            }
        }
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                2, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(1, coarseColors, coarseUvs))
        ));

        // 2. Single LOD0 chunk (0, 4, 0) arrives and propagates up (0 -> 1 -> 2), touching ONLY 1/16 of LOD2 (sy=1)
        int detailGrass = 0xFF70C050;
        int[] detailColors = new int[LodSection.VOLUME];
        long[] detailUvs = new long[LodSection.VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 4; y++) {
                    int idx = LodSection.index(x, y, z);
                    detailColors[idx] = detailGrass;
                    detailUvs[idx] = 77L;
                }
            }
        }
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, detailColors, detailUvs))
        ));

        LodSection lod2 = pyramid.getSection(LodWorldPyramid.packKey(2, 0, 1, 0));
        assertNotNull(lod2);
        // Column (0,0) must have propagated LOD0 data, while sibling columns in that quadrant MUST keep coarse data!
        assertEquals(detailGrass, lod2.get(0, 0, 0));
        assertEquals(coarseGrass, lod2.get(4, 0, 0));
        assertEquals(coarseGrass, lod2.get(0, 0, 4));
        assertEquals(coarseGrass, lod2.get(15, 0, 15));

        // 3. Partial LOD1 (sy=2, octant y=0..7) must ALSO accept coarse LOD1 fill for remaining 3/4 columns
        LodSection lod1 = pyramid.getSection(LodWorldPyramid.packKey(1, 0, 2, 0));
        assertNotNull(lod1);
        assertEquals(0, lod1.get(8, 0, 8));
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                1, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(2, coarseColors, coarseUvs))
        ));
        assertEquals(detailGrass, lod1.get(0, 0, 0)); // refined LOD0 column preserved
        assertEquals(coarseGrass, lod1.get(8, 0, 8)); // previously empty quadrant filled!
    }

    @Test
    void jigsawBoxOctreeMatchesVoxelShapeOverlapAndDeduplicatesPool() {
        AABB outer = new AABB(-80, -64, -80, 81, 320, 81);
        AABB startBox = new AABB(0, 64, 0, 10, 72, 10);
        AABB touchingBox = new AABB(10, 64, 0, 20, 72, 10);
        AABB overlappingBox = new AABB(5, 64, 0, 15, 72, 10);
        AABB outsideBox = new AABB(75, 64, 0, 85, 72, 10);

        VoxelShape freeShape = Shapes.join(Shapes.create(outer), Shapes.create(startBox), BooleanOp.ONLY_FIRST);
        BoxOctree octree = BoxOctree.forAabbBounds(outer);
        octree.insertAabb(startBox);

        for (AABB cand : List.of(touchingBox, overlappingBox, outsideBox)) {
            AABB candDeflated = cand.deflate(0.25);
            boolean vanillaRejected = Shapes.joinIsNotEmpty(freeShape, Shapes.create(candDeflated), BooleanOp.ONLY_SECOND);
            boolean outOfBounds = candDeflated.minX < outer.minX || candDeflated.maxX > outer.maxX
                    || candDeflated.minY < outer.minY || candDeflated.maxY > outer.maxY
                    || candDeflated.minZ < outer.minZ || candDeflated.maxZ > outer.maxZ;
            boolean octreeRejected = outOfBounds || octree.intersectsAabb(candDeflated);
            assertEquals(vanillaRejected, octreeRejected, "Mismatch for candidate " + cand);
        }

        Object a = new Object();
        Object b = new Object();
        List<Object> dedup = TemplatePoolDeduplicator.deduplicateElements(List.of(a, b, a, b, a));
        assertEquals(2, dedup.size());
        assertSame(a, dedup.get(0));
        assertSame(b, dedup.get(1));
    }

    @Test
    void optionalCompatGuardsDisableCleanlyWhenModsAbsent() {
        assertFalse(CompatFlags.HAS_STREAMS_REFLOWING);
        assertFalse(CompatFlags.HAS_RAILWAYS_UNTOLD);
        assertFalse(CompatFlags.HAS_INFINITE_RAILWAYS);
        assertFalse(CompatFlags.hasAnyRailwayMod());

        DirtyChunkRefreshQueue queue = new DirtyChunkRefreshQueue();
        // Guarded static entry point is a safe no-op when railway mods are absent
        DirtyChunkRefreshQueue.markBlockChanged(32, 48);
        assertEquals(0, DirtyChunkRefreshQueue.INSTANCE.drainReady(Long.MAX_VALUE, 16, (cx, cz) -> fail()));

        // Forced queue debounces repeated block updates in same chunk and drains once ready
        queue.markBlockChangedForced(33, 49, 1000L);
        queue.markBlockChangedForced(35, 51, 1100L);
        assertEquals(0, queue.drainReady(1599L, 8, (cx, cz) -> fail()));
        AtomicInteger drained = new AtomicInteger(0);
        int count = queue.drainReady(1600L, 8, (cx, cz) -> {
            assertEquals(2, cx);
            assertEquals(3, cz);
            drained.incrementAndGet();
        });
        assertEquals(1, count);
        assertEquals(1, drained.get());
        assertFalse(RailwayCompat.isPlanningBusy());

        // Pending chunk flush on server unload consumes immediately
        queue.markBlockChangedForced(64, 96, 2000L);
        assertFalse(!queue.consumeIfPending(4, 6));
        assertFalse(queue.consumeIfPending(4, 6));
        assertEquals(0, queue.drainReady(Long.MAX_VALUE, 8, (cx, cz) -> fail()));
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
    void lodRegionStorageRoundTripsSubBoxesAndEmptyColumns(@TempDir Path tempDir) {
        assertFalse(IrisCompat.isShaderPackInUse());

        try (LodRegionStorage storage = new LodRegionStorage(tempDir)) {
            int subBox = BlockVisualResolver.packSubBox(0, 0, 0, 16, 1, 16);
            LodSection sec = new LodSection(0, 12, 4, -5);
            sec.set(2, 3, 4, (LodSection.TAG_PARTIAL << 24) | 0x00AABBCC, 1234L, subBox);
            sec.set(5, 6, 7, (LodSection.TAG_WATER << 24) | 0x003F76E4, 5678L, 0);

            storage.saveColumn(0, 12, -5, List.of(sec));
            List<LodSection> reloaded = storage.loadColumn(0, 12, -5);
            assertEquals(1, reloaded.size());
            LodSection loadedSec = reloaded.get(0);
            assertEquals((LodSection.TAG_PARTIAL << 24) | 0x00AABBCC, loadedSec.get(2, 3, 4));
            assertEquals(subBox, loadedSec.getSubBox(2, 3, 4));
            assertEquals((LodSection.TAG_WATER << 24) | 0x003F76E4, loadedSec.get(5, 6, 7));
            loadedSec.close();
            sec.close();

            // Saving an empty section list (all mountain carved away) must overwrite prior cached column as empty
            storage.saveColumn(0, 12, -5, List.of());
            List<LodSection> emptyReload = storage.loadColumn(0, 12, -5);
            assertEquals(0, emptyReload.size());
        }
    }

    @Test
    void downsamplePreservesSingleColumnTreeTrunksAtLod1() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        int logColor = (LodSection.TAG_OPAQUE << 24) | 0x006B4F2B;
        for (int y = 1; y <= 4; y++) {
            colors[LodSection.index(4, y, 4)] = logColor;
            uvs[LodSection.index(4, y, 4)] = 42L;
        }
        AutonomousWorldGenEngine.GeneratedSectionData secData =
                new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs, null);
        AutonomousWorldGenEngine.GeneratedLodColumn col =
                new AutonomousWorldGenEngine.GeneratedLodColumn(0, 0, 0, List.of(secData));

        pyramid.ingestAutonomousColumn(col);
        LodSection lod1 = pyramid.getSection(LodWorldPyramid.packKey(1, 0, 2, 0));
        assertFalse(lod1 == null, "LOD1 section should be propagated from LOD0");
        assertEquals(logColor, lod1.get(2, 1, 2));
    }

    @Test
    void createTrackBezierRasterizerSpansThreeWideAcrossChunks() {
        net.minecraft.world.phys.Vec3[] samples = new net.minecraft.world.phys.Vec3[] {
                new net.minecraft.world.phys.Vec3(14.5, 64.0, 8.5),
                new net.minecraft.world.phys.Vec3(15.5, 64.25, 8.5),
                new net.minecraft.world.phys.Vec3(16.5, 64.5, 8.5)
        };
        java.util.Map<Long, List<CreateTrackCompat.TrackVoxel>> byChunk = new java.util.HashMap<>();
        CreateTrackCompat.rasterizeSamplesIntoMap(samples, byChunk);

        long chunk0 = net.minecraft.world.level.ChunkPos.asLong(0, 0);
        long chunk1 = net.minecraft.world.level.ChunkPos.asLong(1, 0);
        assertFalse(byChunk.getOrDefault(chunk0, List.of()).isEmpty());
        assertFalse(byChunk.getOrDefault(chunk1, List.of()).isEmpty());

        boolean sawFractionalHeight = false;
        boolean sawRaisedNarrowRail = false;
        boolean sawSpacedTie = false;
        for (var list : byChunk.values()) {
            for (var tv : list) {
                assertEquals(LodSection.TAG_PARTIAL, (tv.color() >>> 24) & 0xFF);
                int sb = tv.subBox();
                assertNotEquals(0, sb);
                int x0 = sb & 0xF;
                int x1 = ((sb >>> 4) & 0xF) + 1;
                int y0 = (sb >>> 8) & 0xF;
                int y1 = ((sb >>> 12) & 0xF) + 1;
                int z0 = (sb >>> 16) & 0xF;
                int z1 = ((sb >>> 20) & 0xF) + 1;
                if (y0 > 0) {
                    sawFractionalHeight = true;
                }
                if (y1 - y0 == 3 && z1 - z0 == 4) {
                    sawRaisedNarrowRail = true;
                }
                if (y1 - y0 == 1 && x1 - x0 == 10) {
                    sawSpacedTie = true;
                }
            }
        }
        assertFalse(!sawFractionalHeight, "Sloped track should encode fractional Y sub-box");
        assertFalse(!sawRaisedNarrowRail, "Outer rail blocks must emit 3/16-tall, 4/16-wide raised rail geometry");
        assertFalse(!sawSpacedTie, "Center track blocks must emit 1/16-tall spaced sleeper ties");
    }

    @Test
    void downsampleNeverTurnsInteriorCliffUnderSnowIntoSkyHole() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];

        // Simulate sloped snowy cliff in LOD0: (0, y=5, 0) has snow plate, while (1, y=5, 0) is buried interior rock
        int snowThin = (LodSection.TAG_THIN << 24) | 0x00FFFFFF;
        colors[LodSection.index(0, 4, 0)] = (LodSection.TAG_OPAQUE << 24) | 0x00707070;
        colors[LodSection.index(0, 5, 0)] = snowThin;
        colors[LodSection.index(1, 5, 0)] = LodSection.SOLID_INTERIOR_SENTINEL;
        colors[LodSection.index(0, 5, 1)] = LodSection.SOLID_INTERIOR_SENTINEL;
        colors[LodSection.index(1, 5, 1)] = LodSection.SOLID_INTERIOR_SENTINEL;

        AutonomousWorldGenEngine.GeneratedSectionData secData =
                new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs, null);
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(0, 0, 0, List.of(secData)));

        LodSection lod1 = pyramid.getSection(LodWorldPyramid.packKey(1, 0, 2, 0));
        int cell = lod1.get(0, 2, 0);
        assertEquals(LodSection.TAG_OPAQUE, (cell >>> 24) & 0xFF,
                "Partially interior cliff box next to snow must materialize as solid opaque stone, not thin snow or sentinel");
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
    void lodRegionStorageRoundTripsBlockIdsAndCurveQuads(@TempDir Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodSection sec = new LodSection(0, 2, 4, -1)) {
            sec.set(1, 2, 3, (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF, 0L,
                    BlockVisualResolver.packSubBox(0, 0, 0, 16, 1, 16), 4242);
            int[] curveQuad = new int[BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD];
            BakedQuadTemplate.packQuad(
                    curveQuad, 0,
                    4.0f, 5.0f, 6.0f, 0.125f, 0.25f,
                    5.0f, 5.0f, 6.0f, 0.375f, 0.25f,
                    5.0f, 5.5f, 7.0f, 0.375f, 0.75f,
                    4.0f, 5.5f, 7.0f, 0.125f, 0.75f,
                    0xFFE0E0E0, 0
            );
            sec.setCurveModelQuads(curveQuad);

            storage.saveColumn(0, 2, -1, List.of(sec));
            List<LodSection> loaded = storage.loadColumn(0, 2, -1);
            assertNotNull(loaded);
            assertEquals(1, loaded.size());

            LodSection copy = loaded.get(0);
            assertEquals(4242, copy.getBlockId(1, 2, 3));
            assertNotNull(copy.getCurveModelQuads());
            assertEquals(BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD, copy.getCurveModelQuads().length);
            assertEquals(4.0f, Float.intBitsToFloat(copy.getCurveModelQuads()[0]), 1e-6f);
            assertEquals(0xFFE0E0E0, copy.getCurveModelQuads()[20]);
            copy.close();
        }
    }

    @Test
    void curveQuadsMergeAcrossSourcesAndAutonomousBlockIdsPersist() {
        LodSection sec = new LodSection(0, 1, 4, 1);
        int[] qA = new int[BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD];
        int[] qB = new int[BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD];
        BakedQuadTemplate.packQuad(qA, 0, 1, 2, 3, 0, 0, 2, 2, 3, 1, 0, 2, 3, 3, 1, 1, 1, 3, 3, 0, 1, -1, 0);
        BakedQuadTemplate.packQuad(qB, 0, 4, 5, 6, 0, 0, 5, 5, 6, 1, 0, 5, 6, 6, 1, 1, 4, 6, 6, 0, 1, -2, 0);

        assertEquals(true, sec.setCurveModelQuadsForSource(10L, qA));
        assertEquals(true, sec.setCurveModelQuadsForSource(20L, qB));
        assertNotNull(sec.getCurveModelQuads());
        assertEquals(2 * BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD, sec.getCurveModelQuads().length);

        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        int[] blockIds = new int[LodSection.VOLUME];
        int idx = LodSection.index(2, 3, 4);
        colors[idx] = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
        blockIds[idx] = 999;
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 3, 3,
                List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs, null, blockIds))
        ));
        LodSection autoSec = pyramid.getSection(0, 3, 4, 3);
        assertNotNull(autoSec);
        assertEquals(999, autoSec.getBlockId(2, 3, 4));
    }

    @Test
    void fencesWallsPanesStairsSlabsAreNotFullBlockGeometry() {
        VoxelShape fencePost = Block.box(6, 0, 6, 10, 16, 10);
        VoxelShape connectedFence = Shapes.or(fencePost, Block.box(7, 6, 0, 9, 15, 16));
        VoxelShape wall = Shapes.or(Block.box(4, 0, 4, 12, 16, 12), Block.box(5, 0, 0, 11, 14, 16));
        VoxelShape glassPane = Block.box(7, 0, 0, 9, 16, 16);
        VoxelShape stairs = Shapes.or(Block.box(0, 0, 0, 16, 8, 16), Block.box(0, 8, 0, 16, 16, 8));
        VoxelShape slabBottom = Block.box(0, 0, 0, 16, 8, 16);
        VoxelShape slabTop = Block.box(0, 8, 0, 16, 16, 16);

        for (VoxelShape partial : List.of(fencePost, connectedFence, wall, glassPane, stairs, slabBottom, slabTop)) {
            assertEquals(false, Block.isShapeFullBlock(partial), "Partial shape must not be treated as full cube");
        }
        assertEquals(true, Block.isShapeFullBlock(Shapes.block()));
    }

    @Test
    void decorationSequenceCountsPriorStepsAndMatchesBclibRotation() {
        int[] structuresPerStep = {0, 0, 2, 1, 12, 1, 0, 3, 0, 0, 0};
        int[] activeFeaturesPerStep = {0, 2, 4, 3, 1, 0, 18, 5, 2};
        assertEquals(54, DecorationFeatureSequence.countPriorSeedCalls(9, structuresPerStep, activeFeaturesPerStep));

        long decoSeed = 0x1234_5678_9ABC_DEF0L;
        assertEquals(decoSeed, DecorationFeatureSequence.effectiveDecorationSeed(decoSeed, 94, false));
        assertEquals(Long.rotateRight(decoSeed, 94),
                DecorationFeatureSequence.effectiveDecorationSeed(decoSeed, 94, true));
    }

    @Test
    void bclibRotatedFeatureSeedMatchesObservedWorldArchwoodPlacement() {
        long worldSeed = 7572721599998489874L;
        int vegStep = 9;
        int placedMixedArchwoodsIdx = 99;
        WorldgenRandom rand = new WorldgenRandom(new XoroshiroRandomSource(0L));

        // Verify that BCLib rotation (iter=94 on chunk (69, 59)) produces the red archwood observed at (1115, 946)
        long deco69 = rand.setDecorationSeed(worldSeed, 69 << 4, 59 << 4);
        rand.setFeatureSeed(DecorationFeatureSequence.effectiveDecorationSeed(deco69, 94, true),
                placedMixedArchwoodsIdx, vegStep);
        assertEquals(true, rand.nextFloat() < 0.01f);
        assertEquals(1115, (69 << 4) + rand.nextInt(16));
        assertEquals(946, (59 << 4) + rand.nextInt(16));
        assertEquals(1, rand.nextInt(4)); // blazing (red) archwood

        // Verify that on (65, 58) & (66, 58), rotated BCLib seed (iter=94) does NOT trigger placed_mixed_archwoods
        for (int cx : new int[]{65, 66}) {
            long deco = rand.setDecorationSeed(worldSeed, cx << 4, 58 << 4);
            rand.setFeatureSeed(DecorationFeatureSequence.effectiveDecorationSeed(deco, 94, true),
                    placedMixedArchwoodsIdx, vegStep);
            assertEquals(false, rand.nextFloat() < 0.01f);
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
    void lodRegionStorageRejectsMismatchedContentStamp(@TempDir Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodSection sec = new LodSection(2, 4, 4, -2)) {
            storage.setExpectedContentStamp(0x1111222233334444L);
            sec.set(1, 1, 1, 0xFF449933, 0x0001000200030004L);
            storage.saveColumn(2, 4, -2, List.of(sec));

            List<LodSection> ok = storage.loadColumn(2, 4, -2);
            assertNotNull(ok);
            ok.forEach(LodSection::close);
            storage.setExpectedContentStamp(0x5555666677778888L);
            assertNull(storage.loadColumn(2, 4, -2), "Changed atlas/palette stamp must invalidate stale .sreg cache");
        }
    }

    @Test
    void evictDistantFineLodsQueuesGpuReclamationAndKeepsCoarseRings() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        colors[LodSection.index(2, 4, 2)] = 0xFF55AA44;

        // Ingest distant LOD0 chunk at (40, 0), clean up dirty flags so eviction can run
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 40, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
        ));
        LodSection farLod0 = pyramid.getSection(0, 40, 4, 0);
        assertNotNull(farLod0);
        farLod0.clearDirtyDisk();
        farLod0.clearDirtyMesh();

        // LOD7 section at the far horizon must remain loaded
        LodSection horizonLod7 = pyramid.getOrCreateSection(7, 5, 0, 0);
        horizonLod7.set(1, 1, 1, 0xFF337744, 0L);
        horizonLod7.clearDirtyDisk();
        horizonLod7.clearDirtyMesh();

        var evicted = pyramid.evictDistantFineLods(0, 0, 20);
        assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, 40, 0, 0)));
        assertNull(pyramid.getSection(0, 40, 4, 0));
        assertNotNull(pyramid.getSection(7, 5, 0, 0), "Coarse LOD7 must stay resident");

        List<Long> gpuEvicted = new java.util.ArrayList<>();
        pyramid.drainGpuEvictions(16, gpuEvicted::add);
        assertEquals(true, gpuEvicted.contains(LodWorldPyramid.packKey(0, 40, 4, 0)));
    }

    @Test
    void propagateUpwardCoversLevelsZeroToSevenWithoutHoles() {
        assertEquals(7, LodWorldPyramid.MAX_LOD_LEVEL);
        assertEquals(128, LodWorldPyramid.scaleXZ(7));
        assertEquals(128, LodWorldPyramid.scaleY(7));

        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        colors[LodSection.index(4, 4, 4)] = 0xFF44AA44;
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
        ));
        // Cubic sy=4 at LOD0 -> sy=2 (LOD1) -> sy=1 (LOD2) -> sy=0 (LOD3..LOD7)
        assertNotNull(pyramid.getSection(1, 0, 2, 0));
        assertNotNull(pyramid.getSection(2, 0, 1, 0));
        assertNotNull(pyramid.getSection(3, 0, 0, 0));
        assertNotNull(pyramid.getSection(5, 0, 0, 0));
        LodSection sec7 = pyramid.getSection(7, 0, 0, 0);
        assertNotNull(sec7);
        assertEquals(false, sec7.isEmpty(), "LOD7 section should receive propagated surface voxel");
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
    void emptyDiskColumnNeverSuppressesSeedgenAndMissingColumnsSelfHeal(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            storage.saveColumn(0, 3, -2, List.of());
            assertFalse(pyramid.tryLoadColumnFromDisk(0, 3, -2),
                    "0-section disk cache entry must return false so Seedgen regenerates instead of leaving holes");

            LodSection sec = pyramid.getOrCreateSection(0, 0, 4, 0);
            sec.set(0, 0, 0, 0xFF668844, 0L);
            assertEquals(true, pyramid.hasAnyNonEmptySection(0, 0, 0));
            assertFalse(pyramid.hasAnyNonEmptySection(0, 1, 0));

            List<Long> missing = pyramid.findMissingNearColumns(0, 0, 0, 1, 16);
            assertEquals(8, missing.size(), "3x3 ring minus populated center (0,0) should report 8 missing columns");
            assertFalse(missing.contains(LodWorldPyramid.packKey(0, 0, 0, 0)));
        }
    }

    @Test
    void spiralQueueForceEnqueuePriorityHealsKnownMissingColumns() {
        dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, Integer.MAX_VALUE);
        long targetTask = LodWorldPyramid.packKey(0, 5, 0, -3);
        queue.markCompleted(net.minecraft.world.level.ChunkPos.asLong(5, -3));

        assertEquals(true, queue.forceEnqueuePriority(targetTask),
                "Self-healing must be able to re-queue a previously known column missing from RAM");
        assertFalse(queue.forceEnqueuePriority(targetTask),
                "Re-queuing the same missing column twice while already pending must be deduplicated");

        long[] batch = new long[4];
        int polled = queue.pollBatch(batch, batch.length);
        assertEquals(true, polled > 0 && batch[0] == targetTask,
                "Priority healed column must be polled immediately at the head of the batch");
    }

    @Test
    void cacheSanitizerAndContentStampIsolateUnicodeNamesAndWorldSeeds() {
        String a = LodRegionStorage.sanitize("sp:Новый мир");
        String b = LodRegionStorage.sanitize("sp:Мир новый");
        assertNotEquals(a, b, "Distinct Unicode world names of identical length must not collide");

        long s1 = LodRegionStorage.combineContentStamp(0x123456789ABCDEF0L, 2456698507506656303L);
        long s2 = LodRegionStorage.combineContentStamp(0x123456789ABCDEF0L, 5255757991045094612L);
        assertNotEquals(s1, s2, "Distinct world seeds must produce distinct .slod content stamps");
    }

    @Test
    void resolveDimensionCacheDirUsesWorldSaveFolderForSingleplayerAndGlobalDirForServers(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        java.nio.file.Path worldDir = tempDir.resolve("saves").resolve("Новый мир");
        java.nio.file.Path spCache = LodRegionStorage.resolveDimensionCacheDir(worldDir, "ignored", "minecraft:overworld");
        assertEquals(worldDir.resolve("seedgenlod_cache").resolve(LodRegionStorage.sanitize("minecraft:overworld")), spCache,
                "Singleplayer LOD cache must live inside the world save folder like Distant Horizons");

        java.nio.file.Path spWorld2 = tempDir.resolve("saves").resolve("Новый мир (1)");
        java.nio.file.Path spCache2 = LodRegionStorage.resolveDimensionCacheDir(spWorld2, "ignored", "minecraft:overworld");
        assertNotEquals(spCache, spCache2, "Two saves must resolve to separate world-local cache directories");
    }

    @Test
    void spiralQueueRefinesApproachedRingsWithoutResettingOuterProgress() {
        dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 256);

        // Drain initial batches so queue advances into outer rings
        long[] batch = new long[512];
        for (int i = 0; i < 8; i++) {
            queue.pollBatch(batch, batch.length);
        }

        // Approach chunks at x = 28 (previously outside LOD0, inside LOD1/2): recenterIfMoved must prioritize LOD0 near x=28
        queue.recenterIfMoved(20, 0, 256);
        int polled = queue.pollBatch(batch, 64);
        assertEquals(true, polled > 0);
        boolean sawApproachedLod0 = false;
        for (int i = 0; i < polled; i++) {
            if (LodWorldPyramid.unpackLevel(batch[i]) == 0 && LodWorldPyramid.unpackSx(batch[i]) >= 20) {
                sawApproachedLod0 = true;
                break;
            }
        }
        assertEquals(true, sawApproachedLod0,
                "Moving toward distant chunks must enqueue LOD0 refinement at the approached coordinates");
    }

    @Test
    void doubleTallCrossPlantsEmitCrossQuadsWithoutCullingGroundOrPromotingToCoarseCubes() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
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

    @Test
    void coarseCanopyLayersCoverLod1To4AndStaySurfaceOnlyOnLod5Plus() {
        assertEquals(0, AutonomousWorldGenEngine.computeCoarseCanopyLayers(0, 1));
        assertEquals(1, AutonomousWorldGenEngine.computeCoarseCanopyLayers(1, LodWorldPyramid.scaleY(1)));
        assertEquals(1, AutonomousWorldGenEngine.computeCoarseCanopyLayers(2, LodWorldPyramid.scaleY(2)));
        assertEquals(1, AutonomousWorldGenEngine.computeCoarseCanopyLayers(3, LodWorldPyramid.scaleY(3)));
        assertEquals(1, AutonomousWorldGenEngine.computeCoarseCanopyLayers(4, LodWorldPyramid.scaleY(4)));
        assertEquals(0, AutonomousWorldGenEngine.computeCoarseCanopyLayers(5, LodWorldPyramid.scaleY(5)));
        assertEquals(0, AutonomousWorldGenEngine.computeCoarseCanopyLayers(7, LodWorldPyramid.scaleY(7)));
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
    void spiralQueuePreservesProgressAcrossFrequentSmallMoves() {
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 256);
        long[] batch = new long[128];
        int initialKnown = queue.getKnownCount();
        assertEquals(0, initialKnown);

        int n1 = queue.pollBatch(batch, 128);
        assertEquals(128, n1);
        int knownAfterPoll = queue.getKnownCount();

        // Moving 5 chunks must refine nearby perimeter without wiping pending progress or shrinking knownTasks
        queue.recenterIfMoved(5, 0, 256);
        assertEquals(true, queue.getKnownCount() >= knownAfterPoll,
                "Small movement recenter must not discard already-queued ring progress");

        // Drain remainder of LOD0 (2401 total around new center plus previously polled inner chunks)
        // and verify it includes newly approached x=29 before advancing to coarse ring 1+
        boolean sawExtendedX = false;
        for (int iter = 0; iter < 30; iter++) {
            int polled = queue.pollBatch(batch, 128);
            if (polled == 0) {
                break;
            }
            for (int i = 0; i < polled; i++) {
                if (LodWorldPyramid.unpackLevel(batch[i]) == 0 && LodWorldPyramid.unpackSx(batch[i]) == 29) {
                    sawExtendedX = true;
                }
            }
        }
        assertEquals(true, sawExtendedX, "Moving 5 chunks must cover newly approached x=29 in LOD0");
    }

    @Test
    void pyramidDirtyMeshAndDiskFlushWorkFairlyAcrossNegativeZ(@TempDir Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);
            pyramid.setPriorityCenterChunk(0, 0);

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            colors[0] = (LodSection.TAG_OPAQUE << 24) | 0x0055AA44;
            uvs[0] = 1L;

            // Populate autonomous LOD0 columns across x=[-16..16], z=[-16..16]
            for (int z = -16; z <= 16; z++) {
                for (int x = -16; x <= 16; x++) {
                    pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                            0, x, z,
                            List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs, null, null)),
                            java.util.Map.of()
                    ));
                }
            }

            // Nearest dirty mesh keys must cluster near (0,0), not at x=-16
            var drained = pyramid.drainDirtyMeshKeys(32);
            assertEquals(32, drained.size());
            for (long key : drained) {
                int sx = LodWorldPyramid.unpackSx(key);
                int sz = LodWorldPyramid.unpackSz(key);
                assertEquals(true, Math.max(Math.abs(sx), Math.abs(sz)) <= 4,
                        "Dirty mesh drain must prioritize sections nearest player instead of sweeping x=-16 first");
            }

            // Flush batch must fairly save negative-Z columns rather than starving behind ConcurrentHashMap z>=0 buckets
            pyramid.flushDirtyBatch(64);
            boolean sawNegZOnDisk = false;
            for (int z = -16; z < 0; z++) {
                for (int x = -16; x <= 16; x++) {
                    if (storage.hasColumn(0, x, z)) {
                        sawNegZOnDisk = true;
                        break;
                    }
                }
                if (sawNegZOnDisk) break;
            }
            assertEquals(true, sawNegZOnDisk, "FIFO dirty disk flush must save negative-Z autonomous columns fairly");
        }
    }

    @Test
    void evictDistantFineLodsIsAtomicPerColumn() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        LodSection cleanBottom = pyramid.getOrCreateSection(0, 50, -2, 0);
        cleanBottom.set(0, 0, 0, (LodSection.TAG_OPAQUE << 24) | 0x00888888, 1L);
        cleanBottom.clearDirtyMesh();
        cleanBottom.clearDirtyDisk();

        LodSection dirtyTop = pyramid.getOrCreateSection(0, 50, 4, 0);
        dirtyTop.set(0, 0, 0, (LodSection.TAG_OPAQUE << 24) | 0x0044AA44, 1L);
        // dirtyTop still has dirtyMesh = true and dirtyDisk = true

        var evictedWhileDirty = pyramid.evictDistantFineLods(0, 0, 30);
        assertEquals(0, evictedWhileDirty.size(), "Must never evict bottom section while top section of same column is dirty");
        assertNotNull(pyramid.getSection(0, 50, -2, 0));

        dirtyTop.clearDirtyMesh();
        dirtyTop.clearDirtyDisk();
        var evictedAfterClean = pyramid.evictDistantFineLods(0, 0, 30);
        assertEquals(true, evictedAfterClean.contains(LodWorldPyramid.packKey(0, 50, 0, 0)));
        assertEquals(false, pyramid.hasAnyNonEmptySection(0, 50, 0));
    }

    @Test
    void clusteredCoarseForestPreservesDenseCoverageAndCrossRingContinuity() {
        long seed = 5255757991045094612L;
        int totalSamples = 0;
        int hitsLod2 = 0;
        int hitsLod3 = 0;
        int matchingBoth = 0;
        for (int z = -256; z < 256; z += 8) {
            for (int x = -256; x < 256; x += 8) {
                totalSamples++;
                float e2 = AutonomousWorldGenEngine.sampleClusteredForestExcess(seed, x, z, 4, 2, 0.65f);
                float e3 = AutonomousWorldGenEngine.sampleClusteredForestExcess(seed, x, z, 8, 3, 0.65f);
                if (e2 > 0.0f) hitsLod2++;
                if (e3 > 0.0f) hitsLod3++;
                if ((e2 > 0.0f) == (e3 > 0.0f)) matchingBoth++;
            }
        }
        double cov2 = (double) hitsLod2 / totalSamples;
        double cov3 = (double) hitsLod3 / totalSamples;
        double agreement = (double) matchingBoth / totalSamples;
        assertEquals(true, cov2 >= 0.45 && cov2 <= 0.85, "LOD2 forest coverage should match real groves: " + cov2);
        assertEquals(true, cov3 >= 0.45 && cov3 <= 0.85, "LOD3 forest coverage should match LOD2 groves: " + cov3);
        assertEquals(true, agreement >= 0.85, "LOD2 and LOD3 forest clearings/groves must stay spatially aligned: " + agreement);
    }

    @Test
    void flyingAwayRetainsAndPropagatesCoarseLayersBehindPlayerWithoutDonutHoles() {
        LodWorldPyramid pyramid = new LodWorldPyramid();
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        colors[LodSection.index(2, 4, 2)] = (LodSection.TAG_OPAQUE << 24) | 0x00448833;
        uvs[LodSection.index(2, 4, 2)] = 1L;

        // Coarse LOD2 (scaleY=4) column at sy=1 (world y=64..127) generated at (sx=10, sz=10)
        pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                2, 10, 10, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(1, colors, uvs))
        ));
        // Coarse propagation must immediately populate LOD3..LOD7 above (10,10) without marking LOD0-refined
        LodSection lod3 = pyramid.getSection(3, 5, 0, 5);
        assertNotNull(lod3, "Coarse LOD2 must propagate upward to LOD3");
        assertEquals(false, lod3.isColumnRefined(2, 2), "Coarse propagation must not block later LOD0 refinement");
        assertNotNull(pyramid.getSection(4, 2, 0, 2), "Coarse LOD2 must populate LOD4 behind player");

        // Clean flags and simulate player flying 200 chunks away -> LOD2 (dist > 80) evicts safely while LOD4 stays!
        for (int lvl = 2; lvl <= 3; lvl++) {
            int s = 1 << (lvl - 2);
            LodSection sec = pyramid.getSection(lvl, 10 / s, lvl == 2 ? 1 : 0, 10 / s);
            if (sec != null) {
                sec.clearDirtyDisk();
                sec.clearDirtyMesh();
            }
        }
        var evicted = pyramid.evictDistantFineLods(0, -200, 30);
        assertEquals(true, evicted.contains(LodWorldPyramid.packKey(2, 10, 0, 10)));
        assertNull(pyramid.getSection(2, 10, 1, 10), "Fine LOD2 far behind player should reclaim RAM");
        assertNotNull(pyramid.getSection(4, 2, 0, 2), "Coarse LOD4 must stay resident to render terrain behind player");

        // All spiral rings must cover down to distance 0 so flying away leaves zero inner donut holes
        for (int k = 0; k <= LodWorldPyramid.MAX_LOD_LEVEL; k++) {
            assertEquals(0, dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.getRingMinChunks(k),
                    "Ring " + k + " must have minChunks=0 to prevent behind-player donut gaps");
        }
        pyramid.close();
    }

    @Test
    void offHeapSlabArenaAllocatesCoalescesAndClosesWithoutLeaks() {
        long baselineAlloc = OffHeapTracker.getAllocatedBytes();
        long baselineUsed = OffHeapTracker.getUsedBytes();
        try (OffHeapSlabArena arena = new OffHeapSlabArena(true)) {
            int count = 200;
            long[] handles = new long[count];
            for (int i = 0; i < count; i++) {
                int req = (i % 4 == 0) ? 32768 : (i % 3 == 0 ? 4096 : 128);
                handles[i] = arena.alloc(req);
                assertEquals(true, OffHeapSlabArena.isValidHandle(handles[i]));
                long addr = arena.addressOf(handles[i]);
                assertEquals(true, addr != 0L);
                org.lwjgl.system.MemoryUtil.memPutInt(addr, 0xCAFE0000 + i);
            }
            assertEquals(true, arena.getLiveSlabCount() >= 1);
            assertEquals(true, arena.getReservedBytes() >= OffHeapSlabArena.SLAB_BYTES);
            for (int i = 0; i < count; i++) {
                long addr = arena.addressOf(handles[i]);
                assertEquals(0xCAFE0000 + i, org.lwjgl.system.MemoryUtil.memGetInt(addr));
                arena.free(handles[i]);
            }
            assertEquals(0L, arena.getUsedBytes(), "All freed buddy blocks must coalesce back cleanly");
            assertEquals(1, arena.getLiveSlabCount(), "Idle overflow slabs should be reclaimed leaving 1 warm slab");
            // Verify large 64KB block fits seamlessly after buddy coalescing
            long coalesced = arena.alloc(OffHeapSlabArena.MAX_BLOCK_BYTES);
            assertEquals(true, OffHeapSlabArena.isValidHandle(coalesced));
            arena.free(coalesced);
        }
        assertEquals(baselineAlloc, OffHeapTracker.getAllocatedBytes(), "Arena close must leak zero off-heap slab bytes");
        assertEquals(baselineUsed, OffHeapTracker.getUsedBytes(), "Arena close must release all used block tracking");
    }

    @Test
    void svdagDeduplicatesIdenticalBricksAndCollapsesInteriorRock() {
        long hitsBefore = OffHeapTracker.getSvdagDedupHits();
        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, true);
             LodWorldPyramid pyramid = new LodWorldPyramid(pool)) {
            int[] solidColors = new int[LodSection.VOLUME];
            long[] solidUvs = new long[LodSection.VOLUME];
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
            Arrays.fill(solidColors, stone);
            Arrays.fill(solidUvs, 0x0002000300040005L);

            LodSection secA = pyramid.getOrCreateSection(0, 0, 4, 0);
            secA.fillFromArray(solidColors, solidUvs);
            assertEquals(true, secA.collapseInterior(), "16x16x16 solid stone must collapse buried (1..14)^3 rock");
            assertEquals(LodSection.SOLID_INTERIOR_SENTINEL, secA.get(8, 8, 8));
            assertEquals(stone, secA.get(0, 0, 0), "Outer shell voxel must remain stone for neighbor visibility");

            LodSection secB = pyramid.getOrCreateSection(0, 1, 4, 0);
            secB.fillFromArray(solidColors, solidUvs);
            secB.collapseInterior();

            assertEquals(true, OffHeapTracker.getSvdagDedupHits() > hitsBefore,
                    "Identical SVDAG outer bricks between sections must deduplicate via ref-count");

            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(secA);
            assertEquals(true, mesh.quadCount() >= 6, "Collapsed interior section must still emit full outer shell");
        }
    }

    @Test
    void packedZstdRegionStorageCompactsAcrossLodsAndPreservesAuthoredMeta(@TempDir Path tempDir) throws Exception {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {

            LodSection sec0 = new LodSection(pool, 0, 4, 4, -3);
            sec0.set(1, 2, 3, (LodSection.TAG_OPAQUE << 24) | 0x0033AA44, 111L);
            LodSection sec2 = new LodSection(pool, 2, 1, 2, -1); // same 512x512 region r.0.-1.sreg
            sec2.set(4, 5, 6, (LodSection.TAG_WATER << 24) | 0x002255CC, 222L);
            LodSection sec7 = new LodSection(pool, 7, 0, 0, -1); // super-column mapped into same container logic

            sec7.set(2, 1, 2, (LodSection.TAG_OPAQUE << 24) | 0x00887766, 333L);

            // Repeated overwrites of large section should exceed compaction threshold (>256 KB dead space)
            for (int iter = 0; iter < 65; iter++) {
                sec0.set(10, 10, 10, (LodSection.TAG_OPAQUE << 24) | (0x00101010 + iter), 1000L + iter);
                // Populate mixed noise pattern so Zstd payload > 4KB to cross compaction bytes quickly
                int[] noisyColors = new int[LodSection.VOLUME];
                long[] noisyUvs = new long[LodSection.VOLUME];
                for (int i = 0; i < LodSection.VOLUME; i++) {
                    noisyColors[i] = (LodSection.TAG_OPAQUE << 24) | (((i * 0x9E3779B9 + iter) ^ (i >> 3)) & 0x00FFFFFF);
                    noisyUvs[i] = ((long) i << 16) ^ iter;
                }
                sec0.fillFromArray(noisyColors, noisyUvs);
                storage.saveColumn(0, 4, -3, List.of(sec0), LodSection.ORIGIN_AUTHORED, 10L + iter);
            }
            storage.saveColumn(2, 1, -1, List.of(sec2), LodSection.ORIGIN_SEEDGEN, 1L);
            storage.saveColumn(7, 0, -1, List.of(sec7), LodSection.ORIGIN_GENERATED, 2L);

            assertEquals(true, Files.exists(storage.getRegionFilePath(0, 4, -3)),
                    "LOD0 column must live inside packed .sreg region file");
            assertEquals(storage.getRegionFilePath(0, 4, -3), storage.getRegionFilePath(2, 1, -1),
                    "Overlying LOD0 and LOD2 columns must share one unified .sreg region file");
            assertEquals(true, storage.getCompactionCount() >= 1L,
                    "Overwriting columns repeatedly must trigger automatic dead-space compaction");

            LodRegionStorage.LoadedColumn loaded0 = storage.loadColumnWithMeta(0, 4, -3, pool);
            assertNotNull(loaded0);
            assertEquals(LodSection.ORIGIN_AUTHORED, loaded0.originFlags());
            assertEquals(74L, loaded0.revision());
            assertEquals(1, loaded0.sections().size());
            loaded0.sections().forEach(LodSection::close);

            LodRegionStorage.LoadedColumn loaded2 = storage.loadColumnWithMeta(2, 1, -1, pool);
            assertNotNull(loaded2);
            assertEquals((LodSection.TAG_WATER << 24) | 0x002255CC, loaded2.sections().get(0).get(4, 5, 6));
            loaded2.sections().forEach(LodSection::close);

            sec0.close();
            sec2.close();
            sec7.close();
        }
    }

    @Test
    void authoredColumnPersistsThroughFlushEvictionAndReloadWithoutRevertingToSeedgen(@TempDir Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            int sx = 50;
            int sz = 50;
            LodSection authoredSec = pyramid.getOrCreateSection(0, sx, 4, sz);
            int goldBuild = (LodSection.TAG_OPAQUE << 24) | 0x00FFD700;
            authoredSec.set(3, 5, 3, goldBuild, 777L);
            authoredSec.setOriginFlags(LodSection.ORIGIN_AUTHORED);
            authoredSec.setRevision(5L);
            authoredSec.clearDirtyMesh();

            // Must NOT evict while dirtyDisk is true!
            assertEquals(0, pyramid.evictDistantFineLods(0, 0, 30).size(),
                    "Dirty AUTHORED chunk must never evict before disk flush");

            // Flush to Zstd .sreg region DB, then evict from off-heap RAM
            pyramid.flushDirtyBatch(16);
            assertFalse(authoredSec.isDirtyDisk());
            var evicted = pyramid.evictDistantFineLods(0, 0, 30);
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, sx, 0, sz)));
            assertNull(pyramid.getSection(0, sx, 4, sz));

            // Returning player loads column from .sreg -> gold build & ORIGIN_AUTHORED protection restored
            assertEquals(true, pyramid.tryLoadColumnFromDisk(0, sx, sz));
            LodSection reloaded = pyramid.getSection(0, sx, 4, sz);
            assertNotNull(reloaded);
            assertEquals(goldBuild, reloaded.get(3, 5, 3));
            assertEquals(LodSection.ORIGIN_AUTHORED, reloaded.getOriginFlags());
            assertEquals(5L, reloaded.getRevision());

            // Seedgen attempt for same chunk must be rejected because ORIGIN_AUTHORED was restored on reload
            int[] seedColors = new int[LodSection.VOLUME];
            long[] seedUvs = new long[LodSection.VOLUME];
            seedColors[LodSection.index(3, 5, 3)] = (LodSection.TAG_OPAQUE << 24) | 0x00222222;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, sx, sz, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, seedColors, seedUvs))
            ));
            assertEquals(goldBuild, reloaded.get(3, 5, 3), "Seedgen must never overwrite restored AUTHORED chunk");
        }
    }

    @Test
    void linearSrgbDownsamplingPreservesPhysicalBrightnessAndDominantUv() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];

            long grassUv = 0x1111222233334444L;
            long stoneUv = 0x5555666677778888L;
            // Fill a 2x1x2 box at (0..1, 0, 0..1) and (0..1, 1, 0..1) for LOD0 -> LOD1:
            // Note scaleY(0) == scaleY(1) == 1, so downsample visits dyCount=1 at each y slice!
            // Mix bright white (255) and very dark (16) -> linear mean (~186) stays physically accurate vs muddy sRGB (135)
            colors[LodSection.index(0, 2, 0)] = 0xFFFFFFFF;
            uvs[LodSection.index(0, 2, 0)] = stoneUv;
            colors[LodSection.index(1, 2, 0)] = 0xFF101010;
            uvs[LodSection.index(1, 2, 0)] = grassUv;
            colors[LodSection.index(0, 2, 1)] = 0xFF101010;
            uvs[LodSection.index(0, 2, 1)] = grassUv;
            colors[LodSection.index(1, 2, 1)] = 0xFFFFFFFF;
            uvs[LodSection.index(1, 2, 1)] = grassUv;

            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
            ));

            // With cubic LOD1 (scaleY=2), LOD0 sy=4 (y=2) downsamples into LOD1 sy=2 (y=1) with dyCount=2
            LodSection lod1 = pyramid.getSection(1, 0, 2, 0);
            assertNotNull(lod1);
            int downColor = lod1.get(0, 1, 0);
            int r = (downColor >>> 16) & 0xFF;
            assertEquals(true, r >= 180 && r <= 195,
                    "Linear sRGB mipping of white+black must stay physically ~186, got " + r);
            assertEquals(grassUv, lod1.getAtlasUv(0, 1, 0),
                    "Majority-vote downsampleUvBox must choose dominant grassUv (3/4) over first stoneUv (1/4)");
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
    void stage4ShadersHaveMatchingVaryingsAndFeatures() throws Exception {
        try (var vIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert");
             var fIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var mfIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.frag");
             var irisIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(vIn);
            assertNotNull(fIn);
            assertNotNull(mfIn);
            assertNotNull(irisIn);

            String vert = new String(vIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String mfrag = new String(mfIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, vert.contains("out vec3 v_WorldPos;") && frag.contains("in vec3 v_WorldPos;"));
            assertEquals(true, vert.contains("flat out float v_LodLevel;") && frag.contains("flat in float v_LodLevel;"));
            assertEquals(false, vert.contains("seamPad"), "Coplanar tangent seamPad overlaps neighbor faces and causes Z-fighting");
            assertEquals(true, frag.contains("bayer4x4") && frag.contains("targetMip") && frag.contains("grainStrength"));
            assertEquals(true, frag.contains("pxPerTexel") && frag.contains("hTile") && frag.contains("seamAo"),
                    "Fragment shader must use screen-space dFdx/dFdy MIP detail, tile anti-repetition, and voxel seam AO");
            assertEquals(true, mfrag.contains("dither"));
            assertEquals(true, iris.contains("grainFactor") && iris.contains("tangentSign = -1.0"));
            assertEquals(true, iris.contains("u_SolidUv") && iris.contains("texAvg / whiteSample"),
                    "Iris expand shader must bake solid averaged color on coarse LOD1..LOD7 instead of stretching textures");
            assertEquals(false, iris.contains("seamPad"), "Iris terrain expand must not overlap coplanar quad edges");
            assertEquals(true, iris.contains("allocOutputQuads"), "Expand shader must batch atomicAdd reservations");
            assertEquals(false, iris.contains("maxSub = (scaleXZ <= 2.5) ? 32"),
                    "Expand shader must not explode coarse water quads into 32x32=1024 subquads");
        }
    }

    @Test
    void drainDirtyMeshKeysPrioritizesNearShellsWithoutFullSort() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setPriorityCenterChunk(0, 0);
            LodSection far = pyramid.getOrCreateSection(0, 200, 4, 200);
            far.set(0, 0, 0, 0xFF337744, 1L);
            LodSection near = pyramid.getOrCreateSection(0, 2, 4, -2);
            near.set(0, 0, 0, 0xFF448855, 1L);
            pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 200, 4, 200));
            pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 2, 4, -2));

            var drained = pyramid.drainDirtyMeshKeys(1);
            assertEquals(1, drained.size());
            assertEquals(true, drained.contains(LodWorldPyramid.packKey(0, 2, 4, -2)),
                    "Near-camera dirty key must always drain before far keys");
        }
    }

    @Test
    void evictDistantFineLodsRequiresPerQuadrantRefinementAndCleanParentMesh() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Create LOD1 parent (25, 2, 25) populated ONLY in quadrant (0, 0) (chunks 50, 50)
            LodSection parentLod1 = pyramid.getOrCreateSection(1, 25, 2, 25);
            parentLod1.set(0, 0, 0, 0xFF448844, 1L);
            parentLod1.markColumnRefined(1, 1);
            parentLod1.clearDirtyMesh();
            parentLod1.clearDirtyDisk();

            // Child (51, 51) sits in quadrant (1, 1) of parent (25, 25), NOT yet refined in parent!
            LodSection unpropagatedChild = pyramid.getOrCreateSection(0, 51, 4, 51);
            unpropagatedChild.set(2, 2, 2, 0xFF88AA44, 2L);
            unpropagatedChild.clearDirtyMesh();
            unpropagatedChild.clearDirtyDisk();

            // Evicting child (51, 51) must detect quadrant (1,1) is unrefined even though parent hasAnyNonEmptySection == true,
            // propagate (51, 51) into parent quadrant (1,1), queue parent for remeshing, and reclaim child RAM/VRAM cleanly.
            var evicted = pyramid.evictDistantFineLods(0, 0, 30);
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, 51, 0, 51)));
            assertNull(pyramid.getSection(0, 51, 4, 51));
            assertEquals(0xFF88AA44, parentLod1.get(9, 1, 9), "Quadrant (1,1) must be propagated into parent LOD1");
            assertEquals(true, parentLod1.isDirtyMesh(), "Parent LOD1 must be queued for remeshing");
        }
    }

    @Test
    void cullShaderImplementsUnifiedAtomicTreeCutWithoutStaticRingBoxes() throws Exception {
        try (var in = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(in);
            String cull = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(false, cull.contains("u_RingMin"), "Stage 6 removes static ring box uniforms from cull.comp");
            assertEquals(true, cull.contains("(metaFlags & 0x10u) == 0u"),
                    "cull.comp must enforce the unified Quadtree atomic cut bit");
            assertEquals(true, cull.contains("chebDist > u_MaxLodDistSq"));
        }
    }

    @Test
    void partialQuadrantCoarseHealingAndCleanParentEvictionPreventStripHoles() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Populate LOD1 parent quadrant (0, 0) via a refined child section at (1, 120, 0) -> parent LOD2 (2, 60, 0),
            // leaving quadrant (1, 0) = (1, 121, 0) in LOD2 empty.
            int[] cA = new int[LodSection.VOLUME];
            java.util.Arrays.fill(cA, 0xFF448822);
            LodSection lod1A = pyramid.getOrCreateSection(1, 120, 2, 0);
            lod1A.fillFromArray(cA, new long[LodSection.VOLUME]);
            lod1A.markColumnRefined(2, 2);
            lod1A.clearDirtyDisk();
            lod1A.clearDirtyMesh();

            int[] cB = new int[LodSection.VOLUME];
            java.util.Arrays.fill(cB, 0xFF337722);
            LodSection lod1B = pyramid.getOrCreateSection(1, 121, 2, 0);
            lod1B.fillFromArray(cB, new long[LodSection.VOLUME]);
            lod1B.clearDirtyDisk();
            lod1B.clearDirtyMesh();

            // Pre-populate only quadrant (0, 0) in LOD2 (60, 1, 0)
            LodSection lod2 = pyramid.getOrCreateSection(2, 60, 1, 0);
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    lod2.set(x, 2, z, 0xFF448822, 0L);
                }
            }
            lod2.clearDirtyDisk();
            lod2.clearDirtyMesh();

            // Partial LOD2 must NOT be considered fully covered by findMissingNearColumns
            assertFalse(pyramid.hasAllFourQuadrantsContent(2, 60, 0));
            List<Long> missingLod2 = pyramid.findMissingNearColumns(2, 60, 0, 0, 8);
            assertEquals(1, missingLod2.size());

            // Eviction with requireCleanParent=true must detect that quadrant (1, 0) in LOD2 is missing,
            // propagate lod1B upward (dirtying lod2), and keep lod1B until lod2 finishes meshing!
            var firstPass = pyramid.evictDistantFineLods(0, 0, 30, true);
            assertEquals(false, firstPass.contains(LodWorldPyramid.packKey(1, 121, 0, 0)));
            assertEquals(true, pyramid.hasQuadrantContent(2, 60, 0, 121, 0));
            assertEquals(true, lod2.isDirtyMesh());

            // Once LodMeshWorker finishes meshing lod2 (clearDirtyMesh), next eviction pass reclaims lod1B cleanly
            lod2.clearDirtyMesh();
            var secondPass = pyramid.evictDistantFineLods(0, 0, 30, true);
            assertEquals(true, secondPass.contains(LodWorldPyramid.packKey(1, 121, 0, 0)));
        }
    }

    @Test
    void lod3TreesPreserveSparseBiomesAndMultiHeightCrownRelief() {
        float savannaCov = AutonomousWorldGenEngine.resolveCoarseTargetCoverage("minecraft:savanna", 0.9f);
        assertEquals(true, savannaCov >= 0.20f && savannaCov <= 0.40f,
                "Sparse savanna biomes must remain vegetated past LOD2->LOD3: " + savannaCov);

        float fallbackSavannaCov = AutonomousWorldGenEngine.resolveCoarseTargetCoverage("minecraft:savanna", -1.0f);
        assertEquals(true, fallbackSavannaCov >= 0.20f);

        int savannaHits = 0;
        for (int z = 0; z < 256; z += 8) {
            for (int x = 0; x < 256; x += 8) {
                if (AutonomousWorldGenEngine.sampleClusteredForestExcess(12345L, x, z, 8, 3, savannaCov) > 0.0f) {
                    savannaHits++;
                }
            }
        }
        assertEquals(true, savannaHits > 20 && savannaHits < 600,
                "LOD3 savanna must scatter distinct trees without dropping to zero: " + savannaHits);

        assertEquals(1, AutonomousWorldGenEngine.computeLod3CanopyVoxelHeight(0.15f, 0.2f));
        assertEquals(2, AutonomousWorldGenEngine.computeLod3CanopyVoxelHeight(0.45f, 0.5f));
        assertEquals(3, AutonomousWorldGenEngine.computeLod3CanopyVoxelHeight(0.75f, 0.8f));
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
    void demandQueueAndSafeGpuConfirmedEviction() {
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 256);
        long[] init = new long[16];
        queue.pollBatch(init, 16);

        long demandKey = LodWorldPyramid.packKey(3, 8, 0, 2);
        assertEquals(true, queue.enqueueDemandPriority(demandKey));
        assertEquals(false, queue.enqueueDemandPriority(demandKey));
        long[] next = new long[4];
        int polled = queue.pollBatch(next, 4);
        assertEquals(true, polled > 0 && next[0] == demandKey, "Demand deficits must drain ahead of background spirals");

        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
            int[] voxels = new int[LodSection.VOLUME];
            java.util.Arrays.fill(voxels, 0xFF559933);
            LodSection child = pyramid.getOrCreateSection(0, 80, 4, 0);
            child.fillFromArray(voxels, new long[LodSection.VOLUME]);
            child.clearDirtyDisk();
            child.clearDirtyMesh();

            LodSection parent = pyramid.getOrCreateSection(1, 40, 2, 0);
            parent.fillFromArray(voxels, new long[LodSection.VOLUME]);
            parent.markColumnRefined(0, 0);
            parent.clearDirtyDisk();
            parent.clearDirtyMesh();

            // Parent is clean in RAM, NOT yet gpuReady in LodQuadTree -> eviction must wait!
            var blocked = pyramid.evictDistantFineLods(0, 0, 30, true, qt::isColumnGpuReady);
            assertEquals(0, blocked.size(), "Fine child must not be evicted before parent is confirmed GPU-ready");

            // Confirm parent GPU-ready -> now eviction succeeds cleanly!
            qt.setColumnGpuReady(1, 40, 0, true);
            var evicted = pyramid.evictDistantFineLods(0, 0, 30, true, qt::isColumnGpuReady);
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, 80, 0, 0)));
        }
    }

    @Test
    void stage7MacroSurfaceRulesClassifyStrataSoilsAndSeabed() {
        long seed = 987654321L;
        int sea = 63;

        // Badlands low apron -> red sand, higher slopes -> banded terracotta strata, wooded summit -> grass/coarse_dirt
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.RED_SAND,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:badlands", 2.0f, 100, 65, 100, sea, 0.3f));
        java.util.Set<AutonomousWorldGenEngine.MacroSurfaceKind> strataSeen = new java.util.HashSet<>();
        for (int y = 74; y < 96; y++) {
            strataSeen.add(AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:badlands", 2.0f, 100, y, 100, sea, 0.5f));
        }
        assertEquals(true, strataSeen.size() >= 5, "Badlands canyon Y bands must cycle through multiple terracotta strata");

        AutonomousWorldGenEngine.MacroSurfaceKind woodedTop = AutonomousWorldGenEngine.classifyMacroSurface(
                seed, "minecraft:wooded_badlands", 2.0f, 120, 96, 120, sea, 0.4f);
        assertEquals(true, woodedTop == AutonomousWorldGenEngine.MacroSurfaceKind.GRASS
                || woodedTop == AutonomousWorldGenEngine.MacroSurfaceKind.COARSE_DIRT);

        // Old growth taiga emits podzol patches; mangrove emits mud above and below sea level
        boolean sawPodzol = false;
        for (int x = 0; x < 128; x += 8) {
            if (AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:old_growth_pine_taiga", 0.3f, x, 70, x, sea, 0.2f)
                    == AutonomousWorldGenEngine.MacroSurfaceKind.PODZOL) {
                sawPodzol = true;
                break;
            }
        }
        assertEquals(true, sawPodzol, "Old growth taiga should expose deterministic podzol patches");
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.MUD,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:mangrove_swamp", 0.8f, 32, 60, 32, sea, 0.2f));
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.MUD,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:mangrove_swamp", 0.8f, 32, 64, 32, sea, 0.2f));

        // High altitude alpine snow line & steep frozen peak ice
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.SNOW_BLOCK,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:windswept_hills", 0.2f, 0, 124, 0, sea, 0.5f));
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.PACKED_ICE,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:frozen_peaks", 0.0f, 0, 140, 0, sea, 1.8f));
        assertEquals(AutonomousWorldGenEngine.MacroSurfaceKind.GRAVEL,
                AutonomousWorldGenEngine.classifyMacroSurface(seed, "minecraft:stony_shore", 0.5f, 0, 63, 0, sea, 0.4f));
    }

    @Test
    void stage7MacroRiversAndStructuresProjectCleanly() {
        // River biome at high elevation stays watery/continuous across hills
        int uplandRiverY = dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner.estimateMacroRiverWaterTopY(
                false, 78, "minecraft:river", 63, 77, 84);
        assertEquals(true, uplandRiverY >= 78, "Mountain river channel must remain filled above seaLevel");

        // Streams mod preserves gentle high-altitude river/stream channels above seaLevel
        int streamValleyY = dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner.estimateMacroRiverWaterTopY(
                true, 85, "minecraft:frozen_river", 63, 84, 86);
        assertEquals(true, streamValleyY >= 85, "Streams mod river valley above seaLevel must stay filled at LOD2..5");

        // Dry non-river mountain meadow must remain dry even when streams mod is active
        assertEquals(Integer.MIN_VALUE,
                dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner.estimateMacroRiverWaterTopY(
                        true, 85, "minecraft:meadow", 63, 84, 86));

        // Dry flat meadow without streams must return dry sentinel
        assertEquals(Integer.MIN_VALUE,
                dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner.estimateMacroRiverWaterTopY(
                        false, 72, "minecraft:plains", 63, 72, 72));

        // Structure footprint XZ intersection test
        var box = new dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.MacroStructureBox(
                16, 64, 32, 31, 74, 47,
                dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.MacroKind.BUILDING);
        assertEquals(true, box.intersectsXZ(24, 40, 31, 47));
        assertEquals(false, box.intersectsXZ(32, 40, 47, 55));
        assertEquals(false, box.intersectsXZ(16, 48, 31, 63));
    }

    @Test
    void stage7CanopyHarmonizationAndLinearForestBlend() {
        assertEquals(1, AutonomousWorldGenEngine.computeLod4CanopyVoxelHeight(0.25f, 0.3f));
        assertEquals(2, AutonomousWorldGenEngine.computeLod4CanopyVoxelHeight(0.80f, 0.7f));

        int grass = 0xFF559038;
        int darkLeaf = 0xFF28521A;
        int lowDenseBlend = AutonomousWorldGenEngine.blendForestCarpetSrgb(grass, darkLeaf, 0.1f);
        int highDenseBlend = AutonomousWorldGenEngine.blendForestCarpetSrgb(grass, darkLeaf, 0.9f);
        assertEquals(0xFF000000, lowDenseBlend & 0xFF000000);
        int gGrass = (grass >>> 8) & 0xFF;
        int gLow = (lowDenseBlend >>> 8) & 0xFF;
        int gHigh = (highDenseBlend >>> 8) & 0xFF;
        int gLeaf = (darkLeaf >>> 8) & 0xFF;
        assertEquals(true, gLow < gGrass && gLow > gHigh && gHigh >= gLeaf,
                "Forest carpet blend should transition monotonically in physical linear space from grass to leaf");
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
    void stage8SpiralQueueMinAltitudeLodSuppressesLowRings() {
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 256);
        queue.setMinAltitudeLod(2);
        assertEquals(2, queue.getMinAltitudeLod());

        // Demand-driven spyglass/Quadtree overrides still enqueue LOD0 even when minAltitudeLod > 0
        long demandLod0 = LodWorldPyramid.packKey(0, 120, 0, 0);
        assertEquals(true, queue.enqueueDemandPriority(demandLod0, 512));
        long[] polled = new long[4];
        int n = queue.pollBatch(polled, 4);
        assertEquals(true, n > 0 && polled[0] == demandLod0);
    }

    @Test
    void concurrentClearAndIngestDoesNotClosePoolMidSection() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            var epoch = new java.util.concurrent.atomic.AtomicLong(1L);
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            java.util.Arrays.fill(colors, 0xFF448833);

            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var errors = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
                var f1 = pool.submit(() -> {
                    for (int i = 0; i < 40; i++) {
                        try {
                            long e = epoch.get();
                            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                                    2, i & 7, 0,
                                    List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
                            ));
                            assertEquals(false, e < 0L);
                        } catch (Throwable t) {
                            errors.add(t);
                        }
                    }
                });
                var f2 = pool.submit(() -> {
                    for (int i = 0; i < 15; i++) {
                        try {
                            epoch.incrementAndGet();
                            pyramid.clear();
                            Thread.sleep(2);
                        } catch (Throwable t) {
                            errors.add(t);
                        }
                    }
                });
                f1.get();
                f2.get();
                assertEquals(0, errors.size(), "Concurrent clear() + ingest must never throw SvdagBrickPool closed / UAF: " + errors);
            } finally {
                pool.shutdownNow();
            }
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
    void tryLoadColumnFromDiskMergesSavedQuadrantsBeneathPartialSpawnPropagation(@TempDir Path tempDir) {
        int diskColor = (LodSection.TAG_OPAQUE << 24) | 0x0044AA55;
        int spawnColor = (LodSection.TAG_OPAQUE << 24) | 0x00FFCC11;

        try (LodRegionStorage storage = new LodRegionStorage(tempDir)) {
            try (LodWorldPyramid session1 = new LodWorldPyramid()) {
                session1.setStorage(storage);
                int[] fullColors = new int[LodSection.VOLUME];
                long[] fullUvs = new long[LodSection.VOLUME];
                for (int z = 0; z < LodSection.SIZE; z++) {
                    for (int x = 0; x < LodSection.SIZE; x++) {
                        fullColors[LodSection.index(x, 4, z)] = diskColor;
                    }
                }
                session1.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                        1, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, fullColors, fullUvs))
                ));
                assertEquals(true, session1.hasAllFourQuadrantsContent(1, 0, 0));
                session1.flushDirtyBatch(16);
                session1.setStorage(null); // Detach without closing shared storage
            }

            try (LodRegionStorage reopen = new LodRegionStorage(tempDir);
                 LodWorldPyramid session2 = new LodWorldPyramid()) {
                session2.setStorage(reopen);
                assertEquals(true, session2.hasColumnInDiskCache(1, 0, 0));

                // Spawn chunk (0, 0, 0) propagates upward into LOD1 (1, 0, 0) quadrant (0, 0) only
                LodSection spawnSec = session2.getOrCreateSection(0, 0, 4, 0);
                for (int z = 0; z < LodSection.SIZE; z++) {
                    for (int x = 0; x < LodSection.SIZE; x++) {
                        spawnSec.set(x, 8, z, spawnColor, 1L);
                    }
                }
                LodSection partialCoarse = session2.getOrCreateSection(1, 0, 4, 0);
                for (int z = 0; z < 8; z++) {
                    for (int x = 0; x < 8; x++) {
                        partialCoarse.set(x, 4, z, spawnColor, 1L);
                        partialCoarse.markColumnRefined(x, z);
                    }
                }
                assertEquals(true, session2.hasAnyNonEmptySection(1, 0, 0));
                assertEquals(false, session2.hasAllFourQuadrantsContent(1, 0, 0));

                // Disk load must succeed despite partial coarse section in RAM
                assertEquals(true, session2.tryLoadColumnFromDisk(1, 0, 0));
                assertEquals(true, session2.hasAllFourQuadrantsContent(1, 0, 0),
                        "Disk merge must restore the 3 unrefined quadrants beneath spawn propagation");
                assertEquals(spawnColor, partialCoarse.get(2, 4, 2),
                        "Refined spawn quadrant must never be overwritten by older disk cache");
                assertEquals(diskColor, partialCoarse.get(10, 4, 2),
                        "Missing quadrant (+X) must be restored from .sreg disk cache");
                assertEquals(diskColor, partialCoarse.get(2, 4, 10),
                        "Missing quadrant (+Z) must be restored from .sreg disk cache");
                assertEquals(diskColor, partialCoarse.get(10, 4, 10),
                        "Missing quadrant (+X,+Z) must be restored from .sreg disk cache");
                assertEquals(false, partialCoarse.hasQuadrantContent(0, 0) && partialCoarse.get(10, 4, 2) == 0);
            }
        }
    }

    @Test
    void findSavedNearColumnsAndSpiralQueuePrioritizesDiskPreloadWithoutBlockingDemand(@TempDir Path tempDir) {
        int blockColor = (LodSection.TAG_OPAQUE << 24) | 0x003388BB;
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            // Populate only LOD0 (0, 2, 0) and LOD2 (2, 0, 0) on disk; keep neighbors absent
            LodSection sec0 = new LodSection(pyramid.getBrickPool(), 0, 2, 4, 0);
            sec0.set(1, 1, 1, blockColor, 0L);
            storage.saveColumn(0, 2, 0, List.of(sec0), LodSection.ORIGIN_SEEDGEN, 1L);
            sec0.close();

            LodSection sec2 = new LodSection(pyramid.getBrickPool(), 2, 0, 4, 0);
            sec2.set(1, 1, 1, blockColor, 0L);
            storage.saveColumn(2, 0, 0, List.of(sec2), LodSection.ORIGIN_SEEDGEN, 1L);
            sec2.close();

            List<Long> found = pyramid.findSavedNearColumnsForPreload(0, 0, 0, 3, 64, 64);
            assertEquals(2, found.size(), "Must return strictly the .sreg-cached columns, skipping uncached neighbors");
            assertEquals(LodWorldPyramid.packKey(2, 0, 0, 0), found.get(0), "Coarsest LOD2 must precede LOD0");
            assertEquals(LodWorldPyramid.packKey(0, 2, 0, 0), found.get(1));

            dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
            queue.reset(0, 0, 64);
            long demandRoot = LodWorldPyramid.packKey(7, 0, 0, 0);
            assertEquals(true, queue.enqueueDemandPriority(demandRoot));
            assertEquals(2, queue.enqueueDiskPreloadBatch(found));
            assertEquals(2, queue.getDiskPreloadPendingCount());

            long[] polled = new long[3];
            int count = queue.pollBatch(polled, 3);
            assertEquals(3, count);
            assertEquals(demandRoot, polled[0], "Quadtree root blocker in demandPending must run before disk preload");
            assertEquals(found.get(0), polled[1], "Cached LOD2 disk preload must drain before cold procedural spiral");
            assertEquals(found.get(1), polled[2], "Cached LOD0 disk preload must drain before cold procedural spiral");

            // High-altitude mode skips fine LOD<minAltitudeLod preloads cleanly
            queue.enqueueDiskPreloadBatch(List.of(
                    LodWorldPyramid.packKey(0, 3, 0, 0),
                    LodWorldPyramid.packKey(2, 1, 0, 0)
            ));
            queue.setMinAltitudeLod(2);
            assertEquals(1, queue.getDiskPreloadPendingCount(),
                    "Altitude degrade must prune <minAltitudeLod columns from disk preload queue");
        }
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
    void stage84UniversalProviderCompiledEvaluatorAndRegistry() {
        int grassId = 17;
        int dirtId = 19;
        int plainsId = 3;
        dev.seedgenlod.worldgen.terrain.LodTerrainProvider custom = new dev.seedgenlod.worldgen.terrain.LodTerrainProvider() {
            @Override public String id() { return "test:terrano_mock"; }
            @Override public Tier tier() { return Tier.CUSTOM; }
            @Override public boolean supports(net.minecraft.world.level.chunk.ChunkGenerator generator) { return false; }

            @Override
            public void sampleGrid(
                    int startWx, int startWz, int size, int step,
                    int[] outHeights, int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds
            ) {
                for (int gz = 0; gz < size; gz++) {
                    for (int gx = 0; gx < size; gx++) {
                        int idx = gz * size + gx;
                        outHeights[idx] = 80 + ((gx + gz) & 3);
                        outTopBlockIds[idx] = grassId;
                        outSubBlockIds[idx] = dirtId;
                        outBiomeIds[idx] = plainsId;
                    }
                }
            }
        };

        dev.seedgenlod.worldgen.terrain.LodTerrainProvider.registerCustomProvider(custom);
        try {
            assertEquals(true, dev.seedgenlod.worldgen.terrain.LodTerrainProvider.getCustomProviders().contains(custom));
            var eval = dev.seedgenlod.bake.NoiseGraphCompiler.compileForProvider(
                    custom, null, null, null, -64, 319, 63, 1, 2
            );
            assertEquals(true, eval.hasSurfaceRules());
            assertEquals(Integer.MIN_VALUE, eval.sampleCachedSurfaceYOrMin(5, 5));

            var session = eval.openChunkSession(0, 0);
            assertEquals(82, eval.sampleSurfaceY(1, 1));
            assertEquals(82, eval.sampleCachedSurfaceYOrMin(1, 1));
            assertEquals(grassId, session.surfaceSession().sampleBlockId(1, 82, 1, 1, 0, -1));
            assertEquals(dirtId, session.surfaceSession().sampleBlockId(1, 80, 1, 3, 0, -1));
            assertEquals(plainsId, eval.sampleBiomeId(1, 82, 1));
        } finally {
            assertEquals(true, dev.seedgenlod.worldgen.terrain.LodTerrainProvider.unregisterCustomProvider(custom));
        }
    }

    @Test
    void stage84DecorationWriteFilterDropsUndergroundAndTinyFoliage() {
        int[] surfaceYs = new int[256];
        java.util.Arrays.fill(surfaceYs, 70);

        // Underground write below surfaceY - 2 (e.g. cave/ore) -> must be filtered out
        assertEquals(true, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterDecorationWrite(
                2, 50, 2, 0, 0, 0, 0, true, true, false, surfaceYs));
        // Tiny surface plant (!blocksMotion && fluidEmpty && !leaves) -> must be filtered out
        assertEquals(true, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterDecorationWrite(
                2, 71, 2, 0, 0, 0, 0, false, true, false, surfaceYs));
        // Tree log (blocksMotion) above surfaceY - 2 -> kept
        assertEquals(false, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterDecorationWrite(
                2, 72, 2, 0, 0, 0, 0, true, true, false, surfaceYs));
        // Tree canopy leaves (!blocksMotion, isLeaves == true) -> kept
        assertEquals(false, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterDecorationWrite(
                2, 75, 2, 0, 0, 0, 0, false, true, true, surfaceYs));
        // Neighboring chunk leaf canopy overhang -> kept
        assertEquals(false, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterDecorationWrite(
                2, 74, 2, 1, 0, 0, 0, false, true, true, surfaceYs));
    }

    @Test
    void lod0IngestClearsStaleFloatingMacroStructureSectionsInParentLods() {
        int wallColor = (LodSection.TAG_OPAQUE << 24) | 0x00AA7744;
        int roofColor = (LodSection.TAG_OPAQUE << 24) | 0x00CC9966;
        int grassColor = (LodSection.TAG_OPAQUE << 24) | 0x0044AA33;

        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Coarse cubic LOD1 (scaleY=2): sy=2 covers LOD0 sy=4..5, sy=3 covers LOD0 sy=6..7
            int[] c2 = new int[LodSection.VOLUME];
            long[] u2 = new long[LodSection.VOLUME];
            int[] c3 = new int[LodSection.VOLUME];
            long[] u3 = new long[LodSection.VOLUME];
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    for (int y = 0; y < 16; y++) {
                        c2[LodSection.index(x, y, z)] = wallColor;
                    }
                    for (int y = 0; y < 6; y++) {
                        c3[LodSection.index(x, y, z)] = roofColor;
                    }
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    1, 0, 0, List.of(
                            new AutonomousWorldGenEngine.GeneratedSectionData(2, c2, u2),
                            new AutonomousWorldGenEngine.GeneratedSectionData(3, c3, u3)
                    )
            ));
            LodSection lod1Sky = pyramid.getSection(1, 0, 3, 0);
            assertEquals(true, lod1Sky != null && lod1Sky.get(2, 5, 2) == roofColor);

            // Authoritative LOD0 arrives ONLY in sy=4 (world y=64..79); sy=5..7 are pure air
            int[] d4 = new int[LodSection.VOLUME];
            long[] du4 = new long[LodSection.VOLUME];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    d4[LodSection.index(x, 2, z)] = grassColor;
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, d4, du4))
            ));

            // Stale floating roof in LOD1 sy=3 & LOD2 sy=1 (LOD0 sy=6) & LOD3 sy=0 must all be cleared
            assertEquals(0, pyramid.getSection(1, 0, 3, 0).get(2, 5, 2),
                    "Stale floating macro-roof in LOD1 sy=3 must be cleared when LOD0 is air above sy=4");
            LodSection lod2Parent = pyramid.getSection(2, 0, 1, 0);
            assertEquals(true, lod2Parent != null && lod2Parent.get(2, 8, 2) == 0,
                    "Stale floating macro-roof in LOD2 sy=1 upper Y-half (sy=6..7) must be cleared");
            LodSection lod3Parent = pyramid.getSection(3, 0, 0, 0);
            assertEquals(true, lod3Parent != null, "Coarse LOD3 parent remains active");
            assertEquals(0, lod3Parent.get(1, 12, 1),
                    "Stale floating macro-roof in LOD3 upper Y-band (sy=6) must also be cleared");
            assertEquals(grassColor, pyramid.getSection(1, 0, 2, 0).get(2, 1, 2),
                    "LOD0 ground in sy=4 must propagate cleanly to LOD1 sy=2 (y=1)");
        }
    }

    @Test
    void stage85CubicVoxelsPreserveTopSurfaceAndClearShaderDetail() {
        for (int level = 0; level <= LodWorldPyramid.MAX_LOD_LEVEL; level++) {
            assertEquals(1 << level, LodWorldPyramid.scaleY(level),
                    "LOD" + level + " must use isotropic 1:1:1 cubes");
        }
        assertEquals(42, LodRegionStorage.FORMAT_VERSION);

        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            int dirtColor = (LodSection.TAG_OPAQUE << 24) | 0x00885533;
            int grassColor = (LodSection.TAG_OPAQUE << 24) | 0x0044BB33;
            long dirtUv = 0x1111222233334444L;
            long grassUv = 0x9999AAAABBBBCCCCL;

            // Fill y=2 (dy=0) with dirt and y=3 (dy=1, top surface) with bright grass -> downsamples into LOD1 (sy=2, y=1)
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    colors[LodSection.index(x, 2, z)] = dirtColor;
                    uvs[LodSection.index(x, 2, z)] = dirtUv;
                    colors[LodSection.index(x, 3, z)] = grassColor;
                    uvs[LodSection.index(x, 3, z)] = grassUv;
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
            ));
            LodSection lod1 = pyramid.getSection(1, 0, 2, 0);
            assertNotNull(lod1);
            assertEquals(grassUv, lod1.getAtlasUv(0, 1, 0),
                    "Top-exposed grass UV must win over buried dirt UV when downsampling 2:1 vertically");
            int mergedColor = lod1.get(0, 1, 0);
            int mr = (mergedColor >>> 16) & 0xFF;
            int mg = (mergedColor >>> 8) & 0xFF;
            assertEquals(true, mg > mr + 20,
                    "3:1 top-surface weighting must keep hills vibrant green instead of muddy brown (r=" + mr + ", g=" + mg + ")");
        }
    }

    @Test
    void detailShellMinYSealsDeepVerticalCliffsPast16BlocksForBothFastAndFullModes() {
        // Flat terrain stays cheap (3 blocks for fastSurfaceOnly, 18 blocks for full overhang backing)
        assertEquals(67, AutonomousWorldGenEngine.computeDetailShellMinY(70, 70, true));
        assertEquals(52, AutonomousWorldGenEngine.computeDetailShellMinY(70, 70, false));

        // 70-block vertical cliff/overhang drop must extend behind neighbor's full 16-block shell without sky windows
        assertEquals(68, AutonomousWorldGenEngine.computeDetailShellMinY(140, 70, true),
                "fastSurfaceOnly cliff drop must seal down to minNeighbor8 - 2");
        assertEquals(52, AutonomousWorldGenEngine.computeDetailShellMinY(140, 70, false),
                "Full LOD0 cliff wall must seal past neighbor's 16-block finalDensity overhang zone (minNeighbor8 - 18)");

        // Clamped cleanly at SECTION_SY_MIN * 16 (-64)
        assertEquals(-64, AutonomousWorldGenEngine.computeDetailShellMinY(80, -64, false));
    }

    @Test
    void cullShaderUsesHorizontalXzCutoffToPreventHorizontalCliffSlices() throws Exception {
        try (var in = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(in, "cull.comp resource must exist");
            String cull = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, cull.contains("length(centerRel.xz)"),
                    "cull.comp must evaluate vanilla cutoff in horizontal XZ so vertical cliff sections are not sliced at camera Y");
            assertEquals(false, cull.contains("shouldDrawLodLevel(sec.drawInfo.z, scaleXZ, radialDist"),
                    "shouldDrawLodLevel must never compare 3D spherical distance against XZ vanilla cutoff");
        }
    }

    @Test
    void shadersShadeCutoutOpaqueLeavesSolidInsteadOfDiscardingToSky() throws Exception {
        try (var fragIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(fragIn, "lod.frag must exist");
            assertNotNull(irisIn, "expand_iris_terrain.comp must exist");
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, frag.contains("isOpaqueCube") && frag.contains("opaqueAvg * 0.56"),
                    "lod.frag must fill opaque cutout leaf gaps with darkened canopy average instead of X-ray discard");
            assertEquals(true, frag.contains("if (s.a >= 0.35)"),
                    "lod.frag must exclude transparent cutout texels when averaging leaf sprites");
            assertEquals(true, iris.contains("bakeSolidCutout") && iris.contains("if (s0.a >= 0.35)"),
                    "expand_iris_terrain.comp must neutralize cutout discard on opaque cubes and skip alpha-0 mip grime");
        }
    }

    @Test
    void bakedVisualDataPersistsTintModesAndFixedModdedLeafColors(@TempDir Path tempDir) {
        BakedCacheStorage storage = new BakedCacheStorage(tempDir);
        int size = 3;
        int[] avgRgba = {0, 0xFFD96B27, 0xFF619961};
        long[] primaryUv = {0L, 12345L, 67890L};
        int[] tintIndex = {-1, -1, 0};
        byte[] shapes = {0, 1, 1};
        float[] bounds6 = new float[size * 6];
        byte[] tintModes = {
                dev.seedgenlod.visual.client.ClientVisualBake.TINT_NONE,
                dev.seedgenlod.visual.client.ClientVisualBake.TINT_NONE,
                dev.seedgenlod.visual.client.ClientVisualBake.TINT_FIXED
        };
        int[] fixedTints = {0, 0, 0xFFE68A2E};

        storage.saveVisualBake(new BakedCacheStorage.BakedVisualData(
                "vis_fp_1", "pal_hash_1", size, avgRgba, primaryUv, tintIndex, shapes, bounds6, tintModes, fixedTints));
        BakedCacheStorage.BakedVisualData loaded = storage.loadVisualBake("vis_fp_1", "pal_hash_1", size);
        assertNotNull(loaded);
        assertEquals(dev.seedgenlod.visual.client.ClientVisualBake.TINT_NONE, loaded.tintModes()[1]);
        assertEquals(dev.seedgenlod.visual.client.ClientVisualBake.TINT_FIXED, loaded.tintModes()[2]);
        assertEquals(0xFFE68A2E, loaded.fixedTintRgb()[2]);
    }

    @Test
    void sparseCavityShellSkipsBulkRockAndEmitsOnlyExposedWalls() {
        int baseY = -32;
        int ny = 7; // 6 vertical 8-block cells: -32..+16
        double[] corners = new double[5 * ny * 5];
        for (int gy = 0; gy < ny; gy++) {
            int wy = baseY + (gy << 3);
            for (int gz = 0; gz < 5; gz++) {
                int lz = gz << 2;
                for (int gx = 0; gx < 5; gx++) {
                    int lx = gx << 2;
                    double dx = lx - 8.0;
                    double dy = wy - (-8.0);
                    double dz = lz - 8.0;
                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    // Underground colossal sphere cavity: negative inside R<5.5, solid bulk outside
                    corners[gy * 25 + gz * 5 + gx] = (dist - 5.5) * 0.25;
                }
            }
        }
        int[] colFillFloorY = new int[256];
        Arrays.fill(colFillFloorY, 16);
        AtomicInteger count = new AtomicInteger(0);
        AtomicInteger deepCoreHits = new AtomicInteger(0);
        int totalEmitted = AutonomousWorldGenEngine.extractSparseCavityGrid(
                corners, ny, baseY, colFillFloorY,
                (lx, wy, lz, cgx, cgy, cgz, isFloorCap) -> {
                    count.incrementAndGet();
                    double d = Math.sqrt((lx - 8.0) * (lx - 8.0) + (wy + 8.0) * (wy + 8.0) + (lz - 8.0) * (lz - 8.0));
                    if (d < 3.0 || (lx == 0 && lz == 0 && wy >= 8 && !isFloorCap)) {
                        deepCoreHits.incrementAndGet();
                    }
                }
        );
        assertEquals(count.get(), totalEmitted);
        assertEquals(true, totalEmitted > 40 && totalEmitted < 900,
                "Sparse cavity shell must materialize only the exposed wall skin (~200-600 blocks), not 12288 bulk stone blocks: " + totalEmitted);
        assertEquals(0, deepCoreHits.get(),
                "Deep solid outer corners and interior cavern air must never emit blocks");
    }

    @Test
    void spiralQueuePrioritizesViewConeWhileKeeping96mSafetyRing() {
        long safetyBehind = LodWorldPyramid.packKey(0, 0, 0, 4);   // 4 chunks behind north look (<= 6 chunk safety ring)
        long farBehind = LodWorldPyramid.packKey(0, 0, 0, 16);     // 16 chunks behind north look
        long farAhead = LodWorldPyramid.packKey(0, 0, 0, -16);     // 16 chunks ahead of north look

        assertEquals(true, dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.isTaskInFrontOrSafetyRing(
                safetyBehind, 0, 0, 0.0f, -1.0f, 6.0f, 0.10f),
                "<=96m behind-camera chunks must stay in the 360-degree safety ring");
        assertEquals(false, dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.isTaskInFrontOrSafetyRing(
                farBehind, 0, 0, 0.0f, -1.0f, 6.0f, 0.10f),
                "Chunks >96m strictly behind camera must defer out of the front view cone");
        assertEquals(true, dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.isTaskInFrontOrSafetyRing(
                farAhead, 0, 0, 0.0f, -1.0f, 6.0f, 0.10f));

        var q = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        q.reset(0, 0, 24);
        q.setViewConeEnabled(true);
        q.setLookDirection(0.0f, -1.0f);
        q.forceEnqueuePriority(farBehind);
        q.forceEnqueuePriority(farAhead);
        long[] polled = new long[1];
        int got = q.pollBatch(polled, 1);
        assertEquals(1, got);
        assertEquals(farAhead, polled[0], "View-cone ahead task must be polled before far behind-camera task");
    }

    @Test
    void terrainSunShadowClipmapRaymarchesMountainPenumbraAndBindsToShaders() throws Exception {
        int gs = 64;
        float[] heights = new float[gs * gs];
        Arrays.fill(heights, 64.0f);
        for (int gz = 10; gz < 54; gz++) {
            for (int gx = 40; gx <= 44; gx++) {
                heights[gz * gs + gx] = 190.0f; // Steep eastern mountain wall
            }
        }
        // Sun in East (+X) at moderate elevation
        float ridgePeakVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                heights, gs, 4.0f, 42, 32, 0.90f, 0.42f, 0.0f);
        float shadowValleyVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                heights, gs, 4.0f, 24, 32, 0.90f, 0.42f, 0.0f);
        assertEquals(true, ridgePeakVis > 0.95f, "Exposed summit must receive full sunlight: " + ridgePeakVis);
        assertEquals(true, shadowValleyVis <= 0.42f, "Valley west of ridge must sit in mountain shadow: " + shadowValleyVis);

        assertEquals(-1024, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.snapClipmapOrigin(10.0, 2048.0f, 64));

        try (var compIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/terrain_sun_shadow.comp");
             var fragIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(compIn);
            String comp = new String(compIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, comp.contains("sampleCascadeHeight") && comp.contains("shadowCeilingY") && comp.contains("rg16f"));
            assertEquals(true, frag.contains("sampleSunVisibility") && frag.contains("inShadowCone"));
            assertEquals(true, iris.contains("sampleSunVisibility") && iris.contains("applyIrisSunShadowColor") && iris.contains("inShadowCone"));
        }
    }

    @Test
    void clipmapBulkHeightExtractionMatchesSectionTopSolidAndProtectsUnpackState() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            LodSection sec = pyramid.getOrCreateSection(2, 1, 1, -1); // LOD2 (scaleXZ=4, scaleY=4)
            sec.set(3, 5, 7, 0xFF448833, 1L); // voxelY = 1*16 + 5 = 21 -> world top = 22 * 4 = 88
            float[] heights = new float[256];
            boolean found = pyramid.extractColumnHeightmap256(2, 1, -1, heights);
            assertEquals(true, found);
            assertEquals(88.0f, heights[(7 << 4) | 3], 0.01f);
            assertEquals(true, heights[0] < -1500.0f);
        }
    }

    @Test
    void sunShadowsDisabledWithoutShadersAndRealChunkOverlayShaderPresent() throws Exception {
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(false, true));
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(false, false));
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(true, false));
        assertEquals(true, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(true, true));

        try (var realIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/real_sun_shadow.frag");
             var compIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/terrain_sun_shadow.comp");
             var cullIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp");
             var irisIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(realIn);
            assertNotNull(compIn);
            assertNotNull(cullIn);
            assertNotNull(irisIn);
            String realFrag = new String(realIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String compSrc = new String(compIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String cullSrc = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String irisSrc = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, realFrag.contains("u_VanillaRealDepth"));
            assertEquals(true, realFrag.contains("u_HasHandDepthMask"));
            assertEquals(true, realFrag.contains("u_InvVanillaViewProj"));
            assertEquals(true, realFrag.contains("u_DepthScale"));
            assertEquals(true, realFrag.contains("sampleSunVisibility"));
            assertEquals(true, realFrag.contains("smoothstep(0.015, 0.085, luma)"));
            assertEquals(true, compSrc.contains("s < 64"));
            assertEquals(true, cullSrc.contains("u_HiZRenderScale"));
            assertEquals(true, irisSrc.contains("vec3(0.42, 0.49, 0.63)"));
        }

        // Verify Sodium G-buffer vertex shader injection runs before deferred/TAAU and is idempotent
        String sampleSodiumVert = """
                #version 400 core
                uniform vec3 u_RegionOffset;
                vec3 _vert_position;
                vec2 _vert_tex_light_coord;
                vec4 _vert_color;
                uint _draw_id;
                vec3 _get_draw_translation(uint p) { return vec3(0.0); }
                void _vert_init() { _vert_position = vec3(0.0); _vert_color = vec4(1.0); _vert_tex_light_coord = vec2(0.0, 240.0); _draw_id = 0u; }
                void main() {
                    _vert_init();
                    gl_Position = vec4(_vert_position + u_RegionOffset, 1.0);
                }
                """;
        String patchedVert = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVertexShader(sampleSodiumVert);
        assertEquals(true, patchedVert.contains("uniform sampler2D u_SeedgenShadowNear;"));
        assertEquals(true, patchedVert.contains("uniform int u_SeedgenSubtleVertexTint;"));
        assertEquals(true, patchedVert.contains("out float v_SeedgenSunVis;"));
        assertEquals(true, patchedVert.contains("void seedgen_applySunShadow()"));
        assertEquals(true, patchedVert.contains("_vert_init(); seedgen_applySunShadow();"));
        assertEquals(patchedVert, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVertexShader(patchedVert));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("terrain"));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("terrain_cutout"));
        assertEquals(false, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("shadow"));
        assertEquals(false, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("translucent"));

        // Verify Sodium fragment shadowmap gating (Complementary & Sildur's patterns)
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());
        String compFrag = """
                #version 330 compatibility
                #extension GL_ARB_texture_query_lod : enable
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                float GetShadow(vec3 sp) {
                    return vec4(texture(shadowtex0, sp)).x * vec4(texture(shadowtex1, sp)).x;
                }
                void main() {
                    float s = GetShadow(vec3(0.5));
                }
                """;
        String patchedCompFrag = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(compFrag);
        assertEquals(true, patchedCompFrag.contains("seedgen_applyShadowSample(texture(shadowtex0, sp), seedgen_fragSunVis())"));
        assertEquals(true, patchedCompFrag.contains("seedgen_applyShadowSample(texture(shadowtex1, sp), seedgen_fragSunVis())"));
        assertEquals(true, patchedCompFrag.indexOf("#extension GL_ARB_texture_query_lod") < patchedCompFrag.indexOf("uniform int u_SeedgenShadowEnabled;"));
        assertEquals(patchedCompFrag, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(patchedCompFrag));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        String sildurFrag = """
                #version 330 compatibility
                uniform sampler2DShadow shadowtex0;
                float shadowfilter(sampler2DShadow shadowtexture, vec3 p) {
                    return vec4(texture(shadowtexture, p)).x;
                }
                void main() { float s = shadowfilter(shadowtex0, vec3(0.5)); }
                """;
        String patchedSildurFrag = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(sildurFrag);
        assertEquals(true, patchedSildurFrag.contains("seedgen_applyShadowSample(texture(shadowtexture, p), seedgen_fragSunVis())"));

        // Verify Iris CompositeRenderer deferred/composite shadowmap gating (Photon & Bliss patterns)
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());
        String photonDeferred4 = """
                #version 400 compatibility
                /* Photon header comment */
                uniform sampler3D depthtex0;
                uniform sampler2D depthtex1;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                vec3 shadow_pcf(vec3 p) {
                    float blocker = texelFetch(shadowtex0, ivec2(1, 2), 0).x;
                    float vis = texture(shadowtex1, p);
                    return vec3(blocker * vis);
                }
                void main() { vec3 r = shadow_pcf(vec3(0.5)); }
                """;
        String patchedPhoton = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonDeferred4);
        assertEquals(true, patchedPhoton.contains("seedgen_applyShadowFetch(texelFetch(shadowtex0, ivec2(1, 2), 0), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedPhoton.contains("seedgen_applyShadowSample(texture(shadowtex1, p), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedPhoton.contains("texelFetch(depthtex1, seedgenTexel, 0).x"));
        assertEquals(false, patchedPhoton.contains("texelFetch(depthtex0, seedgenTexel, 0).x"));
        assertEquals(true, patchedPhoton.contains("uniform float u_SeedgenTaaScale;"));
        assertEquals(patchedPhoton, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("deferred4", patchedPhoton));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        String blissComposite1 = """
                #version 330 compatibility
                uniform sampler2D depthtex0;
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadow;
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                float ComputeShadowMap(vec3 pos) {
                    return vec4(texture(shadow, pos)).x * vec4(texture(shadowtex0, pos)).x;
                }
                void main() { float s = ComputeShadowMap(vec3(0.5)); }
                """;
        String patchedBliss = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", blissComposite1);
        assertEquals(true, patchedBliss.contains("seedgen_applyShadowSample(texture(shadow, pos), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedBliss.contains("seedgen_applyShadowSample(texture(shadowtex0, pos), seedgen_sampleCompositeSunVisibility())"));

        // Verify final, composite3, and TAAU passes are never surface-patched, while composite2 without TAAU is patched
        assertEquals(blissComposite1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("final", blissComposite1));
        assertEquals(blissComposite1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite3", blissComposite1));
        String patchedComp2 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite2", blissComposite1);
        assertEquals(true, patchedComp2.contains("seedgen_sampleCompositeSunVisibility()"));
        assertEquals(blissComposite1 + "// TAAU", dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite2", blissComposite1 + "// TAAU"));
        String vlPass = photonDeferred4.replace("ivec2(1, 2)", "shadow_texel");
        String patchedVl = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite", vlPass);
        assertEquals(true, patchedVl.contains("seedgen_sampleVolumetricCaveGate()"));

        // Verify distant ridges (>500m away) still cast valley shadows in Cascade 0 (~1.3km reach)
        int gsFar = 256;
        float[] farHeights = new float[gsFar * gsFar];
        Arrays.fill(farHeights, 64.0f);
        for (int gz = 40; gz < 210; gz++) {
            for (int gx = 190; gx <= 200; gx++) {
                farHeights[gz * gsFar + gx] = 280.0f; // High mountain 560m+ east of gx=50 (4m/cell)
            }
        }
        float distantValleyVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                farHeights, gsFar, 4.0f, 50, 128, 0.96f, 0.25f, 0.0f);
        assertEquals(true, distantValleyVis <= 0.35f,
                "Valley 560m away from blocking peak must still receive shadow: " + distantValleyVis);
    }

    @Test
    void dhBridgeComputeShadersAndContractsArePresent() throws Exception {
        try (var dhTerrainIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var dhModelIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp")) {
            assertNotNull(dhTerrainIn);
            assertNotNull(dhModelIn);
            String dhTerrain = new String(dhTerrainIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhModel = new String(dhModelIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhTerrain.contains("u_DhRenderOrigin"));
            assertEquals(true, dhTerrain.contains("dhNormalIndex"));
            assertEquals(true, dhTerrain.contains("inferDhMaterialId"));
            assertEquals(true, dhTerrain.contains("writeDhVertex"));
            assertEquals(true, dhTerrain.contains("sampleSunVisibility"));
            assertEquals(true, dhTerrain.contains("(sh.r - 0.24) / 0.76"));
            assertEquals(true, dhTerrain.contains("smoothstep(sh.g - 1.5, sh.g + 5.0, worldPos.y)"));
            assertEquals(true, dhTerrain.contains("skip cross-quad foliage"));
            assertEquals(true, dhModel.contains("u_DhRenderOrigin"));
            assertEquals(true, dhModel.contains("dominantAxisNormIdx"));
            assertEquals(true, dhModel.contains("sampleSunVisibility"));
            assertEquals(true, dhModel.contains("dhLightMeta"));
            assertEquals(true, dhModel.contains("(sh.r - 0.24) / 0.76"));
        }

        assertEquals(false, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.isDhModLoaded());
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getRenderDistanceChunks() >= 8);
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getFarPlane() > dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane());
    }

    @Test
    void cutoutAndSolidSodiumPatchesRemapClipmapOcclusionToZero() {
        String sodiumVert = """
                #version 330 core
                uniform vec3 u_RegionOffset;
                in vec3 _vert_position;
                in vec2 _vert_tex_light_coord;
                in vec4 _vert_color;
                void _vert_init() {}
                void main() {
                    _vert_init();
                    gl_Position = vec4(_vert_position + u_RegionOffset, 1.0);
                }
                """;
        String sodiumFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                float evalShadow(vec3 p) {
                    return shadow2D(shadowtex0, p).x * shadow2D(shadowtex1, p).x;
                }
                void main() { gl_FragColor = vec4(evalShadow(vec3(0.5))); }
                """;
        var cutoutPatched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchShaderSourceMap(
                "terrain_cutout", java.util.Map.of("VERTEX", sodiumVert, "FRAGMENT", sodiumFrag));
        String patchedVert = cutoutPatched.get("VERTEX");
        String patchedFrag = cutoutPatched.get("FRAGMENT");
        assertNotNull(patchedVert);
        assertNotNull(patchedFrag);
        assertEquals(true, patchedVert.contains("clamp((sh.r - 0.24) / 0.76, 0.0, 1.0)"));
        assertEquals(true, patchedVert.contains("smoothstep(sh.g - 1.5, sh.g + 3.5, worldPos.y)"));
        assertEquals(true, patchedVert.contains("104.0"));
        assertEquals(true, patchedFrag.contains("seedgen_applyShadowSample(shadow2D(shadowtex0, p), seedgen_fragSunVis())"));
        assertEquals(true, patchedFrag.contains("seedgen_applyShadowSample(shadow2D(shadowtex1, p), seedgen_fragSunVis())"));
    }

    @Test
    void dhBridgeEnvironmentMacrosInternalPlanesAndDepthMaskContractsHold() throws Exception {
        try (var maskIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/dh_depth_mask.frag");
             var mixinsIn = SeedVerificationTest.class.getResourceAsStream("/seedgenlod.mixins.json")) {
            assertNotNull(maskIn);
            assertNotNull(mixinsIn);
            String maskSrc = new String(maskIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String mixinsJson = new String(mixinsIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                + new String(SeedVerificationTest.class.getResourceAsStream("/seedgenlod.iris.mixins.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                + new String(SeedVerificationTest.class.getResourceAsStream("/seedgenlod.dh.mixins.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, maskSrc.contains("u_VanillaDepth"));
            assertEquals(true, maskSrc.contains("u_Mode"));
            assertEquals(true, maskSrc.contains("gl_FragDepth"));
            assertEquals(true, mixinsJson.contains("\"IrisStandardMacrosMixin\""));
            assertEquals(true, mixinsJson.contains("\"IrisDHCompatInternalMixin\""));
        }
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.shouldDefineDistantHorizonsMacro());

        // Sildur-style helper function taking sampler2DShadow parameter & Bliss-style composite1 lookup
        String sildurStyleVert = """
                #version 330 core
                uniform vec3 u_RegionOffset;
                in vec3 _vert_position;
                in vec2 _vert_tex_light_coord;
                in vec4 _vert_color;
                void _vert_init() {}
                void main() { _vert_init(); gl_Position = vec4(_vert_position + u_RegionOffset, 1.0); }
                """;
        String sildurStyleFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                float shadowfilter(sampler2DShadow shadowtexture) {
                    return shadow2D(shadowtexture, vec3(0.5)).x;
                }
                void main() { gl_FragColor = vec4(shadowfilter(shadowtex0)); }
                """;
        var sildurPatched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchShaderSourceMap(
                "terrain", java.util.Map.of("VERTEX", sildurStyleVert, "FRAGMENT", sildurStyleFrag));
        assertNotNull(sildurPatched.get("FRAGMENT"));
        assertEquals(true, sildurPatched.get("FRAGMENT").contains(
                "seedgen_applyShadowSample(shadow2D(shadowtexture, vec3(0.5)), seedgen_fragSunVis())"));

        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String blissComposite1 = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform sampler2DShadow shadow;
                void main() {
                    float a = shadow2D(shadowtex0, vec3(0.5)).x;
                    float b = shadow2D(shadowtex1, vec3(0.5)).x;
                    float c = shadow2D(shadow, vec3(0.5)).x;
                    gl_FragColor = vec4(a * b * c);
                }
                """;
        String patchedComp = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", blissComposite1);
        assertEquals(true, patchedComp.contains("seedgen_sampleCompositeSunVisibility()"));
        assertEquals(true, patchedComp.contains("seedgen_applyShadowSample(shadow2D(shadowtex0, vec3(0.5))"));
        assertEquals(true, patchedComp.contains("seedgen_applyShadowSample(shadow2D(shadow, vec3(0.5))"));
    }

    @Test
    void dhBridgeNearClipAndCullEdgeGuardsPreventVanillaSeamGapAndFovHoles() throws Exception {
        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.updateFrameMatrices(
                new org.joml.Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 128.0f),
                128.0f,
                2048.0f
        );
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane() <= 12.0f,
                "DH near plane must stay compact for low vanilla render distances");
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getClipNearDistance() <= 6.0f,
                "DH near clip distance must not carve a sky gap past 32m vanilla chunks");

        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.updateFrameMatrices(
                new org.joml.Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 128.0f),
                128.0f,
                2048.0f,
                true
        );
        assertEquals(1.0f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane(), 1e-6f,
                "Underground DH near plane must stay at 1.0m to cover unmeshed vanilla ceiling holes");
        assertEquals(0.5f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getClipNearDistance(), 1e-6f,
                "Underground DH clip distance must stay at 0.5m so close cave ceilings never clip to sky");

        try (var cullIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(cullIn, "cull.comp resource must exist");
            String cull = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, cull.contains("max(6.0, 4.0 * scaleXZ)"),
                    "cull.comp must keep generous frustum padding near FOV edges");
            assertEquals(true, cull.contains("minNdc.x < -0.95 || maxNdc.x > 0.95"),
                    "cull.comp must skip Hi-Z occlusion near viewport edges");
        }
    }

    @Test
    void deepCaveTagPropagationAndDarkCaveShaderContractsHold() throws Exception {
        var downsample = dev.seedgenlod.lod.LodWorldPyramid.class.getDeclaredMethod(
                "downsampleBoxArray", int[].class, int.class, int.class, int.class, int.class);
        downsample.setAccessible(true);
        int[] child = new int[LodSection.VOLUME];
        int caveGrey = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x7D7D7D;
        child[LodSection.index(0, 0, 0)] = caveGrey;
        child[LodSection.index(1, 0, 0)] = caveGrey;
        int outColor = (int) downsample.invoke(null, child, 0, 0, 0, 2);
        assertEquals(LodSection.TAG_CAVE_OPAQUE, (outColor >>> 24) & 0xFF,
                "Downsampling cave voxels to coarse LODs must preserve TAG_CAVE_OPAQUE");

        try (var dhIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var irisIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(dhIn);
            assertNotNull(irisIn);
            String dhSrc = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String irisSrc = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhSrc.contains("skyAtten >= 14u") && dhSrc.contains("? 1u"),
                    "DH terrain must emit minimal cave skyLight=1 for deep cave voxels");
            assertEquals(true, dhSrc.contains("skyAtten >= 10u") && dhSrc.contains("vec3(0.88, 0.90, 0.96)"),
                    "DH terrain must apply subtle cave tint while leaving darkness control to low skyLight");
            assertEquals(true, irisSrc.contains("skyAtten >= 14u ? 1u") && irisSrc.contains("skyAtten >= 10u"),
                    "Universal Iris terrain must drop deep cave skyLight to 1 and attenuate cave brightness");
        }

        String seedTerrainSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/worldgen/terrain/SeedTerrainGenerator.java"));
        assertEquals(true, seedTerrainSrc.contains("generateCarvedChunk(ChunkPos pos)")
                        && seedTerrainSrc.contains("chunkGenerator.applyCarvers("),
                "Custom ChunkGenerators must run applyCarvers so underground caves carve instead of leaving 16x16 solid pillars");

        String seedManagerSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java"));
        assertEquals(true, seedManagerSrc.contains("generator.generateCarvedChunkWithOverhangs(chunkPos)"),
                "Underground cave upgrade must use decorated carved chunk path with overhangs");
    }

    @Test
    void lod1To3CoarseCavesSectionCeilingBorderAndPartialAttenuationWorkTogether() throws Exception {
        // 1) LodWorldPyramid.isUndergroundCaveVoxel must tag y == 0 section ceilings & high mountain cave borders
        var isCaveVoxel = dev.seedgenlod.lod.LodWorldPyramid.class.getDeclaredMethod(
                "isUndergroundCaveVoxel",
                int.class, int.class, int.class, int.class, int.class, int.class,
                boolean.class, boolean[].class, int[].class, int[].class, boolean[].class);
        isCaveVoxel.setAccessible(true);

        boolean[] opaqueMask = new boolean[LodSection.VOLUME];
        int[] caveSolidCover = new int[256];
        int[] caveSurfaceRoofY = new int[256];
        boolean[] passedCaveRoof = new boolean[256];
        int colCenter = (8 << 4) | 8;
        int idxY0 = LodSection.index(8, 0, 8);
        caveSolidCover[colCenter] = 8;
        caveSurfaceRoofY[colCenter] = 100;
        boolean ceilingAtY0 = (boolean) isCaveVoxel.invoke(
                null, 8, 0, 8, 16, idxY0, colCenter, true,
                opaqueMask, caveSolidCover, caveSurfaceRoofY, passedCaveRoof);
        assertEquals(true, ceilingAtY0, "Section boundary y == 0 ceiling above void must receive TAG_CAVE_OPAQUE");

        int colBorder = (8 << 4) | 0;
        int idxBorder = LodSection.index(0, 4, 8);
        caveSolidCover[colBorder] = 12;
        caveSurfaceRoofY[colBorder] = 100;
        boolean mountainBorder = (boolean) isCaveVoxel.invoke(
                null, 0, 4, 8, 84, idxBorder, colBorder, false,
                opaqueMask, caveSolidCover, caveSurfaceRoofY, passedCaveRoof);
        assertEquals(true, mountainBorder, "Mountain cave border wall (>= y52) under thick rock must receive TAG_CAVE_OPAQUE");

        // 2) LodGreedyMesher must attenuate TAG_PARTIAL sub-boxes (dripstone/stalactite) touching cave walls
        LodSection partialCaveSec = new LodSection(0, 0, 0, 0);
        partialCaveSec.set(4, 9, 4, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00666666, 10L);
        partialCaveSec.set(4, 8, 4, (LodSection.TAG_PARTIAL << 24) | 0x00887766, 20L,
                BlockVisualResolver.packSubBox(4, 4, 4, 12, 16, 12));
        LodGreedyMesher.SectionMeshData partialMesh = LodGreedyMesher.mesh(partialCaveSec, null);
        assertFalse(partialMesh.quadCount() == 0);
        int[] pQuads = partialMesh.packedQuads();
        boolean checkedPartialAtten = false;
        for (int q = 0; q < partialMesh.quadCount(); q++) {
            int w0 = pQuads[q * 4];
            if ((w0 & 0xF) == 4 && ((w0 >>> 4) & 0xF) == 8 && ((w0 >>> 8) & 0xF) == 4) {
                int skyAtten = (w0 >>> 28) & 0xF;
                assertEquals(14, skyAtten, "Partial cave sub-box adjacent to TAG_CAVE_OPAQUE must get dark skyAtten=14");
                checkedPartialAtten = true;
            }
        }
        assertEquals(true, checkedPartialAtten, "Must emit partial cave sub-box quads");

        // 3) AutonomousWorldGenEngine.generateCoarseColumn generates 3D LOD1-LOD3 caves with TAG_CAVE_OPAQUE
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:plains"},
                new int[]{0xFF91BD59},
                new int[]{0xFF77AB2F},
                new int[]{0xFF3F76E4},
                new float[]{0.8f},
                new boolean[]{true}
        );
        NoiseGraphCompiler.DensitySampler surfaceOnly = (wx, wy, wz) -> wy <= 80 ? 1.0 : -1.0;
        NoiseGraphCompiler.DensitySampler cavernDensity = (wx, wy, wz) -> {
            if (wy > 80) return -1.0;
            if (wy >= -20 && wy <= 20 && wx >= 16 && wx <= 112 && wz >= 16 && wz <= 112) {
                return -1.0; // Giant subterranean cavern below y=80 surface
            }
            return 1.0;
        };
        NoiseGraphCompiler.CompiledTerrainEvaluator terrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                surfaceOnly, cavernDensity, null, null, biomes, -64, 319, 63, 1, 8
        );
        assertEquals(true, terrain.supportsCoarseCaves());
        AutonomousWorldGenEngine engine = AutonomousWorldGenEngine.createHeadlessForTests(
                12345L, terrain, biomes,
                new AutonomousWorldGenEngine.VoxelVisualMapper() {
                    @Override public int resolveColor(int paletteId, int biomeId, int wx, int wz) { return 0xFF7D7D7D; }
                    @Override public long resolveAtlasUv(int paletteId) { return 1L; }
                }
        );
        for (int lodLevel = 1; lodLevel <= 3; lodLevel++) {
            AutonomousWorldGenEngine.GeneratedLodColumn col = engine.generateCoarseColumn(lodLevel, 0, 0);
            int caveWallVoxels = 0;
            for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
                for (int color : secData.colors()) {
                    if (((color >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                        caveWallVoxels++;
                    }
                }
            }
            assertEquals(true, caveWallVoxels > 20,
                    "LOD" + lodLevel + " must emit coarse cave walls/ceilings with TAG_CAVE_OPAQUE (found " + caveWallVoxels + ")");
        }

        // 4) SOLID_INTERIOR_SENTINEL mixed with air near a TAG_CAVE_OPAQUE ceiling must stay TAG_CAVE_OPAQUE
        var downsample = dev.seedgenlod.lod.LodWorldPyramid.class.getDeclaredMethod(
                "downsampleBoxArray", int[].class, int.class, int.class, int.class, int.class);
        downsample.setAccessible(true);
        int[] caveSentinelChild = new int[LodSection.VOLUME];
        caveSentinelChild[LodSection.index(2, 5, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        caveSentinelChild[LodSection.index(3, 5, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        caveSentinelChild[LodSection.index(1, 5, 2)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x555555;
        int downsampledCave = (int) downsample.invoke(null, caveSentinelChild, 2, 4, 2, 2);
        assertEquals(LodSection.TAG_CAVE_OPAQUE, (downsampledCave >>> 24) & 0xFF,
                "Downsampling interior sentinel next to cave ceiling must emit TAG_CAVE_OPAQUE instead of sunlit TAG_OPAQUE");

        // 5) NoiseGraphCompiler must bind package-private AlpinaBiomeSource.world() and WorldTerrain.caves()
        String compilerSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java"));
        assertEquals(true, compilerSrc.contains("getDeclaredMethod(\"world\")")
                && compilerSrc.contains("world.getClass().getDeclaredMethod(\"caves\")"),
                "KarstCavesSampler must access package-private world() and world.caves() directly");

        // 6) Vanilla lod.vert must clamp deep cave attenuation (skyAtten >= 14) to skyLight 0 (0.5/16)
        try (var lodVertIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert")) {
            assertNotNull(lodVertIn);
            String lodVert = new String(lodVertIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, lodVert.contains("skyAtten >= 14u") && lodVert.contains("0.5 / 16.0"),
                    "Vanilla lod.vert must map skyAtten >= 14u to skyLight 0");
        }

        // 7) Cave TAG_CROSS, TAG_THIN, and BakedQuad models must receive dark skyAtten=14 while outdoor flora stays sunlit
        LodSection mixedFloraCave = new LodSection(0, 0, 1, 0);
        mixedFloraCave.set(4, 3, 4, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00445533, 10L); // cave moss floor
        mixedFloraCave.set(4, 4, 4, (LodSection.TAG_THIN << 24) | 0x0055AA33, 11L);        // moss carpet
        mixedFloraCave.set(4, 5, 4, (LodSection.TAG_CROSS << 24) | 0x0055AA33, 12L);       // short grass above moss carpet
        mixedFloraCave.set(4, 12, 4, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00666666, 13L);// cave ceiling
        mixedFloraCave.set(4, 11, 4, (LodSection.TAG_CROSS << 24) | 0x0077AA44, 14L);      // glow vine top
        mixedFloraCave.set(4, 9, 4, (LodSection.TAG_CROSS << 24) | 0x0077AA44, 15L);       // glow vine tip lower down
        // Outdoor grass above sunlit surface stone (with a cave deeper in same section) must stay skyAtten=0
        mixedFloraCave.set(10, 6, 10, (LodSection.TAG_OPAQUE << 24) | 0x0044AA33, 16L);
        mixedFloraCave.set(10, 7, 10, (LodSection.TAG_CROSS << 24) | 0x0044AA33, 17L);
        mixedFloraCave.set(10, 2, 10, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 18L);

        // Also test BakedQuad custom model (e.g. azalea/dripleaf) on cave moss floor
        float[] quadCoords = {
                0, 0, 0, 0, 0,
                1, 0, 0, 1, 0,
                1, 1, 0, 1, 1,
                0, 1, 0, 0, 1
        };
        BakedQuadTemplate simpleModel = new BakedQuadTemplate(
                quadCoords, new byte[]{-1}, new byte[]{(byte) 255}, new byte[]{1}, false);
        mixedFloraCave.set(6, 3, 6, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00445533, 10L);
        mixedFloraCave.set(6, 4, 6, (LodSection.TAG_PARTIAL << 24) | 0x0055AA33, 19L,
                BlockVisualResolver.packSubBox(0, 0, 0, 16, 16, 16), 99);
        LodGreedyMesher.SectionMeshData floraMesh = LodGreedyMesher.mesh(
                mixedFloraCave, null, id -> id == 99 ? simpleModel : null);
        int[] fq = floraMesh.packedQuads();
        boolean sawDarkCarpet = false, sawDarkFloorGrass = false, sawDarkHangingVine = false, sawLitOutdoorGrass = false;
        for (int q = 0; q < floraMesh.quadCount(); q++) {
            int w0 = fq[q * 4];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int atten = (w0 >>> 28) & 0xF;
            if (qx == 4 && qz == 4 && qy == 4 && atten == 14) sawDarkCarpet = true;
            if (qx == 4 && qz == 4 && qy == 5 && atten == 14) sawDarkFloorGrass = true;
            if (qx == 4 && qz == 4 && qy == 9 && atten == 14) sawDarkHangingVine = true;
            if (qx == 10 && qz == 10 && qy == 7) {
                assertEquals(0, atten, "Outdoor grass sitting on sunlit TAG_OPAQUE must keep skyAtten=0");
                sawLitOutdoorGrass = true;
            }
        }
        assertEquals(true, sawDarkCarpet && sawDarkFloorGrass && sawDarkHangingVine && sawLitOutdoorGrass,
                "All cave carpets/grass/vines must darken (skyAtten=14) while outdoor plants stay sunlit");
        assertEquals(1, floraMesh.modelQuadCount());
        int modelFlags = floraMesh.packedModelQuads()[22];
        assertEquals(14, (modelFlags >>> 8) & 0xF,
                "BakedQuad model in cave must encode skyAtten=14 in flags bits 8..11");

        try (var mvIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.vert");
             var mfIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.frag");
             var dmIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp");
             var imIn = SeedVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_model.comp")) {
            assertNotNull(mvIn); assertNotNull(mfIn); assertNotNull(dmIn); assertNotNull(imIn);
            String mv = new String(mvIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String mf = new String(mfIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dm = new String(dmIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String im = new String(imIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, mv.contains("(mq.meta.z >> 8u)") && mf.contains("v_SkyLightCoord"));
            assertEquals(true, dm.contains("(mq.meta.z >> 8u)") && im.contains("(mq.meta.z >> 8u)"));
        }

        // 8) Underground LOD0 must run cave decoration steps & LOD1-3 must bind KarstFormations
        String terrainSrc2 = Files.readString(Path.of("src/main/java/dev/seedgenlod/worldgen/terrain/SeedTerrainGenerator.java"));
        assertEquals(true, terrainSrc2.contains("generateCarvedChunkWithOverhangs")
                && terrainSrc2.contains("UNDERGROUND_DECORATION")
                && compilerSrc.contains("getDeclaredMethod(\"formations\")"),
                "Underground LOD0 must run underground decoration features and LOD1-3 must sample KarstFormations");

        // 9) Exposed SOLID_INTERIOR_SENTINEL under cave overburden & distant hanging TAG_CROSS must stay dark
        LodSection sentinelRoofSec = new LodSection(0, 0, 2, 0);
        sentinelRoofSec.set(8, 8, 8, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
        sentinelRoofSec.set(8, 9, 8, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
        sentinelRoofSec.set(3, 4, 3, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);
        sentinelRoofSec.set(14, 10, 14, (LodSection.TAG_CROSS << 24) | 0x0077AA44, 14L); // hanging cave_vines > 2 blocks away
        LodGreedyMesher.SectionMeshData sentinelMesh = LodGreedyMesher.mesh(sentinelRoofSec, null, null);
        int[] sq = sentinelMesh.packedQuads();
        boolean sawDarkSentinelRoof = false;
        boolean sawDarkFarVine = false;
        for (int q = 0; q < sentinelMesh.quadCount(); q++) {
            int w0 = sq[q * 4];
            int color = sq[q * 4 + 1];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int atten = (w0 >>> 28) & 0xF;
            if (qx == 8 && qz == 8 && qy == 8) {
                assertEquals(14, atten, "Exposed interior sentinel beneath overburden in cave section must get skyAtten=14");
                assertEquals(LodSection.TAG_CAVE_OPAQUE, (color >>> 24) & 0xFF,
                        "Exposed interior sentinel in cave must materialize with TAG_CAVE_OPAQUE");
                sawDarkSentinelRoof = true;
            }
            if (qx == 14 && qz == 14 && qy == 10) {
                assertEquals(14, atten, "Hanging TAG_CROSS vine far from walls in cave section must get skyAtten=14");
                sawDarkFarVine = true;
            }
        }
        assertEquals(true, sawDarkSentinelRoof && sawDarkFarVine,
                "Exposed sentinel ceiling and far hanging vine in cave section must darken cleanly");

        // 10) Pure interior sentinel box inside cave section (outside 2-voxel halo) must still downsample to TAG_CAVE_OPAQUE
        int[] deepCaveSentinelChild = new int[LodSection.VOLUME];
        deepCaveSentinelChild[LodSection.index(2, 4, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        deepCaveSentinelChild[LodSection.index(3, 4, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        deepCaveSentinelChild[LodSection.index(14, 14, 14)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x555555;
        int deepDownsampled = (int) downsample.invoke(null, deepCaveSentinelChild, 2, 4, 2, 2);
        assertEquals(LodSection.TAG_CAVE_OPAQUE, (deepDownsampled >>> 24) & 0xFF,
                "Interior sentinel box inside cave section must keep TAG_CAVE_OPAQUE");

        // 11) Mid-cavern TAG_PARTIAL dripstone tips covered by ceiling in sy+1 must darken via caveCoveredMask
        try (LodWorldPyramid coverPyramid = new LodWorldPyramid()) {
            LodSection roofAbove = coverPyramid.getOrCreateSection(0, 5, 3, 5);
            roofAbove.set(7, 4, 7, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00886655, 10L);
            LodSection tipBelow = coverPyramid.getOrCreateSection(0, 5, 2, 5);
            tipBelow.set(7, 14, 7, (LodSection.TAG_PARTIAL << 24) | 0x00AA8877, 11L,
                    BlockVisualResolver.packSubBox(4, 0, 4, 12, 16, 12), 0);
            long[] coverMask = coverPyramid.computeCaveCoveredColumnMask(0, 5, 2, 5);
            assertNotNull(coverMask, "Column under ceiling TAG_CAVE_OPAQUE in sy+1 must yield caveCoveredMask");
            LodGreedyMesher.SectionMeshData coveredTipMesh = LodGreedyMesher.mesh(tipBelow, null, null, coverMask);
            assertEquals(true, coveredTipMesh.quadCount() > 0);
            for (int q = 0; q < coveredTipMesh.quadCount(); q++) {
                int atten = (coveredTipMesh.packedQuads()[q * 4] >>> 28) & 0xF;
                assertEquals(14, atten, "Dripstone tip beneath overhead cave ceiling must receive skyAtten=14");
            }
        }

        // 12) TAG_CAVE_OPAQUE floors/ceilings keep boundary overlap skirts against neighbors to seal LOD ring seams
        LodSection caveSkirtA = new LodSection(0, 0, 1, 0);
        LodSection caveSkirtB = new LodSection(0, 1, 1, 0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                caveSkirtA.set(x, 4, z, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);
                caveSkirtB.set(x, 4, z, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);
            }
        }
        LodSection[] skirtNeighbors = new LodSection[6];
        skirtNeighbors[LodGreedyMesher.FACE_POS_X] = caveSkirtB;
        LodGreedyMesher.SectionMeshData skirtMesh = LodGreedyMesher.mesh(caveSkirtA, skirtNeighbors);
        boolean keptCaveFloorSkirt = false;
        for (int q = 0; q < skirtMesh.quadCount(); q++) {
            int w0 = skirtMesh.packedQuads()[q * 4];
            int qx = w0 & 0xF;
            int qy = (w0 >>> 4) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            if (qx == 15 && qy == 4 && face == LodGreedyMesher.FACE_POS_X) {
                keptCaveFloorSkirt = true;
            }
        }
        assertEquals(true, keptCaveFloorSkirt,
                "Cave floor border with air above must keep vertical overlap skirt to avoid LOD transition cracks");
    }

    @Test
    void blockLightPropagatesToNeighboringCaveLodFaces() {
        try (LodSection sec = new LodSection(0, 0, 0, 0)) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sec.set(x, 2, z, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00606060, 10L);
                }
            }
            sec.set(8, 3, 8, (LodSection.TAG_EMISSIVE_OPAQUE << 24) | 0x00FFCC66, 20L);
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec);
            boolean sawSource = false;
            boolean sawLitNeighbor = false;
            boolean sawDarkFar = false;
            for (int q = 0; q < mesh.quadCount(); q++) {
                int w0 = mesh.packedQuads()[q * 4];
                int qx = w0 & 0xF;
                int qy = (w0 >>> 4) & 0xF;
                int qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                int tag = (mesh.packedQuads()[q * 4 + 1] >>> 24) & 0xFF;
                if (tag == LodSection.TAG_EMISSIVE_OPAQUE) {
                    sawSource = true;
                }
                if (qy == 2 && face == LodGreedyMesher.FACE_POS_Y && tag >= 0xE1 && tag <= 0xEF) {
                    sawLitNeighbor = true;
                }
                if (qy == 2 && face == LodGreedyMesher.FACE_POS_Y && qx == 0 && qz == 0 && tag == LodSection.TAG_CAVE_OPAQUE) {
                    sawDarkFar = true;
                }
            }
            assertEquals(true, sawSource, "Emissive source quad must retain TAG_EMISSIVE_OPAQUE");
            assertEquals(true, sawLitNeighbor, "Floor blocks near emissive source must receive 0xE1..0xEF blockLight tag");
            assertEquals(true, sawDarkFar, "Distant floor corner beyond attenuation must stay unlit TAG_CAVE_OPAQUE");
        }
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
    void decorationFilterAndCoarseTreeCoveragePreserveFeatures() {
        int[] surfaceYs = new int[256];
        Arrays.fill(surfaceYs, 80);
        assertFalse(dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterFeatureWrite(
                        4, 81, 4, 0, 0, 0, 0, false, true, false, false, surfaceYs),
                "Non-occluding flowers/grass/vines/glow_lichen must not be filtered out of decoration writes");
        assertFalse(dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterFeatureWrite(
                        4, 76, 4, 0, 0, 0, 0, true, true, false, false, surfaceYs),
                "Slope boulders/roots down to sy-5 must remain writable");
        assertEquals(true, dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterFeatureWrite(
                        4, 40, 4, 0, 0, 0, 0, true, true, false, false, surfaceYs),
                "Buried stone writes deep below sy-5 on solid rock should still be skipped");
        assertFalse(dev.seedgenlod.worldgen.context.RegionWorldGenLevel.shouldFilterFeatureWrite(
                        4, 40, 4, 0, 0, 0, 0, true, true, false, true, surfaceYs),
                "Cave features writing into air spaces below sy-5 must remain writable");

        assertEquals(true, AutonomousWorldGenEngine.resolveCoarseTargetCoverage("minecraft:windswept_forest", 0.02f) > 0.0f,
                "Windswept forest should retain coarse tree coverage even when sandbox bake has low vanilla frequency");
        assertEquals(true, AutonomousWorldGenEngine.resolveCoarseTargetCoverage("minecraft:meadow", 0.0f) > 0.0f,
                "Meadow biome should support sparse coarse trees");
        assertEquals(0.0f, AutonomousWorldGenEngine.resolveCoarseTargetCoverage("minecraft:desert", 0.0f),
                "Desert biome must stay barren on coarse LODs");
    }

    @Test
    void nonFullAndModelBlocksPropagateBlockLight() {
        try (LodSection sec = new LodSection(0, 0, 0, 0)) {
            sec.set(8, 3, 8, (LodSection.TAG_EMISSIVE_OPAQUE << 24) | 0x00FFCC66, 20L);
            // Cross plant right next to emissive (e.g. non-berry cave_vines / grass)
            sec.set(8, 2, 8, (LodSection.TAG_CROSS << 24) | 0x00448833, 30L);
            // Thin carpet (TAG_THIN) next to emissive
            sec.set(9, 3, 8, (LodSection.TAG_THIN << 24) | 0x00557733, 40L);
            // Slab (TAG_SLAB) next to emissive
            sec.set(7, 3, 8, (LodSection.TAG_SLAB << 24) | 0x00886644, 50L);
            // Partial subBox fallback AND BakedQuad model (e.g. azalea) near emissive
            sec.set(8, 3, 9, (LodSection.TAG_PARTIAL << 24) | 0x00668844, 60L, 0, 0);
            sec.set(8, 3, 7, (LodSection.TAG_PARTIAL << 24) | 0x00668844, 70L, 0, 123);

            BakedQuadTemplate modelTmpl = new BakedQuadTemplate(
                    new float[]{
                            0f, 0.5f, 0f, 0f, 0f,
                            0f, 0.5f, 1f, 0f, 1f,
                            1f, 0.5f, 1f, 1f, 1f,
                            1f, 0.5f, 0f, 1f, 0f
                    },
                    new byte[]{-1},
                    new byte[]{(byte) 255},
                    new byte[]{0},
                    true
            );
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(
                    sec, null, bid -> (bid == 123) ? modelTmpl : null, null);

            boolean litCross = false;
            boolean litThin = false;
            boolean litSlab = false;
            boolean litPartialSubBox = false;
            boolean litModelQuad = false;

            for (int q = 0; q < mesh.quadCount(); q++) {
                int w0 = mesh.packedQuads()[q * 4];
                int face = (w0 >>> 20) & 0x7;
                int shape = (w0 >>> 26) & 0x3;
                int tag = (mesh.packedQuads()[q * 4 + 1] >>> 24) & 0xFF;
                int bl = (tag >= 0xE1 && tag <= 0xEF) ? (tag & 0xF) : 0;
                if (face >= 6 && bl >= 13) litCross = true;
                if (face < 6 && shape == 1 && bl >= 13) litThin = true;
                if (face < 6 && shape == 2 && bl >= 13) litSlab = true;
                if (face < 6 && shape == 3 && bl >= 13) litPartialSubBox = true;
            }
            for (int mq = 0; mq < mesh.modelQuadCount(); mq++) {
                int flags = mesh.packedModelQuads()[mq * BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD + 22];
                if ((flags & 0xF) >= 13 && (flags & 0x1000) == 0) {
                    litModelQuad = true;
                }
            }
            assertEquals(true, litCross, "Cross plants near emissive source must receive blockLight 0xE1..0xEF");
            assertEquals(true, litThin, "Thin layers (snow/carpets) near emissive source must receive blockLight");
            assertEquals(true, litSlab, "Slabs near emissive source must receive blockLight");
            assertEquals(true, litPartialSubBox, "Partial sub-box blocks near emissive source must receive blockLight");
            assertEquals(true, litModelQuad, "BakedQuad model blocks (e.g. azalea) near emissive source must encode blockLight in flags bits 0..3");
        }
    }

    @Test
    void lod7CubicOceansPreserveWaterVoxelBelowSeaLevel() {
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:ocean"},
                new int[]{0xFF91BD59},
                new int[]{0xFF77AB2F},
                new int[]{0xFF3F76E4},
                new float[]{0.8f},
                new boolean[]{false}
        );
        NoiseGraphCompiler.DensitySampler seabedY40 = (wx, wy, wz) -> wy <= 40 ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator oceanTerrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                seabedY40, seabedY40, null, null, biomes, -64, 319, 63, 1, 8
        );
        AutonomousWorldGenEngine.VoxelVisualMapper mapper = new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override
            public int resolveColor(int paletteId, int biomeId, int wx, int wz) {
                if (paletteId == 8 || paletteId == 11) {
                    return (LodSection.TAG_WATER << 24) | 0x003F76E4;
                }
                return (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
            }
            @Override public long resolveAtlasUv(int paletteId) { return 1L; }
        };
        AutonomousWorldGenEngine oceanEngine = AutonomousWorldGenEngine.createHeadlessForTests(
                42L, oceanTerrain, biomes, mapper
        );
        AutonomousWorldGenEngine.GeneratedLodColumn col = oceanEngine.generateCoarseColumn(7, 0, 0);
        int waterAtSeaVoxel = 0;
        int seabedBelow = 0;
        for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
            if (secData.sy() == 0) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int c = secData.colors()[LodSection.index(lx, 0, lz)];
                        if (((c >>> 24) & 0xFF) == LodSection.TAG_WATER) {
                            waterAtSeaVoxel++;
                        }
                    }
                }
            } else if (secData.sy() == -1) {
                int c = secData.colors()[LodSection.index(0, 15, 0)];
                if (((c >>> 24) & 0xFF) == LodSection.TAG_OPAQUE) {
                    seabedBelow++;
                }
            }
        }
        assertEquals(256, waterAtSeaVoxel,
                "All 16x16 columns of submerged LOD7 ocean (y=40 < seaLevel=63) must emit TAG_WATER at sy=0, ly=0");
        assertEquals(1, seabedBelow,
                "Submerged LOD7 seabed must sit in the voxel below sea level (sy=-1, ly=15)");

        NoiseGraphCompiler.DensitySampler islandY64 = (wx, wy, wz) -> wy <= 64 ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator islandTerrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                islandY64, islandY64, null, null, biomes, -64, 319, 63, 1, 8
        );
        AutonomousWorldGenEngine islandEngine = AutonomousWorldGenEngine.createHeadlessForTests(
                42L, islandTerrain, biomes, mapper
        );
        AutonomousWorldGenEngine.GeneratedLodColumn islandCol = islandEngine.generateCoarseColumn(7, 0, 0);
        int landAtSeaVoxel = 0;
        for (AutonomousWorldGenEngine.GeneratedSectionData secData : islandCol.sections()) {
            if (secData.sy() == 0) {
                int c = secData.colors()[LodSection.index(0, 0, 0)];
                if (((c >>> 24) & 0xFF) == LodSection.TAG_OPAQUE) {
                    landAtSeaVoxel++;
                }
            }
        }
        assertEquals(1, landAtSeaVoxel, "Dry land (y=64 >= seaLevel=63) at LOD7 must remain solid TAG_OPAQUE");
    }

    @Test
    void structureCoarseFilterAndDeepFillFloorAreConsistent() throws Exception {
        assertEquals(42, LodRegionStorage.FORMAT_VERSION);
        var skipMethod = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.class
                .getDeclaredMethod("shouldSkipCoarsePoolPiece", String.class);
        skipMethod.setAccessible(true);
        assertEquals(true, skipMethod.invoke(null, "single[ctov:village/plains/streets/straight_01]"));
        assertEquals(true, skipMethod.invoke(null, "single[minecraft:village/plains/houses/plains_lamp_1]"));
        assertEquals(true, skipMethod.invoke(null, "single[ctov:village/plains/farms/small_farm_1]"));
        assertEquals(false, skipMethod.invoke(null, "single[ctov:village/plains/houses/farmhouse_1]"));
        assertEquals(false, skipMethod.invoke(null, "single[minecraft:village/plains/houses/plains_small_house_1]"));
    }
}

