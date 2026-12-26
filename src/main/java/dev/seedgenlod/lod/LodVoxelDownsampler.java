package dev.seedgenlod.lod;

/**
 * Linear-sRGB voxel downsampling, texture UV voting, and underground cave shell classification
 * helpers for {@link LodWorldPyramid}.
 */
public final class LodVoxelDownsampler {
    private static final double[] SRGB_TO_LINEAR = new double[256];
    static {
        for (int i = 0; i < 256; i++) {
            SRGB_TO_LINEAR[i] = Math.pow(i / 255.0, 2.2);
        }
    }

    private static final ThreadLocal<long[]> UV_VOTE_SCRATCH =
            ThreadLocal.withInitial(() -> new long[8]);

    private LodVoxelDownsampler() {
    }

    static double srgbChannelToLinear(int channel) {
        return SRGB_TO_LINEAR[channel & 0xFF];
    }

    static int linearChannelToSrgb(double linear) {
        if (linear <= 0.0) {
            return 0;
        }
        if (linear >= 1.0) {
            return 255;
        }
        return Math.max(0, Math.min(255, (int) Math.round(Math.pow(linear, 1.0 / 2.2) * 255.0)));
    }

    static int packLinearAverage(int alphaTag, int count, double linR, double linG, double linB) {
        double inv = 1.0 / Math.max(1, count);
        int r = linearChannelToSrgb(linR * inv);
        int g = linearChannelToSrgb(linG * inv);
        int b = linearChannelToSrgb(linB * inv);
        return ((alphaTag & 0xFF) << 24) | (r << 16) | (g << 8) | b;
    }

    /**
     * Array-backed linear-sRGB downsampling over unpacked child section scratch (zero SVDAG locks per voxel).
     */
    static int downsampleBoxArray(int[] childColors, int bx, int by, int bz, int dyCount) {
        return downsampleBoxArrayWithAbove(childColors, null, bx, by, bz, dyCount);
    }

    public static int downsampleBoxArrayWithAbove(
            int[] childColors,
            @javax.annotation.Nullable int[] aboveColors,
            int bx,
            int by,
            int bz,
            int dyCount
    ) {
        int opaqueRawCount = 0;
        int opaqueWeightSum = 0;
        int caveOpaqueWeightSum = 0;
        int emissiveOpaqueWeightSum = 0;
        int lavaWeightSum = 0;
        int foliageOpaqueWeightSum = 0;
        double opaqueR = 0.0, opaqueG = 0.0, opaqueB = 0.0;
        int logOpaqueWeightSum = 0;
        int logColMask = 0;
        double logR = 0.0, logG = 0.0, logB = 0.0;
        int interiorCount = 0;

        int thinCount = 0;
        int thinEmissiveCount = 0;
        double thinR = 0.0, thinG = 0.0, thinB = 0.0;
        int slabCount = 0;
        int slabEmissiveCount = 0;
        double slabR = 0.0, slabG = 0.0, slabB = 0.0;
        int partialCount = 0;
        int partialEmissiveCount = 0;
        double partialR = 0.0, partialG = 0.0, partialB = 0.0;
        int waterCount = 0;
        double waterR = 0.0, waterG = 0.0, waterB = 0.0;

        int transCount = 0;
        int transA = 0;
        double transR = 0.0, transG = 0.0, transB = 0.0;
        int waterTopCols = 0;
        int dryTopCols = 0;

        for (int dz = 0; dz < 2; dz++) {
            int zOff = (bz + dz) << 4;
            for (int dx = 0; dx < 2; dx++) {
                int xzOff = zOff | (bx + dx);
                boolean seenColumnTop = false;
                for (int dy = dyCount - 1; dy >= 0; dy--) {
                    int sliceWeight = (dyCount > 1 && dy == dyCount - 1) ? 3 : 1;
                    int c = childColors[((by + dy) << 8) | xzOff];
                    if (c == 0) {
                        continue;
                    }
                    if (c == LodSection.SOLID_INTERIOR_SENTINEL) {
                        if (!seenColumnTop) {
                            dryTopCols++;
                            seenColumnTop = true;
                        }
                        interiorCount++;
                        continue;
                    }
                    int a = (c >>> 24) & 0xFF;
                    int baseA = LodSection.baseShapeTag(a);
                    if (baseA == LodSection.TAG_CROSS) {
                        continue;
                    }
                    if (!seenColumnTop) {
                        if (a == LodSection.TAG_WATER) {
                            waterTopCols++;
                        } else if (a >= 0xF0 || baseA == LodSection.TAG_SLAB
                                || baseA == LodSection.TAG_THIN || baseA == LodSection.TAG_PARTIAL) {
                            dryTopCols++;
                        }
                        seenColumnTop = true;
                    }
                    double lr = SRGB_TO_LINEAR[(c >>> 16) & 0xFF];
                    double lg = SRGB_TO_LINEAR[(c >>> 8) & 0xFF];
                    double lb = SRGB_TO_LINEAR[c & 0xFF];
                    if (a == LodSection.TAG_WATER) {
                        waterCount++;
                        waterR += lr;
                        waterG += lg;
                        waterB += lb;
                    } else if (a == LodSection.TAG_LOG_OPAQUE) {
                        logOpaqueWeightSum += sliceWeight;
                        logColMask |= 1 << ((dz << 1) | dx);
                        logR += lr * sliceWeight;
                        logG += lg * sliceWeight;
                        logB += lb * sliceWeight;
                        break;
                    } else if (a >= 0xF0) {
                        opaqueRawCount++;
                        opaqueWeightSum += sliceWeight;
                        if (a == LodSection.TAG_CAVE_OPAQUE) {
                            caveOpaqueWeightSum += sliceWeight;
                        } else if (a == LodSection.TAG_LAVA) {
                            lavaWeightSum += sliceWeight;
                        } else if (a == LodSection.TAG_EMISSIVE_OPAQUE) {
                            emissiveOpaqueWeightSum += sliceWeight;
                        } else if (a == LodSection.TAG_FOLIAGE_OPAQUE) {
                            foliageOpaqueWeightSum += sliceWeight;
                        }
                        opaqueR += lr * sliceWeight;
                        opaqueG += lg * sliceWeight;
                        opaqueB += lb * sliceWeight;
                        // Stop at the topmost full-cube block in each sub-column so buried subsurface tints
                        // (e.g. untinted white 0xFFFFFF dirt/stone at chunk borders) never desaturate surface grass.
                        break;
                    } else if (baseA == LodSection.TAG_SLAB) {
                        slabCount++;
                        if (LodSection.isEmissiveTag(a)) slabEmissiveCount++;
                        slabR += lr;
                        slabG += lg;
                        slabB += lb;
                    } else if (baseA == LodSection.TAG_THIN) {
                        thinCount++;
                        if (LodSection.isEmissiveTag(a)) thinEmissiveCount++;
                        thinR += lr;
                        thinG += lg;
                        thinB += lb;
                    } else if (baseA == LodSection.TAG_PARTIAL) {
                        partialCount++;
                        if (LodSection.isEmissiveTag(a)) partialEmissiveCount++;
                        partialR += lr;
                        partialG += lg;
                        partialB += lb;
                    } else {
                        transCount++;
                        transA += a;
                        transR += lr;
                        transG += lg;
                        transB += lb;
                    }
                }
            }
        }

        int boxVolume = 4 * dyCount;
        int solidTotal = opaqueRawCount + interiorCount;
        if (solidTotal == boxVolume && opaqueRawCount == 0) {
            return LodSection.SOLID_INTERIOR_SENTINEL;
        }
        if (interiorCount > 0 && opaqueRawCount == 0) {
            int haloCaveWeight = 0;
            double haloR = 0.0, haloG = 0.0, haloB = 0.0;
            int hx0 = Math.max(0, bx - 1);
            int hx1 = Math.min(15, bx + 2);
            int hy0 = Math.max(0, by - 1);
            int hy1 = Math.min(15, by + dyCount);
            int hz0 = Math.max(0, bz - 1);
            int hz1 = Math.min(15, bz + 2);
            for (int hy = hy0; hy <= hy1; hy++) {
                int yOff = hy << 8;
                for (int hz = hz0; hz <= hz1; hz++) {
                    int row = yOff | (hz << 4);
                    for (int hx = hx0; hx <= hx1; hx++) {
                        int nc = childColors[row | hx];
                        if (nc != LodSection.SOLID_INTERIOR_SENTINEL
                                && ((nc >>> 24) & 0xFF) == LodSection.TAG_CAVE_OPAQUE) {
                            haloCaveWeight++;
                            haloR += SRGB_TO_LINEAR[(nc >>> 16) & 0xFF];
                            haloG += SRGB_TO_LINEAR[(nc >>> 8) & 0xFF];
                            haloB += SRGB_TO_LINEAR[nc & 0xFF];
                        }
                    }
                }
            }
            if (haloCaveWeight > 0) {
                opaqueWeightSum = haloCaveWeight;
                caveOpaqueWeightSum = haloCaveWeight;
                opaqueR = haloR;
                opaqueG = haloG;
                opaqueB = haloB;
            } else {
                int wideCaveWeight = 0;
                int wideSurfaceWeight = 0;
                double wideR = 0.0, wideG = 0.0, wideB = 0.0;
                int wx0 = Math.max(0, bx - 2);
                int wx1 = Math.min(15, bx + 3);
                int wy0 = Math.max(0, by - 2);
                int wy1 = Math.min(15, by + dyCount + 1);
                int wz0 = Math.max(0, bz - 2);
                int wz1 = Math.min(15, bz + 3);
                for (int hy = wy0; hy <= wy1; hy++) {
                    int yOff = hy << 8;
                    for (int hz = wz0; hz <= wz1; hz++) {
                        int row = yOff | (hz << 4);
                        for (int hx = wx0; hx <= wx1; hx++) {
                            int nc = childColors[row | hx];
                            if (nc == 0 || nc == LodSection.SOLID_INTERIOR_SENTINEL) {
                                continue;
                            }
                            int nTag = (nc >>> 24) & 0xFF;
                            if (nTag == LodSection.TAG_CAVE_OPAQUE) {
                                wideCaveWeight++;
                                wideR += SRGB_TO_LINEAR[(nc >>> 16) & 0xFF];
                                wideG += SRGB_TO_LINEAR[(nc >>> 8) & 0xFF];
                                wideB += SRGB_TO_LINEAR[nc & 0xFF];
                            } else if (nTag == LodSection.TAG_OPAQUE) {
                                wideSurfaceWeight++;
                            }
                        }
                    }
                }
                if (wideCaveWeight > 0 && wideCaveWeight >= wideSurfaceWeight) {
                    opaqueWeightSum = wideCaveWeight;
                    caveOpaqueWeightSum = wideCaveWeight;
                    opaqueR = wideR;
                    opaqueG = wideG;
                    opaqueB = wideB;
                } else {
                    opaqueWeightSum = interiorCount;
                    opaqueR = SRGB_TO_LINEAR[0x7D] * interiorCount;
                    opaqueG = SRGB_TO_LINEAR[0x7D] * interiorCount;
                    opaqueB = SRGB_TO_LINEAR[0x7D] * interiorCount;
                }
            }
        }
        int logColCount = Integer.bitCount(logColMask);
        if (logOpaqueWeightSum > 0) {
            boolean nonLogTerrainPresent = (opaqueWeightSum - foliageOpaqueWeightSum) > 0 || interiorCount > 0;
            if (foliageOpaqueWeightSum > 0 && !nonLogTerrainPresent && logColCount < 4) {
                // Keep leaf canopy color cleanly instead of poking brown bark through foliage crowns
                logOpaqueWeightSum = 0;
            } else if (logColCount >= 2 && (opaqueWeightSum > 0 || interiorCount > 0)) {
                // Thick multi-column wood mixed with terrain merges into solid opaque mass
                opaqueWeightSum += logOpaqueWeightSum;
                opaqueR += logR;
                opaqueG += logG;
                opaqueB += logB;
                logOpaqueWeightSum = 0;
            } else if (nonLogTerrainPresent && logColCount <= 1) {
                // Single trunk column at ground level never stains surrounding grass/stone brown
                logOpaqueWeightSum = 0;
            }
        }

        if (waterTopCols > 0 && dryTopCols == 0 && lavaWeightSum == 0 && waterCount > 0) {
            return packLinearAverage(LodSection.TAG_WATER, waterCount, waterR, waterG, waterB);
        }
        if (opaqueWeightSum > 0) {
            int outTag;
            if (lavaWeightSum * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_LAVA;
            } else if ((emissiveOpaqueWeightSum + lavaWeightSum) * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_EMISSIVE_OPAQUE;
            } else if (caveOpaqueWeightSum * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_CAVE_OPAQUE;
            } else if (foliageOpaqueWeightSum * 2 >= opaqueWeightSum) {
                outTag = LodSection.TAG_FOLIAGE_OPAQUE;
            } else {
                outTag = LodSection.TAG_OPAQUE;
            }
            return packLinearAverage(outTag, opaqueWeightSum, opaqueR, opaqueG, opaqueB);
        }
        if (slabCount > 0) {
            int outTag = (slabEmissiveCount * 2 >= slabCount)
                    ? (LodSection.TAG_SLAB | LodSection.EMISSIVE_PARTIAL_BIT) : LodSection.TAG_SLAB;
            return packLinearAverage(outTag, slabCount, slabR, slabG, slabB);
        }
        if (thinCount > 0) {
            int outTag = (thinEmissiveCount * 2 >= thinCount)
                    ? (LodSection.TAG_THIN | LodSection.EMISSIVE_PARTIAL_BIT) : LodSection.TAG_THIN;
            return packLinearAverage(outTag, thinCount, thinR, thinG, thinB);
        }
        if (waterCount > 0) {
            return packLinearAverage(LodSection.TAG_WATER, waterCount, waterR, waterG, waterB);
        }
        if (logOpaqueWeightSum > 0) {
            if (logColCount >= 2) {
                return packLinearAverage(LodSection.TAG_LOG_OPAQUE, logOpaqueWeightSum, logR, logG, logB);
            }
            int canopySkirt = sampleCanopyAboveColor(
                    childColors, aboveColors, bx, by + dyCount, bz, Math.max(2, dyCount + 1));
            if (canopySkirt != 0) {
                return canopySkirt;
            }
        }
        if (partialCount >= 2) {
            int outTag = (partialEmissiveCount * 2 >= partialCount)
                    ? LodSection.TAG_EMISSIVE_OPAQUE : LodSection.TAG_OPAQUE;
            return packLinearAverage(outTag, partialCount, partialR, partialG, partialB);
        }
        if (transCount > 0) {
            return packLinearAverage(transA / transCount, transCount, transR, transG, transB);
        }
        return interiorCount >= 2 ? LodSection.SOLID_INTERIOR_SENTINEL : 0;
    }

    private static int sampleCanopyAboveColor(
            int[] childColors,
            @javax.annotation.Nullable int[] aboveColors,
            int bx,
            int startY,
            int bz,
            int searchHeight
    ) {
        int count = 0;
        double r = 0.0, g = 0.0, b = 0.0;
        int x0 = Math.max(0, bx - 1);
        int x1 = Math.min(15, bx + 2);
        int z0 = Math.max(0, bz - 1);
        int z1 = Math.min(15, bz + 2);
        int maxY = Math.min(aboveColors != null ? 31 : 15, startY + searchHeight - 1);
        for (int y = startY; y <= maxY; y++) {
            int[] src = (y < 16) ? childColors : aboveColors;
            if (src == null) {
                break;
            }
            int yOff = (y & 15) << 8;
            for (int z = z0; z <= z1; z++) {
                int row = yOff | (z << 4);
                for (int x = x0; x <= x1; x++) {
                    int c = src[row | x];
                    if (c != 0 && c != LodSection.SOLID_INTERIOR_SENTINEL
                            && ((c >>> 24) & 0xFF) == LodSection.TAG_FOLIAGE_OPAQUE) {
                        count++;
                        r += SRGB_TO_LINEAR[(c >>> 16) & 0xFF] * 0.85;
                        g += SRGB_TO_LINEAR[(c >>> 8) & 0xFF] * 0.85;
                        b += SRGB_TO_LINEAR[c & 0xFF] * 0.85;
                    }
                }
            }
            if (count > 0) {
                break;
            }
        }
        if (count == 0) {
            return 0;
        }
        return packLinearAverage(LodSection.TAG_FOLIAGE_OPAQUE, count, r, g, b);
    }

    /**
     * Propagates the exact sub-voxel water surface height from child voxels into parent coarse voxels
     * so lakes and rivers stay level across LOD0..LOD7 transitions.
     */
    public static int downsampleWaterTopSubBox(
            int[] childColors,
            @javax.annotation.Nullable int[] childSubBoxes,
            int bx,
            int by,
            int bz,
            int dyCount,
            int childScaleY,
            int parentScaleY
    ) {
        if (parentScaleY <= 1) {
            return 0;
        }
        int maxTopBlocks = 0;
        for (int dz = 0; dz < 2; dz++) {
            int zOff = (bz + dz) << 4;
            for (int dx = 0; dx < 2; dx++) {
                int xzOff = zOff | (bx + dx);
                for (int dy = dyCount - 1; dy >= 0; dy--) {
                    int idx = ((by + dy) << 8) | xzOff;
                    int c = childColors[idx];
                    if (c == 0 || c == LodSection.SOLID_INTERIOR_SENTINEL) {
                        continue;
                    }
                    int a = (c >>> 24) & 0xFF;
                    if (LodSection.baseShapeTag(a) == LodSection.TAG_CROSS) {
                        continue;
                    }
                    if (a == LodSection.TAG_WATER) {
                        int childTop = (childSubBoxes != null && childScaleY > 1)
                                ? LodSection.decodeWaterTopBlocks(childSubBoxes[idx], childScaleY)
                                : childScaleY;
                        int topInParent = dy * childScaleY + childTop;
                        if (topInParent > maxTopBlocks) {
                            maxTopBlocks = topInParent;
                        }
                    }
                    break;
                }
            }
        }
        return LodSection.encodeWaterTopSubBox(maxTopBlocks, parentScaleY);
    }

    static byte downsampleBlockLightBoxArray(
            byte[] childBlockLights,
            int bx,
            int by,
            int bz,
            int dyCount
    ) {
        int maxBl = 0;
        for (int dy = 0; dy < dyCount; dy++) {
            int yBase = ((by + dy) << 8) | bx;
            for (int dz = 0; dz < 2; dz++) {
                int i0 = yBase | ((bz + dz) << 4);
                int bl0 = childBlockLights[i0] & 0xFF;
                int bl1 = childBlockLights[i0 | 1] & 0xFF;
                if (bl0 > maxBl) maxBl = bl0;
                if (bl1 > maxBl) maxBl = bl1;
            }
        }
        return (byte) maxBl;
    }

    static byte downsampleSkyLightBoxArray(
            int[] childColors,
            byte[] childSkyLights,
            int downsampledColor,
            int bx,
            int by,
            int bz,
            int dyCount
    ) {
        if (LodSkyLightSolver.getColorLightAttenuation(downsampledColor) >= 15) {
            return 0;
        }
        int sum = 0;
        int count = 0;
        for (int dy = 0; dy < dyCount; dy++) {
            int yBase = ((by + dy) << 8) | bx;
            for (int dz = 0; dz < 2; dz++) {
                int i0 = yBase | ((bz + dz) << 4);
                for (int dx = 0; dx < 2; dx++) {
                    int idx = i0 | dx;
                    if (LodSkyLightSolver.getColorLightAttenuation(childColors[idx]) < 15) {
                        sum += childSkyLights[idx] & 0xFF;
                        count++;
                    }
                }
            }
        }
        if (count == 0) {
            return 0;
        }
        return (byte) Math.max(0, Math.min(15, (sum + (count >> 1)) / count));
    }

    static long downsampleUvBoxArray(int[] childColors, long[] childUvs, int bx, int by, int bz, int dyCount) {
        return downsampleUvBoxArrayForTag(childColors, childUvs, bx, by, bz, dyCount, -1);
    }

    public static long downsampleUvBoxArrayForTag(
            int[] childColors,
            long[] childUvs,
            int bx,
            int by,
            int bz,
            int dyCount,
            int resolvedTag
    ) {
        long[] candidates = UV_VOTE_SCRATCH.get();
        int opaqueN = 0;
        long fallbackUv = 0L;
        boolean foliageOnly = (resolvedTag == LodSection.TAG_FOLIAGE_OPAQUE);
        boolean excludeWood = (resolvedTag >= 0 && resolvedTag != LodSection.TAG_LOG_OPAQUE);
        boolean waterOnly = (resolvedTag == LodSection.TAG_WATER);
        boolean excludeWater = (resolvedTag >= 0 && resolvedTag != LodSection.TAG_WATER);
        for (int dy = dyCount - 1; dy >= 0; dy--) {
            int yBase = ((by + dy) << 8) | bx;
            for (int dz = 0; dz < 2; dz++) {
                int i0 = yBase | ((bz + dz) << 4);
                for (int dx = 0; dx < 2; dx++) {
                    int idx = i0 | dx;
                    int c = childColors[idx];
                    if (c == 0) {
                        continue;
                    }
                    int a = (c >>> 24) & 0xFF;
                    if (LodSection.baseShapeTag(a) == LodSection.TAG_CROSS) {
                        continue;
                    }
                    if (foliageOnly && a != LodSection.TAG_FOLIAGE_OPAQUE) {
                        continue;
                    }
                    if (waterOnly && a != LodSection.TAG_WATER) {
                        continue;
                    }
                    if (excludeWood && a == LodSection.TAG_LOG_OPAQUE) {
                        continue;
                    }
                    if (excludeWater && a == LodSection.TAG_WATER) {
                        continue;
                    }
                    long uv = childUvs[idx];
                    if (uv != 0L) {
                        if (a >= 0xF0) {
                            candidates[opaqueN++] = uv;
                        } else if (fallbackUv == 0L) {
                            fallbackUv = uv;
                        }
                    }
                }
            }
            if (opaqueN > 0) {
                break;
            }
        }
        if (opaqueN == 0) {
            return (foliageOnly || waterOnly) ? 0L : fallbackUv;
        }
        if (opaqueN == 1) {
            return candidates[0];
        }
        long bestUv = candidates[0];
        int bestVotes = 1;
        for (int i = 0; i < opaqueN; i++) {
            long u = candidates[i];
            int votes = 0;
            for (int j = 0; j < opaqueN; j++) {
                if (candidates[j] == u) {
                    votes++;
                }
            }
            if (votes > bestVotes) {
                bestVotes = votes;
                bestUv = u;
            }
        }
        return bestUv;
    }

    static boolean isUndergroundCaveVoxel(
            int x, int y, int z, int wy, int idx, int col, boolean belowNonOccluding,
            boolean[] opaqueMask, int[] caveSolidCover, int[] caveSurfaceRoofY, boolean[] passedCaveRoof
    ) {
        if (passedCaveRoof[col]) {
            return true;
        }
        int roofY = caveSurfaceRoofY[col];
        if (roofY != Integer.MIN_VALUE && wy <= roofY - 2 && caveSolidCover[col] >= 2) {
            if (belowNonOccluding) {
                return true; // Ceiling underside (including y == 0 section boundaries) above an underground void
            }
            if ((x > 0 && !opaqueMask[idx - 1] && (passedCaveRoof[col - 1] || caveSolidCover[col - 1] >= 2))
                    || (x < 15 && !opaqueMask[idx + 1] && (passedCaveRoof[col + 1] || caveSolidCover[col + 1] >= 2))
                    || (z > 0 && !opaqueMask[idx - 16] && (passedCaveRoof[col - 16] || caveSolidCover[col - 16] >= 2))
                    || (z < 15 && !opaqueMask[idx + 16] && (passedCaveRoof[col + 16] || caveSolidCover[col + 16] >= 2))) {
                return true; // Interior cave wall facing covered cavern air
            }
        }
        return false;
    }
}

