package dev.seedgenlod;

import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.FloatingIslandSkyLight;
import dev.seedgenlod.lod.LodRegionStorage;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.lod.LodWorldPyramid;
import dev.seedgenlod.lod.SvdagBrickPool;
import dev.seedgenlod.memory.OffHeapSlabArena;
import dev.seedgenlod.memory.OffHeapTracker;
import dev.seedgenlod.render.common.LodGreedyMesher;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockVisualResolver;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.scheduling.SeedgenManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;


final class LodPyramidAndQueueTest {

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
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
    void partialPropagateUpwardDoesNotEraseOrBlockCoarseColumns() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
    }

    @Test
    void downsampleNeverTurnsInteriorCliffUnderSnowIntoSkyHole() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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

        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
    }

    @Test
    void propagateUpwardCoversLevelsZeroToSevenWithoutHoles() {
        assertEquals(7, LodWorldPyramid.MAX_LOD_LEVEL);
        assertEquals(128, LodWorldPyramid.scaleXZ(7));
        assertEquals(128, LodWorldPyramid.scaleY(7));

        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
    }

    @Test
    void flyingAwayRetainsAndPropagatesCoarseLayersBehindPlayerWithoutDonutHoles() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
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
        }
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
        assertEquals(44, LodRegionStorage.FORMAT_VERSION);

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
    void tallWorldAboveY320SupportsBoundsQueriesPropagationAndDiskSave(@TempDir Path tempDir) throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            LodRegionStorage storage = new LodRegionStorage(tempDir);
            pyramid.setStorage(storage);

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            // Populate Y = 1312..1327 (sy = 82) across a 2x2 chunk block (0..1, 0..1)
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    colors[LodSection.index(x, 12, z)] = 0xFF55AA44;
                }
            }
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                            0, dx, dz,
                            List.of(new AutonomousWorldGenEngine.GeneratedSectionData(82, colors, uvs))
                    ));
                }
            }

            assertEquals(true, pyramid.hasAnyNonEmptySection(0, 0, 0),
                    "LOD0 column at sy=82 (Y=1312..1327) must be recognized as non-empty");
            assertEquals(true, pyramid.hasAllFourQuadrantsContent(1, 0, 0),
                    "LOD1 parent of sy=82 chunks must have all four quadrants populated");

            int[] yRange = pyramid.sampleColumnSurfaceYRange(0, 0, 0);
            assertNotNull(yRange, "Surface Y range at Y=1325 must not be truncated at Y=320");
            assertEquals(1312, yRange[0]);
            assertEquals(1328, yRange[1]);

            float topY = pyramid.sampleTopHeightAtWorldXZ(0, 0, 5, 5);
            assertEquals(1325.0f, topY, 0.01f, "Top height lookup must resolve above Y=320");

            // Flush to disk, reload from disk in fresh pyramid, verify sy=82 persisted cleanly
            pyramid.flushDirtyToDisk();
            try (LodWorldPyramid reloaded = new LodWorldPyramid()) {
                reloaded.setStorage(new LodRegionStorage(tempDir));
                assertEquals(true, reloaded.tryLoadColumnFromDisk(0, 0, 0));
                int[] reloadedRange = reloaded.sampleColumnSurfaceYRange(0, 0, 0);
                assertNotNull(reloadedRange);
                assertEquals(1312, reloadedRange[0]);
                assertEquals(1328, reloadedRange[1]);
            }
        }
    }

    @Test
    void deferredRegionBatchAndPartialCacheEviction(@TempDir Path tempDir) {
        // 1) Deferred TOC batching: save multiple columns in same region, verify readable before & after flushPendingTocs() + reopen
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodSection s0 = new LodSection(0, 0, 4, 0);
             LodSection s1 = new LodSection(0, 1, 4, 0);
             LodSection s2 = new LodSection(0, 2, 4, 0)) {
            s0.set(1, 1, 1, 0xFF55AA44, 10L);
            s1.set(2, 2, 2, 0xFF66BB55, 20L);
            s2.set(3, 3, 3, 0xFF77CC66, 30L);

            storage.saveColumnDeferred(0, 0, 0, List.of(s0));
            storage.saveColumnDeferred(0, 1, 0, List.of(s1));
            storage.saveColumnDeferred(0, 2, 0, List.of(s2));
            storage.deleteColumnDeferred(0, 1, 0);

            // Same storage reads in-memory TOC before flushPendingTocs()
            assertNotNull(storage.loadColumn(0, 0, 0));
            assertEquals(false, storage.hasColumn(0, 1, 0));
            assertNotNull(storage.loadColumn(0, 2, 0));

            storage.flushPendingTocs();
        }

        try (LodRegionStorage reopened = new LodRegionStorage(tempDir)) {
            List<LodSection> r0 = reopened.loadColumn(0, 0, 0);
            List<LodSection> r2 = reopened.loadColumn(0, 2, 0);
            assertNotNull(r0);
            assertNotNull(r2);
            assertEquals(false, reopened.hasColumn(0, 1, 0));
            assertEquals(0xFF55AA44, r0.get(0).get(1, 1, 1));
            assertEquals(0xFF77CC66, r2.get(0).get(3, 3, 3));
        }

        // 2) Partial FIFO cache eviction trims only oldest ~25% rather than wiping entire cache
        java.util.concurrent.ConcurrentHashMap<Long, Integer> cache = new java.util.concurrent.ConcurrentHashMap<>();
        java.util.Queue<Long> order = new java.util.concurrent.ConcurrentLinkedQueue<>();
        for (long k = 0; k < 21; k++) {
            if (cache.putIfAbsent(k, (int) k) == null) {
                NoiseGraphCompiler.recordAndTrimMap(cache, order, k, 16);
            }
        }
        assertEquals(true, cache.size() >= 12 && cache.size() <= 16,
                "Partial eviction must retain ~75% of recent hot entries instead of clearing to 0");
        assertEquals(true, cache.containsKey(20L), "Most recent key must stay hot in cache");
        assertEquals(false, cache.containsKey(0L), "Oldest keys must be evicted first");
    }

    @Test
    void farTravel600ChunksPrunesQueuesAndEvictsBeyondHorizon() {
        // 1) Smooth flight at 5 chunks/step (< 16 teleport threshold) across 600+ chunks must prune old tasks and keep generating
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 512);
        long[] polled = new long[16];
        queue.pollBatch(polled, 16);

        for (int cx = 5; cx <= 650; cx += 5) {
            queue.recenterIfMoved(cx, 0, 512);
        }
        int afterTravelPolled = queue.pollBatch(polled, 16);
        assertEquals(true, afterTravelPolled > 0,
                "SpiralChunkQueue must keep producing fresh tasks after travelling 650 chunks");
        int firstLevel = LodWorldPyramid.unpackLevel(polled[0]);
        int firstScale = 1 << firstLevel;
        int firstCenterX = LodWorldPyramid.unpackSx(polled[0]) * firstScale + (firstScale >> 1);
        assertEquals(true, Math.abs(firstCenterX - 650) <= 256,
                "Front of queue after travelling to X=650 must target nearby chunks, not stale X=0 tasks");

        // 2) Horizon eviction removes clean LOD0..LOD7 columns left behind > maxRenderChunks + margin, keeping near-player LOD7
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            LodSection farOldLod7 = pyramid.getOrCreateSection(7, -2, 0, 0);
            farOldLod7.set(2, 2, 2, 0xFF447744, 0L);
            farOldLod7.clearDirtyDisk();
            farOldLod7.clearDirtyMesh();

            LodSection nearNewLod7 = pyramid.getOrCreateSection(7, 5, 0, 0);
            nearNewLod7.set(2, 2, 2, 0xFF447744, 0L);
            nearNewLod7.clearDirtyDisk();
            nearNewLod7.clearDirtyMesh();

            var evicted = pyramid.evictBeyondRenderDistance(650, 0, 512);
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(7, -2, 0, 0)),
                    "LOD7 far behind (>512 chunks from player at 650) must be evicted");
            assertNull(pyramid.getSection(7, -2, 0, 0));
            assertNotNull(pyramid.getSection(7, 5, 0, 0),
                    "LOD7 covering current horizon near X=650 must stay resident");
        }

        // 3) LodQuadTree prunes old LOD7 subtrees beyond render distance
        dev.seedgenlod.lod.LodQuadTree qt = new dev.seedgenlod.lod.LodQuadTree();
        qt.setColumnGpuReady(7, -5, 0, true);
        qt.setColumnGpuReady(7, 5, 0, true);
        int pruned = qt.pruneBeyondDistance(650 * 16.0, 0.0, 512 * 16.0f);
        assertEquals(true, pruned >= 1, "Far-behind LOD7 subtree must be pruned from QuadTree");
        assertNull(qt.getNode(7, -5, 0));
        assertNotNull(qt.getNode(7, 5, 0));
    }

    @Test
    void interiorPropagationSkipsUnnecessaryNeighborRemesh() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Prepare neighbor LOD1 at (1, 0, 0) and clean its dirty flags
            LodSection neighborLod1 = pyramid.getOrCreateSection(1, 1, 0, 0);
            neighborLod1.set(0, 4, 0, 0xFF777777, 10L);
            pyramid.drainDirtyMeshKeys(64);
            assertEquals(0, pyramid.getDirtyMeshCount());

            // Populate interior of LOD0 (0, 0, 0) at local (4..7, 4..5, 4..7) -> maps into LOD1 (0,0,0) interior (2..3)
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            for (int y = 4; y <= 5; y++) {
                for (int z = 4; z <= 7; z++) {
                    for (int x = 4; x <= 7; x++) {
                        colors[LodSection.index(x, y, z)] = 0xFF55AA44;
                    }
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(0, colors, uvs))
            ));
            var dirtyAfterInterior = pyramid.drainDirtyMeshKeys(64);
            assertEquals(false, dirtyAfterInterior.contains(LodWorldPyramid.packKey(1, 1, 0, 0)),
                    "Interior-only LOD1 update must NOT force neighbor LOD1 (1, 0, 0) to re-mesh");

            // Now populate LOD0 (1, 0, 0) at x=14..15 -> maps into LOD1 (0,0,0) border x=15 -> neighbor LOD1 (1, 0, 0) MUST re-mesh
            int[] borderColors = new int[LodSection.VOLUME];
            for (int y = 4; y <= 5; y++) {
                for (int z = 4; z <= 5; z++) {
                    borderColors[LodSection.index(14, y, z)] = 0xFF55AA44;
                    borderColors[LodSection.index(15, y, z)] = 0xFF55AA44;
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 1, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(0, borderColors, uvs))
            ));
            var dirtyAfterBorder = pyramid.drainDirtyMeshKeys(64);
            assertEquals(true, dirtyAfterBorder.contains(LodWorldPyramid.packKey(1, 1, 0, 0)),
                    "Border LOD1 change at x=15 must dirty adjacent neighbor LOD1 (1, 0, 0)");
        }
    }

    @Test
    void deferredDenseStagingMeshesWithoutEagerSvdagPackAndCompactsCleanly() {
        long baselineUsed = OffHeapTracker.getUsedBytes();
        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, true);
             LodWorldPyramid pyramid = new LodWorldPyramid(pool)) {

            int stone = (LodSection.TAG_OPAQUE << 24) | 0x007A7A7A;
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            Arrays.fill(colors, stone);
            Arrays.fill(uvs, 0x0001000200030004L);

            LodSection direct = new LodSection(pool, 0, 2, 4, 2);
            direct.fillFromArrayDeferred(colors, uvs, null, null, false);
            assertEquals(true, direct.hasDenseStaging());
            assertEquals(true, direct.collapseInterior(), "Deferred section must collapse interior rock in place");
            assertEquals(0L, arena.getUsedBytes(), "Deferred staging must allocate zero off-heap SVDAG bytes until commit");
            assertEquals(LodSection.SOLID_INTERIOR_SENTINEL, direct.get(8, 8, 8));
            assertEquals(stone, direct.get(0, 0, 0));

            direct.clearDirtyMesh();
            LodGreedyMesher.SectionMeshData stagedMesh = LodGreedyMesher.mesh(direct);
            assertEquals(true, stagedMesh.quadCount() >= 6);
            assertEquals(true, direct.commitDenseToSvdag());
            assertEquals(false, direct.hasDenseStaging());
            assertEquals(false, direct.isDirtyMesh(), "commitDenseToSvdag must preserve clean dirtyMesh state");
            assertEquals(true, arena.getUsedBytes() > 0L, "commitDenseToSvdag must compact into off-heap SVDAG pool");
            LodGreedyMesher.SectionMeshData packedMesh = LodGreedyMesher.mesh(direct);
            assertEquals(stagedMesh.quadCount(), packedMesh.quadCount());
            assertEquals(0x0001000200030004L, direct.getAtlasUv(0, 0, 0));
            direct.close();

            int[] lod0Colors = colors.clone();
            long[] lod0Uvs = uvs.clone();
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, lod0Colors, lod0Uvs))
            ));
            LodSection ingested = pyramid.getSection(0, 0, 4, 0);
            assertNotNull(ingested);
            assertEquals(true, ingested.hasDenseStaging(), "Autonomous LOD0 ingest should stage dense arrays cleanly");
            assertNotNull(pyramid.getSection(1, 0, 2, 0), "LOD1 parent must still receive propagated voxels from staged LOD0");
            assertEquals(true, ingested.commitDenseToSvdag());
            assertEquals(false, ingested.hasDenseStaging());
        }
        assertEquals(baselineUsed, OffHeapTracker.getUsedBytes(), "All staged and committed sections must release cleanly");
    }

    @Test
    void smartDeltaIngestSkipsUnchangedSeedgenAndAppliesDungeonDiff() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int grass = (LodSection.TAG_OPAQUE << 24) | 0x00448833;
            int dungeonCobble = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00525252;
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    colors[LodSection.index(x, 4, z)] = grass;
                    uvs[LodSection.index(x, 4, z)] = 100L;
                }
            }

            // 1) Initial seedgen chunk populates LOD0..LOD1; drain dirty queues to establish clean baseline
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors.clone(), uvs.clone()))
            ));
            LodSection sec = pyramid.getSection(0, 0, 4, 0);
            assertNotNull(sec);
            assertEquals(true, sec.matchesVoxels(colors, uvs, null, null),
                    "Dense staged seedgen section must match identical incoming chunk voxels");
            pyramid.drainDirtyMeshKeys(64);
            sec.clearDirtyMesh();
            sec.clearDirtyDisk();
            assertEquals(0, pyramid.getDirtyMeshCount());
            assertEquals(LodSection.ORIGIN_SEEDGEN, sec.getOriginFlags());
            assertEquals(0L, sec.getRevision());

            Field ingestorField = LodWorldPyramid.class.getDeclaredField("ingestor");
            ingestorField.setAccessible(true);
            Object ingestor = ingestorField.get(pyramid);
            Method applySection = ingestor.getClass().getDeclaredMethod(
                    "applyPopulatedSectionOnIngest",
                    long.class, int.class, int.class, int.class, long.class,
                    boolean.class, int[].class, long[].class, int[].class, int[].class);
            applySection.setAccessible(true);

            long key0 = LodWorldPyramid.packKey(0, 0, 4, 0);
            long colKey0 = LodWorldPyramid.packKey(0, 0, 0, 0);

            // 2) Real client chunk with identical voxels skips SVDAG re-pack, mesh dirtying, disk flush & LOD propagation
            boolean unchangedResult = (boolean) applySection.invoke(
                    ingestor, key0, 0, 4, 0, colKey0, true,
                    colors.clone(), uvs.clone(), new int[LodSection.VOLUME], null);
            assertFalse(unchangedResult, "Identical seedgen section must skip redundant real-chunk update");
            assertEquals(0, pyramid.getDirtyMeshCount());
            assertFalse(sec.isDirtyMesh());
            assertFalse(sec.isDirtyDisk());
            assertEquals(0L, sec.getRevision());
            assertEquals(LodSection.ORIGIN_SEEDGEN, sec.getOriginFlags());

            // 3) Real client chunk with added dungeon/build blocks updates LOD0 to ORIGIN_AUTHORED and propagates to LOD1..7
            int[] dungeonColors = colors.clone();
            long[] dungeonUvs = uvs.clone();
            int[] dungeonSubs = new int[LodSection.VOLUME];
            int[] dungeonBids = new int[LodSection.VOLUME];
            for (int y = 4; y <= 5; y++) {
                for (int z = 4; z <= 5; z++) {
                    for (int x = 4; x <= 5; x++) {
                        int idx = LodSection.index(x, y, z);
                        dungeonColors[idx] = dungeonCobble;
                        dungeonUvs[idx] = 200L;
                    }
                }
            }
            dungeonSubs[LodSection.index(4, 5, 4)] = 0x11223344;
            dungeonBids[LodSection.index(4, 5, 4)] = 77;
            assertFalse(sec.matchesVoxels(dungeonColors, dungeonUvs, dungeonSubs, dungeonBids));

            boolean changedResult = (boolean) applySection.invoke(
                    ingestor, key0, 0, 4, 0, colKey0, true,
                    dungeonColors, dungeonUvs, dungeonSubs, dungeonBids);
            assertEquals(true, changedResult, "Chunk containing dungeon/structure diff must update LOD0 and pyramid");
            assertEquals(LodSection.ORIGIN_AUTHORED, sec.getOriginFlags());
            assertEquals(1L, sec.getRevision());
            assertEquals(true, sec.isDirtyMesh());
            assertEquals(true, sec.isDirtyDisk());
            assertEquals(true, sec.matchesVoxels(dungeonColors, dungeonUvs, dungeonSubs, dungeonBids));
            var dirtyAfterDiff = pyramid.drainDirtyMeshKeys(64);
            assertEquals(true, dirtyAfterDiff.contains(LodWorldPyramid.packKey(1, 0, 2, 0)),
                    "Dungeon/build diff must propagate upward into parent LOD1");
        }
    }

    @Test
    void regressionGrowCopyBytesAndDirtyMeshPriority() {
        // 1) LodGpuArena growSectionBuffers must never read past oldCapacity even when sectionCount == oldCapacity + 1
        long maxOldBytes = 16384L * 48L;
        assertEquals(maxOldBytes,
                dev.seedgenlod.render.common.LodGpuArena.computeSectionCopyBytes(16384, 16385),
                "Grow copy size must clamp to oldCapacity so glCopyBufferSubData never raises GL_INVALID_VALUE");

        // 2) LodWorldPyramid.drainDirtyMeshKeys prioritizes covering coarse LOD7/LOD4 near player over outer LOD0s
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setPriorityCenterChunk(-9, -11);
            LodSection outerLod0 = pyramid.getOrCreateSection(0, 12, 4, 12);
            outerLod0.set(1, 1, 1, 0xFF448833, 1L);
            pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 12, 4, 12));
            LodSection coveringLod7 = pyramid.getOrCreateSection(7, -1, 0, -1);
            coveringLod7.set(1, 1, 1, 0xFF557744, 2L);
            pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(7, -1, 0, -1));
            LodSection coveringLod4 = pyramid.getOrCreateSection(4, -1, 0, -1);
            coveringLod4.set(1, 1, 1, 0xFF557744, 3L);
            pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(4, -1, 0, -1));

            var drained = pyramid.drainDirtyMeshKeys(2);
            assertEquals(2, drained.size());
            assertEquals(true, drained.contains(LodWorldPyramid.packKey(7, -1, 0, -1)),
                    "Covering LOD7 parent around player must drain immediately in nearest bucket");
            assertEquals(true, drained.contains(LodWorldPyramid.packKey(4, -1, 0, -1)),
                    "Covering LOD4 around player must not starve behind outer LOD0 sections");
        }
    }

    @Test
    void demandOrPreloadCheckDoesNotStarveOnBackgroundSpirals() {
        dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue queue =
                new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        queue.reset(0, 0, 128);
        assertEquals(false, queue.hasDemandOrPreloadWork(),
                "Fresh queue with only background spiral generation must not block Pass-2 upgrades");

        long demandKey = LodWorldPyramid.packKey(1, 5, 0, 5);
        assertEquals(true, queue.enqueueDemandPriority(demandKey));
        assertEquals(true, queue.hasDemandOrPreloadWork(),
                "Active viewport demand task must report urgent work");

        long[] batch = new long[1];
        assertEquals(1, queue.pollBatch(batch, 1));
        assertEquals(demandKey, batch[0]);
        assertEquals(false, queue.hasDemandOrPreloadWork(),
                "Once viewport demand drains, Pass-2 detail upgrades must be permitted alongside spirals");
    }

    @Test
    void invisibleBlockLightPropagatesAcrossSectionBoundariesAndCoarseLods() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            LodSection litCenter = pyramid.getOrCreateSection(0, 0, 0, 0);
            LodSection caveFloorWest = pyramid.getOrCreateSection(0, -1, 0, 0);

            // Place cave walls in (-1, 0, 0) along x=15 with zero emissive blocks inside, and invisible light
            // in (0, 0, 0) along air boundary x=0 (mimicking LightLayer.BLOCK from Blocks.LIGHT).
            int[] floorColors = new int[LodSection.VOLUME];
            long[] floorUvs = new long[LodSection.VOLUME];
            for (int y = 2; y <= 6; y++) {
                for (int z = 4; z <= 8; z++) {
                    floorColors[LodSection.index(15, y, z)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00585858;
                    floorUvs[LodSection.index(15, y, z)] = 10L;
                }
            }
            caveFloorWest.fillFromArray(floorColors, floorUvs);

            int[] airNeighborColors = new int[LodSection.VOLUME];
            long[] airNeighborUvs = new long[LodSection.VOLUME];
            airNeighborColors[LodSection.index(8, 2, 8)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00404040;
            airNeighborUvs[LodSection.index(8, 2, 8)] = 10L;
            litCenter.fillFromArray(airNeighborColors, airNeighborUvs);
            byte[] invisibleBl = new byte[LodSection.VOLUME];
            invisibleBl[LodSection.index(0, 4, 6)] = 11; // light level 11 in adjacent chunk air
            litCenter.setBlockLightGrid(invisibleBl);

            LodSection[] neighbors = new LodSection[6];
            neighbors[LodGreedyMesher.FACE_POS_X] = litCenter;
            LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(caveFloorWest, neighbors);
            boolean sawInvisibleLitFace = false;
            for (int q = 0; q < mesh.quadCount(); q++) {
                int w0 = mesh.packedQuads()[q * 4];
                int face = (w0 >>> 20) & 0x7;
                int tag = (mesh.packedQuads()[q * 4 + 1] >>> 24) & 0xFF;
                if (face == LodGreedyMesher.FACE_POS_X && tag == 0xEB) {
                    sawInvisibleLitFace = true;
                }
            }
            assertEquals(true, sawInvisibleLitFace,
                    "Cave wall bordering adjacent section air with blockLight=11 must emit 0xEB blocklight tag");

            // Verify upward propagation to LOD1 preserves invisible blockLight in parent LOD1 section
            Field ingF = LodWorldPyramid.class.getDeclaredField("ingestor");
            ingF.setAccessible(true);
            Object ing = ingF.get(pyramid);
            Method applyLit = ing.getClass().getDeclaredMethod(
                    "applyPopulatedSectionOnIngest",
                    long.class, int.class, int.class, int.class, long.class,
                    boolean.class, int[].class, long[].class, int[].class, int[].class, byte[].class);
            applyLit.setAccessible(true);
            byte[] blLod0 = new byte[LodSection.VOLUME];
            blLod0[LodSection.index(0, 4, 6)] = 11;
            int[] cLod0 = new int[LodSection.VOLUME];
            long[] uLod0 = new long[LodSection.VOLUME];
            cLod0[LodSection.index(0, 4, 7)] = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00585858;
            uLod0[LodSection.index(0, 4, 7)] = 10L;
            applyLit.invoke(ing, LodWorldPyramid.packKey(0, 0, 0, 0), 0, 0, 0,
                    LodWorldPyramid.packKey(0, 0, 0, 0), true, cLod0, uLod0, null, null, blLod0);

            LodSection lod1 = pyramid.getSection(1, 0, 0, 0);
            assertNotNull(lod1);
            assertEquals(true, lod1.hasBlockLights(), "LOD1 parent must inherit sparse blockLights from LOD0");
            LodGreedyMesher.SectionMeshData lod1Mesh = LodGreedyMesher.mesh(lod1);
            boolean sawLod1Lit = false;
            for (int q = 0; q < lod1Mesh.quadCount(); q++) {
                int tag = (lod1Mesh.packedQuads()[q * 4 + 1] >>> 24) & 0xFF;
                if (tag == 0xEB) {
                    sawLod1Lit = true;
                }
            }
            assertEquals(true, sawLod1Lit, "LOD1 cave wall bordering downsampled blockLight=11 must emit 0xEB");
            assertEquals(true, litCenter.hasBlockLights(), "Lit section must retain sparse blockLights");
            assertEquals(false, caveFloorWest.hasBlockLights(), "Unlit section must keep null blockLights");
        }
    }

    @Test
    void skyLightNibbleStorageRoundTripsDiskAndPropagatesFoliageToParentLods(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            byte[] sky = new byte[LodSection.VOLUME];
            java.util.Arrays.fill(sky, (byte) 15);
            for (int y = 4; y <= 7; y++) {
                for (int z = 4; z <= 7; z++) {
                    for (int x = 4; x <= 7; x++) {
                        int idx = LodSection.index(x, y, z);
                        colors[idx] = (LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x00338822;
                        uvs[idx] = 15L;
                        sky[idx] = (byte) (11 + (y - 4));
                    }
                }
            }
            sky[LodSection.index(5, 2, 5)] = 10;

            LodSection sec = pyramid.getOrCreateSection(0, 1, 4, 1);
            sec.fillFromArray(colors, uvs);
            sec.setSkyLightGrid(sky);
            assertEquals(true, sec.hasSkyLights());
            assertEquals(10, sec.getSkyLight(5, 2, 5));
            assertEquals(15, sec.getSkyLight(0, 0, 0));

            // Save and reload via LodRegionStorage / LodColumnCodec
            storage.saveColumn(0, 1, 1, List.of(sec));
            List<LodSection> reloaded = storage.loadColumn(0, 1, 1);
            assertNotNull(reloaded);
            assertEquals(1, reloaded.size());
            LodSection loadedSec = reloaded.get(0);
            assertEquals(true, loadedSec.hasSkyLights());
            assertEquals(10, loadedSec.getSkyLight(5, 2, 5));
            assertEquals(12, loadedSec.getSkyLight(5, 5, 5));
            assertEquals(15, loadedSec.getSkyLight(0, 0, 0));
            reloaded.forEach(LodSection::close);

            // Upward propagation to LOD1 must preserve TAG_FOLIAGE_OPAQUE and skyLights
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 2, 2, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(
                            4, colors, uvs, null, null, null, sky))
            ));
            LodSection lod1 = pyramid.getSection(1, 1, 2, 1);
            assertNotNull(lod1);
            assertEquals(true, lod1.hasSkyLights());
            int lod1Leaf = lod1.get(2, 2, 2);
            assertEquals(LodSection.TAG_FOLIAGE_OPAQUE, (lod1Leaf >>> 24) & 0xFF,
                    "LOD1 downsampled canopy must preserve TAG_FOLIAGE_OPAQUE");
            int lod1Sky = lod1.getSkyLight(2, 2, 2);
            assertEquals(true, lod1Sky >= 11 && lod1Sky <= 14,
                    "LOD1 foliage skyLight must stay soft (11..14), got " + lod1Sky);
        }
    }

    @Test
    void coarseWaterPreservesSubBoxesAcrossPartialRefinementAndSeaLevelPlusOne(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            int water = (LodSection.TAG_WATER << 24) | 0x002E64B8;
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x007A7A7A;

            // 1. Authoritative LOD0 water at y=63 (surface top=64, seaLevel+1) must NOT collapse to seaLevel=63 in LOD1/LOD2
            int[] lod0C = new int[LodSection.VOLUME];
            long[] lod0U = new long[LodSection.VOLUME];
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    lod0C[LodSection.index(x, 14, z)] = water; // world y=62
                    lod0U[LodSection.index(x, 14, z)] = 20L;
                    lod0C[LodSection.index(x, 15, z)] = water; // world y=63 -> top=64
                    lod0U[LodSection.index(x, 15, z)] = 20L;
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(3, lod0C, lod0U))
            ));
            LodSection lod1FromChild = pyramid.getSection(1, 0, 1, 0);
            assertNotNull(lod1FromChild);
            assertEquals(LodSection.WATER_SUBBOX_MAGIC | 2, lod1FromChild.getSubBox(0, 15, 0),
                    "LOD1 water reaching y=64 must carry explicit WATER_SUBBOX_MAGIC | scaleY so seaLevel clamp won't drop it");
            LodSection lod2FromChild = pyramid.getSection(2, 0, 0, 0);
            assertNotNull(lod2FromChild);
            assertEquals(LodSection.WATER_SUBBOX_MAGIC | 4, lod2FromChild.getSubBox(0, 15, 0),
                    "LOD2 water reaching y=64 must keep explicit WATER_SUBBOX_MAGIC | 4");

            // 2. Coarse LOD2 column ingestion into partially-refined section (where column (0,0) came from LOD0)
            // must preserve subBoxes for all unrefined columns (e.g. elevated lake at y=69 -> top=70, local=2 in [68..71]).
            int[] coarseC = new int[LodSection.VOLUME];
            long[] coarseU = new long[LodSection.VOLUME];
            int[] coarseSb = new int[LodSection.VOLUME];
            int lakeSub = LodSection.encodeSurfaceWaterTopSubBox(69, 17, 4, 63); // sy=1, ly=1 -> vy=17 -> [68..71], top=70 (+2)
            assertEquals(LodSection.WATER_SUBBOX_MAGIC | 2, lakeSub);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int bedIdx = LodSection.index(x, 0, z);
                    coarseC[bedIdx] = stone; coarseU[bedIdx] = 10L;
                    int watIdx = LodSection.index(x, 1, z);
                    coarseC[watIdx] = water; coarseU[watIdx] = 20L;
                    coarseSb[watIdx] = lakeSub;
                }
            }
            // Seed refined chunk at (0,0) in LOD2 (sy=1, ly=1) first so refinedColCount > 0 before coarse arrival
            int[] partC = new int[LodSection.VOLUME];
            long[] partU = new long[LodSection.VOLUME];
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    partC[LodSection.index(x, 5, z)] = stone; partU[LodSection.index(x, 5, z)] = 10L;
                }
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, partC, partU))
            ));
            LodSection targetLod2 = pyramid.getOrCreateSection(2, 0, 1, 0);
            assertEquals(true, targetLod2.getRefinedColCount() > 0);

            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    2, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(1, coarseC, coarseU, coarseSb, null))
            ));
            assertEquals(lakeSub, targetLod2.getSubBox(8, 1, 8),
                    "Coarse LOD2 ingest into partially-refined section must preserve subBoxes for unrefined columns");

            // 3. Disk save + merge into an existing section must preserve subBoxes too
            storage.saveColumn(2, 0, 0, List.of(targetLod2));
            LodSection freshTarget = new LodSection(pyramid.getBrickPool(), 2, 0, 1, 0);
            freshTarget.markColumnRefined(0, 0);
            var diskLoaded = storage.loadColumn(2, 0, 0);
            assertNotNull(diskLoaded);
            LodSection sec1 = diskLoaded.stream().filter(s -> s.sy == 1).findFirst().orElseThrow();
            assertEquals(true, freshTarget.fillCoarseColumns(
                    sec1.exportColorsForDisk(), sec1.exportUvsForDisk(), sec1.exportSubBoxesForDisk()));
            assertEquals(lakeSub, freshTarget.getSubBox(8, 1, 8));
            diskLoaded.forEach(LodSection::close);
            freshTarget.close();
        }
    }

    @Test
    void thinTreeTrunksDoNotBloatIntoStumpsDuringUpwardDownsampling() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int grass = (LodSection.TAG_OPAQUE << 24) | 0x004E8E32;
            int log = (LodSection.TAG_LOG_OPAQUE << 24) | 0x007A5B36;
            int leaf = (LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x00E06A22;
            long grassUv = 11L;
            long logUv = 22L;
            long leafUv = 33L;

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    colors[LodSection.index(x, 0, z)] = grass;
                    uvs[LodSection.index(x, 0, z)] = grassUv;
                }
            }
            // Thin 1x1 trunk at (4, 1..3, 4) under a 4x4 autumn canopy at y=4..6 (bare 1x1 trunk at y=2..3!)
            for (int y = 1; y <= 3; y++) {
                colors[LodSection.index(4, y, 4)] = log;
                uvs[LodSection.index(4, y, 4)] = logUv;
            }
            for (int y = 4; y <= 6; y++) {
                for (int z = 3; z <= 6; z++) {
                    for (int x = 3; x <= 6; x++) {
                        colors[LodSection.index(x, y, z)] = leaf;
                        uvs[LodSection.index(x, y, z)] = leafUv;
                    }
                }
            }
            // Isolated bare 1x1 pole at (12, 1..3, 12) with NO canopy above
            for (int y = 1; y <= 3; y++) {
                colors[LodSection.index(12, y, 12)] = log;
                uvs[LodSection.index(12, y, 12)] = logUv;
            }

            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
            ));

            LodSection lod1 = pyramid.getSection(LodWorldPyramid.packKey(1, 0, 2, 0));
            assertNotNull(lod1);
            // Ground at y=0..1 stays green grass instead of brown bark stain
            int groundCell = lod1.get(2, 0, 2);
            assertEquals(LodSection.TAG_OPAQUE, (groundCell >>> 24) & 0xFF);
            assertEquals(grassUv, lod1.getAtlasUv(2, 0, 2));

            // Trunk box at y=2..3 beneath the canopy merges into foliage skirt instead of a 2m brown stump or floating air gap
            int trunkBox = lod1.get(2, 1, 2);
            assertEquals(LodSection.TAG_FOLIAGE_OPAQUE, (trunkBox >>> 24) & 0xFF,
                    "1x1 trunk under canopy must transition to foliage skirt at LOD1 instead of a 2m stump or floating canopy");
            assertEquals(0L, lod1.getAtlasUv(2, 1, 2),
                    "Foliage skirt replacing 1x1 trunk must never inherit bark log UV");

            // Bare 1x1 pole with no canopy above vanishes cleanly instead of bloating into a 2m monolith
            assertEquals(0, lod1.get(6, 1, 6));

            // LOD2 must have zero brown log stumps
            LodSection lod2 = pyramid.getSection(LodWorldPyramid.packKey(2, 0, 1, 0));
            assertNotNull(lod2);
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int c = lod2.get(x, y, z);
                        assertNotEquals(LodSection.TAG_LOG_OPAQUE, (c >>> 24) & 0xFF,
                                "LOD2 must never preserve fat 4m wood stumps from 1x1 trunks");
                    }
                }
            }
        }
    }

    @Test
    void blockLightPropagatesAcrossChunkEdgesCornersAndAirBridgeSections(@TempDir Path tempDir) {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x007A7A7A;
        int glowstone = (LodSection.TAG_EMISSIVE_OPAQUE << 24) | 0x00FFEEAA;

        try (LodRegionStorage storage = new LodRegionStorage(tempDir)) {
            try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
                pyramid.setStorage(storage);

                // Column (1, 0) arrives FIRST with a stone wall at sy=5 (x=2, y=1, z=8) and floor at sy=4
                int[] wallSec4 = new int[LodSection.VOLUME];
                long[] wallUvs4 = new long[LodSection.VOLUME];
                wallSec4[LodSection.index(2, 0, 8)] = stone;
                int[] wallSec5 = new int[LodSection.VOLUME];
                long[] wallUvs5 = new long[LodSection.VOLUME];
                wallSec5[LodSection.index(2, 1, 8)] = stone;
                pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                        0, 1, 0, List.of(
                                new AutonomousWorldGenEngine.GeneratedSectionData(4, wallSec4, wallUvs4),
                                new AutonomousWorldGenEngine.GeneratedSectionData(5, wallSec5, wallUvs5)
                        )
                ));

                // Column (0, 0) arrives SECOND with an emissive block at (14, 14, 8) in sy=4 (2 blocks from +X and +Y borders)
                // Notice sy=5 in column (0, 0) has NO solid blocks (pure air bridge!).
                int[] lampSec4 = new int[LodSection.VOLUME];
                long[] lampUvs4 = new long[LodSection.VOLUME];
                lampSec4[LodSection.index(14, 14, 8)] = glowstone;
                pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                        0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, lampSec4, lampUvs4))
                ));

                // Air-bridge section (0, 0, 5, 0) must carry propagated blockLight while staying geometry-empty
                LodSection airBridge = pyramid.getSection(0, 0, 5, 0);
                assertNotNull(airBridge, "Air section above light source must hold cross-section blockLight");
                assertEquals(true, airBridge.isEmpty(), "Air-bridge section must remain geometry-empty");
                assertEquals(true, airBridge.hasBlockLights());
                assertEquals(13, airBridge.getBlockLight(14, 0, 8),
                        "Light at (14, 16, 8) = 2 steps above glowstone(14, 14, 8) must be 13");

                // Diagonal section (0, 1, 5, 0) must receive light around the section edge/corner:
                // Manhattan distance from (14, 14, 8) to (17, 17, 8) [local (1, 1, 8)] is 3 + 3 = 6 -> light = 9
                LodSection diagWall = pyramid.getSection(0, 1, 5, 0);
                assertNotNull(diagWall);
                assertEquals(true, diagWall.hasBlockLights());
                assertEquals(9, diagWall.getBlockLight(1, 1, 8),
                        "Diagonal section (sx+1, sy+1) must receive continuous blockLight without cube seam cutoff");

                // Meshing diagonal wall (with its air-bridge neighbor on -X) must emit lit -X face (blockLight == 9)
                LodSection[] neighbors = new LodSection[] {
                        pyramid.getSection(0, 2, 5, 0),
                        pyramid.getSection(0, 0, 5, 0),
                        pyramid.getSection(0, 1, 6, 0),
                        pyramid.getSection(0, 1, 4, 0),
                        pyramid.getSection(0, 1, 5, 1),
                        pyramid.getSection(0, 1, 5, -1)
                };
                LodGreedyMesher.SectionMeshData mesh = LodGreedyMesher.mesh(diagWall, neighbors);
                int maxNegXBlockLight = 0;
                int[] quads = mesh.packedQuads();
                for (int i = 0; i < quads.length; i += 4) {
                    int face = (quads[i] >>> 20) & 0x7;
                    int alpha = (quads[i + 1] >>> 24) & 0xFF;
                    if (face == LodGreedyMesher.FACE_NEG_X && alpha >= 0xE1 && alpha <= 0xEF) {
                        maxNegXBlockLight = Math.max(maxNegXBlockLight, alpha & 0xF);
                    }
                }
                assertEquals(9, maxNegXBlockLight, "Diagonal wall face must be lit continuously across section corner");

                // Flush to disk and reload in a brand-new pyramid: blockLights (including air-bridge) must persist
                pyramid.flushDirtyToDisk();
                pyramid.setStorage(null);
            }

            try (LodRegionStorage reopen = new LodRegionStorage(tempDir);
                 LodWorldPyramid reloadedPyramid = new LodWorldPyramid()) {
                reloadedPyramid.setStorage(reopen);
                assertEquals(true, reloadedPyramid.tryLoadColumnFromDisk(0, 0, 0));
                assertEquals(true, reloadedPyramid.tryLoadColumnFromDisk(0, 1, 0));

                LodSection reloadedAir = reloadedPyramid.getSection(0, 0, 5, 0);
                assertNotNull(reloadedAir, "Air-bridge blockLight section must survive disk round-trip");
                assertEquals(true, reloadedAir.isEmpty());
                assertEquals(13, reloadedAir.getBlockLight(14, 0, 8));

                LodSection reloadedDiag = reloadedPyramid.getSection(0, 1, 5, 0);
                assertNotNull(reloadedDiag);
                assertEquals(9, reloadedDiag.getBlockLight(1, 1, 8),
                        "Reloaded diagonal section must preserve persisted blockLights");
            }
        }
    }

    @Test
    void svdagBrickPoolCloseFreesBricksOnExternalArenaAndRetainAfterReleaseIsSafe() {
        try (OffHeapSlabArena arena = new OffHeapSlabArena(false)) {
            long lastHandle = 0L;
            try (SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
                int[] colors = new int[SvdagBrickPool.BRICK_VOL];
                long[] uvs = new long[SvdagBrickPool.BRICK_VOL];
                for (int b = 0; b < 32; b++) {
                    Arrays.fill(colors, (LodSection.TAG_OPAQUE << 24) | (0x00102030 + b));
                    colors[0] = (LodSection.TAG_OPAQUE << 24) | (0x00550000 + b);
                    Arrays.fill(uvs, 100L + b);
                    lastHandle = pool.acquire(colors, uvs, null, null);
                    assertEquals(true, OffHeapSlabArena.isValidHandle(lastHandle));
                }
                assertEquals(32, pool.getUniqueBrickCount());
                assertEquals(32, arena.getActiveBlockCount());

                // Release one brick and verify retain/release on stale handle safely returns 0L without native UAF
                pool.release(lastHandle);
                assertEquals(31, pool.getUniqueBrickCount());
                assertEquals(0L, pool.retain(lastHandle), "Retaining a released brick must safely return 0L");
                pool.release(lastHandle); // idempotent no-op
            }
            // Closing pool with ownsArena == false must free all 31 remaining bricks while keeping arena open
            assertEquals(0, arena.getActiveBlockCount(), "Pool close must free all bricks even when ownsArena == false");
            assertEquals(0L, arena.getUsedBytes(), "Pool close must leak zero bytes on external arena");
            long probe = arena.alloc(128);
            assertEquals(true, OffHeapSlabArena.isValidHandle(probe), "External arena must remain open after pool close");
            arena.free(probe);
        }
    }

    @Test
    void svdagBrickPoolConcurrentAcquireRetainReleaseMaintainsExactUniqueCount() throws Exception {
        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
            int threads = 6;
            int iterations = 250;
            java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(threads);
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(exec.submit(() -> {
                    int[] colors = new int[SvdagBrickPool.BRICK_VOL];
                    long[] uvs = new long[SvdagBrickPool.BRICK_VOL];
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < iterations; i++) {
                        int key = (i % 16) + ((i % 3 == 0) ? (tid * 100) : 0);
                        Arrays.fill(colors, (LodSection.TAG_OPAQUE << 24) | (0x00223300 + (key & 0xFF)));
                        colors[i & 63] = (LodSection.TAG_OPAQUE << 24) | (0x00880000 + key);
                        Arrays.fill(uvs, 1L + key);
                        long h = pool.acquire(colors, uvs, null, null);
                        long retained = pool.retain(h);
                        assertEquals(h, retained);
                        assertEquals(colors[i & 63], pool.readVoxelColor(h, i & 63));
                        pool.release(retained);
                        pool.release(h);
                    }
                }));
            }
            start.countDown();
            for (var f : futures) {
                f.get();
            }
            exec.shutdownNow();
            assertEquals(0, pool.getUniqueBrickCount(), "uniqueBrickCount must return cleanly to 0 after concurrent churn");
            assertEquals(0, arena.getActiveBlockCount(), "All native blocks must be freed after concurrent churn");
            assertEquals(0L, arena.getUsedBytes());
        }
    }

    @Test
    void flushDirtyToDiskNeverDeletesEvictedColumnAndRefinedSkyLightMarksDirty(@TempDir Path tempDir) throws Exception {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setStorage(storage);

            int sx = 55;
            int sz = -44;
            LodSection sec = pyramid.getOrCreateSection(0, sx, 4, sz);
            int grass = (LodSection.TAG_OPAQUE << 24) | 0x0044AA44;
            sec.set(2, 3, 4, grass, 123L);
            sec.clearDirtyMesh();
            pyramid.flushDirtyToDisk();
            assertEquals(true, storage.hasColumn(0, sx, sz), "Initial column must be persisted to .sreg");
            assertFalse(sec.isDirtyDisk());

            // markColumnRefined and setSkyLightGrid must mark dirtyDisk = true so eviction waits for flush
            sec.markColumnRefined(2, 4);
            assertEquals(true, sec.isDirtyDisk(), "markColumnRefined must mark section dirtyDisk");
            pyramid.flushDirtyToDisk();
            assertFalse(sec.isDirtyDisk());

            byte[] sky = new byte[LodSection.VOLUME];
            Arrays.fill(sky, (byte) 12);
            sec.setSkyLightGrid(sky);
            assertEquals(true, sec.isDirtyDisk(), "setSkyLightGrid must mark section dirtyDisk");
            pyramid.flushDirtyToDisk();
            assertFalse(sec.isDirtyDisk());
            sec.clearDirtyMesh();

            // Simulate a stale dirtyDiskQueue entry remaining after the column is evicted from RAM
            Method markDirtyDiskCol = LodWorldPyramid.class.getDeclaredMethod("markDirtyDiskColumn", long.class);
            markDirtyDiskCol.setAccessible(true);
            markDirtyDiskCol.invoke(pyramid, LodWorldPyramid.packKey(0, sx, 0, sz));

            var evicted = pyramid.evictDistantFineLods(0, 0, 20);
            assertEquals(true, evicted.contains(LodWorldPyramid.packKey(0, sx, 0, sz)));
            assertNull(pyramid.getSection(0, sx, 4, sz));

            // Flushing after eviction must NOT delete the valid disk column just because colSyBounds is null
            pyramid.flushDirtyToDisk();
            assertEquals(true, storage.hasColumn(0, sx, sz),
                    "flushDirtyToDisk must never delete a persisted .sreg column solely because it was evicted from RAM");
            assertEquals(true, pyramid.tryLoadColumnFromDisk(0, sx, sz));
            LodSection reloaded = pyramid.getSection(0, sx, 4, sz);
            assertNotNull(reloaded);
            assertEquals(grass, reloaded.get(2, 3, 4));

            // Conversely, when a column IS resident in RAM and carved empty, flushDirtyToDisk must delete it from disk
            reloaded.clear();
            pyramid.flushDirtyToDisk();
            assertFalse(storage.hasColumn(0, sx, sz),
                    "Carved-empty resident column must be removed from disk on flush");
        }
    }

    @Test
    void evictDistantFineLodsSkipsSectionsCurrentlyInFlightMeshing() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int sx = 60;
            int sz = 0;
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            colors[LodSection.index(4, 4, 4)] = (LodSection.TAG_OPAQUE << 24) | 0x0066AA55;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, sx, sz, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, colors, uvs))
            ));
            LodSection sec = pyramid.getSection(0, sx, 4, sz);
            assertNotNull(sec);
            sec.clearDirtyDisk();

            // Simulate LodMeshWorker draining the section and clearing dirtyMesh before meshing finishes
            long secKey = LodWorldPyramid.packKey(0, sx, 4, sz);
            var drained = pyramid.drainDirtyMeshKeys(64);
            assertEquals(true, drained.contains(secKey));
            sec.clearDirtyMesh();

            // Eviction must NOT close/evict sec while it is still in-flight (pending completion)
            var evictedWhileMeshing = pyramid.evictDistantFineLods(0, 0, 20);
            assertFalse(evictedWhileMeshing.contains(LodWorldPyramid.packKey(0, sx, 0, sz)),
                    "Section drained for meshing must not be evicted before markSectionMeshCompleted");
            assertNotNull(pyramid.getSection(0, sx, 4, sz));

            // Once meshing completes, eviction succeeds cleanly
            pyramid.markSectionMeshCompleted(secKey);
            var evictedAfterComplete = pyramid.evictDistantFineLods(0, 0, 20);
            assertEquals(true, evictedAfterComplete.contains(LodWorldPyramid.packKey(0, sx, 0, sz)));
            assertNull(pyramid.getSection(0, sx, 4, sz));
        }
    }

    @Test
    void lodRegionFileRejectsOverflowingEntryCountWithoutException(@TempDir Path tempDir) throws Exception {
        Path regionsDir = tempDir.resolve("regions");
        Files.createDirectories(regionsDir);
        Path sreg = regionsDir.resolve("r.0.0.sreg");

        int[] maliciousCounts = {0x10000000, 0x04325C54};
        for (int entryCount : maliciousCounts) {
            java.nio.ByteBuffer rawToc = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            rawToc.putInt(entryCount);
            rawToc.putInt(0);
            byte[] tocRaw = rawToc.array();
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(tocRaw);
            int tocCrc = (int) crc.getValue();
            byte[] tocComp = com.github.luben.zstd.Zstd.compress(tocRaw, 3);

            java.nio.ByteBuffer fileBuf = java.nio.ByteBuffer.allocate(64 + tocComp.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            fileBuf.putInt(0x53524547); // MAGIC "SREG"
            fileBuf.putInt(LodRegionStorage.FORMAT_VERSION);
            fileBuf.putLong(0L); // stamp
            fileBuf.putLong(64L); // tocOffset
            fileBuf.putInt(tocComp.length);
            fileBuf.putInt(tocRaw.length);
            fileBuf.putInt(tocCrc);
            fileBuf.putLong(64L + tocComp.length); // dataEnd
            fileBuf.putLong(0L); // liveBytes
            fileBuf.putLong(0L); // deadBytes
            fileBuf.putInt(0); // flags
            fileBuf.put(tocComp);
            Files.write(sreg, fileBuf.array());

            try (LodRegionStorage storage = new LodRegionStorage(tempDir)) {
                assertNull(storage.loadColumn(0, 0, 0),
                        "Corrupted TOC entryCount=" + Integer.toHexString(entryCount) + " must be rejected cleanly");
            }
        }
    }

    @Test
    void lodRegionStorageConcurrentEvictionAcross64RegionsHasNoDualOpenOrNpe(@TempDir Path tempDir) throws Exception {
        try (LodRegionStorage storage = new LodRegionStorage(tempDir);
             OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
            int regionCount = 64; // > MAX_OPEN_REGIONS (48)
            int threads = 6;
            java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(threads);
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(exec.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int r = 0; r < regionCount; r++) {
                        int sx = r * 32 + tid; // distinct column per thread in each of the 64 regions
                        int sz = 0;
                        int color = (LodSection.TAG_OPAQUE << 24) | ((r << 8) | (tid + 1));
                        try (LodSection sec = new LodSection(pool, 0, sx, 4, sz)) {
                            sec.set(1, 2, 3, color, 50L + r);
                            storage.saveColumnDeferred(0, sx, sz, List.of(sec));
                        }
                        if ((r + tid) % 5 == 0) {
                            storage.flushPendingTocs();
                        }
                        var loaded = storage.loadColumnWithMeta(0, sx, sz, pool);
                        assertNotNull(loaded, "Saved column must be readable across concurrent region evictions");
                        assertEquals(1, loaded.sections().size());
                        assertEquals(color, loaded.sections().get(0).get(1, 2, 3));
                        loaded.sections().forEach(LodSection::close);
                    }
                }));
            }
            start.countDown();
            for (var f : futures) {
                f.get();
            }
            exec.shutdownNow();
            storage.flushPendingTocs();

            // Verify persisted integrity across all 64 regions after concurrent eviction churn
            for (int r = 0; r < regionCount; r++) {
                int sx = r * 32;
                int expected = (LodSection.TAG_OPAQUE << 24) | ((r << 8) | 1);
                var loaded = storage.loadColumnWithMeta(0, sx, 0, pool);
                assertNotNull(loaded);
                assertEquals(1, loaded.sections().size());
                assertEquals(expected, loaded.sections().get(0).get(1, 2, 3));
                loaded.sections().forEach(LodSection::close);
            }
        }
    }

    @Test
    void lodColumnCodecCorruptPaletteIndexReturnsNullWithoutLeakingEarlierSections() throws Exception {
        Class<?> codecClass = Class.forName("dev.seedgenlod.lod.LodColumnCodec");
        Method serialize = codecClass.getDeclaredMethod("serializeColumnSections", List.class);
        serialize.setAccessible(true);
        Method deserialize = codecClass.getDeclaredMethod(
                "deserializeColumnSections",
                byte[].class, int.class, int.class, int.class, SvdagBrickPool.class, byte.class, long.class
        );
        deserialize.setAccessible(true);

        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
            // 1. Serialization alone must NOT clear dirtyDisk
            byte[] validSectionPayload;
            try (LodSection sec0 = new LodSection(pool, 0, 1, 4, 1)) {
                sec0.set(1, 2, 3, (LodSection.TAG_OPAQUE << 24) | 0x0044AA44, 111L);
                sec0.set(4, 5, 6, (LodSection.TAG_OPAQUE << 24) | 0x00887766, 222L);
                assertEquals(true, sec0.isDirtyDisk());
                validSectionPayload = (byte[]) serialize.invoke(null, List.of(sec0));
                assertEquals(true, sec0.isDirtyDisk(),
                        "serializeColumnSections must not clear dirtyDisk before disk write succeeds");
            }
            assertEquals(0, arena.getActiveBlockCount());
            assertEquals(0, pool.getUniqueBrickCount());

            // 2. Build 2-section payloads where section 0 is valid (allocating native SVDAG bricks)
            //    and section 1 has an out-of-bounds palette index for bpv=4, 8, and 16.
            int[] testBpvs = {4, 8, 16};
            for (int bpv : testBpvs) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(baos);
                out.writeShort(2); // 2 sections
                // Copy section 0 body directly (skip first 2-byte count header from validSectionPayload)
                out.write(validSectionPayload, 2, validSectionPayload.length - 2);
                // Append corrupted section 1 with palSize=2 and OOB palette index
                out.writeShort(5); // sy = 5
                out.writeByte(0);  // secFlags = 0
                out.writeShort(2); // palSize = 2 (valid indices: 0, 1)
                out.writeInt(0);
                out.writeLong(0L);
                out.writeInt((LodSection.TAG_OPAQUE << 24) | 0x00555555);
                out.writeLong(1L);
                out.writeByte(bpv);
                if (bpv == 4) {
                    byte[] grid = new byte[LodSection.VOLUME / 2];
                    grid[0] = (byte) 0x52; // p0=2 (>= palSize=2)
                    out.write(grid);
                } else if (bpv == 8) {
                    byte[] grid = new byte[LodSection.VOLUME];
                    grid[0] = (byte) 99; // >= palSize=2
                    out.write(grid);
                } else {
                    out.writeShort(500); // >= palSize=2
                    for (int j = 1; j < LodSection.VOLUME; j++) {
                        out.writeShort(0);
                    }
                }
                out.write(new byte[32]); // refinedBytes
                out.flush();

                Object result = deserialize.invoke(
                        null, baos.toByteArray(), 0, 1, 1, pool, LodSection.ORIGIN_SEEDGEN, 1L);
                assertNull(result, "Out-of-bounds palette index (bpv=" + bpv + ") must return null without throwing");
                assertEquals(0, pool.getUniqueBrickCount(),
                        "Failed deserialize (bpv=" + bpv + ") must close earlier sections and leak 0 bricks");
                assertEquals(0, arena.getActiveBlockCount(),
                        "Failed deserialize (bpv=" + bpv + ") must leak 0 native arena blocks");
                assertEquals(0L, arena.getUsedBytes());
            }
        }
    }

    @Test
    void tryLoadColumnFromDiskPreservesSkyAndBlockLightWhenMergingCoarseSection(@TempDir Path tempDir) {
        int coarseStone = (LodSection.TAG_OPAQUE << 24) | 0x00666666;
        int detailGrass = (LodSection.TAG_OPAQUE << 24) | 0x0055AA44;
        try (LodRegionStorage storage = new LodRegionStorage(tempDir)) {
            try (LodSection diskSec = new LodSection(1, 0, 2, 0)) {
                int[] colors = new int[LodSection.VOLUME];
                long[] uvs = new long[LodSection.VOLUME];
                byte[] sky = new byte[LodSection.VOLUME];
                byte[] bl = new byte[LodSection.VOLUME];
                Arrays.fill(colors, coarseStone);
                Arrays.fill(sky, (byte) 7);
                bl[LodSection.index(10, 4, 10)] = 11;
                diskSec.fillFromArray(colors, uvs);
                diskSec.setSkyLightGrid(sky);
                diskSec.setBlockLightGrid(bl);
                storage.saveColumn(1, 0, 0, List.of(diskSec));
            }

            try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
                pyramid.setStorage(storage);
                // Populate ONLY quadrant (0..7, 0..7) of LOD1 via LOD0 (0, 0)
                int[] dColors = new int[LodSection.VOLUME];
                long[] dUvs = new long[LodSection.VOLUME];
                dColors[LodSection.index(4, 4, 4)] = detailGrass;
                pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                        0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, dColors, dUvs))
                ));
                LodSection lod1 = pyramid.getSection(1, 0, 2, 0);
                assertNotNull(lod1);
                assertEquals(0, lod1.get(10, 4, 10));

                // Merge coarse LOD1 section from disk into partially refined RAM section
                assertEquals(true, pyramid.tryLoadColumnFromDisk(1, 0, 0));
                assertEquals(coarseStone, lod1.get(10, 4, 10), "Unrefined voxel must merge from disk");
                assertEquals(7, lod1.getSkyLight(10, 4, 10), "Coarse disk skyLight must be preserved on merge");
                assertEquals(11, lod1.getBlockLight(10, 4, 10), "Coarse disk blockLight must be preserved on merge");
                assertEquals(detailGrass, lod1.get(2, 2, 2), "Refined LOD0 quadrant must stay intact");
            }
        }
    }

    @Test
    void clearStaleParentSkyQuadrantsClearsLod5ToLod7AndPreservesPopulatedSiblings() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00777777;
            // Authoritative LOD0 ground at (0, 4, 0)
            LodSection lod0 = pyramid.getOrCreateSection(0, 0, 4, 0);
            lod0.set(4, 4, 4, stone, 1L);

            // Stale coarse roofs in LOD5 (py=3 -> sy 6..7) and LOD7 (py=1 -> sy 8..15)
            LodSection lod5 = pyramid.getOrCreateSection(5, 0, 0, 0);
            lod5.set(0, 3, 0, stone, 1L);
            LodSection lod7 = pyramid.getOrCreateSection(7, 0, 0, 0);
            lod7.set(0, 1, 0, stone, 1L);

            // Also place a populated sibling mountain at LOD0 (1, 6, 0) sharing LOD5 voxel (0, 3, 0)
            LodSection siblingMountain = pyramid.getOrCreateSection(0, 1, 6, 0);
            siblingMountain.set(2, 2, 2, stone, 1L);

            Field propField = LodWorldPyramid.class.getDeclaredField("propagator");
            propField.setAccessible(true);
            Object propagator = propField.get(pyramid);
            Method clearSky = propagator.getClass().getDeclaredMethod(
                    "clearStaleParentSkyQuadrants", int.class, int.class, int.class);
            clearSky.setAccessible(true);

            // First call: LOD5 (0,3,0) has populated sibling at (1,6,0), while LOD7 (0,1,0) is empty -> LOD7 clears, LOD5 stays
            clearSky.invoke(propagator, 0, 0, 4);
            assertEquals(stone, lod5.get(0, 3, 0), "LOD5 voxel covered by populated sibling chunk must be preserved");
            assertEquals(0, lod7.get(0, 1, 0), "Stale LOD7 sky roof with no populated children must be cleared");

            // Remove sibling mountain and clear again -> LOD5 stale roof must now clear
            siblingMountain.clear();
            clearSky.invoke(propagator, 0, 0, 4);
            assertEquals(0, lod5.get(0, 3, 0), "Stale LOD5 sky roof must be cleared once no sibling chunks occupy it");
        }
    }

    @Test
    void blockLightSolverConcurrentOverlappingSolvesMergeWithoutClobber() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int glowstone = (LodSection.TAG_EMISSIVE_OPAQUE << 24) | 0x00FFEEAA;
            LodSection left = pyramid.getOrCreateSection(0, -1, 4, 0);
            left.set(15, 8, 8, glowstone, 1L);
            LodSection center = pyramid.getOrCreateSection(0, 0, 4, 0);
            center.set(8, 0, 8, (LodSection.TAG_OPAQUE << 24) | 0x00555555, 1L);
            LodSection right = pyramid.getOrCreateSection(0, 1, 4, 0);
            right.set(0, 8, 8, glowstone, 1L);

            Method solveSec = LodWorldPyramid.class.getDeclaredMethod(
                    "propagateBlockLightForSection", int.class, int.class, int.class, int.class, boolean.class);
            solveSec.setAccessible(true);

            java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(2);
            for (int iter = 0; iter < 10; iter++) {
                center.setBlockLightGrid(null);
                java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
                var f1 = exec.submit(() -> {
                    start.await();
                    solveSec.invoke(pyramid, 0, -1, 4, 0, false);
                    return null;
                });
                var f2 = exec.submit(() -> {
                    start.await();
                    solveSec.invoke(pyramid, 0, 1, 4, 0, false);
                    return null;
                });
                start.countDown();
                f1.get();
                f2.get();
                assertEquals(14, center.getBlockLight(0, 8, 8), "Left lamp light in center must not be clobbered");
                assertEquals(14, center.getBlockLight(15, 8, 8), "Right lamp light in center must not be clobbered");
            }
            exec.shutdownNow();
        }
    }

    @Test
    void emptyingStaleParentPillarMarksParentMeshDirtyAndRefinesClearedSkyColumns() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x007D7D7D;
            int grass = (LodSection.TAG_OPAQUE << 24) | 0x0055AA44;

            // Part A: emptying a previously populated parent via propagateUpward must still mark parentKey mesh-dirty
            // so LodMeshWorker uploads an empty mesh and releases the stale pillar from GPU VRAM.
            LodSection lod0Pillar = pyramid.getOrCreateSection(0, 0, 6, 0);
            lod0Pillar.set(2, 2, 2, stone, 1L);
            Method propagateUp = LodWorldPyramid.class.getDeclaredMethod(
                    "propagateUpward", int.class, int.class, int.class, int.class, LodSection.class);
            propagateUp.setAccessible(true);
            propagateUp.invoke(pyramid, 0, 0, 6, 0, lod0Pillar);

            LodSection lod1Pillar = pyramid.getSection(1, 0, 3, 0);
            LodSection lod2Pillar = pyramid.getSection(2, 0, 1, 0);
            assertNotNull(lod1Pillar);
            assertNotNull(lod2Pillar);
            assertFalse(lod1Pillar.isEmpty());
            assertFalse(lod2Pillar.isEmpty());

            // Drain dirty keys so LOD1 and LOD2 start clean
            pyramid.drainDirtyMeshKeys(128);

            // Real chunk clears LOD0 pillar section to pure air and propagates upward
            lod0Pillar.clear();
            propagateUp.invoke(pyramid, 0, 0, 6, 0, lod0Pillar);

            assertEquals(true, lod1Pillar.isEmpty(), "LOD1 pillar section must become empty after LOD0 clears");
            assertEquals(true, lod2Pillar.isEmpty(), "LOD2 pillar section must become empty after LOD1 clears");
            java.util.Set<Long> dirtyAfterClear = pyramid.drainDirtyMeshKeys(128);
            assertEquals(true, dirtyAfterClear.contains(LodWorldPyramid.packKey(1, 0, 3, 0)),
                    "Emptied LOD1 section must be marked mesh-dirty so GPU releases stale pillar mesh");
            assertEquals(true, dirtyAfterClear.contains(LodWorldPyramid.packKey(2, 0, 1, 0)),
                    "Emptied LOD2 section must be marked mesh-dirty so GPU releases stale pillar mesh");

            // Part B: clearStaleParentSkyQuadrants must clear stale pillar slices between ground (sy=4) and
            // floating island (sy=10) AND mark cleared LOD1..4 columns refined so fillCoarseColumns cannot refill them.
            LodSection ground = pyramid.getOrCreateSection(0, 0, 4, 0);
            ground.set(4, 4, 4, grass, 1L);
            LodSection island = pyramid.getOrCreateSection(0, 0, 10, 0);
            island.set(4, 4, 4, grass, 1L);

            LodSection staleMidLod1 = pyramid.getOrCreateSection(1, 0, 4, 0); // covers sy=8..9 (pure air gap)
            int[] pillarColors = new int[LodSection.VOLUME];
            long[] pillarUvs = new long[LodSection.VOLUME];
            Arrays.fill(pillarColors, stone);
            Arrays.fill(pillarUvs, 1L);
            staleMidLod1.fillFromArray(pillarColors, pillarUvs);
            pyramid.drainDirtyMeshKeys(128);

            Field propField = LodWorldPyramid.class.getDeclaredField("propagator");
            propField.setAccessible(true);
            Object propagator = propField.get(pyramid);
            Method clearSky = propagator.getClass().getDeclaredMethod(
                    "clearStaleParentSkyQuadrants", int.class, int.class, int.class);
            clearSky.setAccessible(true);
            clearSky.invoke(propagator, 0, 0, 4);

            assertEquals(0, staleMidLod1.get(2, 4, 2),
                    "Stale LOD1 pillar quadrant under floating island must be cleared to air");
            assertEquals(true, staleMidLod1.isColumnRefined(2, 2),
                    "Cleared LOD1 sky column must be marked refined so coarse generation cannot refill it");
            assertEquals(true, pyramid.drainDirtyMeshKeys(128).contains(LodWorldPyramid.packKey(1, 0, 4, 0)),
                    "Cleared LOD1 sky section must be marked mesh-dirty");

            // Attempting to fill coarse pillar again must leave the cleared (0..7, 0..7) quadrant air
            staleMidLod1.fillCoarseColumns(pillarColors, pillarUvs);
            assertEquals(0, staleMidLod1.get(2, 4, 2),
                    "fillCoarseColumns must not overwrite refined air gap under floating island");
            assertEquals(stone, staleMidLod1.get(10, 4, 10),
                    "Unvisited sibling quadrant may still accept coarse data");
        }
    }

    @Test
    void floatingIslandSkyLightLiftsOpenAirGroundAndPreservesRealCaves() {
        FloatingIslandSkyLight.clear();
        try {
            // Chunk (0, 0): rim chunk with direct daylight inside air gap [65..119]
            // Chunk (1, 0): interior chunk under wide floating island with 0 daylight in gap [65..119]
            // Chunk (10, 10): enclosed deep underground cavern [20..55] with 0 daylight in gap
            int minSec = 0; // Y=0..127 (8 sections)
            int secCount = 8;
            int total = secCount * 4096;

            boolean[] rimSolid = new boolean[total];
            byte[] rimSky = new byte[total];
            boolean[] midSolid = new boolean[total];
            byte[] midSky = new byte[total];
            boolean[] caveSolid = new boolean[total];
            byte[] caveSky = new byte[total];

            int col = (8 << 4) | 8;
            for (int y = 0; y < 128; y++) {
                int idx = ((y >> 4) << 12) | ((y & 15) << 8) | col;
                // Floating island chunks: ground <= 64, open air 65..119, island 120..127
                boolean isIslandTerrain = (y <= 64 || y >= 120);
                rimSolid[idx] = isIslandTerrain;
                rimSky[idx] = (y >= 65 && y <= 119) ? (byte) 14 : (byte) 0;
                midSolid[idx] = isIslandTerrain;
                midSky[idx] = 0;

                // Underground cavern: ground <= 20, cavern air 21..55, mountain roof 56..127
                caveSolid[idx] = (y <= 20 || y >= 56);
                caveSky[idx] = 0;
            }

            // Record interior chunk BEFORE rim chunk to verify neighbor propagation order-independence
            FloatingIslandSkyLight.scanAndRecordChunk(1, 0, minSec, secCount, midSolid, midSky);
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(24, 65, 8, 0),
                    "Unconfirmed floating-island interior must wait for daylight confirmation");

            FloatingIslandSkyLight.scanAndRecordChunk(0, 0, minSec, secCount, rimSolid, rimSky);
            FloatingIslandSkyLight.scanAndRecordChunk(10, 10, minSec, secCount, caveSolid, caveSky);

            // Both rim (0,0) and propagated interior (1,0) open-air space lift skyLight to 15
            assertEquals(15, FloatingIslandSkyLight.liftSkyLight(8, 64, 8, 0));
            assertEquals(15, FloatingIslandSkyLight.liftSkyLight(8, 65, 8, 0));
            assertEquals(15, FloatingIslandSkyLight.liftSkyLight(8, 119, 8, 0));
            assertEquals(15, FloatingIslandSkyLight.liftSkyLight(24, 65, 8, 0),
                    "Wide floating-island interior must inherit open-air confirmation from rim neighbor");

            // Caves strictly below ground floor (floor - 2 = 62) stay dark
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(8, 60, 8, 0));
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(24, 40, 8, 0));

            // Solid island interior above ceiling stays untouched
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(8, 120, 8, 0));
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(8, 125, 8, 0));

            // Real enclosed underground cavern stays completely dark
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(168, 21, 168, 0));
            assertEquals(0, FloatingIslandSkyLight.liftSkyLight(168, 35, 168, 0));

            // Verify baked LOD TAG_CAVE_OPAQUE stripping and skyLight lifting (including steep crater rim face)
            try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
                int caveGrass = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00448833;
                int caveStone = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00777777;
                LodSection sec = pyramid.getOrCreateSection(0, 0, 4, 0); // Y=64..79
                // Column (8,8) has floor=64, ceiling=120; column (7,8) is rim wall with no gap directly above it
                short[] rimFloor = FloatingIslandSkyLight.newSentinelColumnArray();
                short[] rimCeil = FloatingIslandSkyLight.newSentinelColumnArray();
                rimFloor[(8 << 4) | 8] = 64;
                rimCeil[(8 << 4) | 8] = 120;
                rimFloor[(8 << 4) | 7] = 74;
                rimCeil[(8 << 4) | 7] = 120;
                FloatingIslandSkyLight.recordChunkGap(0, 0, rimFloor, rimCeil, 64, 74, 65, 119, true);

                sec.set(8, 0, 8, caveGrass, 1L, 0, 0); // Y=64 ground
                sec.set(7, 4, 8, caveStone, 1L, 0, 0); // Y=68 steep rim face exposed to air (8,4,8)
                sec.set(8, 4, 8, 0, 0L, 0, 0);         // Y=68 open air in clearing
                byte[] sky = new byte[LodSection.VOLUME];
                sec.setSkyLightGrid(sky);

                FloatingIslandSkyLight.ChunkGapData gap = FloatingIslandSkyLight.getConfirmedChunkGap(0, 0);
                assertNotNull(gap);
                FloatingIslandSkyLight.applyToPyramidChunk(pyramid, gap);

                assertEquals(LodSection.TAG_OPAQUE, (sec.get(8, 0, 8) >>> 24) & 0xFF,
                        "Open-air ground under floating island must strip TAG_CAVE_OPAQUE");
                assertEquals(LodSection.TAG_OPAQUE, (sec.get(7, 4, 8) >>> 24) & 0xFF,
                        "Steep crater rim face exposed to open-air clearing must strip TAG_CAVE_OPAQUE");
                assertEquals(15, sec.getSkyLight(8, 4, 8),
                        "Open-air voxel inside floating-island gap must lift baked LOD skyLight to 15");
                assertEquals(0, sec.getSkyLight(8, 0, 8),
                        "Opaque solid block itself stays skyLight=0; adjacent air provides illumination");
            }
        } finally {
            FloatingIslandSkyLight.clear();
        }
    }

    @Test
    void clearOutOfRangeSectionsClearsStaleLod0AboveAndBelowChunkBoundsAndPropagates() throws Exception {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int lava = (LodSection.TAG_LAVA << 24) | 0x00FF5A14;
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00777777;
            // In-range real chunk section (sy=31) plus stale out-of-range sections below (sy=-5) and above (sy=32..33)
            LodSection below = pyramid.getOrCreateSection(0, 0, -5, 0);
            below.set(4, 4, 4, stone, 1L);
            LodSection inRange = pyramid.getOrCreateSection(0, 0, 31, 0);
            inRange.set(4, 4, 4, stone, 1L);
            LodSection staleAbove0 = pyramid.getOrCreateSection(0, 0, 32, 0);
            staleAbove0.set(4, 4, 4, lava, 1L);
            LodSection staleAbove1 = pyramid.getOrCreateSection(0, 0, 33, 0);
            staleAbove1.set(4, 4, 4, lava, 1L);

            // Parent LOD1 covering sy=32..33 (psy=16) populated from stale lava
            LodSection parentLod1 = pyramid.getOrCreateSection(1, 0, 16, 0);
            parentLod1.set(2, 2, 2, lava, 1L);

            Field ingField = LodWorldPyramid.class.getDeclaredField("ingestor");
            ingField.setAccessible(true);
            Object ingestor = ingField.get(pyramid);
            Method clearOut = ingestor.getClass().getDeclaredMethod(
                    "clearOutOfRangeSections", int.class, int.class, int.class, int.class, long.class, boolean.class);
            clearOut.setAccessible(true);

            long colKey = LodWorldPyramid.packKey(0, 0, 0, 0);
            boolean cleared = (boolean) clearOut.invoke(ingestor, 0, 0, -4, 31, colKey, true);
            assertEquals(true, cleared, "Out-of-range sections must report cleared");
            assertEquals(true, below.isEmpty(), "Stale section below chunk minSectionY must be cleared");
            assertEquals(true, staleAbove0.isEmpty(), "Stale lava section at sy=32 must be cleared");
            assertEquals(true, staleAbove1.isEmpty(), "Stale lava section at sy=33 must be cleared");
            assertEquals(stone, inRange.get(4, 4, 4), "In-range section at sy=31 must be preserved");
            assertEquals(LodSection.ORIGIN_AUTHORED, staleAbove0.getOriginFlags(),
                    "Cleared section from real chunk ingest must be marked ORIGIN_AUTHORED");

            // Now clearStaleParentSkyQuadrants is no longer blocked by stale LOD0 sections at sy=32..33
            Field propField = LodWorldPyramid.class.getDeclaredField("propagator");
            propField.setAccessible(true);
            Object propagator = propField.get(pyramid);
            Method clearSky = propagator.getClass().getDeclaredMethod(
                    "clearStaleParentSkyQuadrants", int.class, int.class, int.class);
            clearSky.setAccessible(true);
            clearSky.invoke(propagator, 0, 0, 31);
            assertEquals(0, parentLod1.get(2, 2, 2),
                    "Parent LOD1 voxel above real chunk maxSectionY must clear once stale LOD0 sections are removed");
        }
    }

    @Test
    void lodMemoryBudgetAndDetailRequestQueueContractsHold() {
        // Dynamic vertical layers (no hardcoded Y caps, overflow-safe)
        assertEquals(25, dev.seedgenlod.lod.LodMemoryBudget.computeVerticalLayers(-64, 320, 1));
        assertEquals(13, dev.seedgenlod.lod.LodMemoryBudget.computeVerticalLayers(-64, 320, 2));
        assertEquals(1, dev.seedgenlod.lod.LodMemoryBudget.computeVerticalLayers(100, 50, 1));
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.computeVerticalLayers(Integer.MIN_VALUE, Integer.MAX_VALUE, 1) >= 1);

        // Unbounded sentinel for unknown/zero capacity
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.fromArenaBytes(0L, -64, 512, false).isUnbounded());
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.fromArenaBytes(-100L, -64, 512, true).isUnbounded());

        // Expanded pipeline (Iris/DH) reduces budget proportionally
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot nativeSnap =
                dev.seedgenlod.lod.LodMemoryBudget.fromArenaBytes(64L * 1024L * 1024L, -64, 512, false);
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot expandedSnap =
                dev.seedgenlod.lod.LodMemoryBudget.fromArenaBytes(64L * 1024L * 1024L, -64, 512, true);
        assertEquals(false, nativeSnap.isUnbounded());
        assertEquals(true, nativeSnap.maxSections() > expandedSnap.maxSections());
        assertEquals(true, nativeSnap.maxActiveLeaves() > expandedSnap.maxActiveLeaves());

        // Taller dimension yields fewer horizontal leaves for same GPU arena bytes
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot tallSnap =
                dev.seedgenlod.lod.LodMemoryBudget.fromArenaBytes(64L * 1024L * 1024L, -512, 1024, false);
        assertEquals(true, nativeSnap.maxActiveLeaves() > tallSnap.maxActiveLeaves());

        // DetailRequestQueue deduplication, capacity cap, droppedCount, and partial drain
        dev.seedgenlod.lod.DetailRequestQueue q = new dev.seedgenlod.lod.DetailRequestQueue(3);
        assertEquals(true, q.request(10L));
        assertEquals(false, q.request(10L), "Duplicate key must return false");
        assertEquals(0L, q.getDroppedCount(), "Duplicate must not increment droppedCount");
        assertEquals(true, q.request(20L));
        assertEquals(true, q.request(30L));
        assertEquals(false, q.request(40L), "Full queue must reject new key");
        assertEquals(1L, q.getDroppedCount(), "Full rejection must increment droppedCount");
        assertEquals(true, q.contains(20L));
        assertEquals(3, q.size());
        long[] partial = q.drainUpTo(2);
        assertEquals(2, partial.length);
        assertEquals(1, q.size());
        long[] rest = q.drainAll();
        assertEquals(1, rest.length);
        assertEquals(true, q.isEmpty());
        assertEquals(0, q.drainUpTo(0).length);
    }

    @Test
    void quadTreeRespectsMemoryBudgetAndForwardsMissingDetailRequests() {
        dev.seedgenlod.lod.LodQuadTree tree = new dev.seedgenlod.lod.LodQuadTree();
        dev.seedgenlod.lod.DetailRequestQueue detailQ = new dev.seedgenlod.lod.DetailRequestQueue(64);
        tree.setDetailRequestQueue(detailQ);

        // LOD2 root ready at (0, 0) with 4 ready LOD1 children; children want to split to missing LOD0
        tree.setColumnGpuReady(2, 0, 0, true);
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                tree.setColumnGpuReady(1, dx, dz, true);
            }
        }
        // Unbounded cut splits LOD2 -> 4 LOD1s and queues missing LOD0 requests
        tree.evaluateCut(32.0, 80.0, 32.0, 1024.0f, 0.0f, 900.0f, 5.0f, 4.0f, null, null, null);
        assertEquals(4, tree.getLastActiveLeafCount());
        assertEquals(0, tree.getLastBudgetDeferredSplits());
        assertEquals(false, detailQ.isEmpty(), "Missing LOD0 children inside split must be forwarded to DetailRequestQueue");

        // Tight budget (maxActiveLeaves = 1) keeps LOD2 intact and does not spam DetailRequestQueue
        detailQ.clear();
        tree.setMemoryBudget(new dev.seedgenlod.lod.LodMemoryBudget.Snapshot(10, 1, 16_384L, 1, 1.0));
        tree.evaluateCut(32.0, 80.0, 32.0, 1024.0f, 0.0f, 900.0f, 5.0f, 4.0f, null, null, null);
        assertEquals(1, tree.getLastActiveLeafCount(), "Tight budget must keep coarser LOD2 parent");
        assertEquals(true, tree.getLastBudgetDeferredSplits() >= 1, "Deferred split must be counted");
        assertEquals(true, detailQ.isEmpty(), "Budget-deferred split must not spam DetailRequestQueue");

        // Reset to unbounded restores full splitting
        tree.setMemoryBudget(dev.seedgenlod.lod.LodMemoryBudget.Snapshot.UNBOUNDED);
        tree.evaluateCut(32.0, 80.0, 32.0, 1024.0f, 0.0f, 900.0f, 5.0f, 4.0f, null, null, null);
        assertEquals(4, tree.getLastActiveLeafCount());
        assertEquals(0, tree.getLastBudgetDeferredSplits());
    }

    @Test
    void columnSpanBufferClampsMergesAndPreservesCavesAndFloatingIslands() {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00777777;
        int caveWall = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00555555;
        int water = (LodSection.TAG_WATER << 24) | 0x003F76E4;
        int lava = (LodSection.TAG_LAVA << 24) | 0x00FF5A14;

        dev.seedgenlod.lod.ColumnSpanBuffer buf = new dev.seedgenlod.lod.ColumnSpanBuffer(8);
        buf.reset(-64, 511);

        // Column (0,0): RLE merge + strict dynamic maxBuildY clamp (blocks Origeon water=744)
        buf.beginColumn(0, 0);
        buf.addSpan(10, 20, stone, 1L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID);
        buf.addSpan(20, 30, stone, 1L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID); // merges into [10,30)
        buf.addVoxel(503, lava, 2L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_LAVA);
        buf.addSpan(504, 744, lava, 2L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_LAVA); // clamped to 512 excl (511 incl)
        assertEquals(2, buf.getSpanCount(0, 0));
        assertEquals(10, buf.bottomAt(buf.getSpanOffset(0, 0)));
        assertEquals(30, buf.topExclAt(buf.getSpanOffset(0, 0)));
        assertEquals(503, buf.bottomAt(buf.getSpanOffset(0, 0) + 1));
        assertEquals(512, buf.topExclAt(buf.getSpanOffset(0, 0) + 1), "Lava span must clamp to maxBuildY + 1");

        // Build 5x5x5 solid block at [5..9] x [10..14] x [5..9] with buried interior culled
        buf.reset(0, 128);
        for (int lz = 5; lz <= 9; lz++) {
            for (int lx = 5; lx <= 9; lx++) {
                buf.beginColumn(lx, lz);
                buf.addSpan(10, 15, stone, 1L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID);
            }
        }
        java.util.Map<Integer, LodSection> solidMap = new java.util.HashMap<>();
        int solidWritten = dev.seedgenlod.lod.SpanSectionWriter.writeBufferToMap(buf, 1, solidMap, 0, 0, 0);
        assertEquals(5 * 5 * 5 - 3 * 3 * 3, solidWritten, "Buried 3x3x3 interior stone must be culled");
        assertEquals(0, solidMap.get(0).get(7, 12, 7), "Interior rock voxel must remain air");
        assertEquals(stone, solidMap.get(0).get(5, 12, 7), "Outer wall voxel must be written");

        // Giant karst cave hollow [12..60) + underground lake [12..16) inside mountain [0..80), plus floating island [100..112)
        buf.reset(0, 128);
        for (int lz = 4; lz <= 8; lz++) {
            for (int lx = 4; lx <= 8; lx++) {
                buf.beginColumn(lx, lz);
                boolean inside = (lx >= 5 && lx <= 7 && lz >= 5 && lz <= 7);
                if (inside) {
                    buf.addSpan(0, 12, caveWall, 1L, (byte) (dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID | dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_CAVE));
                    buf.addSpan(12, 16, water, 2L, (byte) (dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_WATER | dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_CAVE));
                    buf.addSpan(60, 80, caveWall, 1L, (byte) (dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID | dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_CAVE));
                } else {
                    buf.addSpan(0, 80, stone, 1L, dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID);
                }
                if (inside) {
                    buf.addSpan(100, 112, stone, 3L, (byte) (dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SOLID | dev.seedgenlod.lod.ColumnSpanBuffer.FLAG_SURFACE));
                }
            }
        }
        java.util.Map<Integer, LodSection> caveMap = new java.util.HashMap<>();
        dev.seedgenlod.lod.SpanSectionWriter.writeBufferToMap(buf, 1, caveMap, 0, 0, 0);
        // Lake surface Y=15 (sy=0, ly=15), cavern floor Y=11 (sy=0, ly=11), ceiling Y=60 (sy=3, ly=12), wall (4, 30, 6) -> (sy=1, ly=14)
        assertEquals(water, caveMap.get(0).get(6, 15, 6), "Underground lake top must be preserved");
        assertEquals(0, caveMap.get(1).get(6, 14, 6), "Cavern open air must stay empty");
        assertEquals(stone, caveMap.get(1).get(4, 14, 6), "Cavern side wall must be preserved");
        assertEquals(caveWall, caveMap.get(3).get(6, 12, 6), "Cavern ceiling must be preserved");
        // Floating island bottom Y=100 (sy=6, ly=4) and top Y=111 (sy=6, ly=15), open sky between 80..99
        assertNull(caveMap.get(5), "Open air section below floating island must not be allocated");
        assertEquals(stone, caveMap.get(6).get(6, 4, 6), "Floating island bottom must be preserved");
        assertEquals(stone, caveMap.get(6).get(6, 15, 6), "Floating island top must be preserved");
        assertEquals(0, caveMap.get(6).get(6, 10, 6), "Floating island buried interior must be culled");
        for (LodSection s : solidMap.values()) s.close();
        for (LodSection s : caveMap.values()) s.close();
    }

    @Test
    void lodMemoryBudgetDynamicEmaCalibrationAdaptsToWorldAndGpu() {
        // First sample initializes directly; subsequent samples smooth via EMA
        long ema0 = dev.seedgenlod.lod.LodMemoryBudget.updateBytesPerSectionEma(0L, 10_000_000L, 1000, 0.2);
        assertEquals(10_000L, ema0);
        long ema1 = dev.seedgenlod.lod.LodMemoryBudget.updateBytesPerSectionEma(ema0, 30_000_000L, 1000, 0.2);
        assertEquals(14_000L, ema1, "EMA(alpha=0.2) of 10k -> 30k must be 14k");

        double spl0 = dev.seedgenlod.lod.LodMemoryBudget.updateSectionsPerLeafEma(0.0, 400, 100, 0.25);
        assertEquals(4.0, spl0, 1e-6);
        double spl1 = dev.seedgenlod.lod.LodMemoryBudget.updateSectionsPerLeafEma(spl0, 800, 100, 0.25);
        assertEquals(5.0, spl1, 1e-6);

        // Unknown driver VRAM (<= 0) returns UNBOUNDED so unknown GPUs are never capped
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                -1L, 64L * 1024L * 1024L, 16_384L, 4.0, false).isUnbounded());
        assertEquals(true, dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(
                0L, 64L * 1024L * 1024L, 16_384L, 4.0, true).isUnbounded());

        // Low-VRAM GPU gets tighter budget than high-VRAM GPU, and expanded pipeline applies 4x factor
        long mb = 1024L * 1024L;
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot lowGpu =
                dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(512L * mb, 64L * mb, 16_384L, 4.0, false);
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot highGpu =
                dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(8192L * mb, 64L * mb, 16_384L, 4.0, false);
        dev.seedgenlod.lod.LodMemoryBudget.Snapshot lowGpuExpanded =
                dev.seedgenlod.lod.LodMemoryBudget.fromMeasuredRuntime(512L * mb, 64L * mb, 16_384L, 4.0, true);
        assertEquals(true, highGpu.maxActiveLeaves() > lowGpu.maxActiveLeaves());
        assertEquals(true, lowGpu.maxActiveLeaves() > lowGpuExpanded.maxActiveLeaves());
        assertEquals(true, lowGpuExpanded.maxActiveLeaves() >= 1, "Budget must never deadlock to 0 leaves");
    }

    @Test
    void uniformSolidInteriorSectionPropagatesToLod1WithoutHolesOrQuads() {
        try (SvdagBrickPool pool = new SvdagBrickPool();
             LodWorldPyramid pyramid = new LodWorldPyramid(pool)) {
            int beforeBricks = pool.getUniqueBrickCount();
            int[] solid = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            byte[] zeroSky = new byte[LodSection.VOLUME];
            Arrays.fill(solid, LodSection.SOLID_INTERIOR_SENTINEL);

            LodSection direct = pyramid.getOrCreateSection(0, 10, 2, 10);
            direct.fillFromArray(solid, uvs, null, null);
            direct.setSkyLightGrid(zeroSky);
            assertEquals(beforeBricks, pool.getUniqueBrickCount(),
                    "Uniform SOLID_INTERIOR_SENTINEL section must allocate 0 SVDAG leaf bricks");
            assertEquals(0, direct.getSkyLightMode(),
                    "All-zero skylight on solid rock section must store uniform 0 without a byte array");
            assertEquals(0, LodGreedyMesher.mesh(direct, null).quadCount(),
                    "100%-solid SOLID_INTERIOR_SENTINEL section must emit 0 quads");

            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(
                            2, solid, uvs, null, null, null, zeroSky))
            ));
            LodSection sec0 = pyramid.getSection(0, 0, 2, 0);
            assertNotNull(sec0, "100%-solid LOD0 section must be retained as SOLID_INTERIOR_SENTINEL");
            assertEquals(0, LodGreedyMesher.mesh(sec0, null).quadCount(),
                    "100%-solid LOD0 section must emit 0 quads");

            LodSection lod1 = pyramid.getSection(1, 0, 1, 0);
            assertNotNull(lod1, "Propagating a 100%-solid LOD0 section must populate its LOD1 parent");
            for (int y = 0; y < 8; y++) {
                for (int z = 0; z < 8; z++) {
                    for (int x = 0; x < 8; x++) {
                        assertEquals(LodSection.SOLID_INTERIOR_SENTINEL, lod1.get(x, y, z),
                                "LOD1 quadrant above 100%-solid LOD0 rock must stay SOLID_INTERIOR_SENTINEL, not air");
                    }
                }
            }
            assertEquals(0, LodGreedyMesher.mesh(lod1, null).quadCount(),
                    "LOD1 parent containing only uniform SOLID_INTERIOR_SENTINEL must emit 0 quads");
        }
    }

    @Test
    void drainDirtyMeshKeysLargeBacklogRebucketsOnCenterMoveAndStaysBounded() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            pyramid.setPriorityCenterChunk(0, 0);
            for (int x = 0; x < 40; x++) {
                for (int z = 0; z < 30; z++) {
                    pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, x, 4, z));
                }
            }
            for (int x = 96; x < 110; x++) {
                for (int z = 96; z < 110; z++) {
                    pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, x, 4, z));
                }
            }
            int initialDirty = pyramid.getDirtyMeshCount();
            assertEquals(1200 + 196, initialDirty);

            var nearZero = pyramid.drainDirtyMeshKeys(32);
            assertEquals(32, nearZero.size());
            for (long key : nearZero) {
                int dist = Math.max(Math.abs(LodWorldPyramid.unpackSx(key)), Math.abs(LodWorldPyramid.unpackSz(key)));
                assertEquals(true, dist <= 12, "Large backlog drain near (0,0) must pick inner shell keys first, got dist=" + dist);
            }

            pyramid.setPriorityCenterChunk(100, 100);
            var nearHundred = pyramid.drainDirtyMeshKeys(16);
            assertEquals(16, nearHundred.size());
            for (long key : nearHundred) {
                int dist = Math.max(Math.abs(LodWorldPyramid.unpackSx(key) - 100), Math.abs(LodWorldPyramid.unpackSz(key) - 100));
                assertEquals(true, dist <= 4, "After moving priority center to (100,100), drain must rebucket to shell 0 around (100,100), got dist=" + dist);
            }

            pyramid.clear();
            assertEquals(0, pyramid.getDirtyMeshCount());
            assertEquals(0, pyramid.drainDirtyMeshKeys(16).size());
        }
    }

    @Test
    void collectDistinctBlockIdsAndAtomicCaptureClearDirty() {
        try (LodSection sec = new LodSection(0, 0, 4, 0)) {
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            int[] blockIds = new int[LodSection.VOLUME];
            colors[LodSection.index(1, 1, 1)] = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
            blockIds[LodSection.index(1, 1, 1)] = 101;
            colors[LodSection.index(8, 8, 8)] = (LodSection.TAG_PARTIAL << 24) | 0x00FFFFFF;
            blockIds[LodSection.index(8, 8, 8)] = 202;

            sec.fillFromArrayDeferred(colors, uvs, null, blockIds, false);
            it.unimi.dsi.fastutil.ints.IntOpenHashSet scratch = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
            scratch.add(999);
            sec.collectDistinctBlockIds(scratch);
            assertEquals(2, scratch.size());
            assertEquals(true, scratch.contains(101) && scratch.contains(202) && !scratch.contains(999));

            long revBeforeCommit = sec.getMeshRevision();
            assertEquals(true, sec.isDirtyMesh());
            assertEquals(revBeforeCommit, sec.captureRevisionAndClearDirtyMesh());
            assertFalse(sec.isDirtyMesh());

            assertEquals(true, sec.commitDenseToSvdag());
            scratch.add(888);
            sec.collectDistinctBlockIds(scratch);
            assertEquals(2, scratch.size());
            assertEquals(true, scratch.contains(101) && scratch.contains(202) && !scratch.contains(888));
        }
    }

    @Test
    void meshWorkerRespectsThreadBudgetAndInFlightCap() {
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            var worker = new dev.seedgenlod.render.common.LodMeshWorker(pyramid);
            try {
                assertEquals(true, worker.getThreadCount() >= 1 && worker.getThreadCount() <= 3,
                        "Mesher thread count must stay capped <= 3 to avoid starving Sodium/Seedgen");

                var gate = new java.util.concurrent.CountDownLatch(1);
                worker.setModelQuadSupport(blockId -> {
                    try {
                        gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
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

                for (int x = 0; x < 120; x++) {
                    LodSection sec = pyramid.getOrCreateSection(0, x, 4, 0);
                    sec.fillFromArray(colors, uvs, subBoxes, blockIds);
                    pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, x, 4, 0));
                }
                worker.scheduleDirtySections();
                assertEquals(true, worker.getInFlightCount() <= 64,
                        "scheduleDirtySections must enforce MAX_IN_FLIGHT=64 instead of overshooting with a 256-key batch");
                assertEquals(true, pyramid.getDirtyMeshCount() >= 56,
                        "Unscheduled dirty keys beyond MAX_IN_FLIGHT must remain queued in pyramid");
                gate.countDown();
            } finally {
                worker.shutdown();
            }
        }
    }

    @Test
    void fillCoarseColumnsSkipsUnchangedWriteWhenUnrefined() {
        try (LodSection sec = new LodSection(4, 0, 1, 0)) {
            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            colors[0] = (LodSection.TAG_OPAQUE << 24) | 0x0066AA44;
            assertEquals(true, sec.fillCoarseColumns(colors, uvs, null));
            long revAfterFirst = sec.getMeshRevision();
            assertEquals(false, sec.fillCoarseColumns(colors, uvs, null),
                    "Identical coarse fill with refinedColCount == 0 must be a no-op");
            assertEquals(revAfterFirst, sec.getMeshRevision(),
                    "No-op fillCoarseColumns must not bump meshRevision");
        }
    }

    @Test
    void spiralQueueExpandsCoarseRingsTowardNearestNeighborCorner() throws Exception {
        var queue = new dev.seedgenlod.worldgen.scheduling.SpiralChunkQueue();
        // Player at chunk (7, 2) is in the NW corner of LOD7 cell (0, 0), closest to (-1, 0), (-1, -1), (0, -1).
        queue.reset(7, 2, 512);
        var signXField = queue.getClass().getDeclaredField("spiralSignX");
        var signZField = queue.getClass().getDeclaredField("spiralSignZ");
        signXField.setAccessible(true);
        signZField.setAccessible(true);
        int[] sx = (int[]) signXField.get(queue);
        int[] sz = (int[]) signZField.get(queue);
        assertEquals(-1, sx[7], "LOD7 spiral must step West first when player is in W half of cell");
        assertEquals(-1, sz[7], "LOD7 spiral must step North first when player is in N half of cell");
        assertEquals(1, sx[0], "LOD0 spiral stays canonical");
        assertEquals(1, sz[0], "LOD0 spiral stays canonical");
    }

    @Test
    void lod0WithDeepCaveSectionDoesNotHollowCoarseCliffBetweenCaveAndSurface() {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        int caveStone = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x00606060;
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            // Coarse LOD4 cliff at sy=1 (world Y 256..511), e.g. mountain skirt under ground at Y=400
            int[] c4 = new int[LodSection.VOLUME];
            long[] u4 = new long[LodSection.VOLUME];
            for (int y = 0; y < 12; y++) {
                c4[LodSection.index(0, y, 0)] = stone;
            }
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    4, 0, 0, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(1, c4, u4))
            ));

            // Authoritative LOD0 has deep cave at sy=1 (Y=16..31) AND surface at sy=25 (Y=400..415); sy=2..24 are empty.
            int[] d1 = new int[LodSection.VOLUME];
            int[] d25 = new int[LodSection.VOLUME];
            long[] du = new long[LodSection.VOLUME];
            d1[LodSection.index(0, 0, 0)] = caveStone;
            d25[LodSection.index(0, 0, 0)] = stone;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 0, 0, List.of(
                            new AutonomousWorldGenEngine.GeneratedSectionData(1, d1, du),
                            new AutonomousWorldGenEngine.GeneratedSectionData(25, d25, du)
                    )
            ));

            // Underground LOD4 cliff below sy=25 (y=0..8 in sy=1 -> Y=256..399) must NOT be wiped to air!
            LodSection lod4 = pyramid.getSection(4, 0, 1, 0);
            assertNotNull(lod4);
            assertEquals(stone, lod4.get(0, 5, 0),
                    "clearStaleParentSkyQuadrants must use maxPopulatedSy so underground caves never hollow out cliffs below surface");
        }
    }

    @Test
    void lodColumnCodecScratchRoundTripsAllBpvsAndIsolatesRefinedBitsAcrossSections() throws Exception {
        Class<?> codecClass = Class.forName("dev.seedgenlod.lod.LodColumnCodec");
        Method serialize = codecClass.getDeclaredMethod("serializeColumnSections", List.class);
        serialize.setAccessible(true);
        Method deserialize = codecClass.getDeclaredMethod(
                "deserializeColumnSections",
                byte[].class, int.class, int.class, int.class, SvdagBrickPool.class, byte.class, long.class
        );
        deserialize.setAccessible(true);
        Method compress = codecClass.getDeclaredMethod("compressPayload", byte[].class, boolean.class);
        compress.setAccessible(true);
        Method decompress = codecClass.getDeclaredMethod("decompressPayload", byte[].class, int.class, boolean.class);
        decompress.setAccessible(true);
        Method crc32 = codecClass.getDeclaredMethod("crc32", byte[].class);
        crc32.setAccessible(true);

        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
            int[] paletteCounts = {1, 8, 64, 320}; // bpv=0, 4, 8, 16
            List<LodSection> input = new java.util.ArrayList<>();
            for (int s = 0; s < paletteCounts.length; s++) {
                LodSection sec = new LodSection(pool, 0, 2, s, -3);
                int[] colors = new int[LodSection.VOLUME];
                long[] uvs = new long[LodSection.VOLUME];
                int[] subs = new int[LodSection.VOLUME];
                int[] bids = new int[LodSection.VOLUME];
                int unique = paletteCounts[s];
                for (int i = 0; i < LodSection.VOLUME; i++) {
                    int k = i % unique;
                    colors[i] = (LodSection.TAG_OPAQUE << 24) | (0x100000 + k * 7919);
                    uvs[i] = 1000L + k;
                    if (s == 2) subs[i] = (k % 3 == 0) ? 0x80000004 : 0;
                    if (s == 3) bids[i] = k + 1;
                }
                sec.fillFromArray(colors, uvs, s == 2 ? subs : null, s == 3 ? bids : null);
                if (s == 0) {
                    sec.markColumnRefined(3, 5);
                }
                input.add(sec);
            }
            try {
                byte[] raw = (byte[]) serialize.invoke(null, input);
                int rawCrc = (int) crc32.invoke(null, (Object) raw);
                byte[] comp = (byte[]) compress.invoke(null, raw, true);
                byte[] decomp = (byte[]) decompress.invoke(null, comp, raw.length, true);
                assertNotNull(decomp);
                assertEquals(rawCrc, (int) crc32.invoke(null, (Object) decomp));

                @SuppressWarnings("unchecked")
                List<LodSection> out = (List<LodSection>) deserialize.invoke(
                        null, decomp, 0, 2, -3, pool, LodSection.ORIGIN_SEEDGEN, 7L);
                assertNotNull(out);
                assertEquals(4, out.size());
                try {
                    assertEquals(true, out.get(0).isColumnRefined(3, 5));
                    assertEquals(false, out.get(1).isColumnRefined(3, 5),
                            "Refined flags from section 0 must not bleed into section 1");
                    assertEquals(input.get(3).get(15, 15, 15), out.get(3).get(15, 15, 15));
                    assertEquals(input.get(3).getBlockId(15, 15, 15), out.get(3).getBlockId(15, 15, 15));
                    assertEquals(input.get(2).getSubBox(0, 0, 0), out.get(2).getSubBox(0, 0, 0));
                } finally {
                    out.forEach(LodSection::close);
                }
            } finally {
                input.forEach(LodSection::close);
            }
        }
    }

    @Test
    void denseStagingTracksActiveCountAndCommitsToSvdagUnderBacklog() {
        long gb = 1024L * 1024L * 1024L;
        int cap2g = LodSection.computeMaxDenseStagingSections(2L * gb);
        int cap10g = LodSection.computeMaxDenseStagingSections(10L * gb);
        assertEquals(true, cap2g >= 128 && cap2g < cap10g && cap10g <= 2048);

        int baseActive = LodSection.getActiveDenseStagingCount();
        try (OffHeapSlabArena arena = new OffHeapSlabArena(false);
             SvdagBrickPool pool = new SvdagBrickPool(arena, false, false)) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
            int[] c = new int[LodSection.VOLUME];
            long[] u = new long[LodSection.VOLUME];
            c[0] = stone;
            try (LodSection sec = new LodSection(pool, 0, 0, 0, 0)) {
                sec.fillFromArrayDeferred(c, u, null, null, false);
                assertEquals(true, sec.hasDenseStaging());
                assertEquals(baseActive + 1, LodSection.getActiveDenseStagingCount());
                sec.commitDenseToSvdag();
                assertEquals(false, sec.hasDenseStaging());
                assertEquals(baseActive, LodSection.getActiveDenseStagingCount());
                assertEquals(stone, sec.get(0, 0, 0));
            }
            assertEquals(baseActive, LodSection.getActiveDenseStagingCount());
        }

        // High dirtyMeshCount backlog forces immediate off-heap SVDAG commit on ingest
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00777777;
            int preloadCap = LodSection.computeMaxDenseStagingSections(Runtime.getRuntime().maxMemory());
            for (int i = 0; i < preloadCap + 4; i++) {
                pyramid.requeueDirtyMesh(LodWorldPyramid.packKey(0, 500 + i, 0, 0));
            }
            int[] dColors = new int[LodSection.VOLUME];
            long[] dUvs = new long[LodSection.VOLUME];
            dColors[LodSection.index(2, 2, 2)] = stone;
            pyramid.ingestAutonomousColumn(new AutonomousWorldGenEngine.GeneratedLodColumn(
                    0, 1, 1, List.of(new AutonomousWorldGenEngine.GeneratedSectionData(4, dColors, dUvs))
            ));
            LodSection ingested = pyramid.getSection(0, 1, 4, 1);
            assertNotNull(ingested);
            assertEquals(false, ingested.hasDenseStaging(),
                    "When dirtyMesh backlog exceeds budget, LOD0 ingest must commit straight to off-heap SVDAG");
            assertEquals(stone, ingested.get(2, 2, 2));
        }
        assertEquals(baseActive, LodSection.getActiveDenseStagingCount());
    }

    @Test
    void seedgenManagerBackpressureThrottlesBackgroundAndPyramidCommitsDenseSections() {
        // Under normal queue depth, full slots are available
        assertEquals(10, SeedgenManager.computeBackgroundSlots(10, 100, 100, 5, false));
        // Soft mesh/disk backlog halves background generation
        assertEquals(5, SeedgenManager.computeBackgroundSlots(10, 1000, 100, 5, false));
        // Hard mesh/disk backlog pauses background generation while keeping viewport demand unblocked
        assertEquals(0, SeedgenManager.computeBackgroundSlots(10, 3000, 100, 5, false));
        assertEquals(0, SeedgenManager.computeBackgroundSlots(10, 100, 3000, 5, false));
        assertEquals(10, SeedgenManager.computeBackgroundSlots(10, 5000, 5000, 5, true));
        assertEquals(256, SeedgenManager.computeDynamicFlushBatch(100));
        assertEquals(1500, SeedgenManager.computeDynamicFlushBatch(3000));
        assertEquals(2048, SeedgenManager.computeDynamicFlushBatch(8000));

        // commitExcessDenseStaging drains staged sections cleanly to off-heap SVDAG
        try (LodWorldPyramid pyramid = new LodWorldPyramid()) {
            int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
            LodSection sec = pyramid.getOrCreateSection(0, 0, 4, 0);
            int[] c = new int[LodSection.VOLUME];
            long[] u = new long[LodSection.VOLUME];
            c[0] = stone;
            sec.fillFromArrayDeferred(c, u, null, null, false);
            assertEquals(true, sec.hasDenseStaging());
            int committed = pyramid.commitExcessDenseStaging(8);
            assertEquals(1, committed);
            assertEquals(false, sec.hasDenseStaging());
            assertEquals(stone, sec.get(0, 0, 0));
        }
    }

    @Test
    void lodSkyLightSolverScratchDoesNotLeakStateAcrossCalls() {
        int stone = (LodSection.TAG_OPAQUE << 24) | 0x00808080;
        int leaves = (LodSection.TAG_FOLIAGE_OPAQUE << 24) | 0x00228822;

        // First call: thick roof casting dark shadow underneath with horizontal BFS bleed from side air
        it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<int[]> darkMap =
                new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
        int[] roof = new int[LodSection.VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 14; x++) {
                roof[LodSection.index(x, 10, z)] = stone;
            }
        }
        darkMap.put(4, roof);
        var darkSky = dev.seedgenlod.lod.LodSkyLightSolver.solveColumnSkyLight(darkMap, 4, 4);
        byte[] darkArr = darkSky.get(4);
        assertEquals(15, darkArr[LodSection.index(15, 10, 8)] & 0xFF);
        assertEquals(0, darkArr[LodSection.index(5, 10, 8)] & 0xFF);
        // Directly under solid roof gets 0 vertically, then horizontal BFS bleed from x=14
        assertEquals(14, darkArr[LodSection.index(13, 9, 8)] & 0xFF);

        // Second call on same thread with clean single-leaf column must not inherit previous colSky or queue
        it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<int[]> cleanMap =
                new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
        int[] cleanColors = new int[LodSection.VOLUME];
        cleanColors[LodSection.index(5, 12, 8)] = leaves;
        cleanMap.put(0, cleanColors);
        var cleanSky1 = dev.seedgenlod.lod.LodSkyLightSolver.solveColumnSkyLight(cleanMap, 0, 0);
        var cleanSky2 = dev.seedgenlod.lod.LodSkyLightSolver.solveColumnSkyLight(cleanMap, 0, 0);
        org.junit.jupiter.api.Assertions.assertArrayEquals(cleanSky1.get(0), cleanSky2.get(0));
        assertEquals(15, cleanSky1.get(0)[LodSection.index(0, 0, 0)] & 0xFF);
        // Attenuation 1 through single leaf voxel at (5,12,8) leaves vertical sky=14 at (5,11,8), boosted or attenuated
        assertEquals(14, cleanSky1.get(0)[LodSection.index(5, 12, 8)] & 0xFF);
    }

}
