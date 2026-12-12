package dev.seedgenlod.worldgen.context;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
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
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 3x3 chunk WorldGenLevel region (center chunk + 8 surrounding surface chunks)
 * supporting full tree canopies, ReTerraForged templates, StreamsReflowing rivers, and light queries.
 */
public final class RegionWorldGenLevel implements WorldGenLevel {
    public interface VoxelBackend {
        BlockState getCenterBlock(int lx, int wy, int lz);
        void setCenterBlock(int lx, int wy, int lz, BlockState state);
        int getCenterHeight(Heightmap.Types type, int lx, int lz);
        BlockState getVirtualNeighborBlock(int wx, int wy, int wz);
        int getVirtualNeighborHeight(Heightmap.Types type, int wx, int wz);
        Holder<Biome> getNoiseBiomeQuart(int qx, int qy, int qz);
        int getMinBuildHeight();
        int getBuildHeight();
    }

    @Nullable
    private final ProtoChunk[] grid; // 3x3 row-major: (dz+1)*3 + (dx+1)
    @Nullable
    private final ProtoChunk centerChunk;
    @Nullable
    private final VoxelBackend voxelBackend;
    @Nullable
    private VoxelBackend virtualNeighborTerrain;
    private final int centerX;
    private final int centerZ;
    private final RegistryAccess registries;
    @Nullable
    private final ServerLevel serverLevel;
    private final DimensionType dimensionType;
    private final BiomeManager biomeManager;
    private final RandomSource random;
    private final long seed;
    private final int seaLevel;
    private final WorldBorder worldBorder = new WorldBorder();
    private final LevelLightEngine lightEngine;
    private final Long2ObjectOpenHashMap<BlockState> neighborWrites = new Long2ObjectOpenHashMap<>();
    private final HashMap<Long, ProtoChunk> virtualChunkStubs = new HashMap<>();
    private boolean filterDecorationWrites = false;
    @Nullable
    private int[] surfaceHeightFilter256 = null;

    public RegionWorldGenLevel(
            ProtoChunk[] grid3x3,
            int centerX,
            int centerZ,
            RegistryAccess registries,
            @Nullable ServerLevel serverLevel,
            DimensionType dimensionType,
            BiomeManager biomeManager,
            RandomSource random,
            long seed,
            int seaLevel) {
        this.grid = grid3x3;
        this.centerChunk = grid3x3[4];
        this.voxelBackend = null;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.registries = registries;
        this.serverLevel = serverLevel;
        this.dimensionType = dimensionType;
        this.biomeManager = biomeManager.withDifferentSource(this);
        this.random = random;
        this.seed = seed;
        this.seaLevel = seaLevel;
        this.lightEngine = new SimpleSurfaceLightEngine(this);
    }

    public RegionWorldGenLevel(
            VoxelBackend voxelBackend,
            @Nullable ProtoChunk fallbackChunk,
            int centerX,
            int centerZ,
            RegistryAccess registries,
            @Nullable ServerLevel serverLevel,
            DimensionType dimensionType,
            long obfuscatedSeed,
            RandomSource random,
            long seed,
            int seaLevel) {
        this.grid = null;
        this.centerChunk = fallbackChunk;
        this.voxelBackend = voxelBackend;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.registries = registries;
        this.serverLevel = serverLevel;
        this.dimensionType = dimensionType;
        this.biomeManager = new BiomeManager(this, obfuscatedSeed);
        this.random = random;
        this.seed = seed;
        this.seaLevel = seaLevel;
        this.lightEngine = new SimpleSurfaceLightEngine(this);
    }

    public void setVirtualNeighborTerrain(@Nullable VoxelBackend virtualNeighborTerrain) {
        this.virtualNeighborTerrain = virtualNeighborTerrain;
    }

    public void setDecorationWriteFilter(boolean enabled, @Nullable int[] surfaceYs256) {
        this.filterDecorationWrites = enabled;
        this.surfaceHeightFilter256 = enabled ? surfaceYs256 : null;
    }

    public static boolean shouldFilterDecorationWrite(
            int localX, int worldY, int localZ,
            int chunkX, int chunkZ, int centerChunkX, int centerChunkZ,
            boolean blocksMotion, boolean fluidEmpty, boolean isLeaves,
            @Nullable int[] surfaceYs256
    ) {
        if (!blocksMotion && fluidEmpty && !isLeaves) {
            return true;
        }
        if (surfaceYs256 != null && chunkX == centerChunkX && chunkZ == centerChunkZ) {
            int sy = surfaceYs256[((localZ & 15) << 4) | (localX & 15)];
            if (worldY < sy - 2) {
                return true;
            }
        }
        return false;
    }

    public static boolean shouldFilterFeatureWrite(
            int localX, int worldY, int localZ,
            int chunkX, int chunkZ, int centerChunkX, int centerChunkZ,
            boolean canOcclude, boolean fluidEmpty, boolean isLogOrLeaf, boolean targetIsAir,
            @Nullable int[] surfaceYs256
    ) {
        if (targetIsAir || !canOcclude || !fluidEmpty || isLogOrLeaf) {
            return false;
        }
        if (surfaceYs256 != null && chunkX == centerChunkX && chunkZ == centerChunkZ) {
            int sy = surfaceYs256[((localZ & 15) << 4) | (localX & 15)];
            if (worldY < sy - 5) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    public ProtoChunk getCenterChunk() {
        return centerChunk;
    }

    @Nullable
    private ProtoChunk getGridChunk(int chunkX, int chunkZ) {
        if (grid == null) {
            return null;
        }
        int dx = chunkX - centerX;
        int dz = chunkZ - centerZ;
        if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
            return grid[(dz + 1) * 3 + (dx + 1)];
        }
        return null;
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    public boolean hasVoxelBackend() {
        return voxelBackend != null;
    }

    public Map<Long, List<OverhangBlock>> exportNeighborOverhangs() {
        if (neighborWrites.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, List<OverhangBlock>> grouped = new HashMap<>();
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (Long2ObjectMap.Entry<BlockState> entry : neighborWrites.long2ObjectEntrySet()) {
            BlockState state = entry.getValue();
            if (state == null || state.isAir()) {
                continue;
            }
            long packedPos = entry.getLongKey();
            int wx = BlockPos.getX(packedPos);
            int wy = BlockPos.getY(packedPos);
            int wz = BlockPos.getZ(packedPos);
            long chunkKey = ChunkPos.asLong(wx >> 4, wz >> 4);
            mpos.set(wx, wy, wz);
            Holder<Biome> biomeHolder = biomeManager.getBiome(mpos);
            Biome biome = biomeHolder != null ? biomeHolder.value() : null;
            List<OverhangBlock> list = grouped.computeIfAbsent(chunkKey, k -> new ArrayList<>());
            list.add(new OverhangBlock(wx, wy, wz, state, biome));
            if (voxelBackend != null && biome != null && state.is(BlockTags.LEAVES)
                    && neighborWrites.get(BlockPos.asLong(wx, wy + 1, wz)) == null) {
                mpos.set(wx, wy + 1, wz);
                if (biome.coldEnoughToSnow(mpos)) {
                    list.add(new OverhangBlock(wx, wy + 1, wz, Blocks.SNOW.defaultBlockState(), biome));
                }
            }
        }
        return grouped;
    }

    public record OverhangBlock(int x, int y, int z, BlockState state, @Nullable Biome biome) {
    }

    private boolean isOutsideBuildHeightPos(int y) {
        int min = getMinBuildHeight();
        return y < min || y >= min + getHeight();
    }

    @Override
    public long getSeed() {
        return seed;
    }

    @Override
    public boolean ensureCanWrite(BlockPos pos) {
        if (isOutsideBuildHeightPos(pos.getY())) {
            return false;
        }
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        int maxRange = voxelBackend != null ? 2 : 1;
        return Math.abs(cx - centerX) <= maxRange && Math.abs(cz - centerZ) <= maxRange;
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
    public BlockState getBlockState(BlockPos pos) {
        if (isOutsideBuildHeightPos(pos.getY())) {
            return Blocks.AIR.defaultBlockState();
        }
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (voxelBackend != null) {
            if (cx == centerX && cz == centerZ) {
                return voxelBackend.getCenterBlock(pos.getX() & 15, pos.getY(), pos.getZ() & 15);
            }
            BlockState written = neighborWrites.get(pos.asLong());
            if (written != null) {
                return written;
            }
            return voxelBackend.getVirtualNeighborBlock(pos.getX(), pos.getY(), pos.getZ());
        }
        if (cx == centerX && cz == centerZ) {
            return centerChunk.getBlockState(pos);
        }
        BlockState written = neighborWrites.get(pos.asLong());
        if (written != null) {
            return written;
        }
        ProtoChunk c = getGridChunk(cx, cz);
        if (c != null) {
            return c.getBlockState(pos);
        }
        return virtualNeighborTerrain != null
                ? virtualNeighborTerrain.getVirtualNeighborBlock(pos.getX(), pos.getY(), pos.getZ())
                : Blocks.AIR.defaultBlockState();
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
        if (isOutsideBuildHeightPos(pos.getY())) {
            return false;
        }
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (filterDecorationWrites && !state.isAir() && shouldFilterFeatureWrite(
                pos.getX() & 15, pos.getY(), pos.getZ() & 15,
                cx, cz, centerX, centerZ,
                state.canOcclude(), state.getFluidState().isEmpty(),
                state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS),
                getBlockState(pos).isAir(),
                surfaceHeightFilter256)) {
            return false;
        }
        if (voxelBackend != null) {
            if (cx == centerX && cz == centerZ) {
                voxelBackend.setCenterBlock(pos.getX() & 15, pos.getY(), pos.getZ() & 15, state);
                return true;
            }
            if (Math.abs(cx - centerX) <= 2 && Math.abs(cz - centerZ) <= 2) {
                neighborWrites.put(pos.asLong(), state);
                return true;
            }
            return false;
        }
        if (cx == centerX && cz == centerZ) {
            centerChunk.setBlockState(pos, state, false);
            return true;
        }
        if (Math.abs(cx - centerX) <= 1 && Math.abs(cz - centerZ) <= 1) {
            neighborWrites.put(pos.asLong(), state);
            return true;
        }
        return false;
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
    public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> state) {
        return state.test(getBlockState(pos));
    }

    @Override
    public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> state) {
        return state.test(getFluidState(pos));
    }

    @Override
    public int getHeight(Heightmap.Types type, int x, int z) {
        if (voxelBackend != null) {
            if ((x >> 4) == centerX && (z >> 4) == centerZ) {
                return voxelBackend.getCenterHeight(type, x & 15, z & 15);
            }
            return voxelBackend.getVirtualNeighborHeight(type, x, z);
        }
        ProtoChunk c = getGridChunk(x >> 4, z >> 4);
        if (c != null) {
            return c.getHeight(type, x & 15, z & 15) + 1;
        }
        if (virtualNeighborTerrain != null) {
            return virtualNeighborTerrain.getVirtualNeighborHeight(type, x, z);
        }
        return seaLevel;
    }

    @Override
    public int getMinBuildHeight() {
        return voxelBackend != null ? voxelBackend.getMinBuildHeight() : centerChunk.getMinBuildHeight();
    }

    @Override
    public int getHeight() {
        return voxelBackend != null ? voxelBackend.getBuildHeight() : centerChunk.getHeight();
    }

    @Override
    public RegistryAccess registryAccess() {
        return registries;
    }

    @Override
    public DimensionType dimensionType() {
        return dimensionType;
    }

    @Override
    public BiomeManager getBiomeManager() {
        return biomeManager;
    }

    @Override
    public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) {
        if (voxelBackend != null) {
            return voxelBackend.getNoiseBiomeQuart(x, y, z);
        }
        ProtoChunk c = getGridChunk(x >> 2, z >> 2);
        if (c != null) {
            return c.getNoiseBiome(x, y, z);
        }
        if (virtualNeighborTerrain != null) {
            return virtualNeighborTerrain.getNoiseBiomeQuart(x, y, z);
        }
        return centerChunk.getNoiseBiome(x, y, z);
    }

    @Override
    public int getSeaLevel() {
        return seaLevel;
    }

    @Override
    public RandomSource getRandom() {
        return random;
    }

    @Override
    public FeatureFlagSet enabledFeatures() {
        return FeatureFlags.DEFAULT_FLAGS;
    }

    @Nullable
    @Override
    public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean nonnull) {
        ProtoChunk c = getGridChunk(x, z);
        if (c != null) {
            return c;
        }
        if (grid != null && virtualNeighborTerrain != null && centerChunk != null) {
            if (x == centerX && z == centerZ) {
                return centerChunk;
            }
            if (!nonnull) {
                return null;
            }
            return getOrCreateVirtualStub(x, z);
        }
        if (voxelBackend != null) {
            if (x == centerX && z == centerZ) {
                return centerChunk;
            }
            if (!nonnull) {
                return null;
            }
            return getOrCreateVirtualStub(x, z);
        }
        return nonnull ? centerChunk : null;
    }

    private ProtoChunk getOrCreateVirtualStub(int x, int z) {
        long key = ChunkPos.asLong(x, z);
        ProtoChunk stub = virtualChunkStubs.get(key);
        if (stub == null && centerChunk != null) {
            stub = new ProtoChunk(new ChunkPos(x, z), UpgradeData.EMPTY, this, registries.registryOrThrow(Registries.BIOME), null) {
                @Override
                public BlockState getBlockState(BlockPos pos) {
                    return RegionWorldGenLevel.this.getBlockState(pos);
                }

                @Override
                public int getHeight(Heightmap.Types type, int wx, int wz) {
                    int worldX = (x << 4) | (wx & 15);
                    int worldZ = (z << 4) | (wz & 15);
                    return RegionWorldGenLevel.this.getHeight(type, worldX, worldZ) - 1;
                }

                @Override
                public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
                    return RegionWorldGenLevel.this.getUncachedNoiseBiome(qx, qy, qz);
                }
            };
            virtualChunkStubs.put(key, stub);
        }
        return stub != null ? stub : centerChunk;
    }

    @Override
    public boolean hasChunk(int x, int z) {
        if (voxelBackend != null || virtualNeighborTerrain != null) {
            return Math.abs(x - centerX) <= 2 && Math.abs(z - centerZ) <= 2;
        }
        return getGridChunk(x, z) != null;
    }

    @Override
    public int getSkyDarken() {
        return 0;
    }

    @Override
    public float getShade(Direction direction, boolean shade) {
        return 1.0f;
    }

    @Override
    public LevelLightEngine getLightEngine() {
        return lightEngine;
    }

    @Override
    public WorldBorder getWorldBorder() {
        return worldBorder;
    }

    @Nullable
    @Override
    public BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public LevelData getLevelData() {
        return serverLevel != null ? serverLevel.getLevelData() : null;
    }

    @Override
    public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
        return new DifficultyInstance(net.minecraft.world.Difficulty.NORMAL, 0L, 0L, 0.0f);
    }

    @Override
    public ChunkSource getChunkSource() {
        return null;
    }

    @Override
    public LevelTickAccess<Block> getBlockTicks() {
        return BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public LevelTickAccess<Fluid> getFluidTicks() {
        return BlackholeTickAccess.emptyLevelList();
    }

    @Override
    public void levelEvent(@Nullable Player player, int type, BlockPos pos, int data) {
    }

    @Override
    public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) {
    }

    @Override
    public List<Entity> getEntities(@Nullable Entity entity, AABB area, Predicate<? super Entity> predicate) {
        return Collections.emptyList();
    }

    @Override
    public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> typeTest, AABB area, Predicate<? super T> predicate) {
        return Collections.emptyList();
    }

    @Override
    public List<? extends Player> players() {
        return Collections.emptyList();
    }

    @Override
    public void playSound(@Nullable Player player, BlockPos pos, SoundEvent sound, SoundSource source, float volume, float pitch) {
    }

    @Override
    public void addParticle(ParticleOptions particleData, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed) {
    }

    @Override
    public long nextSubTickCount() {
        return 0L;
    }

    private static final class SimpleSurfaceLightEngine extends LevelLightEngine {
        private final RegionWorldGenLevel region;

        SimpleSurfaceLightEngine(RegionWorldGenLevel region) {
            super(new LightChunkGetter() {
                @Nullable
                @Override
                public LightChunk getChunkForLighting(int x, int z) {
                    return region.getGridChunk(x, z);
                }

                @Override
                public BlockGetter getLevel() {
                    return region;
                }
            }, false, false);
            this.region = region;
        }

        @Override
        public int getRawBrightness(BlockPos pos, int amount) {
            int surfaceY = region.getHeight(Heightmap.Types.WORLD_SURFACE_WG, pos.getX(), pos.getZ());
            return pos.getY() >= surfaceY - 1 ? Math.max(0, 15 - amount) : 0;
        }

        @Override
        public LayerLightEventListener getLayerListener(LightLayer type) {
            return type == LightLayer.SKY ? LayerLightEventListener.DummyLightLayerEventListener.INSTANCE : LayerLightEventListener.DummyLightLayerEventListener.INSTANCE;
        }
    }
}
