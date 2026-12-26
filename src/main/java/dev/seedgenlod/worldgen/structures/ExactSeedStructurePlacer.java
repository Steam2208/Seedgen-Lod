package dev.seedgenlod.worldgen.structures;

import dev.seedgenlod.SeedgenLodMod;
import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.StructureAccess;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * Seed-exact 1:1 SURFACE_STRUCTURES placer for LOD0 detail chunks.
 * Uses ChunkGeneratorStructureState, Structure.generate, and StructureStart.placeInChunk
 * so vanilla and modded surface structures (villages, outposts, ctov, structurify, etc.)
 * match real world chunks and prevent trees from spawning on roofs or roads.
 */
public final class ExactSeedStructurePlacer {
    private static final int STRUCTURE_SCAN_RADIUS = 8; // Vanilla max structure reference radius (128 blocks)
    private static final int START_CACHE_SHARDS = 16;
    private static final int SURFACE_STRUCTURES_STEP = GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal();
    private static final CompletableFuture<List<StructureStart>> EMPTY_STARTS_FUTURE =
            CompletableFuture.completedFuture(Collections.emptyList());
    private static final AtomicInteger LOGGED_ERRORS = new AtomicInteger(0);

    public static int computeShardCapacity(long maxHeapBytes, int shardCount) {
        long safeHeap = Math.max(256L * 1024L * 1024L, maxHeapBytes);
        long targetTotal = Math.max(256L, Math.min(4096L, safeHeap / (4L * 1024L * 1024L)));
        int shards = Math.max(1, shardCount);
        return (int) Math.max(16L, targetTotal / shards);
    }

    public static int computeMaxTileMasks(long maxHeapBytes) {
        long safeHeap = Math.max(256L * 1024L * 1024L, maxHeapBytes);
        return (int) Math.max(1024L, Math.min(8192L, safeHeap / (1024L * 1024L)));
    }

    @FunctionalInterface
    private interface ChunkVisitor {
        void accept(int scx, int scz);
    }

    public enum MacroKind {
        ROAD_OR_PLATFORM,
        BUILDING,
        MANSION,
        MONUMENT,
        OUTPOST,
        BRIDGE,
        METEORITE
    }

    public record MacroStructureBox(
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            MacroKind kind
    ) {
        public boolean intersectsXZ(int x0, int z0, int x1, int z1) {
            return maxX >= x0 && minX <= x1 && maxZ >= z0 && minZ <= z1;
        }
    }

    private final long seed;
    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final RegistryAccess registries;
    private final Registry<Biome> biomeRegistry;
    private final Registry<Structure> structureRegistry;
    private final ServerLevel serverLevel;
    private final LevelHeightAccessor heightAccessor;
    private final ChunkGeneratorStructureState structureState;
    private final StructureTemplateManager templateManager;
    private final StructureManager structureManager;
    private final ProbeStructureManager probeStructureManager;
    private final List<Holder<StructureSet>> surfaceStructureSets;

    private static final class StartShardMap extends LinkedHashMap<Long, CompletableFuture<List<StructureStart>>> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        StartShardMap(int maxEntries) {
            super(Math.min(64, maxEntries + 1), 0.75f, true);
            this.maxEntries = Math.max(16, maxEntries);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, CompletableFuture<List<StructureStart>>> eldest) {
            return size() > maxEntries;
        }
    }

    private static final class Ref<T> {
        @Nullable
        T value;
    }

    private final StartShardMap[] startShards = new StartShardMap[START_CACHE_SHARDS];
    private final int maxTileMasks;
    private final ConcurrentHashMap<Long, Long> tileMaskCache = new ConcurrentHashMap<>(512);
    private final Queue<Long> tileMaskOrder = new ConcurrentLinkedQueue<>();

    public ExactSeedStructurePlacer(
            long seed,
            ChunkGenerator generator,
            RandomState randomState,
            RegistryAccess registries,
            ServerLevel serverLevel,
            LevelHeightAccessor heightAccessor
    ) {
        this.seed = seed;
        this.generator = generator;
        this.randomState = randomState;
        this.registries = registries;
        this.biomeRegistry = registries.registryOrThrow(Registries.BIOME);
        this.structureRegistry = registries.registryOrThrow(Registries.STRUCTURE);
        this.serverLevel = serverLevel;
        this.heightAccessor = heightAccessor;
        this.structureState = serverLevel.getChunkSource().getGeneratorState();
        this.templateManager = serverLevel.getStructureManager();
        this.structureManager = serverLevel.structureManager();
        this.probeStructureManager = new ProbeStructureManager(serverLevel, seed);

        List<Holder<StructureSet>> filtered = new ArrayList<>();
        for (Holder<StructureSet> setHolder : structureState.possibleStructureSets()) {
            StructureSet set = setHolder.value();
            for (StructureSet.StructureSelectionEntry entry : set.structures()) {
                if (isSurfaceStructure(entry.structure().value())) {
                    filtered.add(setHolder);
                    break;
                }
            }
        }
        this.surfaceStructureSets = filtered;
        long maxHeapBytes = Runtime.getRuntime().maxMemory();
        int shardCapacity = computeShardCapacity(maxHeapBytes, START_CACHE_SHARDS);
        this.maxTileMasks = computeMaxTileMasks(maxHeapBytes);
        for (int s = 0; s < START_CACHE_SHARDS; s++) {
            this.startShards[s] = new StartShardMap(shardCapacity);
        }
        SeedgenLodMod.LOGGER.info(
                "ExactSeedStructurePlacer indexed {}/{} surface StructureSets",
                surfaceStructureSets.size(), structureState.possibleStructureSets().size()
        );
    }

    /**
     * Collects all valid surface StructureStarts intersecting chunk (cx, cz) for Beardifier terrain
     * flattening/carving and binds start/reference metadata onto centerChunk.
     */
    public StructureManager bindAndCreateStructureManager(ProtoChunk centerChunk) {
        if (surfaceStructureSets.isEmpty()) {
            return new ChunkStructureManager(serverLevel, registries, seed, Collections.emptyList());
        }
        ChunkPos targetChunk = centerChunk.getPos();
        BoundingBox chunkBB = new BoundingBox(
                targetChunk.getMinBlockX(),
                heightAccessor.getMinBuildHeight(),
                targetChunk.getMinBlockZ(),
                targetChunk.getMaxBlockX(),
                heightAccessor.getMaxBuildHeight() - 1,
                targetChunk.getMaxBlockZ()
        );
        BoundingBox nearBB = new BoundingBox(
                chunkBB.minX() - 16, chunkBB.minY(), chunkBB.minZ() - 16,
                chunkBB.maxX() + 16, chunkBB.maxY(), chunkBB.maxZ() + 16
        );
        Ref<List<StructureStart>> overlappingHolder = new Ref<>();
        Ref<Map<Structure, StructureStart>> ownHolder = new Ref<>();
        Ref<Map<Structure, LongSet>> refHolder = new Ref<>();

        int cx = targetChunk.x;
        int cz = targetChunk.z;
        forEachPlacementChunkInRange(
                cx - STRUCTURE_SCAN_RADIUS,
                cz - STRUCTURE_SCAN_RADIUS,
                cx + STRUCTURE_SCAN_RADIUS,
                cz + STRUCTURE_SCAN_RADIUS,
                (scx, scz) -> {
                    List<StructureStart> starts = getOrGenerateStarts(scx, scz);
                    long packedOrigin = ChunkPos.asLong(scx, scz);
                    boolean isCenter = (scx == cx && scz == cz);
                    for (int i = 0, n = starts.size(); i < n; i++) {
                        StructureStart start = starts.get(i);
                        if (!start.isValid()) {
                            continue;
                        }
                        if (isCenter) {
                            if (ownHolder.value == null) ownHolder.value = new HashMap<>(4);
                            ownHolder.value.put(start.getStructure(), start);
                        }
                        if (start.getBoundingBox().intersects(nearBB)) {
                            if (overlappingHolder.value == null) overlappingHolder.value = new ArrayList<>(4);
                            overlappingHolder.value.add(start);
                        }
                        if (start.getBoundingBox().intersects(chunkBB)) {
                            if (refHolder.value == null) refHolder.value = new HashMap<>(4);
                            refHolder.value.computeIfAbsent(start.getStructure(), k -> new LongOpenHashSet()).add(packedOrigin);
                        }
                    }
                }
        );
        if (ownHolder.value != null) {
            centerChunk.setAllStarts(ownHolder.value);
        }
        if (refHolder.value != null) {
            centerChunk.setAllReferences(refHolder.value);
        }
        return new ChunkStructureManager(serverLevel, registries, seed,
                overlappingHolder.value != null ? overlappingHolder.value : Collections.emptyList());
    }

    /**
     * Collects coarse structural bounding footprints intersecting [minWx..maxWx] x [minWz..maxWz]
     * for lightweight LOD1..LOD3 roof/wall/road projection without executing per-block piece decoration.
     */
    public List<MacroStructureBox> collectMacroFootprints(int minWx, int minWz, int maxWx, int maxWz) {
        if (surfaceStructureSets.isEmpty()) {
            return Collections.emptyList();
        }
        int minCx = (minWx >> 4) - STRUCTURE_SCAN_RADIUS;
        int maxCx = (maxWx >> 4) + STRUCTURE_SCAN_RADIUS;
        int minCz = (minWz >> 4) - STRUCTURE_SCAN_RADIUS;
        int maxCz = (maxWz >> 4) + STRUCTURE_SCAN_RADIUS;
        Ref<List<MacroStructureBox>> boxesHolder = new Ref<>();

        forEachPlacementChunkInRange(minCx, minCz, maxCx, maxCz, (scx, scz) -> {
            List<StructureStart> starts = getOrGenerateStarts(scx, scz);
            for (int i = 0, n = starts.size(); i < n; i++) {
                StructureStart start = starts.get(i);
                if (!start.isValid()) {
                    continue;
                }
                BoundingBox startBB = start.getBoundingBox();
                if (startBB.maxX() < minWx || startBB.minX() > maxWx
                        || startBB.maxZ() < minWz || startBB.minZ() > maxWz) {
                    continue;
                }
                MacroKind baseKind = classifyMacroKind(start.getStructure());
                List<StructurePiece> pieces = start.getPieces();
                if (baseKind == MacroKind.METEORITE) {
                    BoundingBox centerBB = pieces.isEmpty() ? startBB : pieces.get(0).getBoundingBox();
                    int mx = (centerBB.minX() + centerBB.maxX()) >> 1;
                    int my = centerBB.minY();
                    int mz = (centerBB.minZ() + centerBB.maxZ()) >> 1;
                    if (mx + 4 >= minWx && mx - 4 <= maxWx && mz + 4 >= minWz && mz - 4 <= maxWz) {
                        if (boxesHolder.value == null) {
                            boxesHolder.value = new ArrayList<>(16);
                        }
                        boxesHolder.value.add(new MacroStructureBox(
                                mx - 4, my - 1, mz - 4,
                                mx + 4, my + 3, mz + 4,
                                MacroKind.METEORITE
                        ));
                    }
                    continue;
                }
                for (int p = 0, pn = pieces.size(); p < pn; p++) {
                    StructurePiece piece = pieces.get(p);
                    BoundingBox pbb = piece.getBoundingBox();
                    if (pbb.maxX() < minWx || pbb.minX() > maxWx
                            || pbb.maxZ() < minWz || pbb.minZ() > maxWz) {
                        continue;
                    }
                    int xSpan = pbb.getXSpan();
                    int zSpan = pbb.getZSpan();
                    int ySpan = pbb.maxY() - pbb.minY() + 1;
                    if (baseKind != MacroKind.MONUMENT && pbb.maxY() < 40) {
                        continue;
                    }
                    if (ySpan <= 3 && baseKind != MacroKind.BRIDGE) {
                        // Never flood coarse LOD2..3 terrain with rectangular dirt_path patches from street/plaza bounding boxes.
                        continue;
                    }
                    if (xSpan < 4 || zSpan < 4) {
                        continue;
                    }
                    if (piece instanceof PoolElementStructurePiece poolPiece
                            && shouldSkipCoarsePoolPiece(poolPiece.getElement().toString().toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    int minX = pbb.minX();
                    int maxX = pbb.maxX();
                    int minZ = pbb.minZ();
                    int maxZ = pbb.maxZ();
                    if (baseKind == MacroKind.BUILDING && xSpan >= 8 && zSpan >= 8) {
                        minX++;
                        maxX--;
                        minZ++;
                        maxZ--;
                    }
                    if (boxesHolder.value == null) {
                        boxesHolder.value = new ArrayList<>(16);
                    }
                    boxesHolder.value.add(new MacroStructureBox(
                            minX, pbb.minY(), minZ,
                            maxX, pbb.maxY(), maxZ,
                            baseKind
                    ));
                }
            }
        });
        return boxesHolder.value != null ? boxesHolder.value : Collections.emptyList();
    }

    private MacroKind classifyMacroKind(Structure structure) {
        var key = structureRegistry.getKey(structure);
        if (key == null) {
            return MacroKind.BUILDING;
        }
        String path = key.getPath().toLowerCase(Locale.ROOT);
        if (path.contains("meteorite")) {
            return MacroKind.METEORITE;
        }
        if (path.contains("monument")) {
            return MacroKind.MONUMENT;
        }
        if (path.contains("mansion")) {
            return MacroKind.MANSION;
        }
        if (path.contains("outpost") || path.contains("tower") || path.contains("bastion")) {
            return MacroKind.OUTPOST;
        }
        if (path.contains("bridge") || path.contains("viaduct")) {
            return MacroKind.BRIDGE;
        }
        return MacroKind.BUILDING;
    }

    private static boolean shouldSkipCoarsePoolPiece(String desc) {
        if (desc.contains("empty") || desc.contains("terminator") || desc.contains("street")
                || desc.contains("road") || desc.contains("path") || desc.contains("lamp")
                || desc.contains("lantern") || desc.contains("fence") || desc.contains("hedge")
                || desc.contains("flower") || desc.contains("decor") || desc.contains("tree")) {
            return true;
        }
        boolean looksLikeBuilding = desc.contains("house") || desc.contains("cottage")
                || desc.contains("hall") || desc.contains("inn") || desc.contains("tavern")
                || desc.contains("church") || desc.contains("temple") || desc.contains("library")
                || desc.contains("smith") || desc.contains("bakery") || desc.contains("tower")
                || desc.contains("mill") || desc.contains("manor") || desc.contains("shop");
        return !looksLikeBuilding && (desc.contains("farm") || desc.contains("field")
                || desc.contains("garden") || desc.contains("crop") || desc.contains("pasture")
                || desc.contains("pen") || desc.contains("well") || desc.contains("courtyard")
                || desc.contains("plaza") || desc.contains("fountain"));
    }

    /**
     * Returns all valid surface StructureStarts intersecting chunk (cx, cz), or an empty list if none.
     */
    public List<StructureStart> collectOverlappingStarts(int cx, int cz) {
        if (surfaceStructureSets.isEmpty()) {
            return Collections.emptyList();
        }
        ChunkPos targetChunk = new ChunkPos(cx, cz);
        BoundingBox chunkBB = new BoundingBox(
                targetChunk.getMinBlockX(),
                heightAccessor.getMinBuildHeight(),
                targetChunk.getMinBlockZ(),
                targetChunk.getMaxBlockX(),
                heightAccessor.getMaxBuildHeight() - 1,
                targetChunk.getMaxBlockZ()
        );
        Ref<List<StructureStart>> overlappingHolder = new Ref<>();
        forEachPlacementChunkInRange(
                cx - STRUCTURE_SCAN_RADIUS,
                cz - STRUCTURE_SCAN_RADIUS,
                cx + STRUCTURE_SCAN_RADIUS,
                cz + STRUCTURE_SCAN_RADIUS,
                (scx, scz) -> {
                    List<StructureStart> starts = getOrGenerateStarts(scx, scz);
                    for (int i = 0, n = starts.size(); i < n; i++) {
                        StructureStart start = starts.get(i);
                        if (start.isValid() && start.getBoundingBox().intersects(chunkBB)) {
                            if (overlappingHolder.value == null) {
                                overlappingHolder.value = new ArrayList<>(4);
                            }
                            overlappingHolder.value.add(start);
                        }
                    }
                }
        );
        return overlappingHolder.value != null ? overlappingHolder.value : Collections.emptyList();
    }

    public void placeSurfaceStructures(RegionWorldGenLevel genLevel, int cx, int cz) {
        placeSurfaceStructures(genLevel, cx, cz, null);
    }

    public void placeSurfaceStructures(
            RegionWorldGenLevel genLevel,
            int cx,
            int cz,
            @Nullable List<StructureStart> precomputedStarts
    ) {
        if (surfaceStructureSets.isEmpty()) {
            return;
        }
        List<StructureStart> overlapping = precomputedStarts != null
                ? precomputedStarts
                : collectOverlappingStarts(cx, cz);
        if (overlapping.isEmpty()) {
            return;
        }
        ChunkPos targetChunk = new ChunkPos(cx, cz);
        BoundingBox chunkBB = new BoundingBox(
                targetChunk.getMinBlockX(),
                genLevel.getMinBuildHeight(),
                targetChunk.getMinBlockZ(),
                targetChunk.getMaxBlockX(),
                genLevel.getMaxBuildHeight() - 1,
                targetChunk.getMaxBlockZ()
        );
        ChunkStructureManager localStructureManager = new ChunkStructureManager(serverLevel, registries, seed, overlapping);
        WorldgenRandom placeRandom = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long popSeed = placeRandom.setDecorationSeed(seed, targetChunk.getMinBlockX(), targetChunk.getMinBlockZ());

        for (int i = 0, n = overlapping.size(); i < n; i++) {
            StructureStart start = overlapping.get(i);
            placeRandom.setFeatureSeed(popSeed, i, SURFACE_STRUCTURES_STEP);
            try {
                start.placeInChunk(genLevel, localStructureManager, generator, placeRandom, chunkBB, targetChunk);
            } catch (Throwable t) {
                if (LOGGED_ERRORS.incrementAndGet() <= 5) {
                    SeedgenLodMod.LOGGER.warn("StructureStart placement failed at {}: {}", targetChunk, t.toString());
                }
            }
        }
    }

    private void forEachPlacementChunkInRange(int minCx, int minCz, int maxCx, int maxCz, ChunkVisitor visitor) {
        int minTx = Math.floorDiv(minCx, 8);
        int maxTx = Math.floorDiv(maxCx, 8);
        int minTz = Math.floorDiv(minCz, 8);
        int maxTz = Math.floorDiv(maxCz, 8);
        for (int tz = minTz; tz <= maxTz; tz++) {
            int baseCz = tz << 3;
            for (int tx = minTx; tx <= maxTx; tx++) {
                long mask = getTilePlacementMask(tx, tz);
                if (mask == 0L) {
                    continue;
                }
                int baseCx = tx << 3;
                while (mask != 0L) {
                    int bit = Long.numberOfTrailingZeros(mask);
                    mask &= (mask - 1L);
                    int scx = baseCx + (bit & 7);
                    int scz = baseCz + (bit >>> 3);
                    if (scx >= minCx && scx <= maxCx && scz >= minCz && scz <= maxCz) {
                        visitor.accept(scx, scz);
                    }
                }
            }
        }
    }

    private long getTilePlacementMask(int tx, int tz) {
        long tileKey = ChunkPos.asLong(tx, tz);
        Long cached = tileMaskCache.get(tileKey);
        if (cached != null) {
            return cached;
        }
        int baseCx = tx << 3;
        int baseCz = tz << 3;
        long mask = 0L;
        for (int lz = 0; lz < 8; lz++) {
            int scz = baseCz + lz;
            for (int lx = 0; lx < 8; lx++) {
                if (anyPlacementHit(baseCx + lx, scz)) {
                    mask |= (1L << ((lz << 3) | lx));
                }
            }
        }
        if (tileMaskCache.putIfAbsent(tileKey, mask) == null) {
            NoiseGraphCompiler.recordAndTrimMap(tileMaskCache, tileMaskOrder, tileKey, maxTileMasks);
        }
        return mask;
    }

    public void clearCache() {
        for (StartShardMap shard : startShards) {
            synchronized (shard) {
                shard.clear();
            }
        }
        tileMaskCache.clear();
        tileMaskOrder.clear();
    }

    private boolean anyPlacementHit(int scx, int scz) {
        for (int i = 0, n = surfaceStructureSets.size(); i < n; i++) {
            if (surfaceStructureSets.get(i).value().placement().isStructureChunk(structureState, scx, scz)) {
                return true;
            }
        }
        return false;
    }

    private List<StructureStart> getOrGenerateStarts(int scx, int scz) {
        long key = ChunkPos.asLong(scx, scz);
        Map<Long, CompletableFuture<List<StructureStart>>> shard =
                startShards[(int) ((key ^ (key >>> 32)) & (START_CACHE_SHARDS - 1))];
        CompletableFuture<List<StructureStart>> future;
        boolean owner = false;
        synchronized (shard) {
            future = shard.get(key);
            if (future == null) {
                future = new CompletableFuture<>();
                shard.put(key, future);
                owner = true;
            }
        }
        if (owner) {
            List<StructureStart> computed = Collections.emptyList();
            try {
                computed = generateStartsForChunk(scx, scz);
                future.complete(computed);
            } catch (Throwable t) {
                future.complete(Collections.emptyList());
                if (LOGGED_ERRORS.incrementAndGet() <= 5) {
                    SeedgenLodMod.LOGGER.warn("Structure generation failed at ({}, {}): {}", scx, scz, t.toString());
                }
            }
            if (computed.isEmpty()) {
                synchronized (shard) {
                    if (shard.get(key) == future) {
                        shard.put(key, EMPTY_STARTS_FUTURE);
                    }
                }
            }
        }
        return future.join();
    }

    private static boolean isSurfaceStructure(Structure structure) {
        GenerationStep.Decoration step = structure.step();
        return step != GenerationStep.Decoration.UNDERGROUND_STRUCTURES
                && step != GenerationStep.Decoration.UNDERGROUND_DECORATION
                && step != GenerationStep.Decoration.UNDERGROUND_ORES
                && step != GenerationStep.Decoration.STRONGHOLDS;
    }

    /**
     * Delegates directly to ChunkGenerator.createStructures on a lightweight stub ProtoChunk so all
     * installed mod hooks (Structurify spacing/relocation/flatness, ReTerraForged WorldLookup,
     * Lithostitched AlternateJigsawStructure, CTOV) execute identically to ServerLevel.
     */
    private List<StructureStart> generateStartsForChunk(int scx, int scz) {
        ChunkPos startChunkPos = new ChunkPos(scx, scz);
        ProtoChunk stubChunk = new ProtoChunk(startChunkPos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);
        generator.createStructures(registries, structureState, probeStructureManager, stubChunk, templateManager);
        Map<Structure, StructureStart> generatedMap = stubChunk.getAllStarts();
        if (generatedMap == null || generatedMap.isEmpty()) {
            return Collections.emptyList();
        }
        List<StructureStart> valid = null;
        for (StructureStart start : generatedMap.values()) {
            if (start != null && start.isValid() && isSurfaceStructure(start.getStructure())) {
                if (valid == null) {
                    valid = new ArrayList<>(generatedMap.size());
                }
                valid.add(start);
            }
        }
        return valid != null ? valid : Collections.emptyList();
    }

    private static final class ProbeStructureManager extends StructureManager {
        ProbeStructureManager(ServerLevel serverLevel, long seed) {
            super(
                    serverLevel,
                    serverLevel.getServer() != null
                            ? serverLevel.getServer().getWorldData().worldGenOptions()
                            : new WorldOptions(seed, true, false),
                    null
            );
        }

        @Override
        public StructureCheckResult checkStructurePresence(
                ChunkPos chunkPos,
                Structure structure,
                StructurePlacement placement,
                boolean skipKnownStructures
        ) {
            return StructureCheckResult.START_NOT_PRESENT;
        }

        @Override
        public StructureStart getStartForStructure(SectionPos sectionPos, Structure structure, StructureAccess chunk) {
            return chunk.getStartForStructure(structure);
        }

        @Override
        public void addReference(StructureStart start) {
        }

        @Override
        public boolean shouldGenerateStructures() {
            return true;
        }

        @Override
        public void setStartForStructure(SectionPos sectionPos, Structure structure, StructureStart start, StructureAccess chunk) {
            chunk.setStartForStructure(structure, start);
        }
    }

    private static final class ChunkStructureManager extends StructureManager {
        private final RegistryAccess registries;
        private final List<StructureStart> overlappingStarts;

        ChunkStructureManager(
                @Nullable ServerLevel serverLevel,
                RegistryAccess registries,
                long seed,
                List<StructureStart> overlappingStarts
        ) {
            super(
                    serverLevel,
                    serverLevel != null && serverLevel.getServer() != null
                            ? serverLevel.getServer().getWorldData().worldGenOptions()
                            : new WorldOptions(seed, false, false),
                    null
            );
            this.registries = registries;
            this.overlappingStarts = overlappingStarts;
        }

        @Override
        public RegistryAccess registryAccess() {
            return registries;
        }

        @Override
        public List<StructureStart> startsForStructure(ChunkPos chunkPos, Predicate<Structure> predicate) {
            if (overlappingStarts.isEmpty()) {
                return Collections.emptyList();
            }
            List<StructureStart> out = new ArrayList<>(overlappingStarts.size());
            for (int i = 0, n = overlappingStarts.size(); i < n; i++) {
                StructureStart start = overlappingStarts.get(i);
                if (predicate.test(start.getStructure())) {
                    out.add(start);
                }
            }
            return out;
        }

        @Override
        public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) {
            if (overlappingStarts.isEmpty()) {
                return Collections.emptyList();
            }
            List<StructureStart> out = new ArrayList<>(overlappingStarts.size());
            for (int i = 0, n = overlappingStarts.size(); i < n; i++) {
                StructureStart start = overlappingStarts.get(i);
                if (start.getStructure() == structure) {
                    out.add(start);
                }
            }
            return out;
        }

        @Override
        public Map<Structure, LongSet> getAllStructuresAt(BlockPos pos) {
            if (overlappingStarts.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<Structure, LongSet> out = new HashMap<>(4);
            for (int i = 0, n = overlappingStarts.size(); i < n; i++) {
                StructureStart start = overlappingStarts.get(i);
                if (start.getBoundingBox().isInside(pos)) {
                    out.computeIfAbsent(start.getStructure(), k -> new LongOpenHashSet())
                            .add(start.getChunkPos().toLong());
                }
            }
            return out;
        }

        @Override
        public boolean hasAnyStructureAt(BlockPos pos) {
            for (int i = 0, n = overlappingStarts.size(); i < n; i++) {
                if (overlappingStarts.get(i).getBoundingBox().isInside(pos)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public StructureStart getStructureAt(BlockPos pos, Structure structure) {
            for (int i = 0, n = overlappingStarts.size(); i < n; i++) {
                StructureStart start = overlappingStarts.get(i);
                if (start.getStructure() == structure && start.getBoundingBox().isInside(pos)) {
                    return start;
                }
            }
            return StructureStart.INVALID_START;
        }

        @Override
        public boolean shouldGenerateStructures() {
            return true;
        }

        @Override
        public void addReferenceForStructure(SectionPos sectionPos, Structure structure, long chunkKey, StructureAccess access) {
        }
    }
}

