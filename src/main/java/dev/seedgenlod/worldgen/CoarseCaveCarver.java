package dev.seedgenlod.worldgen;

import dev.seedgenlod.bake.NoiseGraphCompiler;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.visual.BlockPalette;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Coarse 3D cave grid construction, cave/formation voxel emission, and sparse trilinear
 * cavity-shell extraction for {@link AutonomousWorldGenEngine}.
 */
final class CoarseCaveCarver {
    private final AutonomousWorldGenEngine engine;

    CoarseCaveCarver(AutonomousWorldGenEngine engine) {
        this.engine = engine;
    }

    static final class CoarseCaveGrid {
        final int floorVY;
        final int maxCaveVY;
        final int heightVY;
        final byte[] cells;
        @Nullable
        final byte[] formationParts;

        CoarseCaveGrid(int floorVY, int maxCaveVY, int heightVY, byte[] cells, @Nullable byte[] formationParts) {
            this.floorVY = floorVY;
            this.maxCaveVY = maxCaveVY;
            this.heightVY = heightVY;
            this.cells = cells;
            this.formationParts = formationParts;
        }

        byte cellAt(int lx, int vy, int lz) {
            int gx = lx + 1;
            int gz = lz + 1;
            int gridIdx = gz * 18 + gx;
            return cells[gridIdx * heightVY + (vy - floorVY)];
        }

        byte formationPartAt(int lx, int vy, int lz) {
            if (formationParts == null) {
                return 0;
            }
            int gx = lx + 1;
            int gz = lz + 1;
            int gridIdx = gz * 18 + gx;
            return formationParts[gridIdx * heightVY + (vy - floorVY)];
        }

        int adjacentNonSolidTheme(int lx, int vy, int lz) {
            int gx = lx + 1;
            int gz = lz + 1;
            int yIdx = vy - floorVY;
            int base = (gz * 18 + gx) * heightVY + yIdx;
            int strideZ = 18 * heightVY;

            int theme = 0;
            theme = pickExposedTheme(theme, cells[base - heightVY]);
            theme = pickExposedTheme(theme, cells[base + heightVY]);
            theme = pickExposedTheme(theme, cells[base - strideZ]);
            theme = pickExposedTheme(theme, cells[base + strideZ]);
            if (yIdx > 0) {
                theme = pickExposedTheme(theme, cells[base - 1]);
            }
            if (yIdx + 1 < heightVY) {
                theme = pickExposedTheme(theme, cells[base + 1]);
            }
            return theme;
        }

        private static int pickExposedTheme(int current, byte neighborCell) {
            if (neighborCell == 0) {
                return current;
            }
            if (neighborCell == 2 || neighborCell == 3) {
                return neighborCell;
            }
            if (neighborCell == 1) {
                return (current == 2 || current == 3) ? current : 1;
            }
            return current != 0 ? current : 4;
        }

        boolean hasCaveBelowWithin(int lx, int vy, int lz, int maxBelowVoxels) {
            int gx = lx + 1;
            int gz = lz + 1;
            int yIdx = vy - floorVY;
            if (yIdx <= 0) {
                return false;
            }
            int minYIdx = Math.max(0, yIdx - maxBelowVoxels);
            int topYIdx = Math.min(heightVY - 1, yIdx - 1);
            int maxGx = Math.min(17, gx + 1);
            int maxGz = Math.min(17, gz + 1);
            for (int nz = Math.max(0, gz - 1); nz <= maxGz; nz++) {
                for (int nx = Math.max(0, gx - 1); nx <= maxGx; nx++) {
                    if (Math.abs(nx - gx) + Math.abs(nz - gz) > 1) {
                        continue;
                    }
                    int colBase = (nz * 18 + nx) * heightVY;
                    for (int yi = topYIdx; yi >= minYIdx; yi--) {
                        if (cells[colBase + yi] != 0) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
    }

    @Nullable
    CoarseCaveGrid buildCoarseCaveGrid(
            int originWx,
            int originWz,
            int scaleXZ,
            int scaleY,
            int sampleOffset,
            boolean useExactChunkCache,
            int[] surfaceYs
    ) {
        Map<Long, Object> planCache = new HashMap<>(16);
        if (!engine.terrain.hasAnyCoarseCave(originWx - scaleXZ, originWz - scaleXZ, 18 * scaleXZ, planCache)) {
            return null;
        }

        int floorVY = Math.floorDiv(engine.getMinBuildY() + 4, scaleY);
        int minFloorBlockY = floorVY * scaleY;
        int ceilProtectVoxels = Math.max(1, 2 / scaleY);
        int[] colSealVY = new int[18 * 18];
        int[] colMaxBlockY = new int[18 * 18];
        int maxCaveVY = floorVY;

        for (int gz = -1; gz <= 16; gz++) {
            int wz = originWz + gz * scaleXZ + sampleOffset;
            for (int gx = -1; gx <= 16; gx++) {
                int wx = originWx + gx * scaleXZ + sampleOffset;
                int surfY = (gx >= 0 && gx < 16 && gz >= 0 && gz < 16)
                        ? surfaceYs[(gz << 4) | gx]
                        : (useExactChunkCache ? engine.terrain.sampleSurfaceY(wx, wz) : engine.terrain.sampleFastCoarseSurfaceY(wx, wz));
                int topVY = (scaleY == 1) ? surfY : Math.floorDiv(surfY, scaleY);
                int sealVY = topVY - ceilProtectVoxels;
                int gridIdx = (gz + 1) * 18 + (gx + 1);
                colSealVY[gridIdx] = sealVY;
                int caveTopVY = sealVY - 1;
                colMaxBlockY[gridIdx] = Math.min(surfY - 3, caveTopVY * scaleY + (scaleY - 1));
                if (sealVY > maxCaveVY) {
                    maxCaveVY = sealVY;
                }
            }
        }

        if (maxCaveVY <= floorVY + 1) {
            return null;
        }

        int heightVY = maxCaveVY - floorVY + 1;
        byte[] cells = new byte[18 * 18 * heightVY];
        byte[] colBuf = new byte[(maxCaveVY + 1) * scaleY - minFloorBlockY];
        boolean anyNonSolid = false;

        for (int gz = -1; gz <= 16; gz++) {
            int wz = originWz + gz * scaleXZ + sampleOffset;
            for (int gx = -1; gx <= 16; gx++) {
                int gridIdx = (gz + 1) * 18 + (gx + 1);
                int maxBlockY = colMaxBlockY[gridIdx];
                if (maxBlockY <= minFloorBlockY) {
                    continue;
                }
                int wx = originWx + gx * scaleXZ + sampleOffset;
                engine.terrain.sampleCoarseCaveColumn(wx, wz, minFloorBlockY, maxBlockY, scaleY, colBuf, planCache);

                int limitVY = Math.min(maxCaveVY, colSealVY[gridIdx] - 1);
                int cellBase = gridIdx * heightVY;
                for (int vy = floorVY + 1; vy <= limitVY; vy++) {
                    int b0 = vy * scaleY - minFloorBlockY;
                    int b1 = Math.min(maxBlockY - minFloorBlockY, b0 + scaleY - 1);
                    if (b1 < b0) {
                        break;
                    }
                    int airCount = 0;
                    int waterCount = 0;
                    int lavaCount = 0;
                    byte airTheme = 1;
                    for (int bi = b0; bi <= b1; bi++) {
                        byte t = colBuf[bi];
                        if (t == 4) {
                            waterCount++;
                        } else if (t == 20) {
                            lavaCount++;
                        } else if (t == 1 || t == 2 || t == 3) {
                            airCount++;
                            airTheme = t;
                        }
                    }
                    int span = b1 - b0 + 1;
                    byte out = 0;
                    if (waterCount * 2 >= span && waterCount >= lavaCount) {
                        out = 4;
                    } else if (lavaCount * 2 >= span) {
                        out = 20;
                    } else if ((airCount + waterCount + lavaCount) * 2 >= span) {
                        out = (waterCount >= airCount && waterCount >= lavaCount)
                                ? (byte) 4
                                : (lavaCount > airCount ? (byte) 20 : airTheme);
                    }
                    if (out != 0) {
                        cells[cellBase + (vy - floorVY)] = out;
                        anyNonSolid = true;
                    }
                }
            }
        }

        if (!anyNonSolid) {
            return null;
        }
        byte[] formationParts = null;
        if (engine.terrain.hasAnyFormations()) {
            formationParts = new byte[cells.length];
            engine.terrain.overlayCoarseCaveFormations(
                    originWx, originWz, scaleXZ, scaleY, sampleOffset,
                    floorVY, maxCaveVY, colSealVY, cells, formationParts
            );
        }
        return new CoarseCaveGrid(floorVY, maxCaveVY, heightVY, cells, formationParts);
    }

    boolean emitCoarseCaveColumnVoxels(
            CoarseCaveGrid caveGrid,
            int lx,
            int lz,
            int wx,
            int wz,
            int scaleY,
            int secBaseVY,
            int caveStartVY,
            int caveEndVY,
            int biomeId,
            int[] colors,
            long[] uvs
    ) {
        boolean any = false;
        for (int vy = caveStartVY; vy <= caveEndVY; vy++) {
            byte cell = caveGrid.cellAt(lx, vy, lz);
            int vIdx = LodSection.index(lx, vy - secBaseVY, lz);
            if (cell != 0) {
                byte fPart = caveGrid.formationPartAt(lx, vy, lz);
                if (fPart != 0) {
                    emitCoarseFormationVoxel(fPart, biomeId, wx, wz, vIdx, colors, uvs);
                    any = true;
                } else if (emitCoarseCaveFluidVoxel(cell, biomeId, wx, wz, vIdx, colors, uvs)) {
                    any = true;
                }
                continue;
            }
            int exposedTheme = caveGrid.adjacentNonSolidTheme(lx, vy, lz);
            if (exposedTheme != 0) {
                emitCoarseCaveWallVoxel(exposedTheme, biomeId, lx, vy * scaleY, lz, wx, wz, vIdx, colors, uvs);
                any = true;
            }
        }
        return any;
    }

    void emitCoarseFormationVoxel(
            byte fCode,
            int biomeId,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        int blockId;
        int fallbackRgb;
        int tag = LodSection.TAG_CAVE_OPAQUE;
        switch (fCode) {
            case 2 -> { blockId = engine.terracottaId; fallbackRgb = 0xB62E2C; }
            case 3 -> { blockId = engine.brownTerracottaId; fallbackRgb = 0x8B6745; }
            case 4 -> { blockId = engine.amethystBlockId; fallbackRgb = 0x5C4A94; }
            case 5 -> { blockId = engine.mossBlockId; fallbackRgb = 0x5B7A32; }
            case 6 -> { blockId = engine.darkOakLogId; fallbackRgb = 0x684F37; }
            case 7 -> { blockId = engine.amethystBlockId; fallbackRgb = 0x8D5ED6; }
            case 8 -> { blockId = engine.packedIceId; fallbackRgb = 0x4FA8D8; }
            case 9 -> { blockId = engine.dripstoneBlockId; fallbackRgb = 0x866B5C; }
            case 10 -> { blockId = engine.deepslateId; fallbackRgb = 0x45454C; }
            case 11 -> { blockId = engine.sandstoneId; fallbackRgb = 0xD6BE88; }
            case 12 -> { blockId = engine.lavaId; fallbackRgb = 0xF2BF4A; tag = LodSection.TAG_EMISSIVE_OPAQUE; }
            default -> { blockId = engine.clayId; fallbackRgb = 0xD2CAC0; }
        }
        int color = engine.visualMapper.resolveColor(blockId, biomeId, wx, wz);
        if (color == 0) {
            color = fallbackRgb;
        }
        colors[vIdx] = (tag << 24) | (color & 0x00FFFFFF);
        uvs[vIdx] = engine.visualMapper.resolveAtlasUv(blockId);
    }

    boolean emitCoarseCaveFluidVoxel(
            byte cell,
            int biomeId,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        if (cell == 4) {
            int waterColor = engine.visualMapper.resolveColor(engine.waterId, biomeId, wx, wz);
            if (waterColor == 0) {
                waterColor = 0xFF2858B8;
            }
            colors[vIdx] = (LodSection.TAG_WATER << 24) | (waterColor & 0x00FFFFFF);
            uvs[vIdx] = engine.visualMapper.resolveAtlasUv(engine.waterId);
            return true;
        }
        if (cell == 20) {
            int lavaColor = engine.visualMapper.resolveColor(engine.lavaId, biomeId, wx, wz);
            if (lavaColor == 0) {
                lavaColor = 0xFFE65C14;
            }
            colors[vIdx] = (LodSection.TAG_LAVA << 24) | (lavaColor & 0x00FFFFFF);
            uvs[vIdx] = engine.visualMapper.resolveAtlasUv(engine.lavaId);
            return true;
        }
        return false;
    }

    void emitCoarseCaveWallVoxel(
            int exposedTheme,
            int biomeId,
            int lx,
            int wy,
            int lz,
            int wx,
            int wz,
            int vIdx,
            int[] colors,
            long[] uvs
    ) {
        int blockId = pickCoarseCaveWallBlockId(biomeId, exposedTheme, lx, wy, lz);
        int color = engine.visualMapper.resolveColor(blockId, biomeId, wx, wz);
        if (color == 0) {
            blockId = wy < 0 ? engine.deepslateId : engine.stoneId;
            color = engine.visualMapper.resolveColor(blockId, biomeId, wx, wz);
            if (color == 0) {
                color = wy < 0 ? 0xFF4A4A52 : 0xFF7D7D7D;
            }
        }
        colors[vIdx] = (LodSection.TAG_CAVE_OPAQUE << 24) | (color & 0x00FFFFFF);
        uvs[vIdx] = engine.visualMapper.resolveAtlasUv(blockId);
    }

    private int pickCoarseCaveWallBlockId(int biomeId, int exposedTheme, int lx, int wy, int lz) {
        if (exposedTheme == 2) {
            int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
            int mod = hash & 7;
            if (mod <= 2 && engine.mossBlockId != BlockPalette.AIR_ID) return engine.mossBlockId;
            if (mod == 3 && engine.clayId != BlockPalette.AIR_ID) return engine.clayId;
        } else if (exposedTheme == 3) {
            int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
            if ((hash & 7) == 0 && engine.amethystBlockId != BlockPalette.AIR_ID) return engine.amethystBlockId;
            if ((hash & 3) == 1 && engine.dripstoneBlockId != BlockPalette.AIR_ID) return engine.dripstoneBlockId;
        }
        return pickCaveWallBlockId(biomeId, lx, wy, lz);
    }

    static int computeDetailShellMinY(int sy, int minNeighbor8, boolean fastSurfaceOnly) {
        return computeDetailShellMinY(sy, minNeighbor8, fastSurfaceOnly, AutonomousWorldGenEngine.DEFAULT_SECTION_SY_MIN * 16);
    }

    static int computeDetailShellMinY(int sy, int minNeighbor8, boolean fastSurfaceOnly, int minBuildY) {
        // Neighbors running full 3D shell evaluation may carve overhang alcoves down to (neighborSy - 16);
        // back the adjacent wall down past (minNeighbor8 - SURFACE_SHELL_DEPTH - 2) so no sky windows open.
        int neighborDepth = fastSurfaceOnly ? 2 : (NoiseGraphCompiler.SURFACE_SHELL_DEPTH + 2);
        int minNeighborFloor = Math.max(minBuildY, minNeighbor8 - neighborDepth);
        int baseDepth = fastSurfaceOnly ? (sy - 3) : (sy - NoiseGraphCompiler.SURFACE_SHELL_DEPTH);
        return Math.max(minBuildY, Math.min(baseDepth, minNeighborFloor));
    }

    void extractChunkSparseCavityShell(
            int baseWx,
            int baseWz,
            int maxFillFloorY,
            int[] colFillFloorY,
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            Int2ObjectOpenHashMap<long[]> caveShellMask
    ) {
        int baseY = Math.floorDiv(engine.getMinBuildY(), 8) * 8;
        int minSy = Math.floorDiv(baseY, 16);
        int topY = Math.min(engine.terrain.getMaxY(), ((maxFillFloorY + 8) & ~7));
        if (topY <= baseY + 8) {
            return;
        }
        int ny = ((topY - baseY) >> 3) + 1;
        // Sample 7xNyx7 (gx=-1..5, gz=-1..5) so chunk-border voxels lx=0/15, lz=0/15 inspect adjacent chunk density identically
        final int gridSpan = 7;
        double[] corners = new double[gridSpan * ny * gridSpan];
        for (int gy = 0; gy < ny; gy++) {
            int wy = baseY + (gy << 3);
            int yOff = gy * gridSpan * gridSpan;
            for (int gz = 0; gz < gridSpan; gz++) {
                int wz = baseWz + ((gz - 1) << 2);
                int zOff = yOff + gz * gridSpan;
                for (int gx = 0; gx < gridSpan; gx++) {
                    corners[zOff + gx] = engine.terrain.sampleDensity(baseWx + ((gx - 1) << 2), wy, wz);
                }
            }
        }

        int[] cellBiomeIds = new int[4 * Math.max(1, ny - 1) * 4];
        Arrays.fill(cellBiomeIds, -1);

        extractSparseCavityGrid(corners, gridSpan, ny, baseY, colFillFloorY, (lx, wy, lz, cgx, cgy, cgz, isFloorCap) -> {
            int existing = getVoxel(blockSections, lx, wy, lz);
            if (existing != BlockPalette.AIR_ID) {
                return;
            }
            int cellIdx = (cgy << 4) | (cgz << 2) | cgx;
            int bId = cellBiomeIds[cellIdx];
            if (bId < 0) {
                int wxC = baseWx + (cgx << 2) + 2;
                int wzC = baseWz + (cgz << 2) + 2;
                int wyC = baseY + (cgy << 3) + 4;
                bId = engine.terrain.sampleBiomeId(wxC, wyC, wzC);
                cellBiomeIds[cellIdx] = bId;
            }
            int blockId = isFloorCap ? engine.deepslateId : pickCaveWallBlockId(bId, lx, wy, lz);
            setVoxel(blockSections, biomeSections, lx, wy, lz, blockId, bId, minSy);
            markCaveShellBit(caveShellMask, lx, wy, lz);
        });
    }

    static void markCaveShellBit(Int2ObjectOpenHashMap<long[]> caveShellMask, int lx, int wy, int lz) {
        int secY = Math.floorDiv(wy, 16);
        int ly = wy & 15;
        int vIdx = LodSection.index(lx, ly, lz);
        long[] bits = caveShellMask.get(secY);
        if (bits == null) {
            bits = DetailLodChunkGenerator.borrowMaskLongs();
            caveShellMask.put(secY, bits);
        }
        bits[vIdx >>> 6] |= (1L << (vIdx & 63));
    }

    static int extractSparseCavityGrid(
            double[] corners5xNy5,
            int ny,
            int baseY,
            int[] colFillFloorY,
            AutonomousWorldGenEngine.CavityVoxelSink sink
    ) {
        return extractSparseCavityGrid(corners5xNy5, 5, ny, baseY, colFillFloorY, sink);
    }

    static int extractSparseCavityGrid(
            double[] corners,
            int gridSpan,
            int ny,
            int baseY,
            int[] colFillFloorY,
            AutonomousWorldGenEngine.CavityVoxelSink sink
    ) {
        int strideY = gridSpan * gridSpan;
        if (ny < 2 || (gridSpan != 5 && gridSpan != 7) || corners.length < strideY * ny) {
            return 0;
        }
        int haloOffset = (gridSpan == 7) ? 1 : 0;
        int minCheckXZ = (gridSpan == 7) ? -1 : 0;
        int maxCheckXZ = (gridSpan == 7) ? 16 : 15;
        int cellsXZ = gridSpan - 1;
        int cellsY = ny - 1;
        boolean[] cellHasAir = new boolean[cellsY * cellsXZ * cellsXZ];
        for (int iy = 0; iy < cellsY; iy++) {
            int yOff0 = iy * strideY;
            int yOff1 = (iy + 1) * strideY;
            int cellYBase = iy * cellsXZ * cellsXZ;
            for (int iz = 0; iz < cellsXZ; iz++) {
                int zOff0 = iz * gridSpan;
                int zOff1 = (iz + 1) * gridSpan;
                int cellRowBase = cellYBase + iz * cellsXZ;
                for (int ix = 0; ix < cellsXZ; ix++) {
                    double d000 = corners[yOff0 + zOff0 + ix];
                    double d100 = corners[yOff0 + zOff0 + ix + 1];
                    double d001 = corners[yOff0 + zOff1 + ix];
                    double d101 = corners[yOff0 + zOff1 + ix + 1];
                    double d010 = corners[yOff1 + zOff0 + ix];
                    double d110 = corners[yOff1 + zOff0 + ix + 1];
                    double d011 = corners[yOff1 + zOff1 + ix];
                    double d111 = corners[yOff1 + zOff1 + ix + 1];
                    double minD = Math.min(Math.min(Math.min(d000, d100), Math.min(d001, d101)),
                            Math.min(Math.min(d010, d110), Math.min(d011, d111)));
                    if (minD <= 0.0) {
                        cellHasAir[cellRowBase + ix] = true;
                    }
                }
            }
        }

        int emitted = 0;
        for (int gy = 0; gy < cellsY; gy++) {
            int cellBaseY = baseY + (gy << 3);
            int yOff0 = gy * strideY;
            int yOff1 = (gy + 1) * strideY;
            for (int gz = 0; gz < 4; gz++) {
                int cz = gz + haloOffset;
                int zOff0 = cz * gridSpan;
                int zOff1 = (cz + 1) * gridSpan;
                for (int gx = 0; gx < 4; gx++) {
                    int cx = gx + haloOffset;
                    double d000 = corners[yOff0 + zOff0 + cx];
                    double d100 = corners[yOff0 + zOff0 + cx + 1];
                    double d001 = corners[yOff0 + zOff1 + cx];
                    double d101 = corners[yOff0 + zOff1 + cx + 1];
                    double d010 = corners[yOff1 + zOff0 + cx];
                    double d110 = corners[yOff1 + zOff0 + cx + 1];
                    double d011 = corners[yOff1 + zOff1 + cx];
                    double d111 = corners[yOff1 + zOff1 + cx + 1];

                    double maxD = Math.max(Math.max(Math.max(d000, d100), Math.max(d001, d101)),
                            Math.max(Math.max(d010, d110), Math.max(d011, d111)));

                    // All-air cavern interior: skip (except bottom bedrock safety floor at gy == 0)
                    if (maxD <= 0.0) {
                        if (gy == 0) {
                            for (int dz = 0; dz < 4; dz++) {
                                int lz = (gz << 2) + dz;
                                for (int dx = 0; dx < 4; dx++) {
                                    int lx = (gx << 2) + dx;
                                    if (baseY < colFillFloorY[(lz << 4) | lx]) {
                                        sink.emit(lx, baseY, lz, gx, 0, gz, true);
                                        emitted++;
                                    }
                                }
                            }
                        }
                        continue;
                    }

                    // Skip only if neither this cell nor any 6-adjacent cell can contain air (guarantees watertight walls across 4x8x4 and 16x16 chunk borders)
                    int cellIdx = (gy * cellsXZ + cz) * cellsXZ + cx;
                    boolean nearbyAir = cellHasAir[cellIdx]
                            || (cx > 0 && cellHasAir[cellIdx - 1])
                            || (cx + 1 < cellsXZ && cellHasAir[cellIdx + 1])
                            || (cz > 0 && cellHasAir[cellIdx - cellsXZ])
                            || (cz + 1 < cellsXZ && cellHasAir[cellIdx + cellsXZ])
                            || (gy > 0 && cellHasAir[cellIdx - cellsXZ * cellsXZ])
                            || (gy + 1 < cellsY && cellHasAir[cellIdx + cellsXZ * cellsXZ]);
                    if (!nearbyAir) {
                        continue;
                    }

                    // Emit exposed cavity wall voxels (any solid voxel whose 6-neighbor is cavern air, including cross-chunk halo)
                    for (int dy = 0; dy < 8; dy++) {
                        int wy = cellBaseY + dy;
                        for (int dz = 0; dz < 4; dz++) {
                            int lz = (gz << 2) + dz;
                            for (int dx = 0; dx < 4; dx++) {
                                int lx = (gx << 2) + dx;
                                int floorLimit = colFillFloorY[(lz << 4) | lx];
                                if (wy >= floorLimit) {
                                    continue;
                                }
                                double center = evalTrilinearGrid(corners, gridSpan, ny, baseY, lx, wy, lz);
                                if (center <= 0.0) {
                                    if (gy == 0 && dy == 0) {
                                        sink.emit(lx, wy, lz, gx, 0, gz, true);
                                        emitted++;
                                    }
                                    continue;
                                }
                                boolean exposed =
                                        (lx - 1 >= minCheckXZ && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx - 1, wy, lz) <= 0.0)
                                        || (lx + 1 <= maxCheckXZ && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx + 1, wy, lz) <= 0.0)
                                        || (wy > baseY && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx, wy - 1, lz) <= 0.0)
                                        || (wy + 1 < floorLimit && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx, wy + 1, lz) <= 0.0)
                                        || (lz - 1 >= minCheckXZ && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx, wy, lz - 1) <= 0.0)
                                        || (lz + 1 <= maxCheckXZ && evalTrilinearGrid(corners, gridSpan, ny, baseY, lx, wy, lz + 1) <= 0.0);
                                if (exposed) {
                                    sink.emit(lx, wy, lz, gx, gy, gz, false);
                                    emitted++;
                                }
                            }
                        }
                    }
                }
            }
        }
        return emitted;
    }

    private static double evalTrilinearGrid(double[] corners, int gridSpan, int ny, int baseY, int lx, int wy, int lz) {
        int haloOffset = (gridSpan == 7) ? 1 : 0;
        int gx = Math.min(gridSpan - 2, Math.max(0, Math.floorDiv(lx, 4) + haloOffset));
        int gz = Math.min(gridSpan - 2, Math.max(0, Math.floorDiv(lz, 4) + haloOffset));
        int relY = Math.max(0, Math.min((ny - 1) * 8 - 1, wy - baseY));
        int gy = Math.min(ny - 2, relY >> 3);

        double tx = Math.max(0.0, Math.min(1.0, (lx - ((gx - haloOffset) << 2)) * 0.25));
        double ty = Math.max(0.0, Math.min(1.0, (relY - (gy << 3)) * 0.125));
        double tz = Math.max(0.0, Math.min(1.0, (lz - ((gz - haloOffset) << 2)) * 0.25));

        int strideY = gridSpan * gridSpan;
        int yOff0 = gy * strideY;
        int yOff1 = (gy + 1) * strideY;
        int zOff0 = gz * gridSpan;
        int zOff1 = (gz + 1) * gridSpan;

        double c000 = corners[yOff0 + zOff0 + gx];
        double c100 = corners[yOff0 + zOff0 + gx + 1];
        double c001 = corners[yOff0 + zOff1 + gx];
        double c101 = corners[yOff0 + zOff1 + gx + 1];
        double c010 = corners[yOff1 + zOff0 + gx];
        double c110 = corners[yOff1 + zOff0 + gx + 1];
        double c011 = corners[yOff1 + zOff1 + gx];
        double c111 = corners[yOff1 + zOff1 + gx + 1];

        double x00 = c000 + (c100 - c000) * tx;
        double x10 = c001 + (c101 - c001) * tx;
        double x01 = c010 + (c110 - c010) * tx;
        double x11 = c011 + (c111 - c011) * tx;

        double y0 = x00 + (x10 - x00) * tz;
        double y1 = x01 + (x11 - x01) * tz;
        return y0 + (y1 - y0) * ty;
    }

    private int pickCaveWallBlockId(int biomeId, int lx, int wy, int lz) {
        String key = engine.biomeColorMap.getBiomeKey(biomeId).toLowerCase();
        int hash = Math.abs((lx * 73856093) ^ (wy * 19349663) ^ (lz * 83492791));
        if (key.contains("lush_caves")) {
            int mod = hash & 7;
            if (mod <= 2 && engine.mossBlockId != BlockPalette.AIR_ID) return engine.mossBlockId;
            if (mod == 3 && engine.clayId != BlockPalette.AIR_ID) return engine.clayId;
        } else if (key.contains("dripstone_caves")) {
            if ((hash & 3) == 0 && engine.dripstoneBlockId != BlockPalette.AIR_ID) return engine.dripstoneBlockId;
        } else if (key.contains("deep_dark")) {
            if ((hash & 3) == 0 && engine.sculkId != BlockPalette.AIR_ID) return engine.sculkId;
            return engine.deepslateId;
        }
        return wy < 0 ? engine.deepslateId : engine.stoneId;
    }

    static void setVoxel(
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int lx, int wy, int lz,
            int blockId, int biomeId
    ) {
        setVoxel(blockSections, biomeSections, lx, wy, lz, blockId, biomeId, Integer.MIN_VALUE);
    }

    static void setVoxel(
            Int2ObjectOpenHashMap<int[]> blockSections,
            Int2ObjectOpenHashMap<int[]> biomeSections,
            int lx, int wy, int lz,
            int blockId, int biomeId,
            int minSy
    ) {
        int sy = Math.floorDiv(wy, 16);
        if (sy < minSy) {
            return;
        }
        int[] blocks = blockSections.get(sy);
        int[] biomes = biomeSections.get(sy);
        if (blocks == null) {
            blocks = DetailLodChunkGenerator.borrowSectionInts();
            biomes = DetailLodChunkGenerator.borrowSectionInts();
            blockSections.put(sy, blocks);
            biomeSections.put(sy, biomes);
        }
        int idx = LodSection.index(lx, wy & 15, lz);
        blocks[idx] = blockId;
        biomes[idx] = biomeId;
    }

    static int getVoxel(Int2ObjectOpenHashMap<int[]> blockSections, int lx, int y, int lz) {
        int secY = Math.floorDiv(y, 16);
        int[] ids = blockSections.get(secY);
        if (ids == null) {
            return BlockPalette.AIR_ID;
        }
        return ids[LodSection.index(lx, y & 15, lz)];
    }
}

