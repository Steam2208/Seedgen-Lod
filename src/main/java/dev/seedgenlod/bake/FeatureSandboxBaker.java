package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BlockPalette;

import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Stage 1 Feature Sandbox Baker:
 * Runs each biome's VEGETAL_DECORATION ConfiguredFeatures inside a tiny isolated 32x64x32 sandbox
 * once per mod/datapack fingerprint, converting vanilla & modded trees into compact BakedTemplates.
 */
public final class FeatureSandboxBaker {
    private static final int BOX_W = 32;
    private static final int BOX_H = 64;
    private static final int ORIGIN_X = 16;
    private static final int ORIGIN_Y = 17; // Grass floor is at Y=16, feature starts at Y=17
    private static final int ORIGIN_Z = 16;
    private static final int VARIANTS_PER_FEATURE = 4;

    private FeatureSandboxBaker() {
    }

    public record BakeOutput(
            Map<String, List<BakedTemplate>> templatesByFeature,
            Map<String, List<BakedCacheStorage.BiomeFeatureEntry>> biomeTreeEntries
    ) {
    }

    public static BakeOutput bakeTreesForBiomes(
            RegistryAccess registries,
            ChunkGenerator chunkGenerator,
            BlockPalette palette,
            @Nullable ServerLevel serverLevel,
            long sampleSeed
    ) {
        long startMs = System.currentTimeMillis();
        Registry<Biome> biomeRegistry = registries.registryOrThrow(Registries.BIOME);
        DimensionType overworldDim = registries.registryOrThrow(Registries.DIMENSION_TYPE)
                .getOrThrow(BuiltinDimensionTypes.OVERWORLD);

        Map<String, List<BakedTemplate>> bakedCache = new LinkedHashMap<>();
        Map<String, Boolean> nonTreeFeatures = new LinkedHashMap<>();
        Map<String, List<BakedCacheStorage.BiomeFeatureEntry>> biomeEntries = new LinkedHashMap<>();

        SandboxWorldGenLevel sandbox = new SandboxWorldGenLevel(registries, overworldDim, serverLevel, sampleSeed);
        BlockPos origin = new BlockPos(ORIGIN_X, ORIGIN_Y, ORIGIN_Z);
        int stepIdx = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
        int fallbackSkipped = 0;

        for (var entry : biomeRegistry.entrySet()) {
            String biomeKey = entry.getKey().location().toString();
            Holder<Biome> biomeHolder = biomeRegistry.wrapAsHolder(entry.getValue());
            sandbox.setActiveBiome(biomeHolder);

            List<HolderSet<PlacedFeature>> steps = entry.getValue().getGenerationSettings().features();
            if (stepIdx >= steps.size()) {
                continue;
            }

            List<BakedCacheStorage.BiomeFeatureEntry> entriesForBiome = new ArrayList<>();
            for (Holder<PlacedFeature> placedHolder : steps.get(stepIdx)) {
                String featureKey = placedHolder.unwrapKey()
                        .map(k -> k.location().toString())
                        .orElseGet(() -> "inline_" + Integer.toHexString(placedHolder.value().hashCode()));

                if (Boolean.TRUE.equals(nonTreeFeatures.get(featureKey))) {
                    continue;
                }

                List<BakedTemplate> templates = bakedCache.get(featureKey);
                if (templates == null) {
                    ConfiguredFeature<?, ?> configured = placedHolder.value().feature().value();
                    boolean looksLikeTreeConfig = configured.config() instanceof TreeConfiguration;
                    templates = new ArrayList<>(VARIANTS_PER_FEATURE);
                    boolean rejectedAsSmallPatch = false;

                    for (int v = 0; v < VARIANTS_PER_FEATURE; v++) {
                        sandbox.resetTerrain();
                        WorldgenRandom rand = new WorldgenRandom(new LegacyRandomSource(sampleSeed + v * 9187L + featureKey.hashCode()));
                        sandbox.setRandom(rand);
                        boolean placed = false;
                        try {
                            placed = configured.place(sandbox, chunkGenerator, rand, origin);
                        } catch (Throwable t) {
                            int nFail = fallbackSkipped++;
                            if (nFail < 5) {
                                SeedgenLodMod.LOGGER.warn("Sandbox bake skip for {}: {}", featureKey, t.toString());
                            }
                            break;
                        }
                        if (!placed) {
                            continue;
                        }
                        BakedTemplate tmpl = sandbox.exportPlacedTemplate(palette);
                        if (!looksLikeTreeConfig && !isTreeOrLargeStructure(tmpl, palette)) {
                            rejectedAsSmallPatch = true;
                            break;
                        }
                        if (tmpl.blockCount() > 0) {
                            templates.add(tmpl);
                        }
                    }

                    if (rejectedAsSmallPatch || templates.isEmpty()) {
                        nonTreeFeatures.put(featureKey, Boolean.TRUE);
                        continue;
                    }
                    bakedCache.put(featureKey, templates);
                }

                float approxFreq = estimateFrequency(placedHolder.value(), sandbox, chunkGenerator, sampleSeed);
                entriesForBiome.add(new BakedCacheStorage.BiomeFeatureEntry(featureKey, approxFreq));
            }

            if (!entriesForBiome.isEmpty()) {
                biomeEntries.put(biomeKey, entriesForBiome);
            }
        }

        SeedgenLodMod.LOGGER.info(
                "Baked {} tree features ({} biomes, {} exotic fallbacks) in {} ms",
                bakedCache.size(), biomeEntries.size(), fallbackSkipped, System.currentTimeMillis() - startMs
        );
        return new BakeOutput(bakedCache, biomeEntries);
    }

    private static boolean isTreeOrLargeStructure(BakedTemplate tmpl, BlockPalette palette) {
        if (tmpl.blockCount() < 6) {
            return false;
        }
        int height = tmpl.maxY - tmpl.minY + 1;
        if (height >= 4) {
            return true;
        }
        for (int id : tmpl.blockIds) {
            BlockState s = palette.toBlockState(id);
            if (s.is(BlockTags.LOGS) || s.is(BlockTags.LEAVES)) {
                return true;
            }
        }
        return false;
    }

    private static float estimateFrequency(
            PlacedFeature placed,
            SandboxWorldGenLevel sandbox,
            ChunkGenerator chunkGenerator,
            long sampleSeed
    ) {
        PlacementContext ctx = new PlacementContext(sandbox, chunkGenerator, java.util.Optional.of(placed));
        WorldgenRandom rand = new WorldgenRandom(new LegacyRandomSource(sampleSeed));
        float total = 1.0f;
        boolean sawCountOrRarity = false;

        for (PlacementModifier mod : placed.placement()) {
            try {
                if (mod instanceof RepeatingPlacement) {
                    long sum = 0;
                    int samples = 16;
                    for (int i = 0; i < samples; i++) {
                        BlockPos p = new BlockPos((i * 197 - 800), ORIGIN_Y, (i * 313 - 900));
                        sum += mod.getPositions(ctx, rand, p).count();
                    }
                    total *= (sum / (float) samples);
                    sawCountOrRarity = true;
                } else if (mod instanceof RarityFilter) {
                    long passed = 0;
                    int trials = 64;
                    BlockPos origin = new BlockPos(ORIGIN_X, ORIGIN_Y, ORIGIN_Z);
                    for (int i = 0; i < trials; i++) {
                        passed += mod.getPositions(ctx, rand, origin).count();
                    }
                    total *= Math.max(1.0f / trials, passed / (float) trials);
                    sawCountOrRarity = true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!sawCountOrRarity) {
            return 0.5f;
        }
        return Math.max(0.02f, Math.min(6.0f, total));
    }

    /**
     * Minimal isolated 32x64x32 WorldGenLevel sandbox used exclusively during Stage 1 baking.
     */
    private static final class SandboxWorldGenLevel implements WorldGenLevel {
        private final BlockState[] grid = new BlockState[BOX_W * BOX_H * BOX_W];
        private final RegistryAccess registries;
        private final DimensionType dimensionType;
        @Nullable
        private final ServerLevel serverLevel;
        private final long seed;
        private final WorldBorder worldBorder = new WorldBorder();
        private final LevelLightEngine lightEngine;
        private final BiomeManager biomeManager;
        private final ProtoChunk dummyChunk;

        private Holder<Biome> activeBiome;
        private RandomSource random = new LegacyRandomSource(0L);

        SandboxWorldGenLevel(RegistryAccess registries, DimensionType dimensionType, @Nullable ServerLevel serverLevel, long seed) {
            this.registries = registries;
            this.dimensionType = dimensionType;
            this.serverLevel = serverLevel;
            this.seed = seed;
            this.biomeManager = new BiomeManager((qx, qy, qz) -> activeBiome, BiomeManager.obfuscateSeed(seed));
            this.dummyChunk = new ProtoChunk(
                    new ChunkPos(1, 1),
                    UpgradeData.EMPTY,
                    this,
                    registries.registryOrThrow(Registries.BIOME),
                    null
            );
            this.lightEngine = new LevelLightEngine(new LightChunkGetter() {
                @Nullable
                @Override
                public LightChunk getChunkForLighting(int x, int z) {
                    return null;
                }

                @Override
                public BlockGetter getLevel() {
                    return SandboxWorldGenLevel.this;
                }
            }, false, false) {
                @Override
                public int getRawBrightness(BlockPos pos, int amount) {
                    return pos.getY() >= ORIGIN_Y ? Math.max(0, 15 - amount) : 0;
                }

                @Override
                public LayerLightEventListener getLayerListener(LightLayer type) {
                    return LayerLightEventListener.DummyLightLayerEventListener.INSTANCE;
                }
            };
        }

        void setActiveBiome(Holder<Biome> biome) {
            this.activeBiome = biome;
        }

        void setRandom(RandomSource random) {
            this.random = random;
        }

        void resetTerrain() {
            BlockState air = Blocks.AIR.defaultBlockState();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState dirt = Blocks.DIRT.defaultBlockState();
            BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
            Arrays.fill(grid, air);
            for (int y = 0; y <= 12; y++) {
                int base = y * BOX_W * BOX_W;
                Arrays.fill(grid, base, base + BOX_W * BOX_W, stone);
            }
            for (int y = 13; y <= 15; y++) {
                int base = y * BOX_W * BOX_W;
                Arrays.fill(grid, base, base + BOX_W * BOX_W, dirt);
            }
            int grassBase = 16 * BOX_W * BOX_W;
            Arrays.fill(grid, grassBase, grassBase + BOX_W * BOX_W, grass);
        }

        BakedTemplate exportPlacedTemplate(BlockPalette palette) {
            List<int[]> blocks = new ArrayList<>();
            for (int y = 0; y < BOX_H; y++) {
                for (int z = 0; z < BOX_W; z++) {
                    for (int x = 0; x < BOX_W; x++) {
                        BlockState s = grid[(y * BOX_W + z) * BOX_W + x];
                        if (s == null || s.isAir()) {
                            continue;
                        }
                        // Skip untouched base floor layers unless replaced (e.g. roots turning grass into dirt/podzol)
                        if (y <= 12 && s.is(Blocks.STONE)) continue;
                        if (y >= 13 && y <= 15 && s.is(Blocks.DIRT)) continue;
                        if (y == 16 && s.is(Blocks.GRASS_BLOCK)) continue;
                        int id = palette.toInternalId(s);
                        if (id != BlockPalette.AIR_ID) {
                            blocks.add(new int[]{x - ORIGIN_X, y - ORIGIN_Y, z - ORIGIN_Z, id});
                        }
                    }
                }
            }
            return BakedTemplate.fromBlocks(blocks);
        }

        private static boolean inBounds(BlockPos pos) {
            return pos.getX() >= 0 && pos.getX() < BOX_W
                    && pos.getY() >= 0 && pos.getY() < BOX_H
                    && pos.getZ() >= 0 && pos.getZ() < BOX_W;
        }

        private static int idx(BlockPos pos) {
            return (pos.getY() * BOX_W + pos.getZ()) * BOX_W + pos.getX();
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return inBounds(pos) ? grid[idx(pos)] : Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
            if (!inBounds(pos)) {
                return false;
            }
            grid[idx(pos)] = state;
            return true;
        }

        @Override
        public boolean removeBlock(BlockPos pos, boolean isMoving) {
            return setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }

        @Override
        public boolean destroyBlock(BlockPos pos, boolean dropBlock, @Nullable Entity entity, int recursionLeft) {
            return setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
        }

        @Override
        public boolean ensureCanWrite(BlockPos pos) {
            return inBounds(pos);
        }

        @Override
        public void setCurrentlyGenerating(@Nullable java.util.function.Supplier<String> name) {
        }

        @Override
        @Nullable
        public ServerLevel getLevel() {
            return serverLevel;
        }

        @Override
        @Nullable
        public MinecraftServer getServer() {
            return serverLevel != null ? serverLevel.getServer() : null;
        }

        @Override
        public long getSeed() {
            return seed;
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            for (int y = BOX_H - 1; y >= 0; y--) {
                if (x >= 0 && x < BOX_W && z >= 0 && z < BOX_W && !grid[(y * BOX_W + z) * BOX_W + x].isAir()) {
                    return y + 1;
                }
            }
            return ORIGIN_Y;
        }

        @Override public int getMinBuildHeight() { return 0; }
        @Override public int getHeight() { return BOX_H; }
        @Override public RegistryAccess registryAccess() { return registries; }
        @Override public DimensionType dimensionType() { return dimensionType; }
        @Override public BiomeManager getBiomeManager() { return biomeManager; }
        @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return activeBiome; }
        @Override public int getSeaLevel() { return 16; }
        @Override public RandomSource getRandom() { return random; }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.DEFAULT_FLAGS; }
        @Override public boolean isClientSide() { return false; }
        @Nullable @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean nonnull) { return dummyChunk; }
        @Override public boolean hasChunk(int x, int z) { return true; }
        @Override public int getSkyDarken() { return 0; }
        @Override public float getShade(Direction direction, boolean shade) { return 1.0f; }
        @Override public LevelLightEngine getLightEngine() { return lightEngine; }
        @Override public WorldBorder getWorldBorder() { return worldBorder; }
        @Nullable @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
        @Override public LevelData getLevelData() { return serverLevel != null ? serverLevel.getLevelData() : null; }
        @Override public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) { return new DifficultyInstance(net.minecraft.world.Difficulty.NORMAL, 0L, 0L, 0.0f); }
        @Override public ChunkSource getChunkSource() { return null; }
        @Override public LevelTickAccess<Block> getBlockTicks() { return BlackholeTickAccess.emptyLevelList(); }
        @Override public LevelTickAccess<Fluid> getFluidTicks() { return BlackholeTickAccess.emptyLevelList(); }
        @Override public void levelEvent(@Nullable Player player, int type, BlockPos pos, int data) { }
        @Override public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) { }
        @Override public List<Entity> getEntities(@Nullable Entity entity, AABB area, Predicate<? super Entity> predicate) { return Collections.emptyList(); }
        @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> typeTest, AABB area, Predicate<? super T> predicate) { return Collections.emptyList(); }
        @Override public List<? extends Player> players() { return Collections.emptyList(); }
        @Override public void playSound(@Nullable Player player, BlockPos pos, SoundEvent sound, SoundSource source, float volume, float pitch) { }
        @Override public void addParticle(ParticleOptions particleData, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed) { }
        @Override public long nextSubTickCount() { return 0L; }
        @Override public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> state) { return state.test(getBlockState(pos)); }
        @Override public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> state) { return state.test(getFluidState(pos)); }
    }
}

