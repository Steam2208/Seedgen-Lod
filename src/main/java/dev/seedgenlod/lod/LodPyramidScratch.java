package dev.seedgenlod.lod;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Reusable per-thread scratch buffers for LOD chunk voxelization, upward downsampling,
 * and priority dirty-section draining without per-call heap allocations.
 */
final class LodPyramidScratch {
    private static final ThreadLocal<LodPyramidScratch> INSTANCE =
            ThreadLocal.withInitial(LodPyramidScratch::new);

    final int[] secColors = new int[LodSection.VOLUME];
    final long[] secUvs = new long[LodSection.VOLUME];
    final int[] secSubBoxes = new int[LodSection.VOLUME];
    final int[] secBlockIds = new int[LodSection.VOLUME];
    final byte[] secBlockLights = new byte[LodSection.VOLUME];
    final byte[] secSkyLights = new byte[LodSection.VOLUME];
    final BlockState[] stateGrid = new BlockState[LodSection.VOLUME];
    final boolean[] opaqueMask = new boolean[LodSection.VOLUME];
    final int[] caveSolidCover = new int[256];
    final int[] caveSurfaceRoofY = new int[256];
    final boolean[] passedCaveRoof = new boolean[256];
    final int[] caveMaskSolidCounts = new int[256];
    final boolean[] caveMaskSawAir = new boolean[256];
    final byte[] skyBorderResolved = new byte[256];
    final byte[] skyBorderSlice = new byte[256];
    final int[] borderSolidCounts = new int[16];
    final boolean[] borderSawAir = new boolean[16];

    final int[] childColors = new int[LodSection.VOLUME];
    final int[] aboveChildColors = new int[LodSection.VOLUME];
    final long[] childUvs = new long[LodSection.VOLUME];
    final int[] childSubBoxes = new int[LodSection.VOLUME];
    final byte[] childBlockLights = new byte[LodSection.VOLUME];
    final byte[] childSkyLights = new byte[LodSection.VOLUME];
    final int[] parentColors = new int[LodSection.VOLUME];
    final long[] parentUvs = new long[LodSection.VOLUME];
    final int[] parentSubBoxes = new int[LodSection.VOLUME];
    final int[] parentBlockIds = new int[LodSection.VOLUME];
    final byte[] parentBlockLights = new byte[LodSection.VOLUME];
    final byte[] parentSkyLights = new byte[LodSection.VOLUME];
    final int[] sampledColors = new int[LodSection.VOLUME];
    final long[] sampledUvs = new long[LodSection.VOLUME];
    final int[] sampledSubBoxes = new int[LodSection.VOLUME];

    final LongArrayList[] dirtyBuckets = {
            new LongArrayList(128),
            new LongArrayList(256),
            new LongArrayList(256),
            new LongArrayList(256),
            new LongArrayList(256)
    };

    static LodPyramidScratch get() {
        return INSTANCE.get();
    }
}

