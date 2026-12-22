package dev.seedgenlod.lod;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;

import javax.annotation.Nullable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Paletted column binary serialization, Zstd dictionary training/compression, and CRC32
 * verification used by {@link LodRegionStorage}.
 */
final class LodColumnCodec {
    static final int ZSTD_LEVEL = 4;
    static final int MAX_UNCOMPRESSED_RECORD_BYTES = 16 * 1024 * 1024;

    @Nullable
    private static final byte[] SHARED_DICT_BYTES = buildDeterministicDictionary();
    @Nullable
    private static final ZstdDictCompress SHARED_DICT_COMPRESS =
            SHARED_DICT_BYTES != null ? new ZstdDictCompress(SHARED_DICT_BYTES, ZSTD_LEVEL) : null;

    private LodColumnCodec() {
    }

    static boolean hasSharedDict() {
        return SHARED_DICT_COMPRESS != null;
    }

    static byte[] compressPayload(byte[] raw, boolean useDict) {
        if (useDict && SHARED_DICT_COMPRESS != null) {
            long bound = Zstd.compressBound(raw.length);
            byte[] dst = new byte[(int) bound];
            long len = Zstd.compress(dst, raw, SHARED_DICT_COMPRESS);
            if (!Zstd.isError(len)) {
                return Arrays.copyOf(dst, (int) len);
            }
        }
        return Zstd.compress(raw, ZSTD_LEVEL);
    }

    @Nullable
    static byte[] decompressPayload(byte[] compressed, int expectedLen, boolean usedDict) {
        byte[] dst = new byte[expectedLen];
        if (usedDict) {
            if (SHARED_DICT_BYTES == null) {
                return null;
            }
            long res = Zstd.decompress(dst, compressed, SHARED_DICT_BYTES);
            if (!Zstd.isError(res) && (int) res == expectedLen) {
                return dst;
            }
            return null;
        }
        long res = Zstd.decompress(dst, compressed);
        if (Zstd.isError(res) || (int) res != expectedLen) {
            return null;
        }
        return dst;
    }

    /**
     * Compact paletted serialization of all sections inside one LOD column.
     * Typically 10-30x smaller than raw 49KB voxel arrays even before Zstd compression.
     */
    static byte[] serializeColumnSections(List<LodSection> sections) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(512, sections.size() * 1024));
        DataOutputStream out = new DataOutputStream(baos);
        out.writeShort(sections.size());

        int[] secColors = new int[LodSection.VOLUME];
        long[] secUvs = new long[LodSection.VOLUME];
        int[] secSubBoxes = new int[LodSection.VOLUME];
        int[] secBlockIds = new int[LodSection.VOLUME];

        int[] palColors = new int[256];
        long[] palUvs = new long[256];
        int[] palSubs = new int[256];
        int[] palBids = new int[256];
        short[] idxGrid = new short[LodSection.VOLUME];

        for (LodSection sec : sections) {
            boolean hasSub;
            boolean hasBid;
            int[] curveQuads;
            int skyMode;
            byte[] skyPacked;
            byte[] blockLightPacked;
            byte[] refinedBytes = new byte[32];
            synchronized (sec) {
                hasSub = sec.hasSubBoxes();
                hasBid = sec.hasBlockIds();
                curveQuads = sec.getCurveModelQuads();
                skyMode = sec.getSkyLightMode();
                skyPacked = (skyMode == -2) ? sec.copyPackedSkyLights() : null;
                blockLightPacked = sec.copyPackedBlockLights();
                Arrays.fill(secUvs, 0L);
                if (hasSub) Arrays.fill(secSubBoxes, 0);
                if (hasBid) Arrays.fill(secBlockIds, 0);
                sec.extractToScratch(
                        secColors, secUvs,
                        hasSub ? secSubBoxes : null,
                        hasBid ? secBlockIds : null
                );
            }

            // Build section-level canonical palette (entry 0 reserved for air only when present)
            int palSize = 0;
            Map<Long, Integer> lookup = new HashMap<>(64);
            for (int i = 0; i < LodSection.VOLUME; i++) {
                int c = secColors[i];
                long uv = c != 0 ? secUvs[i] : 0L;
                int sb = (c != 0 && hasSub) ? secSubBoxes[i] : 0;
                int bid = (c != 0 && hasBid) ? secBlockIds[i] : 0;

                long k = mixEntryKey(c, uv, sb, bid);
                Integer found = lookup.get(k);
                int pIdx = -1;
                if (found != null) {
                    int candidate = found;
                    if (palColors[candidate] == c && palUvs[candidate] == uv
                            && palSubs[candidate] == sb && palBids[candidate] == bid) {
                        pIdx = candidate;
                    }
                }
                if (pIdx < 0) {
                    // Linear probe fallback on rare 64-bit hash collision
                    for (int p = 0; p < palSize; p++) {
                        if (palColors[p] == c && palUvs[p] == uv && palSubs[p] == sb && palBids[p] == bid) {
                            pIdx = p;
                            break;
                        }
                    }
                }
                if (pIdx < 0) {
                    pIdx = palSize++;
                    if (pIdx >= palColors.length) {
                        int nextCap = palColors.length * 2;
                        palColors = Arrays.copyOf(palColors, nextCap);
                        palUvs = Arrays.copyOf(palUvs, nextCap);
                        palSubs = Arrays.copyOf(palSubs, nextCap);
                        palBids = Arrays.copyOf(palBids, nextCap);
                    }
                    palColors[pIdx] = c;
                    palUvs[pIdx] = uv;
                    palSubs[pIdx] = sb;
                    palBids[pIdx] = bid;
                    lookup.putIfAbsent(k, pIdx);
                }
                idxGrid[i] = (short) pIdx;
            }

            boolean hasUniformSky = skyMode >= 0 && skyMode <= 15;
            boolean hasSkyArray = skyMode == -2 && skyPacked != null && skyPacked.length == LodSection.SKY_LIGHT_PACKED_BYTES;
            boolean hasBlockLightArray = blockLightPacked != null && blockLightPacked.length == LodSection.BLOCK_LIGHT_PACKED_BYTES;
            int secFlags = (hasSub ? 1 : 0)
                    | (hasBid ? 2 : 0)
                    | ((curveQuads != null && curveQuads.length > 0) ? 4 : 0)
                    | (hasUniformSky ? 8 : 0)
                    | (hasSkyArray ? 16 : 0)
                    | (hasBlockLightArray ? 32 : 0);
            out.writeShort(sec.sy);
            out.writeByte(secFlags);
            out.writeShort(palSize);
            for (int p = 0; p < palSize; p++) {
                out.writeInt(palColors[p]);
                out.writeLong(palUvs[p]);
                if (hasSub) out.writeInt(palSubs[p]);
                if (hasBid) out.writeInt(palBids[p]);
            }

            int bpv;
            if (palSize <= 1) bpv = 0;
            else if (palSize <= 16) bpv = 4;
            else if (palSize <= 256) bpv = 8;
            else bpv = 16;
            out.writeByte(bpv);

            if (bpv == 4) {
                byte[] packed = new byte[LodSection.VOLUME / 2];
                for (int i = 0; i < LodSection.VOLUME; i += 2) {
                    packed[i >>> 1] = (byte) ((idxGrid[i] & 0xF) | ((idxGrid[i + 1] & 0xF) << 4));
                }
                out.write(packed);
            } else if (bpv == 8) {
                byte[] packed = new byte[LodSection.VOLUME];
                for (int i = 0; i < LodSection.VOLUME; i++) {
                    packed[i] = (byte) idxGrid[i];
                }
                out.write(packed);
            } else if (bpv == 16) {
                for (int i = 0; i < LodSection.VOLUME; i++) {
                    out.writeShort(idxGrid[i]);
                }
            }

            // Preserve column refinement flags cleanly across reloads
            for (int z = 0; z < LodSection.SIZE; z++) {
                for (int x = 0; x < LodSection.SIZE; x++) {
                    if (sec.isColumnRefined(x, z)) {
                        int bit = (z << 4) | x;
                        refinedBytes[bit >>> 3] |= (byte) (1 << (bit & 7));
                    }
                }
            }
            out.write(refinedBytes);

            if ((secFlags & 4) != 0) {
                out.writeInt(curveQuads.length);
                for (int q : curveQuads) {
                    out.writeInt(q);
                }
            }
            if (hasUniformSky) {
                out.writeByte(skyMode);
            } else if (hasSkyArray) {
                out.write(skyPacked);
            }
            if (hasBlockLightArray) {
                out.write(blockLightPacked);
            }
        }
        out.flush();
        return baos.toByteArray();
    }

    @Nullable
    static List<LodSection> deserializeColumnSections(
            byte[] rawPayload,
            int lodLevel,
            int sx,
            int sz,
            SvdagBrickPool pool,
            byte originFlags,
            long revision
    ) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(rawPayload));
        int count = in.readUnsignedShort();
        if (count > 512) {
            return null;
        }
        if (count == 0) {
            return Collections.emptyList();
        }

        int[] secColors = new int[LodSection.VOLUME];
        long[] secUvs = new long[LodSection.VOLUME];
        int[] secSubBoxes = new int[LodSection.VOLUME];
        int[] secBlockIds = new int[LodSection.VOLUME];
        byte[] refinedBytes = new byte[32];

        List<LodSection> loaded = new ArrayList<>(count);
        boolean ok = false;
        try {
            for (int i = 0; i < count; i++) {
                int sy = in.readShort();
                int secFlags = in.readUnsignedByte();
                boolean hasSub = (secFlags & 1) != 0;
                boolean hasBid = (secFlags & 2) != 0;
                boolean hasCurve = (secFlags & 4) != 0;
                boolean hasUniformSky = (secFlags & 8) != 0;
                boolean hasSkyArray = (secFlags & 16) != 0;
                boolean hasBlockLightArray = (secFlags & 32) != 0;

                int palSize = in.readUnsignedShort();
                if (palSize <= 0 || palSize > LodSection.VOLUME) {
                    return null;
                }
                int[] palColors = new int[palSize];
                long[] palUvs = new long[palSize];
                int[] palSubs = hasSub ? new int[palSize] : null;
                int[] palBids = hasBid ? new int[palSize] : null;
                for (int p = 0; p < palSize; p++) {
                    palColors[p] = in.readInt();
                    palUvs[p] = in.readLong();
                    if (hasSub) palSubs[p] = in.readInt();
                    if (hasBid) palBids[p] = in.readInt();
                }

                int bpv = in.readUnsignedByte();
                if (bpv == 0) {
                    Arrays.fill(secColors, palColors[0]);
                    Arrays.fill(secUvs, palUvs[0]);
                    if (hasSub) Arrays.fill(secSubBoxes, palSubs[0]);
                    if (hasBid) Arrays.fill(secBlockIds, palBids[0]);
                } else if (bpv == 4) {
                    byte[] packed = in.readNBytes(LodSection.VOLUME / 2);
                    if (packed.length != LodSection.VOLUME / 2) return null;
                    for (int j = 0; j < LodSection.VOLUME; j += 2) {
                        int b = packed[j >>> 1] & 0xFF;
                        int p0 = b & 0xF;
                        int p1 = (b >>> 4) & 0xF;
                        if (p0 < 0 || p0 >= palSize || p1 < 0 || p1 >= palSize) {
                            return null;
                        }
                        secColors[j] = palColors[p0];
                        secUvs[j] = palUvs[p0];
                        if (hasSub) secSubBoxes[j] = palSubs[p0];
                        if (hasBid) secBlockIds[j] = palBids[p0];
                        secColors[j + 1] = palColors[p1];
                        secUvs[j + 1] = palUvs[p1];
                        if (hasSub) secSubBoxes[j + 1] = palSubs[p1];
                        if (hasBid) secBlockIds[j + 1] = palBids[p1];
                    }
                } else if (bpv == 8) {
                    byte[] packed = in.readNBytes(LodSection.VOLUME);
                    if (packed.length != LodSection.VOLUME) return null;
                    for (int j = 0; j < LodSection.VOLUME; j++) {
                        int p = packed[j] & 0xFF;
                        if (p < 0 || p >= palSize) {
                            return null;
                        }
                        secColors[j] = palColors[p];
                        secUvs[j] = palUvs[p];
                        if (hasSub) secSubBoxes[j] = palSubs[p];
                        if (hasBid) secBlockIds[j] = palBids[p];
                    }
                } else if (bpv == 16) {
                    for (int j = 0; j < LodSection.VOLUME; j++) {
                        int p = in.readUnsignedShort();
                        if (p < 0 || p >= palSize) {
                            return null;
                        }
                        secColors[j] = palColors[p];
                        secUvs[j] = palUvs[p];
                        if (hasSub) secSubBoxes[j] = palSubs[p];
                        if (hasBid) secBlockIds[j] = palBids[p];
                    }
                } else {
                    return null;
                }

                if (in.readNBytes(refinedBytes, 0, 32) != 32) {
                    return null;
                }

                int[] curveQuads = null;
                if (hasCurve) {
                    int curveCount = in.readInt();
                    if (curveCount < 0 || curveCount > 1_048_576) {
                        return null;
                    }
                    curveQuads = new int[curveCount];
                    for (int c = 0; c < curveCount; c++) {
                        curveQuads[c] = in.readInt();
                    }
                }

                int skyMode = -1;
                byte[] skyPacked = null;
                if (hasUniformSky) {
                    skyMode = in.readUnsignedByte() & 0xF;
                } else if (hasSkyArray) {
                    skyPacked = in.readNBytes(LodSection.SKY_LIGHT_PACKED_BYTES);
                    if (skyPacked.length != LodSection.SKY_LIGHT_PACKED_BYTES) {
                        return null;
                    }
                    skyMode = -2;
                }
                byte[] blockLightPacked = null;
                if (hasBlockLightArray) {
                    blockLightPacked = in.readNBytes(LodSection.BLOCK_LIGHT_PACKED_BYTES);
                    if (blockLightPacked.length != LodSection.BLOCK_LIGHT_PACKED_BYTES) {
                        return null;
                    }
                }

                LodSection sec = new LodSection(pool, lodLevel, sx, sy, sz);
                loaded.add(sec);
                sec.fillFromArray(
                        secColors, secUvs,
                        hasSub ? secSubBoxes : null,
                        hasBid ? secBlockIds : null
                );
                if (skyMode != -1) {
                    sec.setPackedSkyLightState(skyMode, skyPacked);
                }
                if (blockLightPacked != null) {
                    sec.setPackedBlockLightState(blockLightPacked);
                }
                for (int z = 0; z < LodSection.SIZE; z++) {
                    for (int x = 0; x < LodSection.SIZE; x++) {
                        int bit = (z << 4) | x;
                        if ((refinedBytes[bit >>> 3] & (1 << (bit & 7))) != 0) {
                            sec.markColumnRefined(x, z);
                        }
                    }
                }
                if (curveQuads != null) {
                    sec.setCurveModelQuads(curveQuads);
                }
                sec.setOriginFlags(originFlags);
                sec.setRevision(revision);
                sec.clearDirtyDisk();
            }
            ok = true;
            return loaded;
        } finally {
            if (!ok) {
                for (LodSection s : loaded) {
                    s.close();
                }
            }
        }
    }

    static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return (int) crc.getValue();
    }

    private static long mixEntryKey(int c, long uv, int sb, int bid) {
        long h = (c * 0x9E3779B97F4A7C15L) ^ uv;
        h = (h * 0xBF58476D1CE4E5B9L) ^ ((long) sb << 32) ^ (bid & 0xFFFFFFFFL);
        return h ^ (h >>> 31);
    }

    @Nullable
    private static byte[] buildDeterministicDictionary() {
        try {
            byte[][] samples = new byte[24][];
            int total = 0;
            for (int k = 0; k < samples.length; k++) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(2048);
                DataOutputStream out = new DataOutputStream(baos);
                out.writeShort(4);
                for (int sy = 0; sy < 4; sy++) {
                    out.writeShort(sy);
                    out.writeByte(k % 2);
                    out.writeShort(4);
                    out.writeInt(0);
                    out.writeLong(0L);
                    if ((k % 2) != 0) out.writeInt(0);
                    out.writeInt(LodSection.SOLID_INTERIOR_SENTINEL);
                    out.writeLong(0L);
                    if ((k % 2) != 0) out.writeInt(0);
                    out.writeInt(0xFF559944 + (k << 2));
                    out.writeLong(0x0001000200030004L + k);
                    if ((k % 2) != 0) out.writeInt(0x0F0F0F00);
                    out.writeInt(0xFA3F76E4);
                    out.writeLong(0x0005000600070008L);
                    if ((k % 2) != 0) out.writeInt(0);
                    out.writeByte(4);
                    byte[] grid = new byte[LodSection.VOLUME / 2];
                    for (int i = 0; i < grid.length; i++) {
                        grid[i] = (byte) (((i + sy + k) & 3) | ((((i + 1) ^ sy) & 3) << 4));
                    }
                    out.write(grid);
                    out.write(new byte[32]);
                }
                out.flush();
                samples[k] = baos.toByteArray();
                total += samples[k].length;
            }
            if (total < 16384) {
                return null;
            }
            byte[] dictBuf = new byte[16384];
            long dictSize = Zstd.trainFromBuffer(samples, dictBuf);
            if (Zstd.isError(dictSize) || dictSize <= 0) {
                return null;
            }
            return Arrays.copyOf(dictBuf, (int) dictSize);
        } catch (Throwable t) {
            return null;
        }
    }
}

