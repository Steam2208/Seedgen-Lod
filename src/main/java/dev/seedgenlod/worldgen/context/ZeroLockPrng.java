package dev.seedgenlod.worldgen.context;

/**
 * Pure primitive deterministic PRNG (SplitMix64 / Xoroshiro-inspired mixing) for zero-lock
 * chunk-independent decoration, tree placement, and surface flora hashing.
 */
public final class ZeroLockPrng {
    public static final long TREE_SALT = 0x9E3779B97F4A7C15L;
    public static final long FLORA_SALT = 0xBF58476D1CE4E5B9L;
    public static final long SNOW_SALT = 0x94D049BB133111EBL;

    private ZeroLockPrng() {
    }

    public static long hashCoords(long seed, int x, int z, long salt) {
        long h = seed ^ salt;
        h ^= (long) x * 0x517CC1B727220A95L;
        h = Long.rotateLeft(h, 27);
        h ^= (long) z * 0x94D049BB133111EBL;
        return splitMix64(h);
    }

    public static long splitMix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    public static int nextInt(long state, int bound) {
        long mixed = splitMix64(state);
        return (int) Math.floorMod(mixed, bound);
    }

    public static float nextFloat(long state) {
        long mixed = splitMix64(state);
        return ((mixed >>> 40) & 0xFFFFFFL) / (float) (1 << 24);
    }
}

