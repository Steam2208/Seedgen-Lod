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


final class WorldgenVerificationTest {

    @Test
    void blockShapeKindsAndAirIdContractHold() {
        assertEquals(0, BlockPalette.AIR_ID);
        assertEquals(BlockShapeKind.AIR, BlockShapeKind.fromCode(0));
        assertEquals(BlockShapeKind.FULL_CUBE, BlockShapeKind.fromCode(1));
        assertEquals(BlockShapeKind.CROSS_MODEL, BlockShapeKind.fromCode(2));
        assertEquals(BlockShapeKind.PARTIAL_BOX, BlockShapeKind.fromCode(3));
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
        try (var lodVertIn = WorldgenVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert")) {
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

        try (var mvIn = WorldgenVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.vert");
             var mfIn = WorldgenVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.frag");
             var dmIn = WorldgenVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp");
             var imIn = WorldgenVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_model.comp")) {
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
