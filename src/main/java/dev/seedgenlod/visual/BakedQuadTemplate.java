package dev.seedgenlod.visual;

/**
 * Immutable thread-safe template of unpacked BakedQuads in [0..1]-relative block space.
 * Zero client class dependencies so common mesher/worldgen code stays server-safe.
 */
public record BakedQuadTemplate(
        float[] coords20,
        byte[] cullFaces,
        byte[] shadeBytes,
        byte[] tintedFlags,
        boolean skipPartialSubBox
) {
    public static final int INTS_PER_PACKED_MODEL_QUAD = 24;
    public static final int FLOATS_PER_QUAD = 20;

    public static final BakedQuadTemplate EMPTY_SKIP_SUBBOX = new BakedQuadTemplate(
            new float[0], new byte[0], new byte[0], new byte[0], true
    );

    public static final BakedQuadTemplate EMPTY_KEEP_SUBBOX = new BakedQuadTemplate(
            new float[0], new byte[0], new byte[0], new byte[0], false
    );

    public int quadCount() {
        return cullFaces.length;
    }

    /**
     * Packs one model quad (24 ints = 6 uvec4) in section-local coordinates.
     * Offset +21 (sectionIdx) is written as 0 by CPU meshing and patched by LodGpuArena on upload.
     */
    public static void packQuad(
            int[] out,
            int offset,
            float x0, float y0, float z0, float u0, float v0,
            float x1, float y1, float z1, float u1, float v1,
            float x2, float y2, float z2, float u2, float v2,
            float x3, float y3, float z3, float u3, float v3,
            int argbColor,
            int flags
    ) {
        out[offset] = Float.floatToRawIntBits(x0);
        out[offset + 1] = Float.floatToRawIntBits(y0);
        out[offset + 2] = Float.floatToRawIntBits(z0);
        out[offset + 3] = Float.floatToRawIntBits(u0);

        out[offset + 4] = Float.floatToRawIntBits(x1);
        out[offset + 5] = Float.floatToRawIntBits(y1);
        out[offset + 6] = Float.floatToRawIntBits(z1);
        out[offset + 7] = Float.floatToRawIntBits(u1);

        out[offset + 8] = Float.floatToRawIntBits(x2);
        out[offset + 9] = Float.floatToRawIntBits(y2);
        out[offset + 10] = Float.floatToRawIntBits(z2);
        out[offset + 11] = Float.floatToRawIntBits(u2);

        out[offset + 12] = Float.floatToRawIntBits(x3);
        out[offset + 13] = Float.floatToRawIntBits(y3);
        out[offset + 14] = Float.floatToRawIntBits(z3);
        out[offset + 15] = Float.floatToRawIntBits(u3);

        out[offset + 16] = Float.floatToRawIntBits(v0);
        out[offset + 17] = Float.floatToRawIntBits(v1);
        out[offset + 18] = Float.floatToRawIntBits(v2);
        out[offset + 19] = Float.floatToRawIntBits(v3);

        out[offset + 20] = argbColor;
        out[offset + 21] = 0; // Patched with GPU sectionIdx by LodGpuArena
        out[offset + 22] = flags;
        out[offset + 23] = 0;
    }

    public static float computeDirectionalShade(float nx, float ny, float nz) {
        float x2 = nx * nx;
        float y2 = ny * ny;
        float z2 = nz * nz;
        float sx = nx >= 0.0f ? 0.88f : 0.82f;
        float sy = ny >= 0.0f ? 1.00f : 0.65f;
        float sz = nz >= 0.0f ? 0.94f : 0.86f;
        float sum = x2 + y2 + z2;
        if (sum < 1e-6f) {
            return 0.92f;
        }
        return (x2 * sx + y2 * sy + z2 * sz) / sum;
    }
}

