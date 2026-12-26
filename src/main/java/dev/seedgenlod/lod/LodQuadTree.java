package dev.seedgenlod.lod;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.joml.Vector4f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified LOD0..LOD7 Quadtree-of-Columns implementing Voxy/DH2.2-style Atomic Tree Cut selection:
 * - Any region of space is covered strictly by either a parent LOD_k or ALL 4 of its GPU-ready LOD_{k-1} children.
 * - Uses Screen-Space Error (SSE) with hysteresis so zoom grows detail cleanly without border flicker.
 * - Produces demand-driven generation queues ordered by frustum visibility and highest SSE deficit.
 */
public final class LodQuadTree {
    public static final int MAX_LEVEL = LodWorldPyramid.MAX_LOD_LEVEL; // 7
    public static final float REFERENCE_FOCAL_PIXELS = 540.0f * 1.428148f; // 1080p @ 70 deg FOV
    public static final float MAX_FOCAL_PIXELS = 2600.0f; // Conservative global cap prevents frustum-wide LOD0 explosion on zoom
    public static final float MAX_FOCUS_LOCAL_FOCAL_PIXELS = 18000.0f; // High local focal applied strictly at spyglass target point
    public static final float DEFAULT_SPLIT_SSE = 5.8f;
    public static final float DEFAULT_MERGE_SSE = 4.2f;

    public record FocusTarget(
            boolean active,
            double x,
            double y,
            double z,
            float lookX,
            float lookY,
            float lookZ,
            float zoomFactor,
            float focusRadiusBlocks,
            boolean allowLod0,
            @Nullable GazeFocusTracker.ViewCone viewCone
    ) {
        public static final FocusTarget INACTIVE = new FocusTarget(
                false, 0.0, 64.0, 0.0, 0.0f, 0.0f, 1.0f, 1.0f, 0.0f, false, GazeFocusTracker.ViewCone.INACTIVE);

        public FocusTarget(
                boolean active, double x, double y, double z,
                float lookX, float lookY, float lookZ,
                float zoomFactor, float focusRadiusBlocks,
                boolean allowLod0
        ) {
            this(active, x, y, z, lookX, lookY, lookZ, zoomFactor, focusRadiusBlocks, allowLod0, null);
        }

        public FocusTarget(
                boolean active, double x, double y, double z,
                float lookX, float lookY, float lookZ,
                float zoomFactor, float focusRadiusBlocks
        ) {
            this(active, x, y, z, lookX, lookY, lookZ, zoomFactor, focusRadiusBlocks, true, null);
        }
    }

    @FunctionalInterface
    public interface CutDrawConsumer {
        void accept(long colKey, boolean cutDraw);

        default void accept(long colKey, boolean cutDraw, int suppressedQuadMask) {
            accept(colKey, cutDraw);
        }
    }

    @FunctionalInterface
    public interface MaskedCutDrawConsumer extends CutDrawConsumer {
        @Override
        default void accept(long colKey, boolean cutDraw) {
            accept(colKey, cutDraw, 0);
        }

        @Override
        void accept(long colKey, boolean cutDraw, int suppressedQuadMask);
    }

    public static final class ColumnNode {
        public final int level;
        public final int sx;
        public final int sz;
        public final long colKey;

        @Nullable
        ColumnNode parent;
        @Nullable
        ColumnNode[] children;

        boolean gpuReady;
        boolean wasSplit;
        boolean cutDrawSelf;
        boolean subtreeActive;
        boolean lastPushedCutDraw;
        int suppressedQuadMask;
        int lastPushedSuppressedMask;
        boolean hasMeasuredYBounds;
        int minSurfaceY;
        int maxSurfaceY;

        ColumnNode(int level, int sx, int sz, int defaultMinY, int defaultMaxY) {
            this.level = level;
            this.sx = sx;
            this.sz = sz;
            this.colKey = LodWorldPyramid.packKey(level, sx, 0, sz);
            this.minSurfaceY = defaultMinY;
            this.maxSurfaceY = defaultMaxY;
        }

        public boolean isGpuReady() {
            return gpuReady;
        }

        public boolean isCutDrawSelf() {
            return cutDrawSelf;
        }

        public int getSuppressedQuadMask() {
            return suppressedQuadMask;
        }

        public int getMinSurfaceY() {
            return minSurfaceY;
        }

        public int getMaxSurfaceY() {
            return maxSurfaceY;
        }
    }

    private static final class DemandItem {
        long taskKey;
        int level;
        boolean isFocusHotspot;
        boolean inFrustum;
        float camDistBlocks;
        float distSq;

        void set(
                long taskKey,
                int level,
                boolean isFocusHotspot,
                boolean inFrustum,
                float camDistBlocks,
                float distSq
        ) {
            this.taskKey = taskKey;
            this.level = level;
            this.isFocusHotspot = isFocusHotspot;
            this.inFrustum = inFrustum;
            this.camDistBlocks = camDistBlocks;
            this.distSq = distSq;
        }
    }

    private static final float DEMAND_RADIAL_BAND_BLOCKS = 512.0f;

    private static final Comparator<DemandItem> DEMAND_COMPARATOR = (a, b) -> {
        if (a.isFocusHotspot != b.isFocusHotspot) {
            return a.isFocusHotspot ? -1 : 1;
        }
        int bandA = computeDemandBand(a.camDistBlocks);
        int bandB = computeDemandBand(b.camDistBlocks);
        if (bandA != bandB) {
            return Integer.compare(bandA, bandB);
        }
        // Keep the immediate <=512m safety shell 360-degree so spawn view angle cannot starve behind camera
        if (bandA > 0 && a.inFrustum != b.inFrustum) {
            return a.inFrustum ? -1 : 1;
        }
        if (a.level != b.level) {
            return Integer.compare(b.level, a.level); // Coarser missing covering nodes first within same radial band
        }
        return Float.compare(a.distSq, b.distSq);
    };

    private static int computeDemandBand(float camDistBlocks) {
        if (!Float.isFinite(camDistBlocks) || camDistBlocks <= 0.0f) {
            return 0;
        }
        return (int) Math.min(255.0, camDistBlocks / DEMAND_RADIAL_BAND_BLOCKS);
    }

    private static final class LevelColumnMap extends Long2ObjectOpenHashMap<ColumnNode> {
        private static final long serialVersionUID = 1L;
    }

    private final LevelColumnMap[] levels = new LevelColumnMap[MAX_LEVEL + 1];
    private final Set<Long> gpuReadyColumns = ConcurrentHashMap.newKeySet();
    private final List<DemandItem> demandPool = new ArrayList<>(512);
    private final List<DemandItem> demandScratch = new ArrayList<>(256);
    private int demandPoolCursor = 0;
    private volatile long[] latestDemandKeys = new long[0];
    private volatile double lastAltitudeAboveGround = 0.0;
    private volatile int pinnedFocusChunkX = 0;
    private volatile int pinnedFocusChunkZ = 0;
    private volatile int pinnedFocusRadiusChunks = 0;
    private volatile boolean spyglassZoomActive = false;
    private volatile @Nullable LodMemoryBudget.Snapshot memoryBudget;
    private volatile @Nullable DetailRequestQueue detailRequestQueue;
    private volatile int lastActiveLeafCount = 0;
    private volatile int lastBudgetDeferredSplits = 0;
    private int activeLeafCount = 0;
    private int pendingSiblingLeaves = 0;
    private int budgetDeferredSplits = 0;
    private int worldMinY = -64;
    private int worldMaxY = 320;

    public LodQuadTree() {
        for (int i = 0; i <= MAX_LEVEL; i++) {
            levels[i] = new LevelColumnMap();
        }
    }

    public static float computeEffectiveFocal(float projM11) {
        return computeEffectiveFocal(projM11, 1080);
    }

    public static float computeEffectiveFocal(float projM11, int viewportHeightPx) {
        if (!Float.isFinite(projM11) || projM11 <= 0.1f) {
            return REFERENCE_FOCAL_PIXELS;
        }
        float halfH = Math.max(240.0f, viewportHeightPx * 0.5f);
        return Math.max(250.0f, Math.min(MAX_FOCAL_PIXELS, halfH * projM11));
    }

    /**
     * Stage 8.2: When targeted spyglass zoom is active, caps global peripheral focal near base FOV
     * so peripheral chunks stay coarse with zero lag while the visible monitor frustum gets full detail.
     */
    public static float computeZoomSafeGlobalFocal(float projM11, int viewportHeightPx, boolean focusActive) {
        float focal = computeEffectiveFocal(projM11, viewportHeightPx);
        return focusActive ? Math.min(focal, 960.0f) : focal;
    }

    public static float computeFocusLocalFocal(float projM11, int viewportHeightPx) {
        if (!Float.isFinite(projM11) || projM11 <= 0.1f) {
            return REFERENCE_FOCAL_PIXELS;
        }
        float halfH = Math.max(240.0f, viewportHeightPx * 0.5f);
        return Math.max(250.0f, Math.min(MAX_FOCUS_LOCAL_FOCAL_PIXELS, halfH * projM11));
    }

    /**
     * Stage 8.1: smoothly attenuates effective focal length when camera flies high above terrain,
     * with stronger degradation when looking steeply downward (saving VRAM/generation under high flight).
     */
    public static float computeAltitudeEffectiveFocal(
            float baseFocal,
            double altitudeAboveGround,
            float lookDirY,
            double altitudeThreshold,
            double biasStrength
    ) {
        if (biasStrength <= 0.0 || altitudeAboveGround <= altitudeThreshold) {
            return baseFocal;
        }
        double excessNorm = (altitudeAboveGround - altitudeThreshold) / 256.0;
        double downWeight = 0.45 + 0.55 * Math.max(0.0, -lookDirY);
        double scale = 1.0 / (1.0 + excessNorm * biasStrength * downWeight);
        return (float) Math.max(baseFocal * 0.30, baseFocal * scale);
    }

    /**
     * Stage 8.1: minimum proactive ring level below the camera when high above terrain.
     */
    public static int computeMinAltitudeLod(double altitudeAboveGround, double altitudeThreshold) {
        double excess = altitudeAboveGround - altitudeThreshold;
        if (excess <= 0.0) {
            return 0;
        }
        if (excess < 96.0) {
            return 1;
        }
        if (excess < 240.0) {
            return 2;
        }
        return 3;
    }

    public static float computeNodeDistXZ(double camX, double camZ, int level, int sx, int sz) {
        double size = 16.0 * (1 << level);
        double minX = sx * size;
        double minZ = sz * size;
        double maxX = minX + size;
        double maxZ = minZ + size;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return (float) Math.sqrt(dx * dx + dz * dz);
    }

    /**
     * Stage 8.1: True 3D distance from camera (camX, camY, camZ) to column's terrain bounding box.
     */
    public static float computeNodeDist3D(
            double camX, double camY, double camZ,
            int level, int sx, int sz,
            int minSurfaceY, int maxSurfaceY
    ) {
        double size = 16.0 * (1 << level);
        double minX = sx * size;
        double minZ = sz * size;
        double maxX = minX + size;
        double maxZ = minZ + size;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dy = camY < minSurfaceY ? (minSurfaceY - camY) : (camY > maxSurfaceY ? (camY - maxSurfaceY) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    public static float computeNodeCenterDistXZ(double camX, double camZ, int level, int sx, int sz) {
        double size = 16.0 * (1 << level);
        double cx = (sx + 0.5) * size - camX;
        double cz = (sz + 0.5) * size - camZ;
        return (float) Math.sqrt(cx * cx + cz * cz);
    }

    public static float computeNodeSse(int level, float distToAabb, float effectiveFocal) {
        float voxelSize = (float) (1 << level);
        return (voxelSize * effectiveFocal) / Math.max(distToAabb, 16.0f);
    }

    public static float computeNaturalLod0DistBlocks(float splitSseThreshold) {
        float safeSplit = Math.max(0.5f, splitSseThreshold);
        float detailScale = DEFAULT_SPLIT_SSE / safeSplit;
        return LodDetailPreset.scaleDistance(LodDetailPreset.BASE_LOD0_NATURAL_DIST_BLOCKS, detailScale);
    }

    /**
     * Stage 8.2: Computes strictly localized SSE boost around the crosshair/spyglass terrain target point
     * so fine detail refines only near the target without triggering frustum-wide LOD0 generation.
     */
    public static float computeFocusSseMultiplier(
            double camX, double camY, double camZ,
            double minX, double minZ, double maxX, double maxZ,
            int minY, int maxY,
            @Nullable FocusTarget focus
    ) {
        if (focus == null || !focus.active()) {
            return 1.0f;
        }
        double fdx = focus.x() < minX ? (minX - focus.x()) : (focus.x() > maxX ? (focus.x() - maxX) : 0.0);
        double fdz = focus.z() < minZ ? (minZ - focus.z()) : (focus.z() > maxZ ? (focus.z() - maxZ) : 0.0);
        double focusDistXZ = Math.sqrt(fdx * fdx + fdz * fdz);
        double r = Math.max(24.0, focus.focusRadiusBlocks());
        if (focusDistXZ > r) {
            return 1.0f;
        }
        float zoomScale = Math.max(1.0f, Math.min(18.0f, focus.zoomFactor()));
        double falloff = 1.0 - (focusDistXZ / (r + 1.0)) * 0.55;
        return 1.0f + (float) (falloff * (2.0 + zoomScale * 1.15));
    }

    /**
     * Resolves an active {@link GazeFocusTracker.ViewCone} from {@code focusTarget} when present,
     * or derives one directly from camera position, look vector, and zoom factor for legacy callers.
     */
    public static GazeFocusTracker.ViewCone deriveViewCone(
            double camX, double camY, double camZ,
            float effectiveFocal,
            @Nullable FocusTarget focusTarget
    ) {
        if (focusTarget == null || !focusTarget.active()) {
            return GazeFocusTracker.ViewCone.INACTIVE;
        }
        GazeFocusTracker.ViewCone explicit = focusTarget.viewCone();
        if (explicit != null && explicit.isActive()) {
            return explicit;
        }
        double lookLen = Math.sqrt(
                (double) focusTarget.lookX() * focusTarget.lookX()
                        + (double) focusTarget.lookY() * focusTarget.lookY()
                        + (double) focusTarget.lookZ() * focusTarget.lookZ());
        if (lookLen < 1e-5) {
            return GazeFocusTracker.ViewCone.INACTIVE;
        }
        float zoomFactor = Math.max(1.0f, focusTarget.zoomFactor());
        float projM11 = zoomFactor * GazeFocusTracker.BASE_TAN_HALF_FOV_M11;
        float halfAngleRad = (float) Math.atan(GazeFocusTracker.DEFAULT_VIEW_ASPECT / projM11);
        float baseFocal = Float.isFinite(effectiveFocal) && effectiveFocal > 0.0f
                ? effectiveFocal
                : REFERENCE_FOCAL_PIXELS;
        float zoomFocalPx = Math.min(MAX_FOCUS_LOCAL_FOCAL_PIXELS, Math.max(baseFocal, baseFocal * zoomFactor));
        return new GazeFocusTracker.ViewCone(
                camX, camY, camZ,
                (float) (focusTarget.lookX() / lookLen),
                (float) (focusTarget.lookY() / lookLen),
                (float) (focusTarget.lookZ() / lookLen),
                halfAngleRad,
                zoomFocalPx,
                focusTarget.allowLod0()
        );
    }

    public static boolean isNodeInViewCone(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            @Nullable GazeFocusTracker.ViewCone cone
    ) {
        return cone != null && cone.containsNode(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Smoothly boosts effective focal length for nodes inside the forward zoom {@link GazeFocusTracker.ViewCone}
     * with angular falloff and gentle far-range attenuation, bounded by {@link #MAX_FOCUS_LOCAL_FOCAL_PIXELS}.
     */
    public static float computeConeFocalBoost(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            float baseFocal,
            @Nullable GazeFocusTracker.ViewCone cone
    ) {
        if (cone == null || !cone.isActive() || !cone.containsNode(minX, minY, minZ, maxX, maxY, maxZ)) {
            return baseFocal;
        }
        double cx = (minX + maxX) * 0.5;
        double cy = (minY + maxY) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        double hx = Math.abs(maxX - minX) * 0.5;
        double hy = Math.abs(maxY - minY) * 0.5;
        double hz = Math.abs(maxZ - minZ) * 0.5;
        double radius = Math.sqrt(hx * hx + hy * hy + hz * hz);

        double rx = cx - cone.originX();
        double ry = cy - cone.originY();
        double rz = cz - cone.originZ();
        double dist = Math.sqrt(rx * rx + ry * ry + rz * rz);
        double dirLen = Math.sqrt(
                (double) cone.dirX() * cone.dirX()
                        + (double) cone.dirY() * cone.dirY()
                        + (double) cone.dirZ() * cone.dirZ());
        double dot = (dist < 1e-5 || dirLen < 1e-6)
                ? 1.0
                : Math.max(-1.0, Math.min(1.0, (rx * cone.dirX() + ry * cone.dirY() + rz * cone.dirZ()) / (dist * dirLen)));
        double angle = Math.acos(dot);
        double angularPad = Math.asin(Math.min(1.0, radius / Math.max(dist, 1e-5)));
        double angularSpan = Math.min(Math.PI, cone.halfAngleRad() + angularPad);
        double edgeNorm = angularSpan > 1e-5 ? Math.min(1.0, angle / angularSpan) : 0.0;
        double angularWeight = 1.0 - 0.75 * (edgeNorm * edgeNorm);

        double distFactor = dist <= 1200.0 ? 1.0 : (1.0 / (1.0 + (dist - 1200.0) / 4096.0));
        double safeBase = Float.isFinite(baseFocal) && baseFocal > 0.0f ? baseFocal : REFERENCE_FOCAL_PIXELS;
        double targetFocal = Math.min(MAX_FOCUS_LOCAL_FOCAL_PIXELS, Math.max(safeBase, cone.zoomFocalPx()));
        return (float) Math.min(
                MAX_FOCUS_LOCAL_FOCAL_PIXELS,
                safeBase + (targetFocal - safeBase) * angularWeight * distFactor
        );
    }

    public static int computeRootSpan(float maxLodDistBlocks) {
        if (!Float.isFinite(maxLodDistBlocks) || maxLodDistBlocks <= 0.0f) {
            return 1;
        }
        int rootSize = 16 << MAX_LEVEL; // 2048
        long needed = (long) Math.ceil((maxLodDistBlocks + rootSize) / (double) rootSize);
        // Bound only to stay well within 24-bit packed section coordinates and avoid signed-int overflow.
        return (int) Math.max(1L, Math.min(4096L, needed));
    }

    public synchronized void setWorldYBounds(int minWorldY, int maxWorldY) {
        if (minWorldY > maxWorldY) {
            return;
        }
        if (this.worldMinY == minWorldY && this.worldMaxY == maxWorldY) {
            return;
        }
        this.worldMinY = minWorldY;
        this.worldMaxY = maxWorldY;
        for (int i = 0; i <= MAX_LEVEL; i++) {
            for (ColumnNode node : levels[i].values()) {
                if (!node.hasMeasuredYBounds) {
                    node.minSurfaceY = minWorldY;
                    node.maxSurfaceY = maxWorldY;
                }
            }
        }
    }

    public synchronized int getWorldMinY() {
        return worldMinY;
    }

    public synchronized int getWorldMaxY() {
        return worldMaxY;
    }

    public synchronized void setColumnYBounds(int level, int sx, int sz, int minY, int maxY) {
        if (level < 0 || level > MAX_LEVEL || minY > maxY) {
            return;
        }
        ColumnNode node = levels[level].get(LodWorldPyramid.packKey(level, sx, 0, sz));
        if (node == null) {
            return;
        }
        node.minSurfaceY = minY;
        node.maxSurfaceY = maxY;
        node.hasMeasuredYBounds = true;
        ColumnNode cur = node.parent;
        while (cur != null) {
            boolean changed = false;
            if (!cur.hasMeasuredYBounds) {
                cur.minSurfaceY = minY;
                cur.maxSurfaceY = maxY;
                cur.hasMeasuredYBounds = true;
                changed = true;
            } else {
                if (minY < cur.minSurfaceY) {
                    cur.minSurfaceY = minY;
                    changed = true;
                }
                if (maxY > cur.maxSurfaceY) {
                    cur.maxSurfaceY = maxY;
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
            cur = cur.parent;
        }
    }

    public synchronized ColumnNode getOrCreateNode(int level, int sx, int sz) {
        long colKey = LodWorldPyramid.packKey(level, sx, 0, sz);
        ColumnNode existing = levels[level].get(colKey);
        if (existing != null) {
            return existing;
        }
        ColumnNode node = new ColumnNode(level, sx, sz, worldMinY, worldMaxY);
        levels[level].put(colKey, node);
        if (level < MAX_LEVEL) {
            int psx = Math.floorDiv(sx, 2);
            int psz = Math.floorDiv(sz, 2);
            ColumnNode parent = getOrCreateNode(level + 1, psx, psz);
            node.parent = parent;
            if (parent.children == null) {
                parent.children = new ColumnNode[4];
            }
            int idx = (Math.floorMod(sz, 2) << 1) | Math.floorMod(sx, 2);
            parent.children[idx] = node;
        }
        return node;
    }

    @Nullable
    public synchronized ColumnNode getNode(int level, int sx, int sz) {
        if (level < 0 || level > MAX_LEVEL) {
            return null;
        }
        return levels[level].get(LodWorldPyramid.packKey(level, sx, 0, sz));
    }

    public synchronized void setColumnGpuReady(int level, int sx, int sz, boolean ready) {
        if (level < 0 || level > MAX_LEVEL) {
            return;
        }
        long colKey = LodWorldPyramid.packKey(level, sx, 0, sz);
        if (ready) {
            gpuReadyColumns.add(colKey);
            ColumnNode node = getOrCreateNode(level, sx, sz);
            node.gpuReady = true;
        } else {
            gpuReadyColumns.remove(colKey);
            ColumnNode node = levels[level].get(colKey);
            if (node != null) {
                node.gpuReady = false;
                node.cutDrawSelf = false;
                node.lastPushedCutDraw = false;
                node.suppressedQuadMask = 0;
                node.lastPushedSuppressedMask = 0;
            }
        }
    }

    /**
     * Thread-safe O(1) GPU-readiness query used by background eviction threads to guarantee
     * covering coarse parents are fully uploaded to VRAM before fine LOD0..3 columns are reclaimed.
     */
    public boolean isColumnGpuReady(long colKey) {
        return gpuReadyColumns.contains(colKey);
    }

    public synchronized boolean isColumnCutDraw(long colKey) {
        int level = LodWorldPyramid.unpackLevel(colKey);
        if (level < 0 || level > MAX_LEVEL) {
            return false;
        }
        ColumnNode node = levels[level].get(colKey);
        return node != null && node.gpuReady && node.cutDrawSelf;
    }

    public long[] getLatestDemandKeys() {
        return latestDemandKeys;
    }

    public void setMemoryBudget(@Nullable LodMemoryBudget.Snapshot memoryBudget) {
        this.memoryBudget = memoryBudget;
    }

    @Nullable
    public LodMemoryBudget.Snapshot getMemoryBudget() {
        return memoryBudget;
    }

    public void setDetailRequestQueue(@Nullable DetailRequestQueue detailRequestQueue) {
        this.detailRequestQueue = detailRequestQueue;
    }

    @Nullable
    public DetailRequestQueue getDetailRequestQueue() {
        return detailRequestQueue;
    }

    public int getLastActiveLeafCount() {
        return lastActiveLeafCount;
    }

    public int getLastBudgetDeferredSplits() {
        return lastBudgetDeferredSplits;
    }

    public void setFocusTelemetry(
            double altitudeAboveGround,
            boolean spyglassZoomActive,
            int pinnedFocusChunkX,
            int pinnedFocusChunkZ,
            int pinnedFocusRadiusChunks
    ) {
        this.lastAltitudeAboveGround = altitudeAboveGround;
        this.spyglassZoomActive = spyglassZoomActive;
        this.pinnedFocusChunkX = pinnedFocusChunkX;
        this.pinnedFocusChunkZ = pinnedFocusChunkZ;
        this.pinnedFocusRadiusChunks = pinnedFocusRadiusChunks;
    }

    public double getLastAltitudeAboveGround() {
        return lastAltitudeAboveGround;
    }

    public boolean isSpyglassZoomActive() {
        return spyglassZoomActive;
    }

    public int getPinnedFocusChunkX() {
        return pinnedFocusChunkX;
    }

    public int getPinnedFocusChunkZ() {
        return pinnedFocusChunkZ;
    }

    public int getPinnedFocusRadiusChunks() {
        return pinnedFocusRadiusChunks;
    }

    public synchronized void evaluateCut(
            double camX,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        evaluateCut(camX, 64.0, camZ, maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                DEFAULT_SPLIT_SSE, DEFAULT_MERGE_SSE, frustumPlanes, syncConsumer);
    }

    public synchronized void evaluateCut(
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        evaluateCut(camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                splitSseThreshold, mergeSseThreshold, frustumPlanes, null, syncConsumer);
    }

    public synchronized void evaluateCut(
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable FocusTarget focusTarget,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        evaluateCut(camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                splitSseThreshold, mergeSseThreshold, frustumPlanes, focusTarget,
                Float.POSITIVE_INFINITY, syncConsumer);
    }

    public synchronized void evaluateCut(
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable FocusTarget focusTarget,
            float maxLod0SplitDistBlocks,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        evaluateCut(
                camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                splitSseThreshold, mergeSseThreshold, frustumPlanes, focusTarget,
                maxLod0SplitDistBlocks, null, syncConsumer
        );
    }

    public synchronized void evaluateCut(
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable FocusTarget focusTarget,
            float maxLod0SplitDistBlocks,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        evaluateCut(
                camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks, effectiveFocal,
                splitSseThreshold, mergeSseThreshold, frustumPlanes, focusTarget,
                maxLod0SplitDistBlocks, vanillaCoverage, worldMinY, worldMaxY, syncConsumer
        );
    }

    public synchronized void evaluateCut(
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable FocusTarget focusTarget,
            float maxLod0SplitDistBlocks,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            int minWorldY,
            int maxWorldY,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        setWorldYBounds(minWorldY, maxWorldY);
        demandScratch.clear();
        demandPoolCursor = 0;
        activeLeafCount = 0;
        pendingSiblingLeaves = 0;
        budgetDeferredSplits = 0;

        int rootSize = 16 << MAX_LEVEL; // 2048
        int camRootX = Math.floorDiv((int) Math.floor(camX), rootSize);
        int camRootZ = Math.floorDiv((int) Math.floor(camZ), rootSize);
        int rootSpan = computeRootSpan(maxLodDistBlocks);

        for (int rz = camRootZ - rootSpan; rz <= camRootZ + rootSpan; rz++) {
            for (int rx = camRootX - rootSpan; rx <= camRootX + rootSpan; rx++) {
                float dist = computeNodeDistXZ(camX, camZ, MAX_LEVEL, rx, rz);
                if (dist <= maxLodDistBlocks + 64.0f) {
                    getOrCreateNode(MAX_LEVEL, rx, rz);
                }
            }
        }

        // Evaluate all active root trees top-down (LOD7 -> LOD0)
        for (ColumnNode root : levels[MAX_LEVEL].values()) {
            evaluateSubtree(
                    root, camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks,
                    effectiveFocal, splitSseThreshold, mergeSseThreshold, frustumPlanes,
                    focusTarget, maxLod0SplitDistBlocks, vanillaCoverage, syncConsumer
            );
        }

        if (!demandScratch.isEmpty()) {
            demandScratch.sort(DEMAND_COMPARATOR);
            int cap = (focusTarget != null && focusTarget.active()) ? 160 : 192;
            int limit = Math.min(cap, demandScratch.size());
            long[] out = new long[limit];
            for (int i = 0; i < limit; i++) {
                out[i] = demandScratch.get(i).taskKey;
            }
            this.latestDemandKeys = out;
        } else {
            this.latestDemandKeys = new long[0];
        }
        this.lastActiveLeafCount = activeLeafCount;
        this.lastBudgetDeferredSplits = budgetDeferredSplits;
    }

    private void addDemand(
            long taskKey,
            int level,
            boolean isFocusHotspot,
            boolean inFrustum,
            float camDistBlocks,
            float distSq
    ) {
        DemandItem item;
        if (demandPoolCursor < demandPool.size()) {
            item = demandPool.get(demandPoolCursor++);
        } else {
            item = new DemandItem();
            demandPool.add(item);
            demandPoolCursor++;
        }
        item.set(taskKey, level, isFocusHotspot, inFrustum, camDistBlocks, distSq);
        demandScratch.add(item);
    }

    private void evaluateSubtree(
            ColumnNode node,
            double camX,
            double camY,
            double camZ,
            float maxLodDistBlocks,
            float vanillaCutoffBlocks,
            float effectiveFocal,
            float splitSseThreshold,
            float mergeSseThreshold,
            @Nullable Vector4f[] frustumPlanes,
            @Nullable FocusTarget focusTarget,
            float maxLod0SplitDistBlocks,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        VanillaChunkCoverage.State vanillaCov = (vanillaCoverage != null)
                ? vanillaCoverage.classify(node.level, node.sx, node.sz)
                : VanillaChunkCoverage.State.NONE;
        if (vanillaCov == VanillaChunkCoverage.State.FULL) {
            suppressSubtree(node, syncConsumer);
            return;
        }

        double size = 16.0 * (1 << node.level);
        double minX = node.sx * size;
        double minZ = node.sz * size;
        double maxX = minX + size;
        double maxZ = minZ + size;
        double centerX = (minX + maxX) * 0.5;
        double centerZ = (minZ + maxZ) * 0.5;
        double relCenterX = centerX - camX;
        double relCenterZ = centerZ - camZ;
        float chebCenter = (float) Math.max(Math.abs(relCenterX), Math.abs(relCenterZ));
        float distToAabbXZ = computeNodeDistXZ(camX, camZ, node.level, node.sx, node.sz);

        if (distToAabbXZ > maxLodDistBlocks + 64.0f || chebCenter > maxLodDistBlocks + size * 0.5f) {
            suppressSubtree(node, syncConsumer);
            return;
        }

        int nodeMinY = node.hasMeasuredYBounds ? node.minSurfaceY : worldMinY;
        int nodeMaxY = node.hasMeasuredYBounds ? node.maxSurfaceY : worldMaxY;
        int boundMinY = Math.min(worldMinY, nodeMinY - 8);
        int boundMaxY = Math.max(worldMaxY, nodeMaxY + 16);
        boolean inFrustum = frustumPlanes == null || isColumnApproxInFrustum(
                (float) (minX - camX), (float) (boundMinY - camY), (float) (minZ - camZ),
                (float) (maxX - camX), (float) (boundMaxY - camY), (float) (maxZ - camZ),
                frustumPlanes
        );

        boolean isFocusHotspot = false;
        float sortDistSq = (float) (relCenterX * relCenterX + relCenterZ * relCenterZ);
        boolean inCenterCone = false;
        boolean inViewCone = false;
        if (focusTarget != null && focusTarget.active()) {
            double fx = focusTarget.x() - centerX;
            double fz = focusTarget.z() - centerZ;
            double fDistSq = fx * fx + fz * fz;
            double fBound = focusTarget.focusRadiusBlocks() + size * 0.6;
            if (fDistSq <= fBound * fBound) {
                isFocusHotspot = true;
            }
            if (inFrustum) {
                sortDistSq = (float) fDistSq;
            }
            double relY = ((nodeMinY + nodeMaxY) * 0.5) - camY;
            double lenSq = relCenterX * relCenterX + relY * relY + relCenterZ * relCenterZ;
            double dot = relCenterX * focusTarget.lookX() + relY * focusTarget.lookY() + relCenterZ * focusTarget.lookZ();
            inCenterCone = dot > 0.0 && (dot * dot) >= lenSq * 0.9840; // ~7.25 deg center cone
        }

        float distToAabb3D = computeNodeDist3D(
                camX, camY, camZ, node.level, node.sx, node.sz, nodeMinY, nodeMaxY);
        float focusMult = computeFocusSseMultiplier(
                camX, camY, camZ, minX, minZ, maxX, maxZ, nodeMinY, nodeMaxY, focusTarget);
        boolean inMonitorFrustum = (frustumPlanes != null && inFrustum && focusTarget != null && focusTarget.active() && distToAabb3D <= 1500.0f);
        if (inMonitorFrustum) {
            float rawZoomBoost = Math.max(1.0f, focusTarget.zoomFactor() * 0.85f);
            float frustumZoomBoost = (isFocusHotspot || inCenterCone)
                    ? Math.min(8.5f, rawZoomBoost)
                    : Math.min(5.2f, rawZoomBoost);
            focusMult = Math.max(focusMult, frustumZoomBoost);
        }
        float colFocal = (frustumPlanes != null && !inFrustum)
                ? Math.min(effectiveFocal, REFERENCE_FOCAL_PIXELS)
                : effectiveFocal;
        float sse = computeNodeSse(node.level, distToAabb3D, colFocal) * focusMult;
        if (focusTarget != null && focusTarget.active() && (frustumPlanes == null || inFrustum)) {
            GazeFocusTracker.ViewCone activeCone = deriveViewCone(camX, camY, camZ, effectiveFocal, focusTarget);
            if (isNodeInViewCone(minX, nodeMinY, minZ, maxX, nodeMaxY, maxZ, activeCone)) {
                inViewCone = true;
                float coneFocal = computeConeFocalBoost(
                        minX, nodeMinY, minZ, maxX, nodeMaxY, maxZ, colFocal, activeCone);
                sse = Math.max(sse, computeNodeSse(node.level, distToAabb3D, coneFocal));
            }
        }
        boolean wantsSplit = node.level > 0 && (node.wasSplit ? (sse >= mergeSseThreshold) : (sse > splitSseThreshold));
        if (vanillaCov == VanillaChunkCoverage.State.PARTIAL && node.level > 0) {
            // Always refine coarse nodes straddling the vanilla border so loaded chunks are suppressed cleanly
            wantsSplit = true;
        } else {
            if (wantsSplit && node.level == 1 && maxLod0SplitDistBlocks < Float.POSITIVE_INFINITY) {
                if (chebCenter > maxLod0SplitDistBlocks) {
                    wantsSplit = false;
                }
            }
            float naturalLod0Dist = computeNaturalLod0DistBlocks(splitSseThreshold);
            if (wantsSplit && node.level == 1 && distToAabb3D > naturalLod0Dist) {
                // Distant LOD0 is reserved for center crosshair cone <=1400m & inner frustum <=900m; outer stays fast LOD1
                boolean allowFocusZone = isFocusHotspot
                        || (inCenterCone && distToAabb3D <= 1400.0f)
                        || (inMonitorFrustum && distToAabb3D <= 900.0f);
                if (!allowFocusZone || focusTarget == null || !focusTarget.allowLod0()) {
                    wantsSplit = false;
                }
            }
        }

        if (!node.gpuReady) {
            node.cutDrawSelf = false;
            node.wasSplit = wantsSplit;
            if ((inFrustum || isFocusHotspot) && distToAabbXZ <= maxLodDistBlocks && !wantsSplit) {
                addDemand(node.colKey, node.level, isFocusHotspot, inFrustum, distToAabbXZ, sortDistSq);
            } else if ((inFrustum || isFocusHotspot) && distToAabbXZ <= maxLodDistBlocks && node.level <= MAX_LEVEL) {
                addDemand(node.colKey, node.level, isFocusHotspot, inFrustum, distToAabbXZ, sortDistSq);
            }
            if (node.children != null) {
                node.subtreeActive = true;
                for (ColumnNode child : node.children) {
                    if (child != null) {
                        evaluateSubtree(
                                child, camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks,
                                effectiveFocal, splitSseThreshold, mergeSseThreshold, frustumPlanes,
                                focusTarget, maxLod0SplitDistBlocks, vanillaCoverage, syncConsumer
                        );
                    }
                }
            }
            return;
        }

        if (node.level > 0 && wantsSplit) {
            boolean allChildrenReady = true;
            int childLevel = node.level - 1;
            int cx0 = node.sx * 2;
            int cz0 = node.sz * 2;
            int gpuLeafChildCount = 0;
            int readyNonVanillaCount = 0;
            int childReadyMask = 0;
            int childGpuLeafMask = 0;
            int vanillaChildMask = 0;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    int childIdx = (dz << 1) | dx;
                    int childBit = 1 << childIdx;
                    int csx = cx0 + dx;
                    int csz = cz0 + dz;
                    ColumnNode child = node.children != null ? node.children[childIdx] : null;
                    boolean coveredByVanilla = vanillaCoverage != null
                            && vanillaCoverage.classify(childLevel, csx, csz) == VanillaChunkCoverage.State.FULL;
                    boolean ready = coveredByVanilla || (child != null && child.gpuReady);
                    boolean suppressedByCutoff = false;
                    if (!ready && childLevel == 0 && vanillaCutoffBlocks > 32.0f) {
                        // A LOD0 chunk well inside vanilla loaded radius does not need to block splitting sibling LOD0
                        float childCenterDist = computeNodeCenterDistXZ(camX, camZ, 0, csx, csz);
                        if (childCenterDist + 16.0f < vanillaCutoffBlocks) {
                            ready = true;
                            suppressedByCutoff = true;
                        }
                    }
                    if (coveredByVanilla || suppressedByCutoff) {
                        vanillaChildMask |= childBit;
                    }
                    if (ready) {
                        childReadyMask |= childBit;
                    }
                    boolean countsAsGpuLeaf = !coveredByVanilla && !suppressedByCutoff;
                    if (countsAsGpuLeaf) {
                        childGpuLeafMask |= childBit;
                        gpuLeafChildCount++;
                        if (ready) {
                            readyNonVanillaCount++;
                        }
                    }
                    if (!ready) {
                        allChildrenReady = false;
                    }
                }
            }

            int coveredQuadMask = childReadyMask;
            if (!allChildrenReady && (node.level >= 3 || vanillaCov == VanillaChunkCoverage.State.PARTIAL) && node.children != null) {
                for (int i = 0; i < 4; i++) {
                    if ((coveredQuadMask & (1 << i)) != 0) {
                        continue;
                    }
                    ColumnNode child = node.children[i];
                    if (child != null && isSubtreeCovered(
                            child, vanillaCoverage, camX, camZ, vanillaCutoffBlocks, 2)) {
                        coveredQuadMask |= (1 << i);
                    }
                }
            }

            LodMemoryBudget.Snapshot budget = this.memoryBudget;
            boolean deferForBudget = budget != null
                    && !budget.isUnbounded()
                    && vanillaCov != VanillaChunkCoverage.State.PARTIAL
                    && gpuLeafChildCount > 0
                    && (activeLeafCount + pendingSiblingLeaves + gpuLeafChildCount) > budget.maxActiveLeaves();

            if (deferForBudget) {
                budgetDeferredSplits++;
            } else if (!allChildrenReady && coveredQuadMask != 0xF) {
                DetailRequestQueue detailQueue = this.detailRequestQueue;
                boolean forwardDetailRequest = detailQueue != null
                        && (inFrustum || isFocusHotspot || inCenterCone || inViewCone);
                for (int dz = 0; dz < 2; dz++) {
                    for (int dx = 0; dx < 2; dx++) {
                        int childIdx = (dz << 1) | dx;
                        if ((childReadyMask & (1 << childIdx)) != 0) {
                            continue;
                        }
                        int csx = cx0 + dx;
                        int csz = cz0 + dz;
                        long childTaskKey = LodWorldPyramid.packKey(childLevel, csx, 0, csz);
                        if (forwardDetailRequest) {
                            detailQueue.request(childTaskKey);
                        }
                        if (inFrustum || isFocusHotspot || distToAabbXZ <= 256.0f) {
                            double childSize = 16.0 * (1 << childLevel);
                            double ccx = (csx + 0.5) * childSize;
                            double ccz = (csz + 0.5) * childSize;
                            boolean childHotspot = false;
                            float childSortDistSq;
                            if (focusTarget != null && focusTarget.active()) {
                                double cfx = ccx - focusTarget.x();
                                double cfz = ccz - focusTarget.z();
                                double cfSq = cfx * cfx + cfz * cfz;
                                double cfBound = focusTarget.focusRadiusBlocks() + childSize * 0.6;
                                childHotspot = (cfSq <= cfBound * cfBound);
                                childSortDistSq = (childHotspot || inFrustum) ? (float) cfSq
                                        : (float) ((ccx - camX) * (ccx - camX) + (ccz - camZ) * (ccz - camZ));
                            } else {
                                childSortDistSq = (float) ((ccx - camX) * (ccx - camX) + (ccz - camZ) * (ccz - camZ));
                            }
                            float childCamDist = computeNodeDistXZ(camX, camZ, childLevel, csx, csz);
                            float bandDist = (distToAabbXZ <= DEMAND_RADIAL_BAND_BLOCKS) ? distToAabbXZ : childCamDist;
                            addDemand(childTaskKey, childLevel, childHotspot, inFrustum, bandDist, childSortDistSq);
                        }
                    }
                }
                if (node.level >= 4 && distToAabbXZ <= DEMAND_RADIAL_BAND_BLOCKS && node.children != null) {
                    for (ColumnNode child : node.children) {
                        if (child != null && child.gpuReady) {
                            prefetchNearChildrenDemand(
                                    child, camX, camZ, vanillaCoverage, detailQueue, inFrustum
                            );
                        }
                    }
                }
                if ((node.level >= 3 || vanillaCov == VanillaChunkCoverage.State.PARTIAL) && coveredQuadMask != 0) {
                    // Partial Quadrant Split for coarse LOD3..LOD7 (and LOD1..LOD2 straddling the vanilla border):
                    // mask out covered quadrants on GPU so vanilla chunks never overlap and near fine LODs render immediately.
                    node.wasSplit = false;
                    node.cutDrawSelf = true;
                    node.subtreeActive = true;
                    node.suppressedQuadMask = coveredQuadMask;
                    activeLeafCount++;
                    pushCutDraw(node, true, coveredQuadMask, syncConsumer);
                    for (int i = 0; i < 4; i++) {
                        ColumnNode child = node.children != null ? node.children[i] : null;
                        if (child == null) {
                            continue;
                        }
                        if ((coveredQuadMask & (1 << i)) != 0 && (vanillaChildMask & (1 << i)) == 0) {
                            evaluateSubtree(
                                    child, camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks,
                                    effectiveFocal, splitSseThreshold, mergeSseThreshold, frustumPlanes,
                                    focusTarget, maxLod0SplitDistBlocks, vanillaCoverage, syncConsumer
                            );
                        } else {
                            suppressSubtree(child, syncConsumer);
                        }
                    }
                    return;
                }
            } else {
                node.wasSplit = true;
                node.cutDrawSelf = false;
                node.subtreeActive = true;
                node.suppressedQuadMask = 0;
                pushCutDraw(node, false, 0, syncConsumer);
                pendingSiblingLeaves += readyNonVanillaCount;
                for (int i = 0; i < 4; i++) {
                    ColumnNode child = node.children != null ? node.children[i] : null;
                    if (child != null) {
                        if ((childGpuLeafMask & (1 << i)) != 0 && child.gpuReady) {
                            pendingSiblingLeaves--;
                        }
                        evaluateSubtree(
                                child, camX, camY, camZ, maxLodDistBlocks, vanillaCutoffBlocks,
                                effectiveFocal, splitSseThreshold, mergeSseThreshold, frustumPlanes,
                                focusTarget, maxLod0SplitDistBlocks, vanillaCoverage, syncConsumer
                        );
                    }
                }
                return;
            }
        }

        // Strict Atomic Tree Cut: render this parent node and suppress every descendant
        node.wasSplit = false;
        node.cutDrawSelf = true;
        node.subtreeActive = true;
        node.suppressedQuadMask = 0;
        activeLeafCount++;
        pushCutDraw(node, true, 0, syncConsumer);
        if (node.children != null) {
            for (ColumnNode child : node.children) {
                if (child != null) {
                    suppressSubtree(child, syncConsumer);
                }
            }
        }
    }

    private static void pushCutDraw(
            ColumnNode node,
            boolean draw,
            int suppressedQuadMask,
            @Nullable CutDrawConsumer syncConsumer
    ) {
        int masked = draw ? (suppressedQuadMask & 0xF) : 0;
        if (syncConsumer != null && (node.lastPushedCutDraw != draw || (draw && node.lastPushedSuppressedMask != masked))) {
            node.lastPushedCutDraw = draw;
            node.lastPushedSuppressedMask = masked;
            syncConsumer.accept(node.colKey, draw, masked);
        }
    }

    private static boolean isSubtreeCovered(
            ColumnNode node,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            double camX,
            double camZ,
            float vanillaCutoffBlocks,
            int maxDepth
    ) {
        if (node.gpuReady) {
            return true;
        }
        if (maxDepth <= 0 || node.level <= 0 || node.children == null) {
            return false;
        }
        int childLevel = node.level - 1;
        int cx0 = node.sx * 2;
        int cz0 = node.sz * 2;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                int csx = cx0 + dx;
                int csz = cz0 + dz;
                boolean coveredByVanilla = vanillaCoverage != null
                        && vanillaCoverage.classify(childLevel, csx, csz) == VanillaChunkCoverage.State.FULL;
                if (coveredByVanilla) {
                    continue;
                }
                if (childLevel == 0 && vanillaCutoffBlocks > 32.0f
                        && computeNodeCenterDistXZ(camX, camZ, 0, csx, csz) + 16.0f < vanillaCutoffBlocks) {
                    continue;
                }
                ColumnNode child = node.children[(dz << 1) | dx];
                if (child == null || !isSubtreeCovered(
                        child, vanillaCoverage, camX, camZ, vanillaCutoffBlocks, maxDepth - 1)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * When a huge coarse root (LOD4..7) near the camera is blocked from splitting by a far corner child,
     * pre-queues missing LOD2..5 columns inside the near safety ring so surface detail waterfalls without delay,
     * even when a newly ready child node has not allocated its own children array yet.
     */
    private void prefetchNearChildrenDemand(
            ColumnNode readyParent,
            double camX,
            double camZ,
            @Nullable VanillaChunkCoverage vanillaCoverage,
            @Nullable DetailRequestQueue detailQueue,
            boolean inFrustum
    ) {
        if (readyParent.level <= 2) {
            return;
        }
        float parentDist = computeNodeDistXZ(camX, camZ, readyParent.level, readyParent.sx, readyParent.sz);
        if (parentDist > DEMAND_RADIAL_BAND_BLOCKS) {
            return;
        }
        int childLevel = readyParent.level - 1;
        int cx0 = readyParent.sx * 2;
        int cz0 = readyParent.sz * 2;
        double childSize = 16.0 * (1 << childLevel);
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                int csx = cx0 + dx;
                int csz = cz0 + dz;
                if (vanillaCoverage != null
                        && vanillaCoverage.classify(childLevel, csx, csz) == VanillaChunkCoverage.State.FULL) {
                    continue;
                }
                ColumnNode child = (readyParent.children != null)
                        ? readyParent.children[(dz << 1) | dx]
                        : null;
                if (child == null || !child.gpuReady) {
                    long key = LodWorldPyramid.packKey(childLevel, csx, 0, csz);
                    if (detailQueue != null) {
                        detailQueue.request(key);
                    }
                    double ccx = (csx + 0.5) * childSize;
                    double ccz = (csz + 0.5) * childSize;
                    float distSq = (float) ((ccx - camX) * (ccx - camX) + (ccz - camZ) * (ccz - camZ));
                    addDemand(key, childLevel, false, inFrustum, parentDist, distSq);
                } else if (childLevel > 2) {
                    prefetchNearChildrenDemand(child, camX, camZ, vanillaCoverage, detailQueue, inFrustum);
                }
            }
        }
    }

    private static void suppressSubtree(ColumnNode node, @Nullable CutDrawConsumer syncConsumer) {
        if (!node.subtreeActive && !node.cutDrawSelf && !node.wasSplit
                && !node.lastPushedCutDraw && node.suppressedQuadMask == 0) {
            return;
        }
        node.subtreeActive = false;
        node.cutDrawSelf = false;
        node.wasSplit = false;
        node.suppressedQuadMask = 0;
        if (syncConsumer != null && node.lastPushedCutDraw) {
            node.lastPushedCutDraw = false;
            node.lastPushedSuppressedMask = 0;
            syncConsumer.accept(node.colKey, false, 0);
        }
        if (node.children != null) {
            for (ColumnNode child : node.children) {
                if (child != null) {
                    suppressSubtree(child, syncConsumer);
                }
            }
        }
    }

    private static boolean isColumnApproxInFrustum(
            float minX, float minY, float minZ,
            float maxX, float maxY, float maxZ,
            Vector4f[] planes
    ) {
        for (int i = 0; i < 6; i++) {
            Vector4f p = planes[i];
            float px = (p.x >= 0.0f) ? maxX : minX;
            float py = (p.y >= 0.0f) ? maxY : minY;
            float pz = (p.z >= 0.0f) ? maxZ : minZ;
            if (p.x * px + p.y * py + p.z * pz + p.w < 0.0f) {
                return false;
            }
        }
        return true;
    }

    /**
     * Collects all column keys currently selected to draw by the cut (used for unit verification).
     */
    public synchronized LongArrayList collectActiveCutColumns() {
        LongArrayList active = new LongArrayList();
        for (int l = 0; l <= MAX_LEVEL; l++) {
            for (ColumnNode node : levels[l].values()) {
                if (node.gpuReady && node.cutDrawSelf) {
                    active.add(node.colKey);
                }
            }
        }
        return active;
    }

    public synchronized void clear() {
        for (int i = 0; i <= MAX_LEVEL; i++) {
            levels[i].clear();
        }
        gpuReadyColumns.clear();
        demandScratch.clear();
        demandPoolCursor = 0;
        latestDemandKeys = new long[0];
        lastActiveLeafCount = 0;
        lastBudgetDeferredSplits = 0;
        activeLeafCount = 0;
        pendingSiblingLeaves = 0;
        budgetDeferredSplits = 0;
        worldMinY = -64;
        worldMaxY = 320;
    }

    /**
     * Prunes distant LOD7 root subtrees that lie far beyond {@code maxLodDistBlocks},
     * bounding quadtree memory during long-distance travel.
     */
    public synchronized int pruneBeyondDistance(double camX, double camZ, float maxLodDistBlocks) {
        if (levels[MAX_LEVEL].isEmpty()) {
            return 0;
        }
        float rootSize = 16.0f * (1 << MAX_LEVEL);
        float pruneThreshold = maxLodDistBlocks + rootSize * 1.5f;
        List<ColumnNode> toRemove = null;
        for (ColumnNode root : levels[MAX_LEVEL].values()) {
            if (computeNodeDistXZ(camX, camZ, MAX_LEVEL, root.sx, root.sz) > pruneThreshold) {
                if (toRemove == null) {
                    toRemove = new ArrayList<>();
                }
                toRemove.add(root);
            }
        }
        if (toRemove == null) {
            return 0;
        }
        int removedCount = 0;
        for (ColumnNode root : toRemove) {
            removedCount += removeSubtreeNodes(root);
        }
        return removedCount;
    }

    private int removeSubtreeNodes(ColumnNode node) {
        int removed = 0;
        if (node.children != null) {
            for (ColumnNode child : node.children) {
                if (child != null) {
                    removed += removeSubtreeNodes(child);
                }
            }
            node.children = null;
        }
        node.parent = null;
        levels[node.level].remove(node.colKey);
        gpuReadyColumns.remove(node.colKey);
        return removed + 1;
    }
}
