package dev.seedgenlod.worldgen.terrain;

import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.compat.reterraforged.ReTerraForgedCompat;
import dev.seedgenlod.compat.streamsreflowing.StreamsReflowingRunner;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.visual.BiomeColorMap;
import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.worldgen.AutonomousWorldGenEngine;
import dev.seedgenlod.worldgen.context.RegionWorldGenLevel;
import dev.seedgenlod.worldgen.structures.ExactSeedStructurePlacer;
import dev.seedgenlod.worldgen.trees.ExactSeedTreePlacer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.blending.Blender;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * Generates fast heightmap/biome-sampled LOD columns ({@link SeedTerrainGenerator.FastSurfaceChunk},
 * {@link SeedTerrainGenerator.FastLodSectionColumn}) and exact virtual-neighbor LOD0 columns
 * without maintaining a 3x3 chunk cache.
 */
final class FastLodColumnGenerator {
    private final SeedTerrainGenerator owner;

    FastLodColumnGenerator(SeedTerrainGenerator owner) {
        this.owner = owner;
    }

    SeedTerrainGenerator.FastSurfaceChunk generateFastSurfaceChunk(ChunkPos pos) {
        int baseX = pos.getMinBlockX();
        int baseZ = pos.getMinBlockZ();
        int[] heights = new int[16];
        BlockState[] topBlocks = new BlockState[16];
        BlockState[] subBlocks = new BlockState[16];
        Biome[] biomes = new Biome[16];

        ResourceKey<Level> dimension = owner.getDimension();
        var chunkGenerator = owner.getChunkGenerator();
        var biomeSource = owner.getBiomeSource();
        var heightAccessor = owner.getHeightAccessor();
        var randomState = owner.getRandomState();

        for (int gz = 0; gz < 4; gz++) {
            int wz = baseZ + gz * 4 + 2;
            for (int gx = 0; gx < 4; gx++) {
                int wx = baseX + gx * 4 + 2;
                int idx = (gz << 2) | gx;
                int h = chunkGenerator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                heights[idx] = h;

                Holder<Biome> biomeHolder = biomeSource.getNoiseBiome(wx >> 2, h >> 2, wz >> 2, randomState.sampler());
                Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                biomes[idx] = biome;

                if (dimension == Level.NETHER) {
                    topBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                    subBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                } else if (dimension == Level.END) {
                    topBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                    subBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                } else {
                    BlockState top = pickOverworldSurfaceBlock(biomeHolder, biome, h, wx, wz);
                    topBlocks[idx] = top;
                    subBlocks[idx] = (top.is(Blocks.SAND) || top.is(Blocks.RED_SAND))
                            ? Blocks.SANDSTONE.defaultBlockState()
                            : (top.is(Blocks.GRASS_BLOCK) ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState());
                }
            }
        }
        return new SeedTerrainGenerator.FastSurfaceChunk(
                pos.x, pos.z, owner.getSeaLevel(), dimension == Level.OVERWORLD,
                heights, topBlocks, subBlocks, biomes
        );
    }

    SeedTerrainGenerator.FastLodSectionColumn generateFastLodColumn(int lodLevel, int sx, int sz) {
        int scale = 1 << lodLevel;
        int baseWx = sx * 16 * scale;
        int baseWz = sz * 16 * scale;

        int[] heights = new int[64];
        BlockState[] topBlocks = new BlockState[64];
        BlockState[] subBlocks = new BlockState[64];
        BlockState[] treeLeaves = new BlockState[64];
        byte[] treeHeights = new byte[64];
        Biome[] biomes = new Biome[64];

        ResourceKey<Level> dimension = owner.getDimension();
        var chunkGenerator = owner.getChunkGenerator();
        var biomeSource = owner.getBiomeSource();
        var heightAccessor = owner.getHeightAccessor();
        var randomState = owner.getRandomState();
        int seaLevel = owner.getSeaLevel();
        long seed = owner.getSeed();

        for (int gz = 0; gz < 8; gz++) {
            int wz = baseWz + (gz * 2 + 1) * scale;
            for (int gx = 0; gx < 8; gx++) {
                int wx = baseWx + (gx * 2 + 1) * scale;
                int idx = (gz << 3) | gx;
                int h = chunkGenerator.getBaseHeight(wx, wz, Heightmap.Types.WORLD_SURFACE_WG, heightAccessor, randomState);
                heights[idx] = h;

                Holder<Biome> biomeHolder = biomeSource.getNoiseBiome(wx >> 2, h >> 2, wz >> 2, randomState.sampler());
                Biome biome = biomeHolder != null ? biomeHolder.value() : null;
                biomes[idx] = biome;

                if (dimension == Level.NETHER) {
                    topBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                    subBlocks[idx] = Blocks.NETHERRACK.defaultBlockState();
                } else if (dimension == Level.END) {
                    topBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                    subBlocks[idx] = Blocks.END_STONE.defaultBlockState();
                } else {
                    BlockState top = pickOverworldSurfaceBlock(biomeHolder, biome, h, wx, wz);
                    topBlocks[idx] = top;
                    subBlocks[idx] = (top.is(Blocks.SAND) || top.is(Blocks.RED_SAND))
                            ? Blocks.SANDSTONE.defaultBlockState()
                            : (top.is(Blocks.GRASS_BLOCK) ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState());

                    if (lodLevel <= 4 && h > seaLevel && top.is(Blocks.GRASS_BLOCK)) {
                        int treeChance = getForestTreeDensity(biomeHolder);
                        if (treeChance > 0) {
                            long hash = (wx * 341873128712L) ^ (wz * 132897987541L) ^ seed;
                            hash = (hash ^ (hash >>> 30)) * 0xbf58476d1ce4e5b9L;
                            if ((Math.floorMod(hash, 100)) < treeChance) {
                                treeLeaves[idx] = pickTreeLeaves(biomeHolder);
                                treeHeights[idx] = (byte) (3 + Math.floorMod(hash >>> 8, 3));
                            }
                        }
                    }
                }
            }
        }

        return new SeedTerrainGenerator.FastLodSectionColumn(
                lodLevel, sx, sz, seaLevel, dimension == Level.OVERWORLD,
                heights, topBlocks, subBlocks, treeLeaves, treeHeights, biomes
        );
    }

    AutonomousWorldGenEngine.GeneratedLodColumn generateExactLod0Column(
            int cx,
            int cz,
            AutonomousWorldGenEngine autoEngine
    ) {
        ChunkPos pos = new ChunkPos(cx, cz);
        var heightAccessor = owner.getHeightAccessor();
        var biomeRegistry = owner.getBiomeRegistry();
        ProtoChunk chunk = new ProtoChunk(pos, UpgradeData.EMPTY, heightAccessor, biomeRegistry, null);

        ExactSeedStructurePlacer structurePlacer = autoEngine.getExactStructurePlacer();
        StructureManager chunkStructureManager = structurePlacer != null
                ? structurePlacer.bindAndCreateStructureManager(chunk)
                : owner.getNoOpStructureManager();

        var chunkGenerator = owner.getChunkGenerator();
        var randomState = owner.getRandomState();
        chunkGenerator.createBiomes(randomState, Blender.empty(), chunkStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.BIOMES);
        chunkGenerator.fillFromNoise(Blender.empty(), randomState, chunkStructureManager, chunk).join();
        chunk.setPersistedStatus(ChunkStatus.NOISE);

        BiomeManager biomeManager = new BiomeManager(chunk, owner.getObfuscatedSeed());
        NoiseBasedChunkGenerator nbGen = owner.getNoiseGenerator();
        if (nbGen != null) {
            nbGen.buildSurface(
                    chunk,
                    owner.getWorldGenContext(),
                    randomState,
                    chunkStructureManager,
                    biomeManager,
                    biomeRegistry,
                    Blender.empty()
            );
        }
        ReTerraForgedCompat.erodeChunk(owner.getRegistries(), chunkGenerator, randomState, biomeManager, chunk);
        chunk.setPersistedStatus(ChunkStatus.SURFACE);
        owner.applySurfaceCarvers(chunk, biomeManager);
        chunk.setPersistedStatus(ChunkStatus.CARVERS);

        Heightmap.primeHeightmaps(chunk, EnumSet.of(
                Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG,
                Heightmap.Types.MOTION_BLOCKING,
                Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
        ));

        NoiseGraphCompiler.CompiledTerrainEvaluator terrain = autoEngine.getTerrain();
        BiomeColorMap biomeMap = autoEngine.getBiomeColorMap();
        RegionWorldGenLevel genLevel = new RegionWorldGenLevel(
                new ProtoChunk[] {null, null, null, null, chunk, null, null, null, null},
                cx,
                cz,
                owner.getRegistries(),
                owner.getServerLevel(),
                owner.getDimensionType(),
                biomeManager,
                new WorldgenRandom(new XoroshiroRandomSource(0L)),
                owner.getSeed(),
                owner.getSeaLevel()
        );
        genLevel.setVirtualNeighborTerrain(createVirtualNeighborBackend(chunk, terrain, biomeMap));

        int[] surfaceYs = new int[256];
        sampleCenterOceanFloor(chunk, surfaceYs);

        WorldgenRandom decoRandom = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long decoSeed = decoRandom.setDecorationSeed(owner.getSeed(), pos.getMinBlockX(), pos.getMinBlockZ());

        StreamsReflowingRunner streamsRunner = autoEngine.getStreamsReflowingRunner();
        if (streamsRunner != null) {
            streamsRunner.runPreStructureSteps(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed);
            sampleCenterOceanFloor(chunk, surfaceYs);
        }
        if (structurePlacer != null) {
            structurePlacer.placeSurfaceStructures(genLevel, cx, cz);
            sampleCenterOceanFloor(chunk, surfaceYs);
        }
        ExactSeedTreePlacer treePlacer = autoEngine.getExactTreePlacer();
        if (treePlacer != null) {
            treePlacer.placeVisualFeaturesOn(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed, true);
        }
        if (streamsRunner != null) {
            streamsRunner.runPostDecorationSteps(genLevel, cx, cz, surfaceYs, decoRandom, decoSeed);
        }
        applySurfaceSnowPass(chunk, pos, biomeManager);

        List<AutonomousWorldGenEngine.GeneratedSectionData> sections = convertProtoChunkToLodSections(
                chunk, autoEngine.getPalette(), biomeMap, autoEngine.getVisualMapper()
        );
        return new AutonomousWorldGenEngine.GeneratedLodColumn(0, cx, cz, sections, genLevel.exportNeighborOverhangs());
    }

    private static BlockState pickOverworldSurfaceBlock(Holder<Biome> holder, Biome biome, int y, int wx, int wz) {
        if (y <= 62) {
            return Blocks.SAND.defaultBlockState();
        }
        if (holder != null) {
            if (holder.is(Biomes.DESERT) || holder.is(Biomes.BEACH)) {
                return Blocks.SAND.defaultBlockState();
            }
            if (holder.is(Biomes.BADLANDS) || holder.is(Biomes.WOODED_BADLANDS) || holder.is(Biomes.ERODED_BADLANDS)) {
                return Blocks.TERRACOTTA.defaultBlockState();
            }
            if (holder.is(Biomes.SNOWY_PLAINS) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.ICE_SPIKES)
                    || holder.is(Biomes.FROZEN_PEAKS) || holder.is(Biomes.JAGGED_PEAKS) || holder.is(Biomes.GROVE)) {
                return Blocks.SNOW_BLOCK.defaultBlockState();
            }
            if (holder.is(Biomes.STONY_PEAKS) || holder.is(Biomes.STONY_SHORE) || holder.is(Biomes.WINDSWEPT_HILLS)) {
                return y > 105 ? Blocks.STONE.defaultBlockState() : Blocks.GRASS_BLOCK.defaultBlockState();
            }
            if (holder.is(Biomes.MUSHROOM_FIELDS)) {
                return Blocks.MYCELIUM.defaultBlockState();
            }
        }
        if (y > 140) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        if (biome != null && biome.coldEnoughToSnow(new BlockPos(wx, y, wz))) {
            return Blocks.SNOW_BLOCK.defaultBlockState();
        }
        return Blocks.GRASS_BLOCK.defaultBlockState();
    }

    private static int getForestTreeDensity(Holder<Biome> holder) {
        if (holder == null) return 0;
        if (holder.is(Biomes.DARK_FOREST) || holder.is(Biomes.JUNGLE) || holder.is(Biomes.BAMBOO_JUNGLE)) return 38;
        if (holder.is(Biomes.FOREST) || holder.is(Biomes.BIRCH_FOREST) || holder.is(Biomes.OLD_GROWTH_BIRCH_FOREST)
                || holder.is(Biomes.TAIGA) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.OLD_GROWTH_PINE_TAIGA)
                || holder.is(Biomes.OLD_GROWTH_SPRUCE_TAIGA) || holder.is(Biomes.FLOWER_FOREST) || holder.is(Biomes.CHERRY_GROVE)) {
            return 24;
        }
        if (holder.is(Biomes.SWAMP) || holder.is(Biomes.MANGROVE_SWAMP) || holder.is(Biomes.GROVE)
                || holder.is(Biomes.WOODED_BADLANDS) || holder.is(Biomes.SPARSE_JUNGLE)) {
            return 14;
        }
        if (holder.is(Biomes.SAVANNA) || holder.is(Biomes.PLAINS) || holder.is(Biomes.MEADOW)) {
            return 3;
        }
        return 0;
    }

    private static BlockState pickTreeLeaves(Holder<Biome> holder) {
        if (holder == null) return Blocks.OAK_LEAVES.defaultBlockState();
        if (holder.is(Biomes.BIRCH_FOREST) || holder.is(Biomes.OLD_GROWTH_BIRCH_FOREST)) return Blocks.BIRCH_LEAVES.defaultBlockState();
        if (holder.is(Biomes.TAIGA) || holder.is(Biomes.SNOWY_TAIGA) || holder.is(Biomes.OLD_GROWTH_PINE_TAIGA)
                || holder.is(Biomes.OLD_GROWTH_SPRUCE_TAIGA) || holder.is(Biomes.GROVE)) return Blocks.SPRUCE_LEAVES.defaultBlockState();
        if (holder.is(Biomes.JUNGLE) || holder.is(Biomes.SPARSE_JUNGLE) || holder.is(Biomes.BAMBOO_JUNGLE)) return Blocks.JUNGLE_LEAVES.defaultBlockState();
        if (holder.is(Biomes.DARK_FOREST)) return Blocks.DARK_OAK_LEAVES.defaultBlockState();
        if (holder.is(Biomes.CHERRY_GROVE)) return Blocks.CHERRY_LEAVES.defaultBlockState();
        if (holder.is(Biomes.SAVANNA)) return Blocks.ACACIA_LEAVES.defaultBlockState();
        return Blocks.OAK_LEAVES.defaultBlockState();
    }

    private static void sampleCenterOceanFloor(ProtoChunk chunk, int[] outSurfaceYs) {
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                outSurfaceYs[(lz << 4) | lx] = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz);
            }
        }
    }

    private void applySurfaceSnowPass(
            ProtoChunk chunk,
            ChunkPos pos,
            BiomeManager biomeManager
    ) {
        int seaLevel = owner.getSeaLevel();
        BlockState snowState = Blocks.SNOW.defaultBlockState();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        int baseWx = pos.getMinBlockX();
        int baseWz = pos.getMinBlockZ();
        int maxY = chunk.getMaxBuildHeight() - 1;
        for (int lz = 0; lz < 16; lz++) {
            int wz = baseWz + lz;
            for (int lx = 0; lx < 16; lx++) {
                int wx = baseWx + lx;
                int topY = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                if (topY < seaLevel - 1 || topY >= maxY) {
                    continue;
                }
                mpos.set(wx, topY + 1, wz);
                if (!biomeManager.getBiome(mpos).value().coldEnoughToSnow(mpos)) {
                    continue;
                }
                mpos.set(wx, topY, wz);
                BlockState below = chunk.getBlockState(mpos);
                if (below.isAir() || below.is(Blocks.WATER) || below.is(Blocks.ICE) || below.is(Blocks.SNOW)
                        || (!below.isCollisionShapeFullBlock(chunk, mpos) && !below.is(BlockTags.LEAVES))) {
                    continue;
                }
                mpos.set(wx, topY + 1, wz);
                if (chunk.getBlockState(mpos).isAir()) {
                    chunk.setBlockState(mpos, snowState, false);
                }
            }
        }
    }

    private RegionWorldGenLevel.VoxelBackend createVirtualNeighborBackend(
            ProtoChunk centerChunk,
            NoiseGraphCompiler.CompiledTerrainEvaluator terrain,
            BiomeColorMap biomeMap
    ) {
        int seaLevel = owner.getSeaLevel();
        int waterTopY = seaLevel - 1;
        var heightAccessor = owner.getHeightAccessor();
        return new RegionWorldGenLevel.VoxelBackend() {
            @Override
            public BlockState getCenterBlock(int lx, int wy, int lz) {
                return centerChunk.getBlockState(new BlockPos((centerChunk.getPos().x << 4) | lx, wy, (centerChunk.getPos().z << 4) | lz));
            }

            @Override
            public void setCenterBlock(int lx, int wy, int lz, BlockState state) {
                centerChunk.setBlockState(new BlockPos((centerChunk.getPos().x << 4) | lx, wy, (centerChunk.getPos().z << 4) | lz), state, false);
            }

            @Override
            public int getCenterHeight(Heightmap.Types type, int lx, int lz) {
                return centerChunk.getHeight(type, lx, lz) + 1;
            }

            @Override
            public BlockState getVirtualNeighborBlock(int wx, int wy, int wz) {
                int sy = terrain.sampleSurfaceY(wx, wz);
                if (wy > sy) {
                    return wy < seaLevel ? Blocks.WATER.defaultBlockState() : Blocks.AIR.defaultBlockState();
                }
                if (wy == sy) {
                    if (sy < seaLevel - 1) {
                        return Blocks.SAND.defaultBlockState();
                    }
                    int bId = terrain.sampleBiomeId(wx, sy, wz);
                    String bKey = biomeMap.getBiomeKey(bId).toLowerCase(Locale.ROOT);
                    if (bKey.contains("desert") || bKey.contains("beach")) {
                        return Blocks.SAND.defaultBlockState();
                    }
                    if (bKey.contains("badlands")) {
                        return Blocks.TERRACOTTA.defaultBlockState();
                    }
                    if (bKey.contains("snow") || bKey.contains("frozen") || bKey.contains("grove") || bKey.contains("jagged_peaks")) {
                        return Blocks.SNOW_BLOCK.defaultBlockState();
                    }
                    return Blocks.GRASS_BLOCK.defaultBlockState();
                }
                if (wy >= sy - 3) {
                    return Blocks.DIRT.defaultBlockState();
                }
                return wy < 0 ? Blocks.DEEPSLATE.defaultBlockState() : Blocks.STONE.defaultBlockState();
            }

            @Override
            public int getVirtualNeighborHeight(Heightmap.Types type, int wx, int wz) {
                int sy = terrain.sampleSurfaceY(wx, wz);
                if (type == Heightmap.Types.OCEAN_FLOOR || type == Heightmap.Types.OCEAN_FLOOR_WG) {
                    return sy + 1;
                }
                return Math.max(sy, waterTopY) + 1;
            }

            @Override
            public Holder<Biome> getNoiseBiomeQuart(int qx, int qy, int qz) {
                return terrain.sampleBiomeHolderQuart(qx, qy, qz);
            }

            @Override
            public int getMinBuildHeight() {
                return heightAccessor.getMinBuildHeight();
            }

            @Override
            public int getBuildHeight() {
                return heightAccessor.getHeight();
            }
        };
    }

    private static List<AutonomousWorldGenEngine.GeneratedSectionData> convertProtoChunkToLodSections(
            ProtoChunk chunk,
            BlockPalette palette,
            BiomeColorMap biomeMap,
            AutonomousWorldGenEngine.VoxelVisualMapper visualMapper
    ) {
        LevelChunkSection[] chunkSections = chunk.getSections();
        int minSectionY = chunk.getMinSection();
        int baseWx = chunk.getPos().getMinBlockX();
        int baseWz = chunk.getPos().getMinBlockZ();
        List<AutonomousWorldGenEngine.GeneratedSectionData> out = new ArrayList<>(8);

        BlockState[] stateGrid = new BlockState[LodSection.VOLUME];
        boolean[] opaqueMask = new boolean[LodSection.VOLUME];
        int[] quartBiomes = new int[64];

        for (int i = 0; i < chunkSections.length; i++) {
            int sy = minSectionY + i;
            if (sy < -2) {
                continue;
            }
            LevelChunkSection sec = chunkSections[i];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        BlockState s = sec.getBlockState(x, y, z);
                        stateGrid[idx] = s;
                        opaqueMask[idx] = !s.isAir() && s.canOcclude() && BlockPalette.isFullBlockGeometry(s);
                    }
                }
            }

            for (int qy = 0; qy < 4; qy++) {
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        Holder<Biome> bh = sec.getNoiseBiome(qx, qy, qz);
                        int bId = bh != null ? biomeMap.getBiomeId(bh.unwrapKey().map(ResourceKey::location).orElse(null)) : 0;
                        quartBiomes[(qy << 4) | (qz << 2) | qx] = Math.max(0, bId);
                    }
                }
            }

            int[] colors = new int[LodSection.VOLUME];
            long[] uvs = new long[LodSection.VOLUME];
            int[] subBoxes = null;
            int[] blockIds = null;
            boolean anyVisible = false;

            for (int y = 0; y < 16; y++) {
                int yOff = y << 8;
                int qyOff = (y >> 2) << 4;
                for (int z = 0; z < 16; z++) {
                    int zOff = yOff | (z << 4);
                    int qzOff = qyOff | ((z >> 2) << 2);
                    int wz = baseWz + z;
                    for (int x = 0; x < 16; x++) {
                        int idx = zOff | x;
                        BlockState s = stateGrid[idx];
                        if (s.isAir()) {
                            continue;
                        }
                        if (x > 0 && x < 15 && y > 0 && y < 15 && z > 0 && z < 15
                                && opaqueMask[idx]
                                && opaqueMask[idx + 1] && opaqueMask[idx - 1]
                                && opaqueMask[idx + 16] && opaqueMask[idx - 16]
                                && opaqueMask[idx + 256] && opaqueMask[idx - 256]) {
                            colors[idx] = LodSection.SOLID_INTERIOR_SENTINEL;
                            continue;
                        }
                        int pId = palette.toInternalId(s);
                        if (pId == BlockPalette.AIR_ID) {
                            continue;
                        }
                        int bId = quartBiomes[qzOff | (x >> 2)];
                        int c = visualMapper.resolveColor(pId, bId, baseWx + x, wz);
                        if (c != 0) {
                            colors[idx] = c;
                            uvs[idx] = visualMapper.resolveAtlasUv(pId);
                            int sb = visualMapper.resolveSubBox(pId);
                            if (sb != 0) {
                                if (subBoxes == null) {
                                    subBoxes = new int[LodSection.VOLUME];
                                }
                                subBoxes[idx] = sb;
                            }
                            if (visualMapper.needsModelId(pId)) {
                                if (blockIds == null) {
                                    blockIds = new int[LodSection.VOLUME];
                                }
                                blockIds[idx] = pId;
                            }
                            anyVisible = true;
                        }
                    }
                }
            }
            if (anyVisible) {
                out.add(new AutonomousWorldGenEngine.GeneratedSectionData(sy, colors, uvs, subBoxes, blockIds));
            }
        }
        return out;
    }
}
