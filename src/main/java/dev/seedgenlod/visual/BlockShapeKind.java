package dev.seedgenlod.visual;

/**
 * Geometric classification of a block state for ring-1 (N=1) LOD meshing.
 */
public enum BlockShapeKind {
    AIR(0),
    FULL_CUBE(1),
    CROSS_MODEL(2),
    PARTIAL_BOX(3);

    public final byte code;

    BlockShapeKind(int code) {
        this.code = (byte) code;
    }

    public static BlockShapeKind fromCode(int code) {
        return switch (code) {
            case 1 -> FULL_CUBE;
            case 2 -> CROSS_MODEL;
            case 3 -> PARTIAL_BOX;
            default -> AIR;
        };
    }
}

