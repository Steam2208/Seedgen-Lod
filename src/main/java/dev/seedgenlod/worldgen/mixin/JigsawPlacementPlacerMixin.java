package dev.seedgenlod.worldgen.mixin;

import dev.seedgenlod.structure.BoxOctree;
import dev.seedgenlod.structure.TemplatePoolDeduplicator;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Slice;

import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Replaces vanilla O(N^2) VoxelShape boolean carving and repeated failed template
 * retries in JigsawPlacement$Placer with a per-placer BoxOctree and pool deduplication.
 * Shared across both integrated/dedicated server chunk gen and AutonomousWorldGenEngine
 * so buildings and villages match 1:1.
 */
@Mixin(JigsawPlacement.Placer.class)
public abstract class JigsawPlacementPlacerMixin {
    @Shadow
    @Final
    private List<? super PoolElementStructurePiece> pieces;

    @Unique
    private final Map<VoxelShape, FreeSpaceState> seedgenlod$freeSpaceTrackers = new IdentityHashMap<>(4);

    @Redirect(
            method = "tryPlacingChildren",
            slice = @Slice(
                    from = @At(
                            value = "INVOKE",
                            target = "Lnet/minecraft/world/level/levelgen/structure/pools/StructureTemplatePool;getShuffledTemplates(Lnet/minecraft/util/RandomSource;)Ljava/util/List;"
                    ),
                    to = @At(
                            value = "INVOKE",
                            target = "Lnet/minecraft/world/level/block/Rotation;getShuffled(Lnet/minecraft/util/RandomSource;)Ljava/util/List;"
                    )
            ),
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;iterator()Ljava/util/Iterator;"
            )
    )
    private Iterator<StructurePoolElement> seedgenlod$deduplicateCandidates(List<StructurePoolElement> candidates) {
        return TemplatePoolDeduplicator.deduplicateElements(candidates).iterator();
    }

    @Redirect(
            method = "tryPlacingChildren",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/phys/shapes/Shapes;joinIsNotEmpty(Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/BooleanOp;)Z"
            )
    )
    private boolean seedgenlod$fastIntersectsOrOutOfBounds(VoxelShape freeSpace, VoxelShape candidateDeflated, BooleanOp op) {
        if (op != BooleanOp.ONLY_SECOND || candidateDeflated.isEmpty()) {
            return net.minecraft.world.phys.shapes.Shapes.joinIsNotEmpty(freeSpace, candidateDeflated, op);
        }
        if (freeSpace.isEmpty()) {
            return true;
        }
        FreeSpaceState tracker = seedgenlod$getOrCreateTracker(freeSpace);
        return tracker.conflicts(candidateDeflated.bounds());
    }

    @Redirect(
            method = "tryPlacingChildren",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/phys/shapes/Shapes;joinUnoptimized(Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/VoxelShape;Lnet/minecraft/world/phys/shapes/BooleanOp;)Lnet/minecraft/world/phys/shapes/VoxelShape;"
            )
    )
    private VoxelShape seedgenlod$fastSubtractAcceptedPiece(VoxelShape freeSpace, VoxelShape acceptedPieceShape, BooleanOp op) {
        if (op != BooleanOp.ONLY_FIRST) {
            return net.minecraft.world.phys.shapes.Shapes.joinUnoptimized(freeSpace, acceptedPieceShape, op);
        }
        if (!freeSpace.isEmpty() && !acceptedPieceShape.isEmpty()) {
            FreeSpaceState tracker = seedgenlod$getOrCreateTracker(freeSpace);
            tracker.addOccupied(acceptedPieceShape.bounds());
        }
        // Keep the original key reference so subsequent lookups stay O(1) without allocating VoxelShape trees.
        return freeSpace;
    }

    @Unique
    private FreeSpaceState seedgenlod$getOrCreateTracker(VoxelShape key) {
        FreeSpaceState tracker = seedgenlod$freeSpaceTrackers.get(key);
        if (tracker != null) {
            return tracker;
        }
        AABB outerBounds = key.bounds();
        tracker = new FreeSpaceState(outerBounds);
        // When invoked for the root piece, lambda$addPieces already punched pieces.get(0) out of key.
        if (pieces != null && !pieces.isEmpty()) {
            for (int i = 0, n = pieces.size(); i < n; i++) {
                if (pieces.get(i) instanceof PoolElementStructurePiece existingPiece) {
                    AABB existingBox = AABB.of(existingPiece.getBoundingBox());
                    if (!net.minecraft.world.phys.shapes.Shapes.joinIsNotEmpty(
                            key,
                            net.minecraft.world.phys.shapes.Shapes.create(existingBox.deflate(0.01)),
                            BooleanOp.AND)) {
                        tracker.addOccupied(existingBox);
                    }
                }
            }
        }
        seedgenlod$freeSpaceTrackers.put(key, tracker);
        return tracker;
    }

    @Unique
    private static final class FreeSpaceState {
        private final AABB outerBounds;
        private final BoxOctree occupied;

        FreeSpaceState(AABB outerBounds) {
            this.outerBounds = outerBounds;
            this.occupied = BoxOctree.forAabbBounds(outerBounds);
        }

        boolean conflicts(AABB candDeflated) {
            if (candDeflated.minX < outerBounds.minX || candDeflated.maxX > outerBounds.maxX
                    || candDeflated.minY < outerBounds.minY || candDeflated.maxY > outerBounds.maxY
                    || candDeflated.minZ < outerBounds.minZ || candDeflated.maxZ > outerBounds.maxZ) {
                return true;
            }
            return occupied.intersectsAabb(candDeflated);
        }

        void addOccupied(AABB box) {
            occupied.insertAabb(box);
        }
    }
}
