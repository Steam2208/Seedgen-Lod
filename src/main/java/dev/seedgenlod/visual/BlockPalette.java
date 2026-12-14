package dev.seedgenlod.visual;

import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.EndRodBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Headless canonical BlockState <-> internal int ID palette usable on both server and client.
 * ID 0 is always AIR. Mapping from Minecraft's IdMapper is O(1) via flat int[].
 */
public final class BlockPalette {
    public static final int AIR_ID = 0;

    private final BlockState[] idToState;
    private final byte[] shapeKindCodes;
    private final boolean[] occluding;
    private final boolean[] biomeGrassTinted;
    private final boolean[] biomeFoliageTinted;
    private final boolean[] waterTinted;
    private final int[] fallbackRgba;
    private final float[] boxBounds6; // 6 floats per id: minX, minY, minZ, maxX, maxY, maxZ
    private final int[] mcStateIdToPaletteId;
    private final Reference2IntOpenHashMap<BlockState> stateToInternal;
    private final String paletteHash;

    private BlockPalette(
            BlockState[] idToState,
            byte[] shapeKindCodes,
            boolean[] occluding,
            boolean[] biomeGrassTinted,
            boolean[] biomeFoliageTinted,
            boolean[] waterTinted,
            int[] fallbackRgba,
            float[] boxBounds6,
            int[] mcStateIdToPaletteId,
            Reference2IntOpenHashMap<BlockState> stateToInternal,
            String paletteHash
    ) {
        this.idToState = idToState;
        this.shapeKindCodes = shapeKindCodes;
        this.occluding = occluding;
        this.biomeGrassTinted = biomeGrassTinted;
        this.biomeFoliageTinted = biomeFoliageTinted;
        this.waterTinted = waterTinted;
        this.fallbackRgba = fallbackRgba;
        this.boxBounds6 = boxBounds6;
        this.mcStateIdToPaletteId = mcStateIdToPaletteId;
        this.stateToInternal = stateToInternal;
        this.paletteHash = paletteHash;
    }

    /**
     * Builds deterministic palette ordered by block registry ResourceLocation and state order.
     */
    public static BlockPalette bakeFromRegistries() {
        List<Block> sortedBlocks = new ArrayList<>(BuiltInRegistries.BLOCK.size());
        for (Block block : BuiltInRegistries.BLOCK) {
            sortedBlocks.add(block);
        }
        sortedBlocks.sort(Comparator.comparing(b -> BuiltInRegistries.BLOCK.getKey(b).toString()));

        List<BlockState> orderedStates = new ArrayList<>(16384);
        orderedStates.add(Blocks.AIR.defaultBlockState()); // ID 0 reserved for air

        for (Block block : sortedBlocks) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (!state.isAir()) {
                    orderedStates.add(state);
                }
            }
        }

        int count = orderedStates.size();
        BlockState[] idToState = orderedStates.toArray(new BlockState[0]);
        byte[] shapeCodes = new byte[count];
        boolean[] occluding = new boolean[count];
        boolean[] grassTinted = new boolean[count];
        boolean[] foliageTinted = new boolean[count];
        boolean[] waterTinted = new boolean[count];
        int[] fallbackRgba = new int[count];
        float[] boxBounds6 = new float[count * 6];

        int maxMcStateId = Math.max(count, Block.BLOCK_STATE_REGISTRY.size());
        int[] mcToInternal = new int[maxMcStateId + 16];
        Arrays.fill(mcToInternal, AIR_ID);
        Reference2IntOpenHashMap<BlockState> stateToInternal = new Reference2IntOpenHashMap<>(count);
        stateToInternal.defaultReturnValue(AIR_ID);

        MessageDigest sha = newSha256();
        ResourceLocation prevBlockKey = null;

        for (int id = 1; id < count; id++) {
            BlockState state = idToState[id];
            stateToInternal.put(state, id);
            ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            if (!key.equals(prevBlockKey)) {
                sha.update(key.toString().getBytes(StandardCharsets.UTF_8));
                sha.update((byte) '|');
                prevBlockKey = key;
            }
            sha.update((byte) (id & 0xFF));

            int mcId = Block.BLOCK_STATE_REGISTRY.getId(state);
            if (mcId >= 0) {
                if (mcId >= mcToInternal.length) {
                    int oldLen = mcToInternal.length;
                    mcToInternal = Arrays.copyOf(mcToInternal, mcId + 256);
                    Arrays.fill(mcToInternal, oldLen, mcToInternal.length, AIR_ID);
                }
                mcToInternal[mcId] = id;
            }

            BlockShapeKind kind = classifyShape(state);
            sha.update(kind.code);
            shapeCodes[id] = kind.code;
            occluding[id] = kind == BlockShapeKind.FULL_CUBE && state.canOcclude();
            grassTinted[id] = isGrassTinted(state);
            foliageTinted[id] = isFoliageTinted(state);
            waterTinted[id] = state.is(Blocks.WATER) || state.getFluidState().is(FluidTags.WATER);
            fallbackRgba[id] = computeFallbackRgba(state);

            extractBoxBounds(state, kind, boxBounds6, id * 6);
        }

        String hash = toHex(sha.digest());
        return new BlockPalette(
                idToState, shapeCodes, occluding,
                grassTinted, foliageTinted, waterTinted,
                fallbackRgba, boxBounds6, mcToInternal, stateToInternal, hash
        );
    }

    public int toInternalId(BlockState state) {
        if (state == null || state.isAir()) {
            return AIR_ID;
        }
        int mcId = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (mcId >= 0 && mcId < mcStateIdToPaletteId.length) {
            int mapped = mcStateIdToPaletteId[mcId];
            if (mapped != AIR_ID) {
                return mapped;
            }
        }
        return stateToInternal.getInt(state);
    }

    public BlockState toBlockState(int internalId) {
        if (internalId <= 0 || internalId >= idToState.length) {
            return Blocks.AIR.defaultBlockState();
        }
        return idToState[internalId];
    }

    public int size() {
        return idToState.length;
    }

    public String getPaletteHash() {
        return paletteHash;
    }

    public BlockShapeKind getShapeKind(int id) {
        if (id <= 0 || id >= shapeKindCodes.length) {
            return BlockShapeKind.AIR;
        }
        return BlockShapeKind.fromCode(shapeKindCodes[id]);
    }

    public boolean isOccluding(int id) {
        return id > 0 && id < occluding.length && occluding[id];
    }

    public boolean isGrassTinted(int id) {
        return id > 0 && id < biomeGrassTinted.length && biomeGrassTinted[id];
    }

    public boolean isFoliageTinted(int id) {
        return id > 0 && id < biomeFoliageTinted.length && biomeFoliageTinted[id];
    }

    public boolean isWaterTinted(int id) {
        return id > 0 && id < waterTinted.length && waterTinted[id];
    }

    public int getFallbackRgba(int id) {
        return (id > 0 && id < fallbackRgba.length) ? fallbackRgba[id] : 0;
    }

    public float getMinX(int id) { return boxBounds6[id * 6]; }
    public float getMinY(int id) { return boxBounds6[id * 6 + 1]; }
    public float getMinZ(int id) { return boxBounds6[id * 6 + 2]; }
    public float getMaxX(int id) { return boxBounds6[id * 6 + 3]; }
    public float getMaxY(int id) { return boxBounds6[id * 6 + 4]; }
    public float getMaxZ(int id) { return boxBounds6[id * 6 + 5]; }

    public byte[] copyShapeCodes() {
        return Arrays.copyOf(shapeKindCodes, shapeKindCodes.length);
    }

    public int[] copyFallbackRgba() {
        return Arrays.copyOf(fallbackRgba, fallbackRgba.length);
    }

    public float[] copyBoxBounds6() {
        return Arrays.copyOf(boxBounds6, boxBounds6.length);
    }

    public static boolean isRailOrTrack(BlockState state) {
        if (state.getBlock() instanceof BaseRailBlock || state.is(BlockTags.RAILS)) {
            return true;
        }
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (key == null) {
            return false;
        }
        String path = key.getPath();
        return path.equals("track")
                || path.endsWith("_track") || path.endsWith("_rail") || path.endsWith("_rails");
    }

    public static boolean isCrossPlant(BlockState state) {
        if (state.isAir() || isRailOrTrack(state)) {
            return false;
        }
        Block b = state.getBlock();
        if (b instanceof net.minecraft.world.level.block.AzaleaBlock) {
            return false;
        }
        if (state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS) || state.is(BlockTags.CROPS)
                || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.DEAD_BUSH)
                || state.is(Blocks.SUGAR_CANE) || state.is(Blocks.BAMBOO)
                || state.is(Blocks.RED_MUSHROOM) || state.is(Blocks.BROWN_MUSHROOM)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || b instanceof net.minecraft.world.level.block.DoublePlantBlock
                || b instanceof BushBlock) {
            return true;
        }
        if (b instanceof BaseTorchBlock || b instanceof FaceAttachedHorizontalDirectionalBlock
                || b instanceof BasePressurePlateBlock || b instanceof BannerBlock
                || b instanceof SignBlock || b instanceof EndRodBlock) {
            return false;
        }
        return !state.canOcclude()
                && !state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)
                && state.getFluidState().isEmpty()
                && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    public static boolean usesCustomModel(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        if (state.getBlock() instanceof SnowLayerBlock) {
            return false;
        }
        return classifyShape(state) == BlockShapeKind.PARTIAL_BOX;
    }

    public static BlockShapeKind classifyShape(BlockState state) {
        if (state.isAir() || state.getRenderShape() == net.minecraft.world.level.block.RenderShape.INVISIBLE) {
            return BlockShapeKind.AIR;
        }
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (key != null && "fake_track".equals(key.getPath())) {
            return BlockShapeKind.AIR;
        }
        if (!state.canOcclude() && !state.getFluidState().isEmpty()) {
            return BlockShapeKind.FULL_CUBE;
        }
        if (state.getBlock() instanceof LiquidBlock) {
            return BlockShapeKind.FULL_CUBE;
        }
        if (state.is(Blocks.SNOW)) {
            int layers = state.hasProperty(SnowLayerBlock.LAYERS) ? state.getValue(SnowLayerBlock.LAYERS) : 1;
            return layers >= 8 ? BlockShapeKind.FULL_CUBE : BlockShapeKind.PARTIAL_BOX;
        }
        if (state.getBlock() instanceof SlabBlock && state.hasProperty(SlabBlock.TYPE)
                && state.getValue(SlabBlock.TYPE) != SlabType.BOTTOM && state.getValue(SlabBlock.TYPE) != SlabType.TOP) {
            return BlockShapeKind.FULL_CUBE;
        }
        if (state.getBlock() instanceof SlabBlock && state.hasProperty(SlabBlock.TYPE)
                && state.getValue(SlabBlock.TYPE) != SlabType.DOUBLE) {
            return BlockShapeKind.PARTIAL_BOX;
        }
        if (state.is(Blocks.MOSS_CARPET) || state.is(BlockTags.WOOL_CARPETS)
                || state.is(Blocks.PINK_PETALS) || state.is(Blocks.LILY_PAD)
                || state.getBlock() instanceof CarpetBlock
                || isRailOrTrack(state)) {
            return BlockShapeKind.PARTIAL_BOX;
        }
        if (state.is(BlockTags.LEAVES) || state.is(Blocks.ICE) || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE) || state.is(Blocks.CACTUS)) {
            return BlockShapeKind.FULL_CUBE;
        }
        if (isCrossPlant(state)) {
            return BlockShapeKind.CROSS_MODEL;
        }
        if (isFullBlockGeometry(state)) {
            return BlockShapeKind.FULL_CUBE;
        }
        return BlockShapeKind.PARTIAL_BOX;
    }

    private static final ThreadLocal<Reference2ByteOpenHashMap<BlockState>> FULL_BLOCK_CACHE =
            ThreadLocal.withInitial(() -> {
                Reference2ByteOpenHashMap<BlockState> m = new Reference2ByteOpenHashMap<>(256);
                m.defaultReturnValue((byte) -1);
                return m;
            });

    public static boolean isFullBlockGeometry(BlockState state) {
        Reference2ByteOpenHashMap<BlockState> cache = FULL_BLOCK_CACHE.get();
        byte cached = cache.getByte(state);
        if (cached >= 0) {
            return cached != 0;
        }
        boolean full;
        try {
            VoxelShape shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            full = Block.isShapeFullBlock(shape);
        } catch (Throwable ignored) {
            full = state.canOcclude() && state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        }
        if (cache.size() < 4096) {
            cache.put(state, full ? (byte) 1 : (byte) 0);
        }
        return full;
    }

    private static void extractBoxBounds(BlockState state, BlockShapeKind kind, float[] out, int offset) {
        if (kind == BlockShapeKind.AIR) {
            return;
        }
        if (kind == BlockShapeKind.PARTIAL_BOX) {
            try {
                VoxelShape shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                if (!shape.isEmpty()) {
                    AABB bounds = shape.bounds();
                    out[offset] = (float) bounds.minX;
                    out[offset + 1] = (float) bounds.minY;
                    out[offset + 2] = (float) bounds.minZ;
                    out[offset + 3] = (float) bounds.maxX;
                    out[offset + 4] = (float) bounds.maxY;
                    out[offset + 5] = (float) bounds.maxZ;
                    return;
                }
            } catch (Throwable ignored) {
            }
            out[offset] = 0.0f;
            out[offset + 1] = 0.0f;
            out[offset + 2] = 0.0f;
            out[offset + 3] = 1.0f;
            out[offset + 4] = 0.125f;
            out[offset + 5] = 1.0f;
            return;
        }
        out[offset] = 0.0f;
        out[offset + 1] = 0.0f;
        out[offset + 2] = 0.0f;
        out[offset + 3] = 1.0f;
        out[offset + 4] = 1.0f;
        out[offset + 5] = 1.0f;
    }

    private static boolean isGrassTinted(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.SHORT_GRASS)
                || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN)
                || state.is(Blocks.LARGE_FERN);
    }

    private static boolean isFoliageTinted(BlockState state) {
        if (state.is(Blocks.CHERRY_LEAVES) || state.is(Blocks.AZALEA_LEAVES)
                || state.is(Blocks.FLOWERING_AZALEA_LEAVES)
                || state.is(Blocks.SPRUCE_LEAVES) || state.is(Blocks.BIRCH_LEAVES)) {
            return false;
        }
        return state.is(BlockTags.LEAVES) || state.is(Blocks.VINE) || state.is(Blocks.SUGAR_CANE);
    }

    private static int computeFallbackRgba(BlockState state) {
        if (state.is(Blocks.WATER) || state.getFluidState().is(FluidTags.WATER)) {
            return 0xFF3F76E4;
        }
        if (state.is(Blocks.LAVA)) {
            return 0xFFFF5A14;
        }
        if (state.is(Blocks.SPRUCE_LEAVES)) {
            return 0xFF619961;
        }
        if (state.is(Blocks.BIRCH_LEAVES)) {
            return 0xFF80A755;
        }
        MapColor mc = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (mc == MapColor.NONE) {
            return 0xFFFFFFFF;
        }
        return 0xFF000000 | (mc.col & 0x00FFFFFF);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}

