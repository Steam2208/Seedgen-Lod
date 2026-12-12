package dev.seedgenlod.structure;

import dev.seedgenlod.bake.BakedTemplate;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Optimizes jigsaw / structure pool expansion over primitive AABB space:
 * 1) Pool deduplication: never tests an identical pool piece more than once per socket regardless of weight.
 * 2) Early blocked-socket rejection against BoxOctree before testing candidates.
 * (Adapted algorithmically from MIT Structure Layout Optimizer).
 */
public final class TemplatePoolDeduplicator {
    private TemplatePoolDeduplicator() {
    }

    public record PoolPiece(String pieceId, int weight, BakedTemplate template) {
    }

    public record PlacedPiece(PoolPiece piece, int originX, int originY, int originZ) {
    }

    /**
     * Preserves shuffled order while dropping duplicate StructurePoolElement instances
     * so JigsawPlacement$Placer never retries identical failed elements across rotations.
     */
    public static <T> List<T> deduplicateElements(List<T> candidates) {
        int size = candidates.size();
        if (size <= 1) {
            return candidates;
        }
        Set<T> seen = Collections.newSetFromMap(new IdentityHashMap<>(size));
        List<T> out = null;
        for (int i = 0; i < size; i++) {
            T elem = candidates.get(i);
            if (!seen.add(elem)) {
                if (out == null) {
                    out = new ArrayList<>(size);
                    for (int j = 0; j < i; j++) {
                        out.add(candidates.get(j));
                    }
                }
            } else if (out != null) {
                out.add(elem);
            }
        }
        return out != null ? out : candidates;
    }

    /**
     * Checks if a jigsaw connector socket facing (dirX, dirY, dirZ) already points into occupied structure space.
     */
    public static boolean isJigsawSocketBlocked(
            BoxOctree octree,
            int socketX, int socketY, int socketZ,
            int dirX, int dirY, int dirZ
    ) {
        int probeX = socketX + dirX;
        int probeY = socketY + dirY;
        int probeZ = socketZ + dirZ;
        return octree.intersectsAny(probeX, probeY, probeZ, probeX + 1, probeY + 1, probeZ + 1);
    }

    /**
     * Shuffles weighted pool candidates deterministically, skips duplicate pieceIds after their first failure,
     * and inserts the first piece whose AABB fits in BoxOctree without overlapping existing rooms.
     */
    @Nullable
    public static PlacedPiece tryPlaceDeduplicated(
            BoxOctree octree,
            List<PoolPiece> weightedCandidates,
            int anchorX, int anchorY, int anchorZ,
            long prngSeed,
            @Nullable Consumer<String> attemptedPieceTracker
    ) {
        if (weightedCandidates.isEmpty()) {
            return null;
        }

        // Expand weights or pick weighted order deterministically, then deduplicate failed attempts
        List<PoolPiece> expanded = expandByWeight(weightedCandidates);
        shuffleDeterministic(expanded, prngSeed);

        Set<String> failedIds = new HashSet<>();
        for (PoolPiece candidate : expanded) {
            if (!failedIds.add(candidate.pieceId())) {
                // Already tested and rejected at this socket -> skip all duplicate entries
                continue;
            }
            if (attemptedPieceTracker != null) {
                attemptedPieceTracker.accept(candidate.pieceId());
            }

            BakedTemplate tmpl = candidate.template();
            int bMinX = anchorX + tmpl.minX;
            int bMinY = anchorY + tmpl.minY;
            int bMinZ = anchorZ + tmpl.minZ;
            int bMaxX = anchorX + tmpl.maxX + 1;
            int bMaxY = anchorY + tmpl.maxY + 1;
            int bMaxZ = anchorZ + tmpl.maxZ + 1;

            if (!octree.intersectsAny(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ)) {
                octree.insert(bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ);
                return new PlacedPiece(candidate, anchorX, anchorY, anchorZ);
            }
        }
        return null;
    }

    private static List<PoolPiece> expandByWeight(List<PoolPiece> candidates) {
        int totalWeight = 0;
        for (PoolPiece p : candidates) {
            totalWeight += Math.max(1, p.weight());
        }
        List<PoolPiece> expanded = new ArrayList<>(Math.min(totalWeight, 2048));
        for (PoolPiece p : candidates) {
            int w = Math.max(1, p.weight());
            for (int i = 0; i < w; i++) {
                expanded.add(p);
            }
        }
        return expanded;
    }

    private static void shuffleDeterministic(List<PoolPiece> list, long seed) {
        long s = seed ^ 0xD6E8FEB86659FD93L;
        for (int i = list.size() - 1; i > 0; i--) {
            s += 0x9E3779B97F4A7C15L;
            long z = (s ^ (s >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            int j = (int) Math.floorMod(z ^ (z >>> 31), i + 1);
            PoolPiece tmp = list.get(i);
            list.set(i, list.get(j));
            list.set(j, tmp);
        }
    }
}

