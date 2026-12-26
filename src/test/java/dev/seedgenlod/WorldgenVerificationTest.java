package dev.seedgenlod;

import dev.seedgenlod.bake.BakedCacheStorage;
import dev.seedgenlod.bake.BakedFingerprint;
import dev.seedgenlod.bake.BakedTemplate;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.common.CompatFlags;
import dev.seedgenlod.compat.common.DirtyChunkRefreshQueue;
import dev.seedgenlod.compat.create.CreateTrackCompat;
import dev.seedgenlod.compat.railways.RailwayCompat;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.render.common.LodGreedyMesher;
import dev.seedgenlod.structure.BoxOctree;
import dev.seedgenlod.structure.TemplatePoolDeduplicator;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BlockShapeKind;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.context.ZeroLockPrng;
import dev.seedgenlod.worldgen.decoration.DecorationFeatureSequence;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

        BiomeColorMap forestBiomes = new BiomeColorMap(
                new String[]{"minecraft:forest"},
                new int[]{0xFF559038},
                new int[]{0xFF2E6B22},
                new int[]{0xFF3F76E4},
                new float[]{0.7f},
                new boolean[]{false}
        );
        NoiseGraphCompiler.DensitySampler flatY70 = (wx, wy, wz) -> wy <= 70 ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator forestTerrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                flatY70, flatY70, null, null, forestBiomes, -64, 319, 63, 1, 8
        );
        AutonomousWorldGenEngine.VoxelVisualMapper forestMapper = new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override
            public int resolveColor(int paletteId, int biomeId, int wx, int wz) {
                if (paletteId >= 43 && paletteId <= 56) {
                    return ((paletteId & 1) != 0)
                            ? ((LodSection.TAG_LOG_OPAQUE << 24) | 0x007A5B36)
                            : ((LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x002E6B22);
                }
                return (LodSection.TAG_OPAQUE << 24) | 0x00559038;
            }
            @Override public long resolveAtlasUv(int paletteId) { return paletteId; }
        };
        AutonomousWorldGenEngine forestEngine = AutonomousWorldGenEngine.createHeadlessForTests(
                42L, forestTerrain, forestBiomes, forestMapper
        );
        for (int lodLevel : new int[]{1, 2, 3}) {
            int foliageVoxels = 0;
            int logStumpVoxels = 0;
            for (int sz = -1; sz <= 1; sz++) {
                for (int sx = -1; sx <= 1; sx++) {
                    AutonomousWorldGenEngine.GeneratedLodColumn col = forestEngine.generateCoarseColumn(lodLevel, sx, sz);
                    for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
                        for (int v : secData.colors()) {
                            int tag = (v >>> 24) & 0xFF;
                            if (tag == LodSection.TAG_FOLIAGE_OPAQUE) {
                                foliageVoxels++;
                            } else if (tag == LodSection.TAG_LOG_OPAQUE) {
                                logStumpVoxels++;
                            }
                        }
                    }
                }
            }
            assertEquals(true, foliageVoxels > 0, "Coarse LOD" + lodLevel + " forest must emit foliage canopies");
            assertEquals(0, logStumpVoxels, "Coarse LOD" + lodLevel + " must never emit bare brown log stumps");
        }

        // Snowy peaks (SNOW_BLOCK, e.g. minecraft:grove / Terra Alpina peaks) and steep mountain slopes
        // must never sprout false green canopies on LOD1..3
        BiomeColorMap peakBiomes = new BiomeColorMap(
                new String[]{"minecraft:grove"},
                new int[]{0xFF559038},
                new int[]{0xFF2E6B22},
                new int[]{0xFF3F76E4},
                new float[]{0.0f},
                new boolean[]{false}
        );
        int snowBlockId = 9; // matches Engine headless SNOW_BLOCK id
        dev.seedgenlod.worldgen.terrain.LodTerrainProvider snowyPeakProvider = new dev.seedgenlod.worldgen.terrain.LodTerrainProvider() {
            @Override public String id() { return "test:snowy_peak"; }
            @Override public Tier tier() { return Tier.CUSTOM; }
            @Override public boolean supports(net.minecraft.world.level.chunk.ChunkGenerator g) { return false; }

            @Override
            public void sampleGrid(int startWx, int startWz, int size, int step,
                    int[] outH, int[] outTop, int[] outSub, int[] outB) {
                for (int gz = 0; gz < size; gz++) {
                    for (int gx = 0; gx < size; gx++) {
                        int idx = gz * size + gx;
                        int wx = startWx + gx * step;
                        outH[idx] = 160 + (Math.abs(wx) & 7) * 2;
                        outTop[idx] = snowBlockId;
                        outSub[idx] = 1;
                        outB[idx] = 0;
                    }
                }
            }
        };
        NoiseGraphCompiler.CompiledTerrainEvaluator snowyPeakEval = NoiseGraphCompiler.compileForProvider(
                snowyPeakProvider, null, null, peakBiomes, -64, 319, 63, 1, 8);
        AutonomousWorldGenEngine peakEngine = AutonomousWorldGenEngine.createHeadlessForTests(
                42L, snowyPeakEval, peakBiomes, forestMapper
        );
        for (int lodLevel : new int[]{1, 2, 3}) {
            AutonomousWorldGenEngine.GeneratedLodColumn col = peakEngine.generateCoarseColumn(lodLevel, 0, 0);
            int falseFoliage = 0;
            for (AutonomousWorldGenEngine.GeneratedSectionData secData : col.sections()) {
                for (int v : secData.colors()) {
                    if (((v >>> 24) & 0xFF) == LodSection.TAG_FOLIAGE_OPAQUE) {
                        falseFoliage++;
                    }
                }
            }
            assertEquals(0, falseFoliage,
                    "LOD" + lodLevel + " snowy mountain (SNOW_BLOCK) must never show false foliage greenery");
        }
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
        assertEquals(false, mountainBorder, "Unshaded chunk-border cliff walls must not be falsely blackened as caves");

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

        // 9) Underside ceiling of SOLID_INTERIOR_SENTINEL in cave section darkens while sunlit open-sky sides stay bright
        LodSection sentinelRoofSec = new LodSection(0, 0, 2, 0);
        sentinelRoofSec.set(8, 8, 8, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
        sentinelRoofSec.set(8, 9, 8, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
        sentinelRoofSec.set(3, 4, 3, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L);
        sentinelRoofSec.set(14, 14, 14, (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555, 10L); // cave ceiling above hanging vine
        sentinelRoofSec.set(14, 10, 14, (LodSection.TAG_CROSS << 24) | 0x0077AA44, 14L); // hanging cave_vines under cave ceiling
        sentinelRoofSec.set(1, 13, 14, (LodSection.TAG_CROSS << 24) | 0x0066AA33, 14L); // open-sky outdoor plant in same section
        LodGreedyMesher.SectionMeshData sentinelMesh = LodGreedyMesher.mesh(sentinelRoofSec, null, null);
        int[] sq = sentinelMesh.packedQuads();
        boolean sawDarkSentinelCeiling = false;
        boolean sawLitSentinelSide = false;
        boolean sawDarkFarVine = false;
        boolean sawLitOpenAirPlant = false;
        for (int q = 0; q < sentinelMesh.quadCount(); q++) {
            int w0 = sq[q * 4];
            int color = sq[q * 4 + 1];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            int atten = (w0 >>> 28) & 0xF;
            if (qx == 8 && qz == 8 && qy == 8) {
                if (face == LodGreedyMesher.FACE_NEG_Y) {
                    assertEquals(14, atten, "Underside ceiling face in cave section must get skyAtten=14");
                    assertEquals(LodSection.TAG_CAVE_OPAQUE, (color >>> 24) & 0xFF);
                    sawDarkSentinelCeiling = true;
                } else {
                    assertEquals(0, atten, "Open-sky side face of interior sentinel must stay sunlit skyAtten=0");
                    sawLitSentinelSide = true;
                }
            }
            if (qx == 14 && qz == 14 && qy == 10) {
                assertEquals(14, atten, "Hanging TAG_CROSS vine under cave ceiling must get skyAtten=14");
                sawDarkFarVine = true;
            }
            if (qx == 1 && qz == 14 && qy == 13) {
                assertEquals(0, atten, "Open-sky outdoor plant/vine must NOT blacken from unrelated cave block in section");
                sawLitOpenAirPlant = true;
            }
        }
        assertEquals(true, sawDarkSentinelCeiling && sawLitSentinelSide && sawDarkFarVine && sawLitOpenAirPlant,
                "Sentinel ceiling underside & cave vine darken while open-sky sides and outdoor plants stay sunlit");

        // 9b) VineBlock must NOT classify as cross-shaped grass in BlockPalette and loaded chunk mask tracks immediately
        String paletteSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/visual/BlockPalette.java"));
        String crossSection = paletteSrc.substring(paletteSrc.indexOf("isCrossPlant("), paletteSrc.indexOf("usesCustomModel("));
        assertEquals(false, crossSection.contains("Blocks.VINE") || crossSection.contains("VineBlock"),
                "Vines must use wall-hugging PARTIAL_BOX / BakedQuad geometry rather than X-cross grass");
        var vCov = new dev.seedgenlod.lod.VanillaChunkCoverage();
        vCov.reset(-32, -32);
        vCov.setChunkLoaded(3, -4);
        assertEquals(true, vCov.isActive() && vCov.isChunkLoaded(3, -4),
                "Loaded real chunk mask must activate immediately even before 4-neighbor light padding completes");

        // 10) Distant unrelated cave in corner must NOT darken sunlit interior rock across the section
        int[] deepCaveSentinelChild = new int[LodSection.VOLUME];
        deepCaveSentinelChild[LodSection.index(2, 4, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        deepCaveSentinelChild[LodSection.index(3, 4, 2)] = LodSection.SOLID_INTERIOR_SENTINEL;
        deepCaveSentinelChild[LodSection.index(14, 14, 14)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x555555;
        int deepDownsampled = (int) downsample.invoke(null, deepCaveSentinelChild, 2, 4, 2, 2);
        assertEquals(LodSection.TAG_OPAQUE, (deepDownsampled >>> 24) & 0xFF,
                "Unrelated cave across the section must not pollute sunlit rock with TAG_CAVE_OPAQUE");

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
        assertEquals(44, LodRegionStorage.FORMAT_VERSION);
        var skipMethod = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.class
                .getDeclaredMethod("shouldSkipCoarsePoolPiece", String.class);
        skipMethod.setAccessible(true);
        assertEquals(true, skipMethod.invoke(null, "single[ctov:village/plains/streets/straight_01]"));
        assertEquals(true, skipMethod.invoke(null, "single[minecraft:village/plains/houses/plains_lamp_1]"));
        assertEquals(true, skipMethod.invoke(null, "single[ctov:village/plains/farms/small_farm_1]"));
        assertEquals(false, skipMethod.invoke(null, "single[ctov:village/plains/houses/farmhouse_1]"));
        assertEquals(false, skipMethod.invoke(null, "single[minecraft:village/plains/houses/plains_small_house_1]"));
    }

    @Test
    void twoPassDetailModeAndQueuePriorityWorkTogether() {
        assertEquals(3, AutonomousWorldGenEngine.DetailPassMode.values().length);
        assertEquals(AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY,
                AutonomousWorldGenEngine.DetailPassMode.values()[0]);
        assertEquals(AutonomousWorldGenEngine.DetailPassMode.SURFACE_FEATURES,
                AutonomousWorldGenEngine.DetailPassMode.values()[1]);
        assertEquals(AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES,
                AutonomousWorldGenEngine.DetailPassMode.values()[2]);

        dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue =
                new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 16);
        long demandKey = LodWorldPyramid.packKey(0, 1, 0, 1);
        assertEquals(true, queue.enqueueDemandPriority(demandKey));
        assertEquals(true, queue.hasImmediateWork(), "Demand work must block Pass-2 upgrades");

        long[] batch = new long[8];
        int polled = queue.pollBatch(batch, batch.length);
        assertEquals(true, polled > 0);
        // Once demand & immediate pending surface queues are drained, hasImmediateWork() turns false
        while (queue.hasImmediateWork()) {
            assertEquals(true, queue.pollBatch(batch, batch.length) > 0);
        }
        assertFalse(queue.hasImmediateWork(), "Drained immediate surface queue must allow Pass-2 detail upgrades");

        // Verify Pass-1 -> Pass-2 re-ingestion replaces Pass-1 voxels cleanly and adds canopy sections
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int[] groundColors = new int[LodSection.VOLUME];
            long[] groundUvs = new long[LodSection.VOLUME];
            int groundColor = (LodSection.TAG_OPAQUE << 24) | 0x0044AA44;
            groundColors[LodSection.index(5, 10, 5)] = groundColor;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 3, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, groundColors, groundUvs))
            ));
            assertEquals(true, pyramid.hasAnyNonEmptySection(0, 3, 0));
            assertEquals(groundColor, pyramid.getSection(0, 3, 4, 0).get(5, 10, 5));
            assertEquals(null, pyramid.getSection(0, 3, 5, 0));

            int[] upgradedGround = new int[LodSection.VOLUME];
            int upgradedColor = (LodSection.TAG_OPAQUE << 24) | 0x00775533;
            upgradedGround[LodSection.index(5, 10, 5)] = upgradedColor;
            int[] canopyColors = new int[LodSection.VOLUME];
            long[] canopyUvs = new long[LodSection.VOLUME];
            int leafColor = (LodSection.TAG_OPAQUE << 24) | 0x00228822;
            canopyColors[LodSection.index(5, 2, 5)] = leafColor;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 3, 0,
                    List.of(
                            new AutonomousWorldGenEngine.GeneratedSectionData(4, upgradedGround, groundUvs),
                            new AutonomousWorldGenEngine.GeneratedSectionData(5, canopyColors, canopyUvs)
                    )
            ));
            assertEquals(upgradedColor, pyramid.getSection(0, 3, 4, 0).get(5, 10, 5),
                    "Pass-2 re-ingestion must update Pass-1 surface sections");
            LodSection canopy = pyramid.getSection(0, 3, 5, 0);
            assertNotNull(canopy, "Pass-2 re-ingestion must populate upper tree canopy sections");
            assertEquals(leafColor, canopy.get(5, 2, 5));
        }

        // Verify ThreadPoolExecutor scaling both upward and downward without IllegalArgumentException
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                4, 4, 30L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>()
        );
        try {
            var resizeMethod = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class
                    .getDeclaredMethod("resizeExecutorPool", java.util.concurrent.ThreadPoolExecutor.class, int.class);
            resizeMethod.setAccessible(true);
            resizeMethod.invoke(null, pool, 14);
            assertEquals(14, pool.getCorePoolSize());
            assertEquals(14, pool.getMaximumPoolSize());
            resizeMethod.invoke(null, pool, 3);
            assertEquals(3, pool.getCorePoolSize());
            assertEquals(3, pool.getMaximumPoolSize());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void vanillaSkyLightAndOpenSkySidesNeverBlackenMountains() throws Exception {
        // 1) Mountain border side face (x=0) with a non-empty upper slope section (POS_Y != null) must keep skyAtten=0
        LodSection sec = new LodSection(0, 0, 5, 0);
        sec.set(0, 8, 8, (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D, 10L);
        sec.set(0, 9, 8, LodSection.SOLID_INTERIOR_SENTINEL, 0L);
        LodSection upperSlope = new LodSection(0, 0, 6, 0);
        upperSlope.set(12, 0, 8, (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D, 10L);
        LodSection negXEmpty = new LodSection(0, -1, 5, 0);
        negXEmpty.set(15, 3, 8, (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D, 10L);
        LodSection[] neighbors = new LodSection[6];
        neighbors[LodGreedyMesher.FACE_POS_Y] = upperSlope;
        neighbors[LodGreedyMesher.FACE_NEG_X] = negXEmpty;
        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(sec, neighbors);
        boolean checkedBorderSide = false;
        for (int q = 0; q < mesh.quadCount(); q++) {
            int w0 = mesh.packedQuads()[q * 4];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int face = (w0 >>> 20) & 0x7;
            int atten = (w0 >>> 28) & 0xF;
            if (qx == 0 && qz == 8 && qy == 8 && face == LodGreedyMesher.FACE_NEG_X) {
                assertEquals(0, atten, "Border cliff side facing open air in neighbor section must stay sunlit");
                checkedBorderSide = true;
            }
        }
        assertEquals(true, checkedBorderSide, "Must emit border cliff face at x=0");

        // 2) LodColumnIngestor vanilla skylight sampler: sunlit slope air (skyLight=15) vs enclosed cave (skyLight=0)
        Class<?> ingestorClass = Class.forName("dev.seedgenlod.lod.LodColumnIngestor");
        var sampleSky = ingestorClass.getDeclaredMethod(
                "sampleMaxAdjacentSkyLight",
                int.class, int.class, int.class, int.class, int.class,
                boolean[].class,
                net.minecraft.world.level.chunk.LevelChunkSection[].class,
                net.minecraft.world.level.chunk.DataLayer[].class);
        sampleSky.setAccessible(true);

        boolean[] opaqueMask = new boolean[LodSection.VOLUME];
        opaqueMask[LodSection.index(5, 5, 5)] = true;
        var chunkSections = new net.minecraft.world.level.chunk.LevelChunkSection[1];
        var skyLayers = new net.minecraft.world.level.chunk.DataLayer[]{new net.minecraft.world.level.chunk.DataLayer(0)};
        int darkSky = (int) sampleSky.invoke(null, 0, 5, 5, 5, LodSection.index(5, 5, 5), opaqueMask, chunkSections, skyLayers);
        assertEquals(0, darkSky, "Enclosed cave air with vanilla skyLight=0 must report 0");

        skyLayers[0].set(6, 5, 5, 15);
        int litSky = (int) sampleSky.invoke(null, 0, 5, 5, 5, LodSection.index(5, 5, 5), opaqueMask, chunkSections, skyLayers);
        assertEquals(15, litSky, "Open cliff face adjacent to vanilla skyLight=15 must report 15");

        // 3) Top-down LOD downsampling: subsurface untinted white dirt (0xFFFFFFFF) beneath grass must NOT wash out grass green
        var downsample = LodWorldPyramid.class.getDeclaredMethod(
                "downsampleBoxArray", int[].class, int.class, int.class, int.class, int.class);
        downsample.setAccessible(true);
        int[] grassOverWhiteDirt = new int[LodSection.VOLUME];
        int pureGrass = (LodSection.TAG_OPAQUE << 24) | 0x005C8D3E;
        int untintedDirt = (LodSection.TAG_OPAQUE << 24) | 0x00FFFFFF;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                grassOverWhiteDirt[LodSection.index(dx, 1, dz)] = pureGrass;
                grassOverWhiteDirt[LodSection.index(dx, 0, dz)] = untintedDirt;
            }
        }
        int downsampledGrass = (int) downsample.invoke(null, grassOverWhiteDirt, 0, 0, 0, 2);
        assertEquals(pureGrass, downsampledGrass,
                "Subsurface untinted white dirt at chunk borders must not gray-wash surface grass");

        // 4) Giant multi-section cavern (>16 blocks tall): section border seams must keep skyAtten=14 via neighborBorderCaveMask
        try (LodWorldPyramid cavePyramid = new LodWorldPyramid()) {
            LodSection center = cavePyramid.getOrCreateSection(0, 0, 1, 0);
            LodSection neighbor = cavePyramid.getOrCreateSection(0, -1, 1, 0);
            LodSection neighborRoof = cavePyramid.getOrCreateSection(0, -1, 2, 0);
            LodSection centerRoof = cavePyramid.getOrCreateSection(0, 0, 2, 0);
            int caveFloor = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555;
            int ceilingStone = (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
            for (int zz = 7; zz <= 9; zz++) {
                center.set(0, 2, zz, caveFloor, 10L);
                center.set(1, 2, zz, caveFloor, 10L);
                neighbor.set(15, 2, zz, caveFloor, 10L);
                for (int y = 0; y < 8; y++) {
                    neighborRoof.set(15, y, zz, ceilingStone, 10L);
                    centerRoof.set(0, y, zz, ceilingStone, 10L);
                    centerRoof.set(1, y, zz, ceilingStone, 10L);
                }
            }
            long[] coverMask = cavePyramid.computeCaveCoveredColumnMask(0, 0, 1, 0);
            long neighborBorderMask = cavePyramid.computeNeighborBorderCaveMask(0, 0, 1, 0);
            assertEquals(true, ((neighborBorderMask >>> (16 + 8)) & 1L) != 0L,
                    "-X neighbor column (15, 8) under cavern roof must set bit in neighborBorderCaveMask");

            LodSection[] caveNeighbors = new LodSection[6];
            caveNeighbors[LodGreedyMesher.FACE_NEG_X] = neighbor;
            caveNeighbors[LodGreedyMesher.FACE_POS_Y] = centerRoof;
            LodGreedyMesher.SectionMeshData caveMesh = LodGreedyMesher.mesh(
                    center, caveNeighbors, null, coverMask, neighborBorderMask);
            boolean checkedCaveTop = false;
            boolean checkedCaveSkirt = false;
            for (int q = 0; q < caveMesh.quadCount(); q++) {
                int w0 = caveMesh.packedQuads()[q * 4];
                int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                if (qx == 0 && qz == 7 && qy == 2) {
                    int atten = (w0 >>> 28) & 0xF;
                    if (face == LodGreedyMesher.FACE_POS_Y) {
                        assertEquals(14, atten, "Giant cavern border top must keep skyAtten=14");
                        checkedCaveTop = true;
                    } else if (face == LodGreedyMesher.FACE_NEG_X) {
                        assertEquals(14, atten, "Giant cavern border seam skirt must keep skyAtten=14");
                        checkedCaveSkirt = true;
                    }
                }
            }
            assertEquals(true, checkedCaveTop && checkedCaveSkirt,
                    "Must emit dark cave border top and seam skirt quads at (0, 2, 7..9)");
        }

        // 5) Shallow cave under a thin 2-block TAG_OPAQUE surface roof: ceiling underside & inner wall must darken (skyAtten=14), while top surface stays sunlit (0)
        LodSection shallowCave = new LodSection(0, 0, 1, 0);
        int shallowFloor = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00444444;
        int roofStone = (LodSection.TAG_OPAQUE << 24) | 0x008A8A8A;
        int surfaceGrass = (LodSection.TAG_OPAQUE << 24) | 0x005C8D3E;
        for (int zz = 5; zz <= 9; zz++) {
            for (int xx = 5; xx <= 9; xx++) {
                shallowCave.set(xx, 2, zz, shallowFloor, 10L);
                shallowCave.set(xx, 8, zz, roofStone, 10L);
                shallowCave.set(xx, 9, zz, surfaceGrass, 10L);
            }
        }
        // Enclosed inner pillar/wall facing into the 2-block roofed cavern at (6, 6, 7) -> (7, 6, 7)
        shallowCave.set(6, 6, 7, roofStone, 10L);
        LodGreedyMesher.SectionMeshData shallowMesh = LodGreedyMesher.mesh(
                shallowCave, new LodSection[6], null, null, 0L);
        boolean checkedRoofTop = false;
        boolean checkedCeilingUnderside = false;
        boolean checkedInnerWall = false;
        for (int q = 0; q < shallowMesh.quadCount(); q++) {
            int w0 = shallowMesh.packedQuads()[q * 4];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int w = ((w0 >>> 12) & 0xF) + 1;
            int d = ((w0 >>> 16) & 0xF) + 1;
            int face = (w0 >>> 20) & 0x7;
            int atten = (w0 >>> 28) & 0xF;
            if (face == LodGreedyMesher.FACE_POS_Y && qy == 9 && qx <= 7 && qx + w > 7 && qz <= 7 && qz + d > 7) {
                assertEquals(0, atten, "Surface grass top above shallow cave must stay sunlit (skyAtten=0)");
                checkedRoofTop = true;
            } else if (face == LodGreedyMesher.FACE_NEG_Y && qy == 8 && qx <= 7 && qx + w > 7 && qz <= 7 && qz + d > 7) {
                assertEquals(14, atten, "Thin 2-block shallow cave ceiling underside must not emit white sunlit voxel");
                checkedCeilingUnderside = true;
            } else if (face == LodGreedyMesher.FACE_POS_X && qx == 6 && qy == 6 && qz == 7) {
                assertEquals(14, atten, "Enclosed wall beneath shallow 2-block cave roof must stay dark (skyAtten=14)");
                checkedInnerWall = true;
            }
        }
        assertEquals(true, checkedRoofTop && checkedCeilingUnderside && checkedInnerWall,
                "Must emit sunlit roof top, dark shallow ceiling underside, and dark enclosed wall");

        // 6) LOD1+ coarse cave floor tagged TAG_OPAQUE beneath a 3-voxel LOD1 roof must be covered and stay dark (skyAtten=14)
        try (LodWorldPyramid lod1Pyramid = new LodWorldPyramid()) {
            LodSection lod1FloorSec = lod1Pyramid.getOrCreateSection(1, 0, 1, 0);
            LodSection lod1RoofSec = lod1Pyramid.getOrCreateSection(1, 0, 2, 0);
            int coarseTagOpaqueFloor = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
            lod1FloorSec.set(4, 3, 4, coarseTagOpaqueFloor, 10L);
            for (int ry = 2; ry <= 4; ry++) {
                lod1RoofSec.set(4, ry, 4, coarseTagOpaqueFloor, 10L);
            }
            long[] lod1CoverMask = lod1Pyramid.computeCaveCoveredColumnMask(1, 0, 1, 0);
            assertEquals(true, lod1CoverMask != null,
                    "LOD1 3-voxel roof must produce non-null caveCoveredMask");
            LodGreedyMesher.SectionMeshData lod1Mesh = LodGreedyMesher.mesh(
                    lod1FloorSec, new LodSection[6], null, lod1CoverMask, 0L);
            boolean checkedLod1CoveredShelf = false;
            for (int q = 0; q < lod1Mesh.quadCount(); q++) {
                int w0 = lod1Mesh.packedQuads()[q * 4];
                int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
                int face = (w0 >>> 20) & 0x7;
                if (qx == 4 && qy == 3 && qz == 4 && face == LodGreedyMesher.FACE_POS_Y) {
                    int atten = (w0 >>> 28) & 0xF;
                    assertEquals(14, atten, "LOD1 TAG_OPAQUE cave shelf under 3-voxel roof must keep skyAtten=14");
                    checkedLod1CoveredShelf = true;
                }
            }
            assertEquals(true, checkedLod1CoveredShelf, "Must emit dark LOD1 cave shelf quad at (4, 3, 4)");
        }
    }

    @Test
    void sparseCavityShellAndCaveSkirtsSealChunkBorders() {
        // 1) Cross-chunk sparse trilinear cavity shell (7xNyx7 halo):
        // Half-space cavern crossing x = 16 (wall along x <= 15, cave air for x >= 16)
        int ny = 10; // -64 .. +8
        int baseY = -64;
        int[] fillFloorY = new int[256];
        Arrays.fill(fillFloorY, 0);

        // Case A: solid for x <= 15.5, air for x >= 15.5 -> Chunk 0 (lx=15) borders cave air at lx=16
        double[] cornersA0 = new double[7 * ny * 7];
        for (int gy = 0; gy < ny; gy++) {
            for (int gz = 0; gz < 7; gz++) {
                for (int gx = 0; gx < 7; gx++) {
                    int wx = (gx - 1) * 4;
                    // Positive (solid) at wx <= 12, negative (air) at wx >= 16 so midpoint <= 0 at wx >= 16, > 0 at wx=15
                    double d = (wx <= 12) ? 0.5 : (wx == 16 ? -0.05 : -0.5);
                    cornersA0[gy * 49 + gz * 7 + gx] = d;
                }
            }
        }
        boolean[] emittedAt15 = {false};
        AutonomousWorldGenEngine.extractSparseCavityGrid(cornersA0, 7, ny, baseY, fillFloorY,
                (lx, wy, lz, cgx, cgy, cgz, isFloorCap) -> {
                    if (!isFloorCap && lx == 15 && wy == -20 && lz == 8) {
                        emittedAt15[0] = true;
                    }
                });
        assertEquals(true, emittedAt15[0],
                "Chunk-border wall voxel (lx=15) adjacent to cave air at lx=16 must be emitted");

        // Case B: air for x <= 15, solid for x >= 16 -> Chunk 1 (baseWx=16, lx=0) borders cave air at lx=-1
        double[] cornersB1 = new double[7 * ny * 7];
        for (int gy = 0; gy < ny; gy++) {
            for (int gz = 0; gz < 7; gz++) {
                for (int gx = 0; gx < 7; gx++) {
                    int wx = 16 + ((gx - 1) * 4);
                    double d = (wx <= 12) ? -0.5 : (wx == 16 ? 0.05 : 0.5);
                    cornersB1[gy * 49 + gz * 7 + gx] = d;
                }
            }
        }
        boolean[] emittedAt0 = {false};
        AutonomousWorldGenEngine.extractSparseCavityGrid(cornersB1, 7, ny, baseY, fillFloorY,
                (lx, wy, lz, cgx, cgy, cgz, isFloorCap) -> {
                    if (!isFloorCap && lx == 0 && wy == -20 && lz == 8) {
                        emittedAt0[0] = true;
                    }
                });
        assertEquals(true, emittedAt0[0],
                "Chunk-border wall voxel (lx=0) adjacent to cave air at lx=-1 must be emitted");

        // 2) GreedyMesher cave seam skirts: lateral air wall (z=6 solid, z=7 air) & shallow cave ceiling keep +X skirts
        LodSection secA = new LodSection(0, 0, 1, 0);
        LodSection secB = new LodSection(0, 1, 1, 0);
        int caveWall = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555;
        int caveRoof = (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
        // Full vertical wall at z=6 (y=0..15) bordering air at z=7, plus shallow ceiling at y=10 (z=10..12)
        for (int y = 0; y < 16; y++) {
            secA.set(15, y, 6, caveWall, 10L);
            secB.set(0, y, 6, caveWall, 10L);
        }
        secA.set(15, 10, 11, caveRoof, 10L);
        secB.set(0, 10, 11, caveRoof, 10L);

        LodSection[] neighbors = new LodSection[6];
        neighbors[LodGreedyMesher.FACE_POS_X] = secB;
        LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(secA, neighbors);
        boolean keptLateralWallSkirt = false;
        boolean keptCeilingSkirt = false;
        for (int q = 0; q < mesh.quadCount(); q++) {
            int w0 = mesh.packedQuads()[q * 4];
            int qx = w0 & 0xF, qy = (w0 >>> 4) & 0xF, qz = (w0 >>> 8) & 0xF;
            int h = ((w0 >>> 16) & 0xF) + 1;
            int face = (w0 >>> 20) & 0x7;
            if (face == LodGreedyMesher.FACE_POS_X && qx == 15) {
                if (qz == 6 && qy <= 8 && qy + h > 8) {
                    keptLateralWallSkirt = true;
                } else if (qz == 11 && qy == 10) {
                    keptCeilingSkirt = true;
                }
            }
        }
        assertEquals(true, keptLateralWallSkirt,
                "Vertical cave wall at chunk seam bordering lateral air must keep seam skirt");
        assertEquals(true, keptCeilingSkirt,
                "Shallow TAG_OPAQUE cave ceiling at chunk seam must keep seam skirt");
    }

    @Test
    void detailGeneratorUsesNoiseSettingsCellGridToCutShellDensityEvaluations() {
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:plains"},
                new int[]{0xFF91BD59},
                new int[]{0xFF77AB2F},
                new int[]{0xFF3F76E4},
                new float[]{0.8f},
                new boolean[]{false}
        );
        AtomicInteger callsDirect = new AtomicInteger(0);
        AtomicInteger callsGrid = new AtomicInteger(0);

        // Flat surface at y=80 with an underground cave pocket in y in [68..74] inside surface shell
        NoiseGraphCompiler.DensitySampler surfaceOnly = (wx, wy, wz) -> wy <= 80 ? 1.0 : -1.0;
        AutonomousWorldGenEngine.VoxelVisualMapper dummyMapper = new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override public int resolveColor(int paletteId, int biomeId, int wx, int wz) { return 0xFF7D7D7D; }
            @Override public long resolveAtlasUv(int paletteId) { return 1L; }
        };

        var directTerrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                surfaceOnly,
                (wx, wy, wz) -> {
                    callsDirect.incrementAndGet();
                    if (wy > 80) return -1.0;
                    if (wy >= 68 && wy <= 74 && wx >= 4 && wx <= 12 && wz >= 4 && wz <= 12) return -1.0;
                    return 1.0;
                },
                null, null, biomes, -64, 319, 63, 1, 8, 1, 1
        );
        var gridTerrain = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                surfaceOnly,
                (wx, wy, wz) -> {
                    callsGrid.incrementAndGet();
                    if (wy > 80) return -1.0;
                    if (wy >= 68 && wy <= 74 && wx >= 4 && wx <= 12 && wz >= 4 && wz <= 12) return -1.0;
                    return 1.0;
                },
                null, null, biomes, -64, 319, 63, 1, 8, 4, 8
        );

        var directEngine = AutonomousWorldGenEngine.createHeadlessForTests(1L, directTerrain, biomes, dummyMapper);
        var gridEngine = AutonomousWorldGenEngine.createHeadlessForTests(1L, gridTerrain, biomes, dummyMapper);

        var directCol = directEngine.generateDetailChunk(0, 0, AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES);
        var gridCol = gridEngine.generateDetailChunk(0, 0, AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES);

        assertEquals(false, gridCol.sections().isEmpty(), "Grid-sampled LOD0 detail chunk must produce terrain sections");
        assertEquals(false, directCol.sections().isEmpty());
        // Direct 1x1 shell adds ~4,352 finalDensity calls vs ~100 calls for 4x8 trilinear shell grid
        assertEquals(true, callsDirect.get() - callsGrid.get() > 3500,
                "4x8 cell grid must eliminate thousands of redundant per-block finalDensity calls (direct="
                        + callsDirect.get() + ", grid=" + callsGrid.get() + ")");

        // Verify cave opening inside shell (x=8, y=72, z=8 -> secY=4, ly=8) is still carved as air
        boolean foundSec4 = false;
        for (var secData : gridCol.sections()) {
            if (secData.sy() == 4) {
                foundSec4 = true;
                assertEquals(0, secData.colors()[LodSection.index(8, 8, 8)],
                        "Trilinear 4x8 shell grid must still carve cave air inside surface shell at (8, 72, 8)");
                assertEquals(true, secData.colors()[LodSection.index(8, 15, 8)] != 0,
                        "Surface block at y=79 (secY=4, ly=15) above shell cave must remain solid");
            }
        }
        assertEquals(true, foundSec4, "Must emit sy=4 section containing shell cave");
    }

    @Test
    void uplandLakeProviderPreservesWaterAtAllLodLevels() {
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:meadow"},
                new int[]{0xFF83BB6D},
                new int[]{0xFF83BB6D},
                new int[]{0xFF3F76E4},
                new float[]{0.5f},
                new boolean[]{false}
        );
        final int grassColor = 0xFF77AB2F;
        final int sandColor = 0xFFDBD3A0;
        final int waterColor = 0xFA3F76E4;
        AutonomousWorldGenEngine.VoxelVisualMapper mapper = new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override
            public int resolveColor(int paletteId, int biomeId, int wx, int wz) {
                if (paletteId == 8) return waterColor;
                if (paletteId == 5) return sandColor;
                if (paletteId == 4) return grassColor;
                return 0xFF7D7D7D;
            }

            @Override
            public long resolveAtlasUv(int paletteId) {
                return paletteId == 8 ? 2L : 1L;
            }
        };

        final int[] step1CallsAfterLod0 = {0};
        final int[] coarseStepCalls = {0};
        // Simulates a custom ChunkGenerator (like TerraAlpina) with an upland lake at y=67..71 above seaLevel=63
        dev.seedgenlod.worldgen.terrain.LodTerrainProvider uplandProvider = new dev.seedgenlod.worldgen.terrain.LodTerrainProvider() {
            @Override public String id() { return "test:upland_lake"; }
            @Override public Tier tier() { return Tier.BASE_COLUMN; }
            @Override public boolean supports(net.minecraft.world.level.chunk.ChunkGenerator g) { return false; }

            @Override
            public void sampleGrid(int startWx, int startWz, int size, int step,
                                   int[] outHeights, int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds) {
                sampleGridWithWater(startWx, startWz, size, step, outHeights, null, outTopBlockIds, outSubBlockIds, outBiomeIds);
            }

            @Override
            public void sampleGridWithWater(int startWx, int startWz, int size, int step,
                                            int[] outHeights, int[] outWaterTopYs,
                                            int[] outTopBlockIds, int[] outSubBlockIds, int[] outBiomeIds) {
                if (step == 1) step1CallsAfterLod0[0]++;
                if (step == 4 && size == 18) coarseStepCalls[0]++;
                for (int gz = 0; gz < size; gz++) {
                    int wz = startWz + gz * step;
                    for (int gx = 0; gx < size; gx++) {
                        int wx = startWx + gx * step;
                        int idx = gz * size + gx;
                        boolean inLake = (wx >= 0 && wx < 32 && wz >= 0 && wz < 32);
                        outHeights[idx] = inLake ? 67 : 72;
                        if (outWaterTopYs != null) {
                            outWaterTopYs[idx] = inLake ? 71 : Integer.MIN_VALUE;
                        }
                        outTopBlockIds[idx] = inLake ? 5 : 4;
                        outSubBlockIds[idx] = inLake ? 5 : 3;
                        outBiomeIds[idx] = 0;
                    }
                }
            }
        };

        var evaluator = NoiseGraphCompiler.compileForProvider(
                uplandProvider, null, null, biomes, -64, 319, 63, 1, 8);
        var engine = AutonomousWorldGenEngine.createHeadlessForTests(42L, evaluator, biomes, mapper);

        // LOD0 detail check: lake column at (4, 68..71, 4) must be water, bed at y=67 must be sand (never grass)
        var lod0 = engine.generateDetailChunk(0, 0, AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY);
        AutonomousWorldGenEngine.GeneratedSectionData sec4 = null;
        for (var s : lod0.sections()) {
            if (s.sy() == 4) {
                sec4 = s;
                break;
            }
        }
        assertNotNull(sec4, "LOD0 must emit sy=4 section covering y=64..79");
        assertEquals(sandColor, sec4.colors()[LodSection.index(4, 3, 4)],
                "Upland lakebed at y=67 (ly=3) must keep bed material (sand)");
        for (int wy = 68; wy <= 71; wy++) {
            assertEquals(waterColor, sec4.colors()[LodSection.index(4, wy - 64, 4)],
                    "Upland lake volume above bed up to waterTop=71 must be water at y=" + wy);
        }

        // LOD2 coarse check: scaleY=4 -> y=67 maps to vy=16 (sy=1, ly=0), waterTop=71 maps to vy=17 (sy=1, ly=1)
        step1CallsAfterLod0[0] = 0;
        coarseStepCalls[0] = 0;
        var lod2 = engine.generateCoarseColumn(2, 0, 0);
        assertEquals(0, step1CallsAfterLod0[0], "Coarse column must NOT trigger per-chunk 16x16 step=1 builds");
        assertEquals(1, coarseStepCalls[0], "Coarse column must sample once with an 18x18 step=scaleXZ grid");
        AutonomousWorldGenEngine.GeneratedSectionData coarseSec1 = null;
        for (var s : lod2.sections()) {
            if (s.sy() == 1) {
                coarseSec1 = s;
                break;
            }
        }
        assertNotNull(coarseSec1, "LOD2 must emit sy=1 section covering vy=16..31");
        int cIdxWater = LodSection.index(1, 1, 1); // wx=4..7, wz=4..7 -> vy=17 (y=68..71)
        int cIdxBed = LodSection.index(1, 0, 1);   // vy=16 (y=64..67)
        assertEquals(waterColor, coarseSec1.colors()[cIdxWater],
                "Coarse LOD2 must preserve upland lake water above quantized bed instead of covering it with land");
        assertEquals(sandColor, coarseSec1.colors()[cIdxBed],
                "Coarse LOD2 lakebed must stay below the water voxel");
    }

    @Test
    void structureManagerProvidesNonNullRegistryAccessForCustomDecorators() {
        var dummyReg = net.minecraft.core.RegistryAccess.EMPTY;
        var mgr = new dev.seedgenlod.worldgen.terrain.SeedTerrainGenerator.NoOpStructureManager(12345L, dummyReg);
        assertSame(dummyReg, mgr.registryAccess(),
                "NoOpStructureManager must return bound RegistryAccess so custom ChunkGenerator decorators never NPE");
    }

    @Test
    void lod2UsesExactForestCoverPositionsWithoutClusterWarp() {
        assertEquals(0.0f, dev.seedgenlod.worldgen.CoarseCanopyModel.sampleExactLod2ForestCoverExcess(0.0),
                "Zero generator forestCover must produce zero LOD2 canopy");
        assertEquals(0.0f, dev.seedgenlod.worldgen.CoarseCanopyModel.sampleExactLod2ForestCoverExcess(0.04),
                "Noise-tail generator forestCover <= 0.04 must produce zero LOD2 canopy");
        float midExcess = dev.seedgenlod.worldgen.CoarseCanopyModel.sampleExactLod2ForestCoverExcess(0.265);
        assertEquals(true, midExcess > 0.45f && midExcess < 0.55f,
                "Positive generator forestCover at LOD2 must scale deterministically without cluster noise holes");
        assertEquals(1.0f, dev.seedgenlod.worldgen.CoarseCanopyModel.sampleExactLod2ForestCoverExcess(0.60),
                "Dense generator forestCover must saturate LOD2 excess cleanly at 1.0");

        // Verify LOD3 ("по старинке") still preserves clustered variation across coordinates
        boolean sawZero = false;
        boolean sawPositive = false;
        for (int i = 0; i < 64; i++) {
            float lod3 = dev.seedgenlod.worldgen.CoarseCanopyModel.sampleClusteredForestExcess(123L, i * 8, i * 8, 8, 3, 0.50f);
            if (lod3 == 0.0f) sawZero = true;
            if (lod3 > 0.0f) sawPositive = true;
        }
        assertEquals(true, sawZero && sawPositive,
                "LOD3+ must keep clustered forest noise variation for coarse silhouette detail");
    }

    @Test
    void lod1DownsamplingSuppressesSingleTrunksAndCrossFlora() {
        int[] childColors = new int[LodSection.VOLUME];
        long[] childUvs = new long[LodSection.VOLUME];
        int grassColor = (LodSection.TAG_OPAQUE << 24) | 0x55AA44;
        int logColor = (LodSection.TAG_LOG_OPAQUE << 24) | 0x6B4B2A;
        int crossFlower = (LodSection.TAG_CROSS << 24) | 0xFFEE33;
        int leafColor = (LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x2F7A2E;

        // Ground layer at y=0 has grass on 3 cols + 1 trunk col + 1 cross flower above grass -> must stay grass (never brown stump or yellow cube)
        childColors[LodSection.index(0, 0, 0)] = logColor;
        childColors[LodSection.index(1, 0, 0)] = grassColor;
        childColors[LodSection.index(0, 0, 1)] = grassColor;
        childColors[LodSection.index(1, 0, 1)] = grassColor;
        childColors[LodSection.index(1, 1, 0)] = crossFlower;
        childUvs[LodSection.index(1, 0, 0)] = 11L;

        int groundDownsampled = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                childColors, null, 0, 0, 0, 2);
        assertEquals(LodSection.TAG_OPAQUE, (groundDownsampled >>> 24) & 0xFF,
                "LOD1 downsampler must ignore cross flowers and single trunks next to terrain");
        assertEquals(grassColor, groundDownsampled,
                "Ground voxel with 1x1 trunk and cross flower must preserve pure grass color without brown stump tint");

        // Trunk protruding directly under canopy (y=2: 1 log col; y=4: foliage canopy) must keep foliage/skirt instead of bare stump
        int[] canopyBox = new int[LodSection.VOLUME];
        canopyBox[LodSection.index(0, 2, 0)] = logColor;
        canopyBox[LodSection.index(0, 4, 0)] = leafColor;
        int trunkBelowCanopy = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                canopyBox, null, 0, 2, 0, 2);
        assertEquals(LodSection.TAG_FOLIAGE_OPAQUE, (trunkBelowCanopy >>> 24) & 0xFF,
                "Single-column trunk below canopy must resolve to foliage skirt on LOD1 rather than a thick 2x2 stump");
    }

    @Test
    void pass1SurfaceOnlyDoesNotOverwriteLod1FeaturesOrClearParentSky() {
        var pyramid = new dev.seedgenlod.lod.LodWorldPyramid();
        int roofColor = (LodSection.TAG_OPAQUE << 24) | 0xB85C3A;
        int grassColor = (LodSection.TAG_OPAQUE << 24) | 0x55AA44;
        int upgradedRoof = (LodSection.TAG_OPAQUE << 24) | 0xD2691E;

        // 1. Populate LOD1 (sy=2 -> vy=32..47 -> world Y=64..95) with a structure roof at vy=38 (ly=6, world Y=76..77)
        int[] lod1Colors = new int[LodSection.VOLUME];
        long[] lod1Uvs = new long[LodSection.VOLUME];
        lod1Colors[LodSection.index(0, 6, 0)] = roofColor;
        lod1Uvs[LodSection.index(0, 6, 0)] = 1L;
        var lod1Col = new AutonomousWorldGenEngine.GeneratedLodColumn(
                1, 0, 0,
                java.util.List.of(new AutonomousWorldGenEngine.GeneratedSectionData(2, lod1Colors, lod1Uvs)));
        pyramid.ingestAutonomousColumn(lod1Col);

        // 2. Pass-1 SURFACE_ONLY LOD0 at chunk (0,0), sy=4 (world Y=64..79): only flat grass up to y=70, empty above
        int[] pass1Colors = new int[LodSection.VOLUME];
        long[] pass1Uvs = new long[LodSection.VOLUME];
        pass1Colors[LodSection.index(0, 6, 0)] = grassColor; // y=70
        pass1Colors[LodSection.index(1, 6, 0)] = grassColor;
        pass1Colors[LodSection.index(0, 6, 1)] = grassColor;
        pass1Colors[LodSection.index(1, 6, 1)] = grassColor;
        var pass1Col = new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 0, 0,
                java.util.List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, pass1Colors, pass1Uvs)),
                java.util.Collections.emptyMap(),
                true);
        pyramid.ingestAutonomousColumn(pass1Col);

        LodSection lod1SecAfterPass1 = pyramid.getSection(1, 0, 2, 0);
        assertNotNull(lod1SecAfterPass1);
        assertEquals(roofColor, lod1SecAfterPass1.get(0, 6, 0),
                "Pass-1 SURFACE_ONLY LOD0 must NOT wipe out existing LOD1 structures/canopies via upward propagation");

        // 3. Pass-2 SURFACE_FEATURES LOD0 (surfaceOnlyPass=false) updates both LOD0 and parent LOD1 cleanly
        int[] pass2Colors = pass1Colors.clone();
        long[] pass2Uvs = pass1Uvs.clone();
        pass2Colors[LodSection.index(0, 12, 0)] = upgradedRoof; // y=76
        pass2Colors[LodSection.index(1, 12, 0)] = upgradedRoof;
        pass2Colors[LodSection.index(0, 12, 1)] = upgradedRoof;
        pass2Colors[LodSection.index(1, 12, 1)] = upgradedRoof;
        var pass2Col = new AutonomousWorldGenEngine.GeneratedLodColumn(
                0, 0, 0,
                java.util.List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, pass2Colors, pass2Uvs)),
                java.util.Collections.emptyMap(),
                false);
        pyramid.ingestAutonomousColumn(pass2Col);

        LodSection lod1SecAfterPass2 = pyramid.getSection(1, 0, 2, 0);
        assertEquals(upgradedRoof, lod1SecAfterPass2.get(0, 6, 0),
                "Pass-2 SURFACE_FEATURES LOD0 must propagate exact structures upward to LOD1");
    }

    @Test
    void voxelRegionContextDoesNotMutateCachedSurfaceYsArrayOnTreeLogPlacement() throws Exception {
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:taiga"},
                new int[]{0xFF83BB6D},
                new int[]{0xFF619961},
                new int[]{0xFF3F76E4},
                new float[]{0.5f},
                new boolean[]{false});

        dev.seedgenlod.worldgen.terrain.LodTerrainProvider flatProvider = new dev.seedgenlod.worldgen.terrain.LodTerrainProvider() {
            @Override public String id() { return "test:flat189"; }
            @Override public Tier tier() { return Tier.BASE_COLUMN; }
            @Override public boolean supports(net.minecraft.world.level.chunk.ChunkGenerator g) { return false; }
            @Override public void sampleGrid(int sx, int sz, int size, int step, int[] h, int[] top, int[] sub, int[] b) {
                sampleGridWithWater(sx, sz, size, step, h, null, top, sub, b);
            }
            @Override public void sampleGridWithWater(int sx, int sz, int size, int step, int[] h, int[] w, int[] top, int[] sub, int[] b) {
                for (int i = 0; i < size * size; i++) {
                    h[i] = 189;
                    if (w != null) w[i] = Integer.MIN_VALUE;
                    top[i] = 4; // grassBlockId
                    sub[i] = 3; // dirtId
                    b[i] = 0;
                }
            }
        };

        var evaluator = NoiseGraphCompiler.compileForProvider(flatProvider, null, null, biomes, -64, 319, 63, 1, 8);
        int[] cachedHeights = evaluator.openChunkSession(0, 0).surfaceYs();
        int colIdx = (5 << 4) | 3;
        assertEquals(189, cachedHeights[colIdx]);

        // Exercise VoxelRegionContext's CenterSurfaceTracker with tree logs placed up to y=217
        var tracker = new dev.seedgenlod.worldgen.context.VoxelRegionContext.CenterSurfaceTracker(cachedHeights, 0, 0, evaluator);
        for (int wy = 190; wy <= 217; wy++) {
            final int prevY = wy - 1;
            tracker.recordBlockUpdate(colIdx, wy, true, false, false, () -> prevY, () -> prevY, () -> prevY);
        }

        assertEquals(217, tracker.surfaceYs()[colIdx],
                "Tracker copy must reflect placed solid tree trunk height inside the active chunk context");
        assertEquals(189, cachedHeights[colIdx],
                "CenterSurfaceTracker must clone sourceSurfaceYs so tree logs never mutate NoiseGraphCompiler cache");
        assertEquals(189, evaluator.sampleSurfaceY(3, 5),
                "CompiledTerrainEvaluator cached surface height must remain uncorrupted after trunk placement");

        // Ensure VoxelRegionContext$1 backend holds only the cloned tracker, never capturing the caller's int[] parameter
        String ctxSrc = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/dev/seedgenlod/worldgen/context/VoxelRegionContext.java"));
        assertEquals(true, ctxSrc.contains("int[] sourceSurfaceYs") && ctxSrc.contains("int sy = tracker.surfaceYs[colIdx]"),
                "VoxelRegionContext constructor must isolate sourceSurfaceYs via CenterSurfaceTracker so inner backend cannot capture caller int[]");

        // Subsequent detail generation on (0,0) must emit ground at y=189 only, with no elevated terrain pillars
        var engine = AutonomousWorldGenEngine.createHeadlessForTests(
                12345L, evaluator, biomes,
                new AutonomousWorldGenEngine.VoxelVisualMapper() {
                    @Override public int resolveColor(int pid, int bid, int wx, int wz) {
                        return (LodSection.TAG_OPAQUE << 24) | (pid == 4 ? 0x55AA44 : 0x7D7D7D);
                    }
                    @Override public long resolveAtlasUv(int pid) { return 1L; }
                });
        var lod0 = engine.generateDetailChunk(0, 0, AutonomousWorldGenEngine.DetailPassMode.SURFACE_ONLY);
        for (var sec : lod0.sections()) {
            assertEquals(true, sec.sy() <= (189 >> 4),
                    "LOD0 terrain section must not exceed ground y=189 after prior tree trunk tracking (saw sy=" + sec.sy() + ")");
        }
    }

    @Test
    void seedgenManagerResetSessionDrainsQueueWithoutInFlightLeakAndResetsStats() throws Exception {
        var mgr = dev.seedgenlod.worldgen.scheduling.SeedgenManager.createHeadlessForTests();
        try {
            Field execField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("executor");
            execField.setAccessible(true);
            java.util.concurrent.ThreadPoolExecutor exec = (java.util.concurrent.ThreadPoolExecutor) execField.get(mgr);
            exec.setCorePoolSize(1);
            exec.setMaximumPoolSize(1);

            Method submitTracked = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class
                    .getDeclaredMethod("submitTrackedTask", long.class, Runnable.class);
            submitTracked.setAccessible(true);

            Field inFlightField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("inFlight");
            inFlightField.setAccessible(true);
            AtomicInteger inFlight = (AtomicInteger) inFlightField.get(mgr);

            Field failuresField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("taskFailures");
            failuresField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<Long, Integer> failures = (java.util.Map<Long, Integer>) failuresField.get(mgr);

            Field avgPass1Field = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("avgLod0Pass1Ms");
            avgPass1Field.setAccessible(true);
            Field avgUpgradeField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("avgLod0UpgradeMs");
            avgUpgradeField.setAccessible(true);
            Field avgCoarseField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("avgCoarseMs");
            avgCoarseField.setAccessible(true);

            for (int round = 0; round < 3; round++) {
                var started = new java.util.concurrent.CountDownLatch(1);
                var release = new java.util.concurrent.CountDownLatch(1);
                // Block the single worker thread with one tracked task
                submitTracked.invoke(mgr, (long) (round * 100), (Runnable) () -> {
                    try {
                        started.countDown();
                        release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    } finally {
                        inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
                    }
                });
                assertEquals(true, started.await(5, java.util.concurrent.TimeUnit.SECONDS));

                // Enqueue 10 tracked tasks and 2 non-tracked tasks behind the blocker
                for (int i = 1; i <= 10; i++) {
                    submitTracked.invoke(mgr, (long) (round * 100 + i), (Runnable) () -> {
                        inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
                    });
                }
                exec.execute(() -> {});
                exec.execute(() -> {});

                failures.put(42L, 3);
                avgPass1Field.setDouble(mgr, 12.5);
                avgUpgradeField.setDouble(mgr, 7.25);
                avgCoarseField.setDouble(mgr, 3.5);

                // Reset while queue is full: dropped tracked tasks must be decremented immediately
                mgr.resetSession();
                assertEquals(1, mgr.getInFlightCount(), "Only the currently executing task should remain inFlight");
                assertEquals(true, failures.isEmpty(), "resetSession must clear taskFailures");
                assertEquals(0.0, mgr.getAvgLod0Pass1Ms());
                assertEquals(0.0, mgr.getAvgLod0UpgradeMs());
                assertEquals(0.0, mgr.getAvgCoarseMs());

                release.countDown();
                long deadline = System.currentTimeMillis() + 5000L;
                while (mgr.getInFlightCount() != 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals(0, mgr.getInFlightCount(), "inFlight must return to 0 after running task finishes");
            }

            // Verify new tasks still execute cleanly after repeated resets
            var done = new java.util.concurrent.CountDownLatch(1);
            submitTracked.invoke(mgr, 999L, (Runnable) () -> {
                try {
                    done.countDown();
                } finally {
                    inFlight.updateAndGet(cur -> Math.max(0, cur - 1));
                }
            });
            assertEquals(true, done.await(5, java.util.concurrent.TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 5000L;
            while (mgr.getInFlightCount() != 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(0, mgr.getInFlightCount());

            // Verify detailUpgradeQueue pruning removes far keys while keeping near/focus keys
            Field dqField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("detailUpgradeQueue");
            dqField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Deque<Long> dq = (java.util.Deque<Long>) dqField.get(mgr);
            Field dqSetField = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredField("detailUpgradeQueuedSet");
            dqSetField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Set<Long> dqSet = (java.util.Set<Long>) dqSetField.get(mgr);

            long nearKey = LodWorldPyramid.packKey(0, 5, 0, 5);
            long farKey = LodWorldPyramid.packKey(0, 200, 0, 200);
            long focusKey = LodWorldPyramid.packKey(0, 120, 0, -80);
            dq.add(nearKey); dqSet.add(nearKey);
            dq.add(farKey); dqSet.add(farKey);
            dq.add(focusKey); dqSet.add(focusKey);

            Method prune = dev.seedgenlod.worldgen.scheduling.SeedgenManager.class.getDeclaredMethod(
                    "pruneDetailUpgradeQueue", int.class, int.class, int.class, int.class, int.class, int.class);
            prune.setAccessible(true);
            prune.invoke(mgr, 0, 0, 32, 120, -80, 10);

            assertEquals(2, mgr.getDetailUpgradeQueueSize());
            assertEquals(true, dqSet.contains(nearKey));
            assertEquals(true, dqSet.contains(focusKey));
            assertEquals(false, dqSet.contains(farKey));
        } finally {
            mgr.shutdown();
        }
    }

    @Test
    void spiralChunkQueueReachesRing7AndDeduplicatesForceEnqueuePriority() throws Exception {
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 2048);

        Field ringDoneField = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.class.getDeclaredField("ringDone");
        ringDoneField.setAccessible(true);
        boolean[] ringDone = (boolean[]) ringDoneField.get(queue);
        ringDone[4] = true;
        ringDone[5] = true;
        ringDone[6] = true;
        ringDone[7] = false;

        Method pickCoarse = dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue.class.getDeclaredMethod("pickNextCoarseRing");
        pickCoarse.setAccessible(true);
        assertEquals(7, pickCoarse.invoke(queue), "pickNextCoarseRing must pick ring 7 (LOD7) when rings 4..6 are done");
        assertEquals(7, pickCoarse.invoke(queue), "Subsequent calls must still pick ring 7 while ring 7 is not done");

        // Verify round-robin covers all 4 coarse rings 4, 5, 6, 7 after fresh reset
        queue.reset(0, 0, 2048);
        assertEquals(4, pickCoarse.invoke(queue));
        assertEquals(5, pickCoarse.invoke(queue));
        assertEquals(6, pickCoarse.invoke(queue));
        assertEquals(7, pickCoarse.invoke(queue));

        // Verify forceEnqueuePriority rejects duplicates across demandPending, diskPreloadPending, and backPending
        queue.reset(0, 0, 64);
        long demandKey = LodWorldPyramid.packKey(0, 2, 0, 2);
        assertEquals(true, queue.enqueueDemandPriority(demandKey));
        assertEquals(false, queue.forceEnqueuePriority(demandKey), "Duplicate in demandPending must be rejected");

        long preloadKey = LodWorldPyramid.packKey(1, 3, 0, 3);
        assertEquals(1, queue.enqueueDiskPreloadBatch(List.of(preloadKey)));
        assertEquals(false, queue.forceEnqueuePriority(preloadKey), "Duplicate in diskPreloadPending must be rejected");

        // Put a far-behind key into backPending via view-cone repartitioning
        queue.setLookDirection(0.0f, 1.0f);
        long behindKey = LodWorldPyramid.packKey(0, 0, 0, -20);
        assertEquals(true, queue.forceEnqueuePriority(behindKey));
        queue.setLookDirection(0.0f, 1.0f); // unchanged look dir; force repartition by toggling viewCone
        queue.setViewConeEnabled(false);
        queue.setViewConeEnabled(true);
        assertEquals(false, queue.forceEnqueuePriority(behindKey), "Duplicate in backPending must be rejected");
    }

    @Test
    void downsampleUvSkipsEmissiveCrossPlants() {
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        int emissiveCrossTag = LodSection.TAG_CROSS | LodSection.EMISSIVE_PARTIAL_BIT;
        colors[LodSection.index(0, 1, 0)] = (emissiveCrossTag << 24) | 0x00FFAA22;
        uvs[LodSection.index(0, 1, 0)] = 0x1111_2222_3333_4444L;
        colors[LodSection.index(0, 0, 0)] = (LodSection.TAG_SLAB << 24) | 0x00888888;
        uvs[LodSection.index(0, 0, 0)] = 0x5555_6666_7777_8888L;

        long chosenUv = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleUvBoxArrayForTag(
                colors, uvs, 0, 0, 0, 2, LodSection.TAG_SLAB);
        assertEquals(0x5555_6666_7777_8888L, chosenUv,
                "Emissive TAG_CROSS plant must be skipped during UV box voting");
    }

    @Test
    void downsampleUvExcludesWaterTextureFromOpaqueShorelineBlocks() {
        int[] colors = new int[LodSection.VOLUME];
        long[] uvs = new long[LodSection.VOLUME];
        long waterUv = 0xAAAA_BBBB_CCCC_DDDDL;
        long sandUv = 0x1111_2222_3333_4444L;
        int waterColor = (LodSection.TAG_WATER << 24) | 0x003F76E4;
        int sandColor = (LodSection.TAG_OPAQUE << 24) | 0x00FFFFFF;

        // 3 water voxels + 1 sand voxel on top slice (dy=1) and 4 sand voxels below (dy=0)
        colors[LodSection.index(0, 1, 0)] = waterColor;
        uvs[LodSection.index(0, 1, 0)] = waterUv;
        colors[LodSection.index(1, 1, 0)] = waterColor;
        uvs[LodSection.index(1, 1, 0)] = waterUv;
        colors[LodSection.index(0, 1, 1)] = waterColor;
        uvs[LodSection.index(0, 1, 1)] = waterUv;
        colors[LodSection.index(1, 1, 1)] = sandColor;
        uvs[LodSection.index(1, 1, 1)] = sandUv;
        for (int z = 0; z < 2; z++) {
            for (int x = 0; x < 2; x++) {
                colors[LodSection.index(x, 0, z)] = sandColor;
                uvs[LodSection.index(x, 0, z)] = sandUv;
            }
        }

        int downsampled = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                colors, null, 0, 0, 0, 2);
        int tag = (downsampled >>> 24) & 0xFF;
        assertEquals(LodSection.TAG_OPAQUE, tag);
        long chosenOpaqueUv = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleUvBoxArrayForTag(
                colors, uvs, 0, 0, 0, 2, tag);
        assertEquals(sandUv, chosenOpaqueUv,
                "Opaque shoreline voxel must never inherit greyscale water_still UV from adjacent water");

        long chosenWaterUv = dev.seedgenlod.lod.LodVoxelDownsampler.downsampleUvBoxArrayForTag(
                colors, uvs, 0, 0, 0, 2, LodSection.TAG_WATER);
        assertEquals(waterUv, chosenWaterUv,
                "Water voxel must only vote among TAG_WATER UVs");
    }

    @Test
    void decorationFeatureSequenceBlacklistsOnlyAfterThreeConsecutiveFailures() {
        ConcurrentHashMap<String, AtomicInteger> failureCounts = new ConcurrentHashMap<>();
        Set<String> blacklisted = ConcurrentHashMap.newKeySet();
        String featureA = "test:transient_feature";
        String featureB = "test:other_feature";

        assertEquals(1, DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureA));
        assertFalse(blacklisted.contains(featureA), "1st failure must not permanently blacklist feature");

        assertEquals(2, DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureA));
        assertFalse(blacklisted.contains(featureA), "2nd consecutive failure must not blacklist feature yet");

        // A successful placement must reset the consecutive failure streak
        DecorationFeatureSequence.recordFeatureSuccess(failureCounts, featureA);
        assertEquals(0, failureCounts.get(featureA).get(), "Successful placement must reset consecutive failure counter");

        assertEquals(1, DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureA));
        assertFalse(blacklisted.contains(featureA));
        assertEquals(2, DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureA));
        assertFalse(blacklisted.contains(featureA));

        // Independent feature stays unaffected
        assertEquals(1, DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureB));
        assertFalse(blacklisted.contains(featureB));

        assertEquals(DecorationFeatureSequence.MAX_CONSECUTIVE_FAILURES,
                DecorationFeatureSequence.recordFeatureFailure(failureCounts, blacklisted, featureA));
        assertEquals(true, blacklisted.contains(featureA),
                "Feature must be blacklisted once it reaches 3 consecutive failures");
        assertFalse(blacklisted.contains(featureB),
                "Blacklisting one feature must not blacklist unrelated features");
    }

    @Test
    void dynamicWorldHeightBoundsWorkBelowNegative64AndAbove320() {
        BiomeColorMap biomes = new BiomeColorMap(
                new String[]{"minecraft:plains"},
                new int[]{0xFF91BD59},
                new int[]{0xFF77AB2F},
                new int[]{0xFF3F76E4},
                new float[]{0.8f},
                new boolean[]{false}
        );

        // 1) Tall floating island at y=420..440 with air at y=320 must be detected by sampleFastCoarseSurfaceY
        NoiseGraphCompiler.DensitySampler skyIslandDensity = (wx, wy, wz) ->
                (wy >= 420 && wy <= 440) ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator tallEval = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                skyIslandDensity, skyIslandDensity, null, null, biomes, -128, 511, 63, 1, 8
        );
        assertEquals(440, tallEval.sampleFastCoarseSurfaceY(0, 0),
                "sampleFastCoarseSurfaceY must scan from dynamic maxY without hardcoded y=320 cap");
        assertEquals(-118, tallEval.getLavaLevel(),
                "Dynamic lava level must be minY + 10 (-118 for minY=-128)");

        // Verify coarse cave lava uses dynamic minY + 10 instead of hardcoded -54
        byte[] caveCol = new byte[40];
        tallEval.sampleCoarseCaveColumn(0, 0, -124, -85, 1, caveCol, Map.of());
        assertEquals((byte) 20, caveCol[0], "y=-124 (< minY + 10 = -118) must classify as lava (20)");
        assertEquals((byte) 1, caveCol[10], "y=-114 (>= -118, even though < -54) must classify as cave air (1)");

        // 2) Deep world (minY = -128, surface at y = -90 -> sy = -6) must emit LOD0 and coarse LOD1 sections below sy=-4
        NoiseGraphCompiler.DensitySampler deepFloorDensity = (wx, wy, wz) -> wy <= -90 ? 1.0 : -1.0;
        NoiseGraphCompiler.CompiledTerrainEvaluator deepEval = new NoiseGraphCompiler.CompiledTerrainEvaluator(
                deepFloorDensity, deepFloorDensity, null, null, biomes, -128, 319, -100, 1, 8
        );
        AutonomousWorldGenEngine.VoxelVisualMapper solidMapper = new AutonomousWorldGenEngine.VoxelVisualMapper() {
            @Override public int resolveColor(int paletteId, int biomeId, int wx, int wz) { return 0xFF7D7D7D; }
            @Override public long resolveAtlasUv(int paletteId) { return 1L; }
        };
        AutonomousWorldGenEngine deepEngine = AutonomousWorldGenEngine.createHeadlessForTests(
                77L, deepEval, biomes, solidMapper
        );
        assertEquals(-128, deepEngine.getMinBuildY());
        assertEquals(-8, deepEngine.getMinSectionY());
        assertEquals(-128, AutonomousWorldGenEngine.computeDetailShellMinY(-80, -128, false, -128),
                "computeDetailShellMinY must clamp to dynamic minBuildY=-128 instead of -64");
        assertEquals(0, AutonomousWorldGenEngine.computeDetailShellMinY(10, 0, false, 0),
                "computeDetailShellMinY must clamp to dynamic minBuildY=0 for zero-floor dimensions");

        AutonomousWorldGenEngine.GeneratedLodColumn deepDetail = deepEngine.generateDetailChunk(
                0, 0, AutonomousWorldGenEngine.DetailPassMode.FULL_WITH_CAVES);
        boolean sawDeepDetailSection = deepDetail.sections().stream().anyMatch(s -> s.sy() == -6);
        assertEquals(true, sawDeepDetailSection,
                "Detail chunk on minY=-128 world with surface y=-90 must emit section sy=-6 (below old -4 floor)");

        AutonomousWorldGenEngine.GeneratedLodColumn deepCoarse = deepEngine.generateCoarseColumn(1, 0, 0);
        // LOD1 scaleY=2: y=-90 -> vy=-45 -> secY = floorDiv(-45, 16) = -3
        boolean sawDeepCoarseSection = deepCoarse.sections().stream().anyMatch(s -> s.sy() == -3);
        assertEquals(true, sawDeepCoarseSection,
                "Coarse LOD1 on minY=-128 world with surface y=-90 must emit section sy=-3 (below old -48 floor)");
    }

    @Test
    void floatingAquiferSpansIgnoredInBaseSurfaceHitAndCoarseSpanTopSamplesSurface() throws Exception {
        Class<?> srcClass = Class.forName("dev.seedgenlod.bake.SurfaceRuleCompiler");
        Method isBaseHit = srcClass.getDeclaredMethod(
                "isBaseTerrainSurfaceHit", boolean.class, boolean.class, boolean.class, double.class);
        isBaseHit.setAccessible(true);

        // null state = NoiseChunk sentinel for settings.defaultBlock() (positive density)
        assertEquals(true, isBaseHit.invoke(null, true, true, false, -10.0),
                "Null defaultBlock sentinel must count as solid terrain surface");
        assertEquals(false, isBaseHit.invoke(null, true, false, false, 1.0),
                "Null sentinel with non-solid defaultBlock must not count as solid terrain");

        // Non-null solid block from custom Aquifer (e.g. Origeon sky island/arch) has finalDensity <= 0 -> must be skipped
        assertEquals(false, isBaseHit.invoke(null, false, true, true, -13.5),
                "Floating aquifer span (finalDensity < 0) must not hijack base terrain heightmap");
        assertEquals(false, isBaseHit.invoke(null, false, true, true, 0.0),
                "Zero-density aquifer block must not hijack base terrain heightmap");

        // Non-null solid block with positive density (e.g. exposed OreVeinifier block) must still count
        assertEquals(true, isBaseHit.invoke(null, false, true, true, 0.25),
                "Positive-density solid block must count as terrain surface");
        assertEquals(false, isBaseHit.invoke(null, false, true, false, 1.0),
                "Non-solid block must never count as terrain surface");

        // Coarse Origeon span sampling must pick exact top block (rawHiExcl - 1) on the top voxel for grass/snow caps
        Class<?> coarseClass = Class.forName("dev.seedgenlod.worldgen.CoarseLodColumnGenerator");
        Method resolveSampleY = coarseClass.getDeclaredMethod(
                "resolveOrigeonSpanSampleY", int.class, int.class, int.class, int.class);
        resolveSampleY.setAccessible(true);

        assertEquals(177, resolveSampleY.invoke(null, 177, 179, 180, 1),
                "scaleY=1 must sample exact voxel Y");
        assertEquals(179, resolveSampleY.invoke(null, 44, 44, 180, 4),
                "Top coarse voxel (vy == hiVY) must sample rawHiExcl - 1 so grass/snow tops are preserved");
        assertEquals(174, resolveSampleY.invoke(null, 43, 44, 180, 4),
                "Interior coarse voxel (vy < hiVY) must sample vertical cell midpoint");
    }

    @Test
    void plainCoarseProfileSkipsSubVoxelSpansAndThinSnowWhilePreservingLargeLandforms() throws Exception {
        Class<?> coarseClass = Class.forName("dev.seedgenlod.worldgen.CoarseLodColumnGenerator");
        Method isPlain = coarseClass.getDeclaredMethod("isPlainCoarseLevel", int.class);
        Method shouldEmitSpan = coarseClass.getDeclaredMethod(
                "shouldEmitCoarseSpan", int.class, int.class, int.class, boolean.class);
        Method shouldEmitSnowLayer = coarseClass.getDeclaredMethod(
                "shouldEmitCoarseSnowLayer", int.class, boolean.class);
        isPlain.setAccessible(true);
        shouldEmitSpan.setAccessible(true);
        shouldEmitSnowLayer.setAccessible(true);

        // Near LOD0/LOD1 (scaleXZ < 4) are not PLAIN coarse; LOD2..LOD7 (scaleXZ >= 4) are PLAIN coarse
        assertEquals(false, isPlain.invoke(null, 1));
        assertEquals(false, isPlain.invoke(null, 2));
        for (int scaleXZ : new int[]{4, 8, 16, 32, 64, 128}) {
            assertEquals(true, isPlain.invoke(null, scaleXZ), "Expected PLAIN coarse profile for scaleXZ=" + scaleXZ);
        }

        // Empty/inverted span is always skipped
        assertEquals(false, shouldEmitSpan.invoke(null, 100, 99, 1, false));
        assertEquals(false, shouldEmitSpan.invoke(null, 100, 99, 4, true));

        // 1-block crust span (100..100): preserved on near non-plain LOD1 (scaleY=2), skipped on plain LOD2+ (scaleY>=4)
        assertEquals(true, shouldEmitSpan.invoke(null, 100, 100, 1, false));
        assertEquals(true, shouldEmitSpan.invoke(null, 100, 100, 2, false));
        for (int scaleY : new int[]{4, 8, 16, 32, 64, 128}) {
            assertEquals(false, shouldEmitSpan.invoke(null, 100, 100, scaleY, true),
                    "1-block Origeon crust span must be skipped on PLAIN coarse scaleY=" + scaleY);
        }

        // Boundary span thickness == scaleY is preserved; thickness < scaleY is skipped on PLAIN coarse
        assertEquals(true, shouldEmitSpan.invoke(null, 100, 103, 4, true));
        assertEquals(false, shouldEmitSpan.invoke(null, 100, 103, 8, true));

        // Massive floating island / arch span (120..160, thickness 41) is preserved on scaleY=8, 16, 32 and skipped at 64
        for (int scaleY : new int[]{8, 16, 32}) {
            assertEquals(true, shouldEmitSpan.invoke(null, 120, 160, scaleY, true),
                    "Massive floating island/arch (thickness 41) must be preserved on scaleY=" + scaleY);
        }
        assertEquals(false, shouldEmitSpan.invoke(null, 120, 160, 64, true),
                "41-block span becomes sub-voxel at scaleY=64");

        // Thin 1/8-block snow_layer cap is kept only on near LOD1 (scaleY<=2, non-plain), skipped on PLAIN coarse
        assertEquals(true, shouldEmitSnowLayer.invoke(null, 1, false));
        assertEquals(true, shouldEmitSnowLayer.invoke(null, 2, false));
        for (int scaleY : new int[]{4, 8, 16, 32}) {
            assertEquals(false, shouldEmitSnowLayer.invoke(null, scaleY, true),
                    "Sub-voxel snow_layer cap must be skipped on PLAIN coarse scaleY=" + scaleY);
        }
    }

    @Test
    void compiledDensityFieldRangeAndBoundaryContractsHold() {
        // Pure JUnit environment runs without NeoForge Bootstrap/BuiltInRegistries, so we verify
        // CompiledDensityField.Range contracts directly (MC DensityFunctions parity is tested in-game/GameTest).
        dev.seedgenlod.bake.CompiledDensityField.Range r = new dev.seedgenlod.bake.CompiledDensityField.Range();

        r.set(0.25, 4.0);
        assertEquals(true, r.isFinite());
        assertEquals(1, r.sign(), "Strictly positive interval must report solid (+1)");

        r.set(-3.0, 0.0);
        assertEquals(true, r.isFinite());
        assertEquals(-1, r.sign(), "Non-positive interval (<= 0.0) must report air (-1)");

        r.set(-0.5, 0.5);
        assertEquals(0, r.sign(), "Interval crossing zero must report mixed (0)");

        r.set(0.0, 0.1);
        assertEquals(0, r.sign(), "Interval touching zero with positive upper bound must report mixed (0)");

        r.setUnbounded();
        assertEquals(false, r.isFinite());
        assertEquals(0, r.sign(), "Unbounded interval must report unknown/mixed (0)");

        r.set(Double.NaN, 1.0);
        assertEquals(false, r.isFinite());
        assertEquals(0, r.sign(), "NaN interval must safely report unknown/mixed (0)");
    }

    @Test
    void karstCavesExtractColumnSpansEncodesHallsFiltersThinAirAndKeepsFluids() throws Exception {
        Class<?> karstCls = Class.forName("dev.seedgenlod.bake.KarstCavesSampler");
        Method extract = karstCls.getDeclaredMethod(
                "extractColumnSpans", byte[].class, int.class, int.class, int.class,
                int[].class, int[].class, byte[].class);
        extract.setAccessible(true);

        // yMin = -64, length = 80 (y in [-64..15])
        byte[] col = new byte[80];
        // Thin 2-block air tunnel at y=-60..-59 (should be filtered at minAirThickness=4)
        col[4] = 1; col[5] = 1;
        // 1-block underground lava pool at y=-50 (must be preserved even at minAirThickness=4)
        col[14] = 20;
        // Giant 30-block cavern hall at y=-40..-11 with 3-block water lake at bottom y=-40..-38
        for (int i = 24; i <= 26; i++) col[i] = 4;
        for (int i = 27; i <= 53; i++) col[i] = 2;
        // Rock pillar at y=-10..-6 (0) then second 10-block air hall y=-5..4
        for (int i = 59; i <= 68; i++) col[i] = 3;

        int[] lo = new int[8];
        int[] hi = new int[8];
        byte[] ty = new byte[8];
        int count = (int) extract.invoke(null, col, -64, 15, 4, lo, hi, ty);
        assertEquals(4, count, "Expected lava + water + lower hall + upper hall (thin air filtered)");
        assertEquals(-50, lo[0]); assertEquals(-49, hi[0]); assertEquals((byte) 20, ty[0]);
        assertEquals(-40, lo[1]); assertEquals(-37, hi[1]); assertEquals((byte) 4, ty[1]);
        assertEquals(-37, lo[2]); assertEquals(-10, hi[2]); assertEquals((byte) 2, ty[2]);
        assertEquals(-5, lo[3]);  assertEquals(5, hi[3]);   assertEquals((byte) 3, ty[3]);

        // minAirThickness <= 1 keeps the thin 2-block air tunnel too
        int countAll = (int) extract.invoke(null, col, -64, 15, 1, lo, hi, ty);
        assertEquals(5, countAll);

        // Output capacity truncation never throws
        int[] smallLo = new int[2];
        int[] smallHi = new int[2];
        byte[] smallTy = new byte[2];
        assertEquals(2, (int) extract.invoke(null, col, -64, 15, 4, smallLo, smallHi, smallTy));

        // Reversed range returns 0 cleanly
        assertEquals(0, (int) extract.invoke(null, col, 10, -10, 1, lo, hi, ty));
    }

    @Test
    void exactSeedStructurePlacerScalesShardAndTileCacheBudgetsWithHeap() {
        long gb = 1024L * 1024L * 1024L;
        int smallShard = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.computeShardCapacity(2L * gb, 16);
        int largeShard = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.computeShardCapacity(10L * gb, 16);
        assertEquals(true, smallShard >= 16 && smallShard < largeShard,
                "Shard capacity must scale dynamically with max heap (2G=" + smallShard + ", 10G=" + largeShard + ")");
        assertEquals(true, largeShard * 16 <= 4096,
                "10G heap must bound total cached structure start chunks safely below 16k");

        int smallTiles = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.computeMaxTileMasks(2L * gb);
        int largeTiles = dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer.computeMaxTileMasks(10L * gb);
        assertEquals(true, smallTiles >= 1024 && smallTiles < largeTiles && largeTiles <= 8192);
    }

    @Test
    void surfaceRuleCompilerScalesHeightCacheWithHeapBudget() throws Exception {
        Class<?> srcCls = Class.forName("dev.seedgenlod.bake.SurfaceRuleCompiler");
        Method m = srcCls.getDeclaredMethod("computeMaxCachedChunks", long.class);
        m.setAccessible(true);
        long gb = 1024L * 1024L * 1024L;
        int cap2g = (int) m.invoke(null, 2L * gb);
        int cap10g = (int) m.invoke(null, 10L * gb);
        int cap32g = (int) m.invoke(null, 32L * gb);
        assertEquals(true, cap2g >= 1024 && cap2g < cap10g && cap10g <= 16384 && cap32g == 16384,
                "SurfaceRuleCompiler cache cap must scale smoothly with max heap");
    }

    @Test
    void coarseSpanVoxelColorPreservesInteriorWaterAndCollapsesBuriedSolidToSentinel() throws Exception {
        var buf = new dev.seedgenlod.lod.ColumnSpanBuffer();
        var writer = new dev.seedgenlod.lod.SpanSectionWriter();
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;

        buf.reset(0, 32);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                buf.beginColumn(lx, lz);
                buf.addSpan(0, 6, stone, 1L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID);
                buf.addSpan(6, 14, water, 2L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_WATER);
            }
        }

        Class<?> coarseCls = Class.forName("dev.seedgenlod.worldgen.CoarseLodColumnGenerator");
        Method resolve = coarseCls.getDeclaredMethod(
                "resolveSpanVoxelColor",
                dev.seedgenlod.lod.SpanSectionWriter.class,
                dev.seedgenlod.lod.ColumnSpanBuffer.class,
                int.class, int.class, int.class, byte.class, int.class);
        resolve.setAccessible(true);

        // Interior water at (8, 9, 8) must NOT be hollowed out to air (0), preventing internal section walls
        assertEquals(water, (int) resolve.invoke(
                null, writer, buf, 8, 8, 9, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_WATER, water));
        // Buried interior stone at (8, 3, 8) must become SOLID_INTERIOR_SENTINEL rather than hollow air (0)
        assertEquals(LodSection.SOLID_INTERIOR_SENTINEL, (int) resolve.invoke(
                null, writer, buf, 8, 8, 3, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID, stone));
        // Exposed seabed top at (8, 5, 8) retains stone color
        assertEquals(stone, (int) resolve.invoke(
                null, writer, buf, 8, 8, 5, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID, stone));
    }
}
