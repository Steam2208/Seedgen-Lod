package dev.seedgenlod.lod;

import java.util.Arrays;

/**
 * Propagates fine and coarse LOD sections upward through levels 1..7 and clears stale parent
 * sky quadrants when an authoritative chunk has empty upper sections.
 */
final class LodPyramidPropagator {
    private final LodWorldPyramid pyramid;

    LodPyramidPropagator(LodWorldPyramid pyramid) {
        this.pyramid = pyramid;
    }

    @javax.annotation.Nullable
    private int[] extractAboveColors(
            int currentLevel, int sx, int sy, int sz, int[] outScratch, long[] scratchUvs
    ) {
        LodSection aboveChild = pyramid.getInternalSection(
                LodWorldPyramid.packKey(currentLevel, sx, sy + 1, sz));
        if (aboveChild == null || aboveChild.isEmpty()) {
            return null;
        }
        synchronized (aboveChild) {
            aboveChild.extractToScratch(outScratch, scratchUvs, null, null);
        }
        return outScratch;
    }

    void propagateUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        int currentLevel = childLevel;
        int sx = childSx;
        int sy = childSy;
        int sz = childSz;
        LodSection current = childSection;
        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] childColors = ws.childColors;
        long[] childUvs = ws.childUvs;
        int[] childSubBoxes = ws.childSubBoxes;
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;
        byte[] childLights = ws.childBlockLights;
        byte[] pLights = ws.parentBlockLights;
        byte[] childSkyLights = ws.childSkyLights;
        byte[] pSkyLights = ws.parentSkyLights;

        int seaLevel = pyramid.getSeaLevel();
        int retries = 0;
        while (currentLevel < LodWorldPyramid.MAX_LOD_LEVEL) {
            if (current.isClosed()) {
                break;
            }
            int parentLevel = currentLevel + 1;
            int childScaleY = LodWorldPyramid.scaleY(currentLevel);
            int parentScaleY = LodWorldPyramid.scaleY(parentLevel);
            int psx = Math.floorDiv(sx, 2);
            int psz = Math.floorDiv(sz, 2);
            boolean compressY = parentScaleY > childScaleY;
            int psy = compressY ? Math.floorDiv(sy, 2) : sy;

            int octX = Math.floorMod(sx, 2) * 8;
            int octY = compressY ? Math.floorMod(sy, 2) * 8 : 0;
            int octZ = Math.floorMod(sz, 2) * 8;
            int yCount = compressY ? 8 : 16;
            int dyStep = compressY ? 2 : 1;

            boolean childHasSub;
            boolean childHasLights;
            boolean childHasSky;
            long childVersion;
            synchronized (current) {
                if (current.isClosed()) {
                    break;
                }
                childVersion = current.getContentVersion();
                Arrays.fill(childUvs, 0L);
                childHasSub = current.hasSubBoxes();
                if (childHasSub) Arrays.fill(childSubBoxes, 0);
                current.extractToScratch(childColors, childUvs, childHasSub ? childSubBoxes : null, null);
                childHasLights = current.hasBlockLights();
                if (childHasLights) {
                    current.extractBlockLightsToScratch(childLights);
                }
                childHasSky = current.hasSkyLights();
                if (childHasSky) {
                    current.extractSkyLightsToScratch(childSkyLights);
                }
            }

            int[] aboveChildColors = extractAboveColors(currentLevel, sx, sy, sz, ws.aboveChildColors, pUvs);

            long parentKey = LodWorldPyramid.packKey(parentLevel, psx, psy, psz);
            LodSection parent = pyramid.getOrCreateInternalSection(parentKey, parentLevel, psx, psy, psz);

            boolean anyChanged = false;
            boolean lightsChanged = false;
            boolean skyChanged = false;
            boolean borderChanged = false;
            boolean refinedAdded = false;
            boolean staleChild = false;
            boolean wasNonEmpty = false;
            synchronized (parent) {
                if (parent.isClosed() || current.isClosed()) {
                    break;
                }
                wasNonEmpty = !parent.isEmpty();
                if (current.getContentVersion() != childVersion) {
                    staleChild = true;
                } else {
                    boolean hasSub = parent.hasSubBoxes();
                    boolean parentAnySub = hasSub;
                    boolean hasBid = parent.hasBlockIds();
                    boolean parentHasLights = parent.hasBlockLights();
                    boolean processLights = childHasLights || parentHasLights;
                    boolean parentHasSky = parent.hasSkyLights();
                    boolean processSky = childHasSky || parentHasSky;
                    Arrays.fill(pUvs, 0L);
                    Arrays.fill(pSubs, 0);
                    if (hasBid) Arrays.fill(pBids, 0);
                    parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                    if (processLights) {
                        if (parentHasLights) {
                            parent.extractBlockLightsToScratch(pLights);
                        } else {
                            Arrays.fill(pLights, (byte) 0);
                        }
                        if (!childHasLights) {
                            Arrays.fill(childLights, (byte) 0);
                        }
                    }
                    if (processSky) {
                        if (parentHasSky) {
                            parent.extractSkyLightsToScratch(pSkyLights);
                        } else {
                            Arrays.fill(pSkyLights, (byte) 15);
                        }
                        if (!childHasSky) {
                            Arrays.fill(childSkyLights, (byte) 15);
                        }
                    }

                    for (int z = 0; z < 8; z++) {
                        int cz = z * 2;
                        for (int x = 0; x < 8; x++) {
                            int cx = x * 2;
                            boolean colRefined = (currentLevel == 0) || current.isChildBoxRefined(cx, cz);
                            if (!colRefined) {
                                // Never let an ungenerated quadrant of a coarse intermediate section overwrite parent LODs with air
                                continue;
                            }
                            int px = octX + x;
                            int pz = octZ + z;
                            if (!parent.isColumnRefined(px, pz)) {
                                parent.markColumnRefined(px, pz);
                                refinedAdded = true;
                            }
                            boolean xzBorder = (px == 0 || px == 15 || pz == 0 || pz == 15);
                            for (int y = 0; y < yCount; y++) {
                                int cy = y * dyStep;
                                int downsampled = LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                                        childColors, aboveChildColors, cx, cy, cz, dyStep);
                                long downsampledUv = (downsampled == 0 || downsampled == LodSection.SOLID_INTERIOR_SENTINEL)
                                        ? 0L
                                        : LodVoxelDownsampler.downsampleUvBoxArrayForTag(
                                                childColors, childUvs, cx, cy, cz, dyStep, (downsampled >>> 24) & 0xFF);
                                int downsampledSub = (((downsampled >>> 24) & 0xFF) == LodSection.TAG_WATER)
                                        ? LodVoxelDownsampler.downsampleWaterTopSubBox(
                                                childColors, childHasSub ? childSubBoxes : null,
                                                cx, cy, cz, dyStep, childScaleY, parentScaleY)
                                        : 0;
                                int py = octY + y;
                                int worldBotY = (psy * 16 + py) * parentScaleY;
                                if (downsampledSub == 0
                                        && ((downsampled >>> 24) & 0xFF) == LodSection.TAG_WATER
                                        && worldBotY < seaLevel && worldBotY + parentScaleY > seaLevel) {
                                    downsampledSub = LodSection.WATER_SUBBOX_MAGIC | (parentScaleY & 0xFF);
                                }
                                if (downsampledSub != 0) {
                                    parentAnySub = true;
                                }
                                int pIdx = LodSection.index(px, py, pz);
                                if (pColors[pIdx] != downsampled || pUvs[pIdx] != downsampledUv
                                        || pSubs[pIdx] != downsampledSub || (hasBid && pBids[pIdx] != 0)) {
                                    pColors[pIdx] = downsampled;
                                    pUvs[pIdx] = downsampledUv;
                                    pSubs[pIdx] = downsampledSub;
                                    if (hasBid) pBids[pIdx] = 0;
                                    anyChanged = true;
                                    if (xzBorder || py == 0 || py == 15) {
                                        borderChanged = true;
                                    }
                                }
                                if (processLights) {
                                    byte bl = LodVoxelDownsampler.downsampleBlockLightBoxArray(
                                            childLights, cx, cy, cz, dyStep);
                                    if (pLights[pIdx] != bl) {
                                        pLights[pIdx] = bl;
                                        lightsChanged = true;
                                        if (xzBorder || py == 0 || py == 15) {
                                            borderChanged = true;
                                        }
                                    }
                                }
                                if (processSky) {
                                    byte sl = LodVoxelDownsampler.downsampleSkyLightBoxArray(
                                            childColors, childSkyLights, downsampled, cx, cy, cz, dyStep);
                                    if (pSkyLights[pIdx] != sl) {
                                        pSkyLights[pIdx] = sl;
                                        skyChanged = true;
                                        if (xzBorder || py == 0 || py == 15) {
                                            borderChanged = true;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (anyChanged) {
                        parent.fillFromArray(pColors, pUvs, parentAnySub ? pSubs : null, hasBid ? pBids : null);
                    }
                    if (lightsChanged) {
                        parent.setBlockLightGrid(pLights);
                    }
                    if (skyChanged) {
                        parent.setSkyLightGrid(pSkyLights);
                    }
                }
            }

            if (staleChild) {
                if (++retries <= 4) {
                    continue;
                }
                break;
            }
            retries = 0;

            if (anyChanged || lightsChanged || skyChanged) {
                if (!parent.isEmpty() || wasNonEmpty) {
                    pyramid.markSectionMeshDirty(parentKey);
                }
                if (borderChanged) {
                    pyramid.markNeighborMeshesDirty(parentLevel, psx, psy, psz);
                }
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
            } else if (refinedAdded) {
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
            } else {
                break;
            }
            currentLevel = parentLevel;
            sx = psx;
            sy = psy;
            sz = psz;
            current = parent;
        }
    }

    /**
     * Clears any stale coarse roofs/canopies left behind in existing LOD1..LOD7 parent sections
     * at sky section heights {@code sy > minPopulatedSy} where the authoritative LOD0 chunk is pure air.
     * Never allocates new parent sections when none exist in RAM.
     */
    void clearStaleParentSkyQuadrants(int chunkSx, int chunkSz, int minPopulatedSy, long populatedMask) {
        clearStaleParentSkyQuadrants(chunkSx, chunkSz, minPopulatedSy);
    }

    void clearStaleParentSkyQuadrants(int chunkSx, int chunkSz, int minPopulatedSy) {
        if (minPopulatedSy == Integer.MAX_VALUE) {
            return;
        }
        for (int parentLevel = 1; parentLevel <= LodWorldPyramid.MAX_LOD_LEVEL; parentLevel++) {
            int xzSpan = 1 << parentLevel;
            int psx = Math.floorDiv(chunkSx, xzSpan);
            int psz = Math.floorDiv(chunkSz, xzSpan);
            Long bounds = pyramid.getColumnSyBounds(parentLevel, psx, psz);
            if (bounds == null) {
                continue;
            }
            int sY = LodWorldPyramid.scaleY(parentLevel);
            int pMinSy = LodWorldPyramid.unpackMinSy(bounds);
            int pMaxSy = LodWorldPyramid.unpackMaxSy(bounds);
            int startSy = Math.max(minPopulatedSy + 1, pMinSy * sY);
            int endSy = (pMaxSy + 1) * sY - 1;
            if (parentLevel <= 4) {
                for (int skySy = startSy; skySy <= endSy; skySy++) {
                    LodSection existing = pyramid.getInternalSection(LodWorldPyramid.packKey(0, chunkSx, skySy, chunkSz));
                    if (existing != null && !existing.isEmpty()) {
                        continue;
                    }
                    clearEmptyChildSliceInParentLevel(parentLevel, psx, psz, chunkSx, skySy, chunkSz);
                }
            } else {
                int chunksPerVoxel = 1 << (parentLevel - 4);
                int firstAlignedSy = Math.floorDiv(startSy, chunksPerVoxel) * chunksPerVoxel;
                for (int syBase = firstAlignedSy; syBase <= endSy; syBase += chunksPerVoxel) {
                    clearEmptyCoarseVoxelInParentLevel(parentLevel, psx, psz, chunkSx, syBase, chunkSz, chunksPerVoxel);
                }
            }
        }
    }

    private void clearEmptyCoarseVoxelInParentLevel(
            int parentLevel,
            int psx,
            int psz,
            int childSx,
            int syBase,
            int childSz,
            int chunksPerVoxel
    ) {
        int xzSpan = 1 << parentLevel;
        int sY = LodWorldPyramid.scaleY(parentLevel);
        int psy = Math.floorDiv(syBase, sY);
        long parentKey = LodWorldPyramid.packKey(parentLevel, psx, psy, psz);
        LodSection parent = pyramid.getInternalSection(parentKey);
        if (parent == null || parent.isEmpty()) {
            return;
        }
        int px = Math.floorMod(childSx, xzSpan) / chunksPerVoxel;
        int pz = Math.floorMod(childSz, xzSpan) / chunksPerVoxel;
        int py = Math.floorMod(syBase, sY) / chunksPerVoxel;

        // Check direct child level (parentLevel - 1) 2x2x2 sub-box first; if populated, preserve parent voxel
        int childLevel = parentLevel - 1;
        int cSx = (psx << 1) + (px >>> 3);
        int cSz = (psz << 1) + (pz >>> 3);
        int cSy = (psy << 1) + (py >>> 3);
        LodSection childSec = pyramid.getInternalSection(LodWorldPyramid.packKey(childLevel, cSx, cSy, cSz));
        if (childSec != null && !childSec.isEmpty()) {
            int cx0 = (px & 7) << 1;
            int cy0 = (py & 7) << 1;
            int cz0 = (pz & 7) << 1;
            synchronized (childSec) {
                for (int dy = 0; dy < 2; dy++) {
                    for (int dz = 0; dz < 2; dz++) {
                        for (int dx = 0; dx < 2; dx++) {
                            if (childSec.get(cx0 + dx, cy0 + dy, cz0 + dz) != 0) {
                                return;
                            }
                        }
                    }
                }
            }
        }

        // Also check all sibling LOD0 sections covered by this single coarse voxel
        int baseChunkX = Math.floorDiv(childSx, chunksPerVoxel) * chunksPerVoxel;
        int baseChunkZ = Math.floorDiv(childSz, chunksPerVoxel) * chunksPerVoxel;
        for (int dy = 0; dy < chunksPerVoxel; dy++) {
            int testSy = syBase + dy;
            for (int dz = 0; dz < chunksPerVoxel; dz++) {
                int testSz = baseChunkZ + dz;
                for (int dx = 0; dx < chunksPerVoxel; dx++) {
                    LodSection sib = pyramid.getInternalSection(LodWorldPyramid.packKey(0, baseChunkX + dx, testSy, testSz));
                    if (sib != null && !sib.isEmpty()) {
                        return;
                    }
                }
            }
        }

        boolean anyChanged = false;
        boolean skyChanged = false;
        LodPyramidScratch ws = LodPyramidScratch.get();
        byte[] pSkyLights = ws.parentSkyLights;
        synchronized (parent) {
            if (parent.isClosed()) {
                return;
            }
            if (parent.get(px, py, pz) != 0) {
                parent.set(px, py, pz, 0, 0L, 0, 0);
                anyChanged = true;
            }
            if (parent.hasSkyLights() && parent.getSkyLight(px, py, pz) != 15) {
                parent.extractSkyLightsToScratch(pSkyLights);
                pSkyLights[LodSection.index(px, py, pz)] = 15;
                parent.setSkyLightGrid(pSkyLights);
                skyChanged = true;
            }
        }
        if (anyChanged || skyChanged) {
            pyramid.markSectionMeshDirty(parentKey);
            pyramid.markNeighborMeshesDirty(parentLevel, psx, psy, psz);
            pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
        }
    }

    private void clearEmptyChildSliceInParentLevel(int parentLevel, int psx, int psz, int childSx, int childSy, int childSz) {
        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;

        int xzSpan = 1 << parentLevel;
        int boxW = 16 >> parentLevel; // 8, 4, 2, 1
        int sY = LodWorldPyramid.scaleY(parentLevel);
        int psy = Math.floorDiv(childSy, sY);
        long parentKey = LodWorldPyramid.packKey(parentLevel, psx, psy, psz);
        LodSection parent = pyramid.getInternalSection(parentKey);
        if (parent == null) {
            return;
        }
        int px0 = Math.floorMod(childSx, xzSpan) * boxW;
        int pz0 = Math.floorMod(childSz, xzSpan) * boxW;
        int vyCount = 16 / sY;
        int vy0 = Math.floorMod(childSy, sY) * vyCount;

        boolean anyChanged = false;
        boolean skyChanged = false;
        boolean refinedAdded = false;
        byte[] pSkyLights = ws.parentSkyLights;
        synchronized (parent) {
            if (parent.isClosed()) {
                return;
            }
            for (int z = 0; z < boxW; z++) {
                int pz = pz0 + z;
                for (int x = 0; x < boxW; x++) {
                    int px = px0 + x;
                    if (!parent.isColumnRefined(px, pz)) {
                        parent.markColumnRefined(px, pz);
                        refinedAdded = true;
                    }
                }
            }
            if (!parent.isEmpty() || parent.hasSkyLights()) {
                boolean hasSub = parent.hasSubBoxes();
                boolean hasBid = parent.hasBlockIds();
                boolean parentHasSky = parent.hasSkyLights();
                Arrays.fill(pUvs, 0L);
                if (hasSub) Arrays.fill(pSubs, 0);
                if (hasBid) Arrays.fill(pBids, 0);
                parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                if (parentHasSky) {
                    parent.extractSkyLightsToScratch(pSkyLights);
                }
                for (int z = 0; z < boxW; z++) {
                    int pz = pz0 + z;
                    for (int x = 0; x < boxW; x++) {
                        int px = px0 + x;
                        for (int y = 0; y < vyCount; y++) {
                            int pIdx = LodSection.index(px, vy0 + y, pz);
                            if (pColors[pIdx] != 0 || pUvs[pIdx] != 0L
                                    || (hasSub && pSubs[pIdx] != 0) || (hasBid && pBids[pIdx] != 0)) {
                                pColors[pIdx] = 0;
                                pUvs[pIdx] = 0L;
                                if (hasSub) pSubs[pIdx] = 0;
                                if (hasBid) pBids[pIdx] = 0;
                                anyChanged = true;
                            }
                            if (parentHasSky && pSkyLights[pIdx] != 15) {
                                pSkyLights[pIdx] = 15;
                                skyChanged = true;
                            }
                        }
                    }
                }
                if (anyChanged) {
                    parent.fillFromArray(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                }
                if (skyChanged) {
                    parent.setSkyLightGrid(pSkyLights);
                }
            }
        }
        if (anyChanged || skyChanged) {
            pyramid.markSectionMeshDirty(parentKey);
            pyramid.markNeighborMeshesDirty(parentLevel, psx, psy, psz);
            pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
        } else if (refinedAdded) {
            pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
        }
    }

    /**
     * Propagates coarse LOD1..LOD6 data upward into unrefined parent voxels up to LOD7 so distant
     * rings behind a fast-moving player always retain valid lower-detail geometry when fine rings evict.
     */
    void propagateCoarseUpward(int childLevel, int childSx, int childSy, int childSz, LodSection childSection) {
        int currentLevel = childLevel;
        int sx = childSx;
        int sy = childSy;
        int sz = childSz;
        LodSection current = childSection;
        int boxX0 = 0;
        int boxZ0 = 0;
        int boxW = 16;
        LodPyramidScratch ws = LodPyramidScratch.get();
        int[] childColors = ws.childColors;
        long[] childUvs = ws.childUvs;
        int[] childSubBoxes = ws.childSubBoxes;
        int[] sampledColors = ws.sampledColors;
        long[] sampledUvs = ws.sampledUvs;
        int[] sampledSubBoxes = ws.sampledSubBoxes;
        int[] pColors = ws.parentColors;
        long[] pUvs = ws.parentUvs;
        int[] pSubs = ws.parentSubBoxes;
        int[] pBids = ws.parentBlockIds;
        byte[] childLights = ws.childBlockLights;
        byte[] sampledLights = ws.secBlockLights;
        byte[] pLights = ws.parentBlockLights;
        byte[] childSkyLights = ws.childSkyLights;
        byte[] sampledSky = ws.secSkyLights;
        byte[] pSkyLights = ws.parentSkyLights;

        int seaLevel = pyramid.getSeaLevel();
        int retries = 0;
        while (currentLevel < LodWorldPyramid.MAX_LOD_LEVEL) {
            if (current.isClosed()) {
                break;
            }
            int parentLevel = currentLevel + 1;
            int childScaleY = LodWorldPyramid.scaleY(currentLevel);
            int parentScaleY = LodWorldPyramid.scaleY(parentLevel);
            int psx = Math.floorDiv(sx, 2);
            int psz = Math.floorDiv(sz, 2);
            boolean compressY = parentScaleY > childScaleY;
            int psy = compressY ? Math.floorDiv(sy, 2) : sy;

            int octX = Math.floorMod(sx, 2) * 8;
            int octY = compressY ? Math.floorMod(sy, 2) * 8 : 0;
            int octZ = Math.floorMod(sz, 2) * 8;
            int yCount = compressY ? 8 : 16;
            int dyStep = compressY ? 2 : 1;

            int cX0 = boxX0 >> 1;
            int cZ0 = boxZ0 >> 1;
            int cW = Math.max(1, boxW >> 1);
            boolean childHasSub;
            boolean childHasLights;
            boolean childHasSky;
            long childVersion;
            synchronized (current) {
                if (current.isClosed()) {
                    break;
                }
                childVersion = current.getContentVersion();
                Arrays.fill(childUvs, 0L);
                childHasSub = current.hasSubBoxes();
                if (childHasSub) Arrays.fill(childSubBoxes, 0);
                current.extractToScratch(childColors, childUvs, childHasSub ? childSubBoxes : null, null);
                childHasLights = current.hasBlockLights();
                if (childHasLights) {
                    current.extractBlockLightsToScratch(childLights);
                } else {
                    Arrays.fill(childLights, (byte) 0);
                }
                childHasSky = current.hasSkyLights();
                if (childHasSky) {
                    current.extractSkyLightsToScratch(childSkyLights);
                } else {
                    Arrays.fill(childSkyLights, (byte) 15);
                }
            }
            int[] aboveChildColors = extractAboveColors(currentLevel, sx, sy, sz, ws.aboveChildColors, pUvs);
            int ptr = 0;
            for (int dz = 0; dz < cW; dz++) {
                int cz = (cZ0 + dz) * 2;
                for (int dx = 0; dx < cW; dx++) {
                    int cx = (cX0 + dx) * 2;
                    for (int y = 0; y < yCount; y++) {
                        int cy = y * dyStep;
                        int downsampled = LodVoxelDownsampler.downsampleBoxArrayWithAbove(
                                childColors, aboveChildColors, cx, cy, cz, dyStep);
                        sampledUvs[ptr] = (downsampled == 0 || downsampled == LodSection.SOLID_INTERIOR_SENTINEL)
                                ? 0L
                                : LodVoxelDownsampler.downsampleUvBoxArrayForTag(
                                        childColors, childUvs, cx, cy, cz, dyStep, (downsampled >>> 24) & 0xFF);
                        sampledColors[ptr] = downsampled;
                        int subSampled = (((downsampled >>> 24) & 0xFF) == LodSection.TAG_WATER)
                                ? LodVoxelDownsampler.downsampleWaterTopSubBox(
                                        childColors, childHasSub ? childSubBoxes : null,
                                        cx, cy, cz, dyStep, childScaleY, parentScaleY)
                                : 0;
                        int pyCheck = octY + y;
                        int worldBotCheck = (psy * 16 + pyCheck) * parentScaleY;
                        if (subSampled == 0
                                && ((downsampled >>> 24) & 0xFF) == LodSection.TAG_WATER
                                && worldBotCheck < seaLevel && worldBotCheck + parentScaleY > seaLevel) {
                            subSampled = LodSection.WATER_SUBBOX_MAGIC | (parentScaleY & 0xFF);
                        }
                        sampledSubBoxes[ptr] = subSampled;
                        if (childHasLights) {
                            sampledLights[ptr] = LodVoxelDownsampler.downsampleBlockLightBoxArray(
                                    childLights, cx, cy, cz, dyStep);
                        }
                        if (childHasSky) {
                            sampledSky[ptr] = LodVoxelDownsampler.downsampleSkyLightBoxArray(
                                    childColors, childSkyLights, downsampled, cx, cy, cz, dyStep);
                        }
                        ptr++;
                    }
                }
            }

            long parentKey = LodWorldPyramid.packKey(parentLevel, psx, psy, psz);
            LodSection parent = pyramid.getOrCreateInternalSection(parentKey, parentLevel, psx, psy, psz);
            boolean anyChanged = false;
            boolean lightsChanged = false;
            boolean skyChanged = false;
            boolean borderChanged = false;
            boolean staleChild = false;
            boolean wasNonEmpty = false;
            synchronized (parent) {
                if (parent.isClosed() || current.isClosed()) {
                    break;
                }
                wasNonEmpty = !parent.isEmpty();
                if (current.getContentVersion() != childVersion) {
                    staleChild = true;
                } else {
                    boolean hasSub = parent.hasSubBoxes();
                    boolean parentAnySub = hasSub;
                    boolean hasBid = parent.hasBlockIds();
                    boolean parentHasLights = parent.hasBlockLights();
                    boolean processLights = childHasLights || parentHasLights;
                    boolean parentHasSky = parent.hasSkyLights();
                    boolean processSky = childHasSky || parentHasSky;
                    Arrays.fill(pUvs, 0L);
                    Arrays.fill(pSubs, 0);
                    if (hasBid) Arrays.fill(pBids, 0);
                    parent.extractToScratch(pColors, pUvs, hasSub ? pSubs : null, hasBid ? pBids : null);
                    if (processLights) {
                        if (parentHasLights) {
                            parent.extractBlockLightsToScratch(pLights);
                        } else {
                            Arrays.fill(pLights, (byte) 0);
                        }
                    }
                    if (processSky) {
                        if (parentHasSky) {
                            parent.extractSkyLightsToScratch(pSkyLights);
                        } else {
                            Arrays.fill(pSkyLights, (byte) 15);
                        }
                    }

                    ptr = 0;
                    for (int dz = 0; dz < cW; dz++) {
                        int pz = octZ + cZ0 + dz;
                        for (int dx = 0; dx < cW; dx++) {
                            int px = octX + cX0 + dx;
                            if (parent.isColumnRefined(px, pz)) {
                                ptr += yCount;
                                continue;
                            }
                            boolean xzBorder = (px == 0 || px == 15 || pz == 0 || pz == 15);
                            for (int y = 0; y < yCount; y++) {
                                int colVal = sampledColors[ptr];
                                long uvVal = sampledUvs[ptr];
                                int subVal = sampledSubBoxes[ptr];
                                byte blVal = childHasLights ? sampledLights[ptr] : (byte) 0;
                                byte slVal = childHasSky ? sampledSky[ptr] : (byte) 15;
                                ptr++;
                                int py = octY + y;
                                int pIdx = LodSection.index(px, py, pz);
                                if (colVal != 0 || pColors[pIdx] != 0) {
                                    if (subVal != 0) {
                                        parentAnySub = true;
                                    }
                                    if (pColors[pIdx] != colVal || pUvs[pIdx] != uvVal
                                            || pSubs[pIdx] != subVal || (hasBid && pBids[pIdx] != 0)) {
                                        pColors[pIdx] = colVal;
                                        pUvs[pIdx] = uvVal;
                                        pSubs[pIdx] = subVal;
                                        if (hasBid) pBids[pIdx] = 0;
                                        anyChanged = true;
                                        if (xzBorder || py == 0 || py == 15) {
                                            borderChanged = true;
                                        }
                                    }
                                }
                                if (processLights && pLights[pIdx] != blVal) {
                                    pLights[pIdx] = blVal;
                                    lightsChanged = true;
                                    if (xzBorder || py == 0 || py == 15) {
                                        borderChanged = true;
                                    }
                                }
                                if (processSky && pSkyLights[pIdx] != slVal) {
                                    pSkyLights[pIdx] = slVal;
                                    skyChanged = true;
                                    if (xzBorder || py == 0 || py == 15) {
                                        borderChanged = true;
                                    }
                                }
                            }
                        }
                    }
                    if (anyChanged) {
                        parent.fillFromArray(pColors, pUvs, parentAnySub ? pSubs : null, hasBid ? pBids : null);
                    }
                    if (lightsChanged) {
                        parent.setBlockLightGrid(pLights);
                    }
                    if (skyChanged) {
                        parent.setSkyLightGrid(pSkyLights);
                    }
                }
            }

            if (staleChild) {
                if (++retries <= 4) {
                    continue;
                }
                break;
            }
            retries = 0;

            if (anyChanged || lightsChanged || skyChanged) {
                if (!parent.isEmpty() || wasNonEmpty) {
                    pyramid.markSectionMeshDirty(parentKey);
                }
                if (borderChanged) {
                    pyramid.markNeighborMeshesDirty(parentLevel, psx, psy, psz);
                }
                pyramid.markDirtyDiskColumn(LodWorldPyramid.packKey(parentLevel, psx, 0, psz));
            } else {
                break;
            }
            boxX0 = octX + cX0;
            boxZ0 = octZ + cZ0;
            boxW = cW;
            currentLevel = parentLevel;
            sx = psx;
            sy = psy;
            sz = psz;
            current = parent;
        }
    }
}

