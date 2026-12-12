package dev.seedgenlod.structure;

import net.minecraft.world.phys.AABB;

/**
 * Lightweight 3D spatial AABB octree replacing heavy VoxelShape boolean checks
 * during jigsaw/structure layout assembly (MIT-inspired Structure Layout Optimizer design).
 */
public final class BoxOctree {
    private static final int MAX_ITEMS_PER_LEAF = 8;
    private static final int MAX_DEPTH = 6;

    private final Node root;

    public BoxOctree(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        this.root = new Node(minX, minY, minZ, maxX, maxY, maxZ, 0);
    }

    public static BoxOctree forAabbBounds(AABB bounds) {
        return new BoxOctree(
                (int) Math.floor(bounds.minX) - 64,
                (int) Math.floor(bounds.minY) - 64,
                (int) Math.floor(bounds.minZ) - 64,
                (int) Math.ceil(bounds.maxX) + 64,
                (int) Math.ceil(bounds.maxY) + 64,
                (int) Math.ceil(bounds.maxZ) + 64
        );
    }

    public void insertAabb(AABB box) {
        insert(
                (int) Math.floor(box.minX + 1e-6),
                (int) Math.floor(box.minY + 1e-6),
                (int) Math.floor(box.minZ + 1e-6),
                (int) Math.ceil(box.maxX - 1e-6),
                (int) Math.ceil(box.maxY - 1e-6),
                (int) Math.ceil(box.maxZ - 1e-6)
        );
    }

    public boolean intersectsAabb(AABB box) {
        int bMinX = (int) Math.floor(box.minX + 1e-6);
        int bMinY = (int) Math.floor(box.minY + 1e-6);
        int bMinZ = (int) Math.floor(box.minZ + 1e-6);
        int bMaxX = (int) Math.ceil(box.maxX - 1e-6);
        int bMaxY = (int) Math.ceil(box.maxY - 1e-6);
        int bMaxZ = (int) Math.ceil(box.maxZ - 1e-6);
        if (bMaxX <= bMinX || bMaxY <= bMinY || bMaxZ <= bMinZ) {
            return false;
        }
        return intersectsAny(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ);
    }

    public void insert(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        root.insert(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public boolean intersectsAny(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        return root.intersectsAny(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static final class Node {
        final int minX, minY, minZ, maxX, maxY, maxZ;
        final int midX, midY, midZ;
        final int depth;
        // Flat primitive AABB storage: 6 ints per box
        int[] boxes = new int[MAX_ITEMS_PER_LEAF * 6];
        int count = 0;
        Node[] children;

        Node(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int depth) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.midX = (minX + maxX) >> 1;
            this.midY = (minY + maxY) >> 1;
            this.midZ = (minZ + maxZ) >> 1;
            this.depth = depth;
        }

        boolean overlapsBounds(int bMinX, int bMinY, int bMinZ, int bMaxX, int bMaxY, int bMaxZ) {
            return bMaxX > minX && bMinX < maxX
                    && bMaxY > minY && bMinY < maxY
                    && bMaxZ > minZ && bMinZ < maxZ;
        }

        void insert(int bMinX, int bMinY, int bMinZ, int bMaxX, int bMaxY, int bMaxZ) {
            if (!overlapsBounds(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)) {
                return;
            }
            if (children == null && (count < MAX_ITEMS_PER_LEAF || depth >= MAX_DEPTH)) {
                appendLocalBox(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ);
                return;
            }
            if (children == null) {
                subdivide();
            }
            for (Node child : children) {
                if (child.overlapsBounds(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)) {
                    child.insert(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ);
                }
            }
        }

        boolean intersectsAny(int bMinX, int bMinY, int bMinZ, int bMaxX, int bMaxY, int bMaxZ) {
            if (!overlapsBounds(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                int off = i * 6;
                if (bMaxX > boxes[off] && bMinX < boxes[off + 3]
                        && bMaxY > boxes[off + 1] && bMinY < boxes[off + 4]
                        && bMaxZ > boxes[off + 2] && bMinZ < boxes[off + 5]) {
                    return true;
                }
            }
            if (children != null) {
                for (Node child : children) {
                    if (child.intersectsAny(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private void appendLocalBox(int bMinX, int bMinY, int bMinZ, int bMaxX, int bMaxY, int bMaxZ) {
            int off = count * 6;
            if (off + 6 > boxes.length) {
                boxes = java.util.Arrays.copyOf(boxes, boxes.length * 2);
            }
            boxes[off] = bMinX;
            boxes[off + 1] = bMinY;
            boxes[off + 2] = bMinZ;
            boxes[off + 3] = bMaxX;
            boxes[off + 4] = bMaxY;
            boxes[off + 5] = bMaxZ;
            count++;
        }

        private void subdivide() {
            children = new Node[8];
            for (int i = 0; i < 8; i++) {
                int cMinX = (i & 1) == 0 ? minX : midX;
                int cMaxX = (i & 1) == 0 ? midX : maxX;
                int cMinY = (i & 2) == 0 ? minY : midY;
                int cMaxY = (i & 2) == 0 ? midY : maxY;
                int cMinZ = (i & 4) == 0 ? minZ : midZ;
                int cMaxZ = (i & 4) == 0 ? midZ : maxZ;
                children[i] = new Node(cMinX, cMinY, cMinZ, cMaxX, cMaxY, cMaxZ, depth + 1);
            }
            int prevCount = count;
            count = 0;
            for (int i = 0; i < prevCount; i++) {
                int off = i * 6;
                for (Node child : children) {
                    if (child.overlapsBounds(boxes[off], boxes[off + 1], boxes[off + 2],
                            boxes[off + 3], boxes[off + 4], boxes[off + 5])) {
                        child.insert(boxes[off], boxes[off + 1], boxes[off + 2],
                                boxes[off + 3], boxes[off + 4], boxes[off + 5]);
                    }
                }
            }
        }
    }
}

