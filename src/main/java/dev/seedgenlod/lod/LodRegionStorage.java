package dev.seedgenlod.lod;

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdDictCompress;
import com.github.luben.zstd.ZstdDictDecompress;
import dev.seedgenlod.SeedgenLodMod;
import net.neoforged.fml.loading.FMLPaths;

import javax.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Zstd-compressed packed region storage (.sreg) storing all LOD0..LOD7 columns inside 32x32-chunk
 * super-region containers (no thousands of small .slod files).
 *
 * Crash-safe append-only log + trailing compressed TOC + 64-byte header commit:
 * - New column blobs and updated TOCs are appended past the old TOC before updating the header,
 *   so an unexpected crash leaves the previous header -> TOC pointer completely intact.
 * - Background/automatic compaction reclaims dead space once fragmentation exceeds 25% (>256 KB).
 */
public final class LodRegionStorage implements AutoCloseable {
    private static final int MAGIC = 0x53524547; // "SREG"
    public static final int FORMAT_VERSION = 42;
    private static final int HEADER_BYTES = 64;
    private static final int REGION_CHUNKS_SHIFT = 5; // 32 chunks = 512 blocks
    private static final int MAX_OPEN_REGIONS = 48;
    private static final int ZSTD_LEVEL = 4;
    private static final long COMPACTION_MIN_DEAD_BYTES = 256L * 1024L;
    private static final int MAX_UNCOMPRESSED_RECORD_BYTES = 16 * 1024 * 1024;
    private static final int ENTRY_FLAG_EMPTY = 1;
    private static final int ENTRY_FLAG_USED_DICT = 2;

    @Nullable
    private static final byte[] SHARED_DICT_BYTES = buildDeterministicDictionary();
    @Nullable
    private static final ZstdDictCompress SHARED_DICT_COMPRESS =
            SHARED_DICT_BYTES != null ? new ZstdDictCompress(SHARED_DICT_BYTES, ZSTD_LEVEL) : null;
    @Nullable
    private static final ZstdDictDecompress SHARED_DICT_DECOMPRESS =
            SHARED_DICT_BYTES != null ? new ZstdDictDecompress(SHARED_DICT_BYTES) : null;

    private final Path baseDir;
    private final Path regionsDir;
    private volatile long expectedContentStamp = 0L;

    private final Object regionsLock = new Object();
    private final LinkedHashMap<Long, RegionContainer> openRegions = new LinkedHashMap<>(32, 0.75f, true);
    private long compactionCount = 0L;

    public LodRegionStorage(String worldKey, String dimensionId) {
        String safeWorld = sanitize(worldKey);
        String safeDim = sanitize(dimensionId);
        this.baseDir = FMLPaths.GAMEDIR.get()
                .resolve("seedgenlod_cache")
                .resolve(safeWorld)
                .resolve(safeDim);
        this.regionsDir = this.baseDir.resolve("regions");
    }

    public LodRegionStorage(Path baseDir) {
        this.baseDir = baseDir;
        this.regionsDir = this.baseDir.resolve("regions");
    }

    /**
     * Resolves the on-disk LOD cache directory: inside {@code <singleplayerWorldDir>/seedgenlod_cache/<dim>}
     * for local worlds, or global {@code .minecraft/seedgenlod_cache/<world>/<dim>} for multiplayer servers.
     */
    public static Path resolveDimensionCacheDir(
            @Nullable Path singleplayerWorldDir,
            String fallbackWorldKey,
            String dimensionId
    ) {
        String safeDim = sanitize(dimensionId);
        if (singleplayerWorldDir != null) {
            return singleplayerWorldDir.resolve("seedgenlod_cache").resolve(safeDim);
        }
        return FMLPaths.GAMEDIR.get()
                .resolve("seedgenlod_cache")
                .resolve(sanitize(fallbackWorldKey))
                .resolve(safeDim);
    }

    public Path getBaseDir() {
        return baseDir;
    }

    public Path getRegionFilePath(int lodLevel, int sx, int sz) {
        int rx = regionCoord(lodLevel, sx);
        int rz = regionCoord(lodLevel, sz);
        return regionsDir.resolve("r." + rx + "." + rz + ".sreg");
    }

    public static int regionCoord(int lodLevel, int sectionCoord) {
        int chunk0 = sectionCoord << lodLevel;
        return Math.floorDiv(chunk0, 1 << REGION_CHUNKS_SHIFT);
    }

    private static long regionKey(int lodLevel, int sx, int sz) {
        int rx = regionCoord(lodLevel, sx);
        int rz = regionCoord(lodLevel, sz);
        return (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
    }

    public void setExpectedContentStamp(long contentStamp) {
        synchronized (regionsLock) {
            if (this.expectedContentStamp != contentStamp) {
                this.expectedContentStamp = contentStamp;
                closeOpenRegionsLocked();
            }
        }
    }

    public long getExpectedContentStamp() {
        return expectedContentStamp;
    }

    public boolean hasColumn(int lodLevel, int sx, int sz) {
        Path path = getRegionFilePath(lodLevel, sx, sz);
        if (!Files.exists(path)) {
            return false;
        }
        RegionContainer region = getOrOpenRegion(lodLevel, sx, sz, false);
        if (region == null) {
            return false;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        synchronized (region) {
            return region.toc.containsKey(colKey);
        }
    }

    public void deleteColumn(int lodLevel, int sx, int sz) {
        RegionContainer region = getOrOpenRegion(lodLevel, sx, sz, false);
        if (region == null) {
            return;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        synchronized (region) {
            TocEntry removed = region.toc.remove(colKey);
            if (removed == null) {
                return;
            }
            if (removed.compressedLen > 0) {
                region.liveBytes = Math.max(0L, region.liveBytes - removed.compressedLen);
                region.deadBytes += removed.compressedLen;
            }
            try {
                region.flushTocAndHeader();
                maybeCompactRegionLocked(region);
            } catch (IOException e) {
                SeedgenLodMod.LOGGER.debug("Failed to delete LOD column ({}, {}, {}) from region", lodLevel, sx, sz, e);
            }
        }
    }

    public void saveColumn(int lodLevel, int sx, int sz, List<LodSection> sections) {
        byte origin = LodSection.ORIGIN_SEEDGEN;
        long rev = 0L;
        for (LodSection sec : sections) {
            synchronized (sec) {
                if (sec.getOriginFlags() > origin) {
                    origin = sec.getOriginFlags();
                }
                if (sec.getRevision() > rev) {
                    rev = sec.getRevision();
                }
            }
        }
        saveColumn(lodLevel, sx, sz, sections, origin, rev);
    }

    public void saveColumn(int lodLevel, int sx, int sz, List<LodSection> sections, byte originFlags, long revision) {
        RegionContainer region = getOrOpenRegion(lodLevel, sx, sz, true);
        if (region == null) {
            return;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        try {
            if (sections.isEmpty()) {
                synchronized (region) {
                    TocEntry old = region.toc.get(colKey);
                    if (old != null && old.compressedLen > 0) {
                        region.liveBytes = Math.max(0L, region.liveBytes - old.compressedLen);
                        region.deadBytes += old.compressedLen;
                    }
                    region.toc.put(colKey, new TocEntry(colKey, -1L, 0, 0, 0, revision, originFlags, (byte) ENTRY_FLAG_EMPTY));
                    region.flushTocAndHeader();
                    maybeCompactRegionLocked(region);
                }
                return;
            }

            byte[] rawPayload = serializeColumnSections(sections);
            int rawCrc = crc32(rawPayload);
            boolean useDict = SHARED_DICT_COMPRESS != null;
            byte[] compressed = compressPayload(rawPayload, useDict);
            byte eFlags = (byte) (useDict ? ENTRY_FLAG_USED_DICT : 0);

            synchronized (region) {
                if (region.channel == null || !region.channel.isOpen()) {
                    region.reopen(expectedContentStamp);
                }
                long writeOffset = Math.max(HEADER_BYTES, region.dataEnd);
                writeFully(region.channel, ByteBuffer.wrap(compressed), writeOffset);
                TocEntry prev = region.toc.put(
                        colKey,
                        new TocEntry(colKey, writeOffset, compressed.length, rawPayload.length, rawCrc, revision, originFlags, eFlags)
                );
                if (prev != null && prev.compressedLen > 0) {
                    region.liveBytes = Math.max(0L, region.liveBytes - prev.compressedLen);
                    region.deadBytes += prev.compressedLen;
                }
                region.liveBytes += compressed.length;
                region.dataEnd = writeOffset + compressed.length;
                region.flushTocAndHeader();
                maybeCompactRegionLocked(region);
            }
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.debug("Failed to save LOD column ({}, {}, {}) to region container", lodLevel, sx, sz, e);
        }
    }

    @Nullable
    public List<LodSection> loadColumn(int lodLevel, int sx, int sz) {
        return loadColumn(lodLevel, sx, sz, LodSection.getDefaultPool());
    }

    @Nullable
    public List<LodSection> loadColumn(int lodLevel, int sx, int sz, SvdagBrickPool targetPool) {
        LoadedColumn loaded = loadColumnWithMeta(lodLevel, sx, sz, targetPool);
        return loaded != null ? loaded.sections() : null;
    }

    @Nullable
    public LoadedColumn loadColumnWithMeta(int lodLevel, int sx, int sz, SvdagBrickPool targetPool) {
        Path path = getRegionFilePath(lodLevel, sx, sz);
        if (!Files.exists(path)) {
            return null;
        }
        RegionContainer region = getOrOpenRegion(lodLevel, sx, sz, false);
        if (region == null) {
            return null;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        byte[] compressed;
        TocEntry entry;
        synchronized (region) {
            entry = region.toc.get(colKey);
            if (entry == null) {
                return null;
            }
            if ((entry.entryFlags & ENTRY_FLAG_EMPTY) != 0) {
                return new LoadedColumn(Collections.emptyList(), entry.originFlags, entry.revision);
            }
            if (entry.compressedLen <= 0 || entry.uncompressedLen <= 0 || entry.uncompressedLen > MAX_UNCOMPRESSED_RECORD_BYTES) {
                return null;
            }
            compressed = new byte[entry.compressedLen];
            try {
                if (region.channel == null || !region.channel.isOpen()) {
                    region.reopen(expectedContentStamp);
                }
                readFully(region.channel, ByteBuffer.wrap(compressed), entry.dataOffset);
            } catch (IOException e) {
                SeedgenLodMod.LOGGER.debug("Failed to read LOD column ({}, {}, {}) from region", lodLevel, sx, sz, e);
                return null;
            }
        }

        try {
            byte[] rawPayload = decompressPayload(compressed, entry.uncompressedLen, (entry.entryFlags & ENTRY_FLAG_USED_DICT) != 0);
            if (rawPayload == null || crc32(rawPayload) != entry.crc32) {
                SeedgenLodMod.LOGGER.debug("CRC mismatch loading LOD column ({}, {}, {})", lodLevel, sx, sz);
                return null;
            }
            List<LodSection> sections = deserializeColumnSections(rawPayload, lodLevel, sx, sz, targetPool, entry.originFlags, entry.revision);
            return sections != null ? new LoadedColumn(sections, entry.originFlags, entry.revision) : null;
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.debug("Failed to decode LOD column ({}, {}, {})", lodLevel, sx, sz, e);
            return null;
        }
    }

    public int getOpenRegionCount() {
        synchronized (regionsLock) {
            return openRegions.size();
        }
    }

    public long getCompactionCount() {
        return compactionCount;
    }

    public void flushAll() {
        synchronized (regionsLock) {
            for (RegionContainer region : openRegions.values()) {
                synchronized (region) {
                    try {
                        if (region.channel != null && region.channel.isOpen()) {
                            region.channel.force(false);
                        }
                    } catch (IOException ignored) {
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (regionsLock) {
            closeOpenRegionsLocked();
        }
    }

    private void closeOpenRegionsLocked() {
        for (RegionContainer region : openRegions.values()) {
            synchronized (region) {
                region.closeQuietly();
            }
        }
        openRegions.clear();
    }

    @Nullable
    private RegionContainer getOrOpenRegion(int lodLevel, int sx, int sz, boolean createIfMissing) {
        long rKey = regionKey(lodLevel, sx, sz);
        synchronized (regionsLock) {
            RegionContainer cached = openRegions.get(rKey);
            if (cached != null) {
                if (cached.contentStamp == this.expectedContentStamp || (this.expectedContentStamp == 0L)) {
                    return cached;
                }
                openRegions.remove(rKey);
                synchronized (cached) {
                    cached.closeQuietly();
                }
            }

            Path path = getRegionFilePath(lodLevel, sx, sz);
            if (!createIfMissing && !Files.exists(path)) {
                return null;
            }
            while (openRegions.size() >= MAX_OPEN_REGIONS) {
                Iterator<Map.Entry<Long, RegionContainer>> it = openRegions.entrySet().iterator();
                if (!it.hasNext()) break;
                Map.Entry<Long, RegionContainer> eldest = it.next();
                it.remove();
                synchronized (eldest.getValue()) {
                    eldest.getValue().closeQuietly();
                }
            }

            try {
                Files.createDirectories(regionsDir);
                RegionContainer rc = RegionContainer.open(path, expectedContentStamp, createIfMissing);
                if (rc == null) {
                    return null;
                }
                openRegions.put(rKey, rc);
                return rc;
            } catch (IOException e) {
                SeedgenLodMod.LOGGER.debug("Failed to open region file {}", path, e);
                return null;
            }
        }
    }

    private void maybeCompactRegionLocked(RegionContainer region) throws IOException {
        if (region.deadBytes < COMPACTION_MIN_DEAD_BYTES) {
            return;
        }
        if (region.deadBytes * 4L <= Math.max(1L, region.liveBytes)) {
            return;
        }
        region.compact();
        compactionCount++;
    }

    private static byte[] compressPayload(byte[] raw, boolean useDict) {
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
    private static byte[] decompressPayload(byte[] compressed, int expectedLen, boolean usedDict) {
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
    private static byte[] serializeColumnSections(List<LodSection> sections) throws IOException {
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
            byte[] refinedBytes = new byte[32];
            synchronized (sec) {
                hasSub = sec.hasSubBoxes();
                hasBid = sec.hasBlockIds();
                curveQuads = sec.getCurveModelQuads();
                Arrays.fill(secUvs, 0L);
                if (hasSub) Arrays.fill(secSubBoxes, 0);
                if (hasBid) Arrays.fill(secBlockIds, 0);
                sec.extractToScratch(
                        secColors, secUvs,
                        hasSub ? secSubBoxes : null,
                        hasBid ? secBlockIds : null
                );
                sec.clearDirtyDisk();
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

            int secFlags = (hasSub ? 1 : 0)
                    | (hasBid ? 2 : 0)
                    | ((curveQuads != null && curveQuads.length > 0) ? 4 : 0);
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
        }
        out.flush();
        return baos.toByteArray();
    }

    @Nullable
    private static List<LodSection> deserializeColumnSections(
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
        if (count > 128) {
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
        for (int i = 0; i < count; i++) {
            int sy = in.readShort();
            int secFlags = in.readUnsignedByte();
            boolean hasSub = (secFlags & 1) != 0;
            boolean hasBid = (secFlags & 2) != 0;
            boolean hasCurve = (secFlags & 4) != 0;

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
                    secColors[j] = palColors[p];
                    secUvs[j] = palUvs[p];
                    if (hasSub) secSubBoxes[j] = palSubs[p];
                    if (hasBid) secBlockIds[j] = palBids[p];
                }
            } else if (bpv == 16) {
                for (int j = 0; j < LodSection.VOLUME; j++) {
                    int p = in.readUnsignedShort();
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

            LodSection sec = new LodSection(pool, lodLevel, sx, sy, sz);
            sec.fillFromArray(
                    secColors, secUvs,
                    hasSub ? secSubBoxes : null,
                    hasBid ? secBlockIds : null
            );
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
            loaded.add(sec);
        }
        return loaded;
    }

    private static long mixEntryKey(int c, long uv, int sb, int bid) {
        long h = (c * 0x9E3779B97F4A7C15L) ^ uv;
        h = (h * 0xBF58476D1CE4E5B9L) ^ ((long) sb << 32) ^ (bid & 0xFFFFFFFFL);
        return h ^ (h >>> 31);
    }

    private static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return (int) crc.getValue();
    }

    private static void writeFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long cur = pos;
        while (buf.hasRemaining()) {
            cur += ch.write(buf, cur);
        }
    }

    private static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long cur = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, cur);
            if (n < 0) {
                throw new IOException("Unexpected EOF at offset " + cur);
            }
            cur += n;
        }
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

    public static long combineContentStamp(long visualStamp, @Nullable Long worldSeed) {
        if (worldSeed == null) {
            return visualStamp;
        }
        long mixed = visualStamp ^ (worldSeed * 0x9E3779B97F4A7C15L);
        mixed ^= (mixed >>> 33);
        mixed *= 0xFF51AFD7ED558CCDL;
        mixed ^= (mixed >>> 33);
        return mixed == 0L ? 1L : mixed;
    }

    public static String sanitize(String value) {
        String clean = value.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (clean.equals(value)) {
            return clean;
        }
        long h = 0xCBF29CE484222325L;
        for (int i = 0; i < value.length(); i++) {
            h ^= value.charAt(i);
            h *= 0x100000001B3L;
        }
        if (clean.length() > 40) {
            clean = clean.substring(0, 40);
        }
        return clean + "_" + Long.toHexString(h);
    }

    public record LoadedColumn(List<LodSection> sections, byte originFlags, long revision) {
    }

    private static final class TocEntry {
        final long colKey;
        long dataOffset;
        final int compressedLen;
        final int uncompressedLen;
        final int crc32;
        final long revision;
        final byte originFlags;
        final byte entryFlags;

        TocEntry(
                long colKey,
                long dataOffset,
                int compressedLen,
                int uncompressedLen,
                int crc32,
                long revision,
                byte originFlags,
                byte entryFlags
        ) {
            this.colKey = colKey;
            this.dataOffset = dataOffset;
            this.compressedLen = compressedLen;
            this.uncompressedLen = uncompressedLen;
            this.crc32 = crc32;
            this.revision = revision;
            this.originFlags = originFlags;
            this.entryFlags = entryFlags;
        }
    }

    private static final class RegionContainer {
        final Path path;
        final long contentStamp;
        final Map<Long, TocEntry> toc = new HashMap<>(64);
        FileChannel channel;
        long dataEnd = HEADER_BYTES;
        long liveBytes = 0L;
        long deadBytes = 0L;

        private RegionContainer(Path path, long contentStamp, FileChannel channel) {
            this.path = path;
            this.contentStamp = contentStamp;
            this.channel = channel;
        }

        @Nullable
        static RegionContainer open(Path path, long expectedStamp, boolean createIfMissing) throws IOException {
            boolean existed = Files.exists(path);
            if (!existed && !createIfMissing) {
                return null;
            }
            FileChannel ch = FileChannel.open(
                    path,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            );
            RegionContainer rc = new RegionContainer(path, expectedStamp, ch);
            if (existed && ch.size() >= HEADER_BYTES) {
                if (rc.tryLoadHeaderAndToc(expectedStamp)) {
                    return rc;
                }
                if (!createIfMissing) {
                    rc.closeQuietly();
                    return null;
                }
            }
            if (!createIfMissing) {
                rc.closeQuietly();
                return null;
            }
            rc.resetEmpty(expectedStamp);
            return rc;
        }

        void reopen(long expectedStamp) throws IOException {
            closeQuietly();
            this.channel = FileChannel.open(
                    path,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            );
            if (channel.size() >= HEADER_BYTES && tryLoadHeaderAndToc(expectedStamp)) {
                return;
            }
            resetEmpty(expectedStamp);
        }

        private void resetEmpty(long stamp) throws IOException {
            toc.clear();
            dataEnd = HEADER_BYTES;
            liveBytes = 0L;
            deadBytes = 0L;
            channel.truncate(HEADER_BYTES);
            writeHeader(0L, 0, 0, 0, 0);
        }

        private boolean tryLoadHeaderAndToc(long expectedStamp) throws IOException {
            ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            readFully(channel, hdr, 0L);
            hdr.flip();
            int magic = hdr.getInt();
            int version = hdr.getInt();
            long fileStamp = hdr.getLong();
            long tocOffset = hdr.getLong();
            int tocCompLen = hdr.getInt();
            int tocRawLen = hdr.getInt();
            int tocCrc = hdr.getInt();
            long fileDataEnd = hdr.getLong();
            long fileLive = hdr.getLong();
            long fileDead = hdr.getLong();
            int flags = hdr.getInt();

            if (magic != MAGIC || version != FORMAT_VERSION) {
                return false;
            }
            if (expectedStamp != 0L && fileStamp != expectedStamp) {
                return false;
            }
            this.dataEnd = Math.max(HEADER_BYTES, fileDataEnd);
            this.liveBytes = Math.max(0L, fileLive);
            this.deadBytes = Math.max(0L, fileDead);
            toc.clear();

            if (tocOffset == 0L || tocCompLen == 0) {
                return true;
            }
            if (tocOffset < HEADER_BYTES || tocCompLen < 0 || tocRawLen <= 0 || tocRawLen > MAX_UNCOMPRESSED_RECORD_BYTES) {
                return false;
            }
            if (tocOffset + tocCompLen > channel.size()) {
                return false;
            }
            byte[] tocComp = new byte[tocCompLen];
            readFully(channel, ByteBuffer.wrap(tocComp), tocOffset);
            byte[] tocRaw = new byte[tocRawLen];
            long res = Zstd.decompress(tocRaw, tocComp);
            if (Zstd.isError(res) || (int) res != tocRawLen || crc32(tocRaw) != tocCrc) {
                return false;
            }

            ByteBuffer tb = ByteBuffer.wrap(tocRaw).order(ByteOrder.LITTLE_ENDIAN);
            int entryCount = tb.getInt();
            if (entryCount < 0 || tb.remaining() < entryCount * 38) {
                return false;
            }
            for (int i = 0; i < entryCount; i++) {
                long colKey = tb.getLong();
                long offset = tb.getLong();
                int compLen = tb.getInt();
                int rawLen = tb.getInt();
                int crc = tb.getInt();
                long rev = tb.getLong();
                byte origin = tb.get();
                byte eFlags = tb.get();
                toc.put(colKey, new TocEntry(colKey, offset, compLen, rawLen, crc, rev, origin, eFlags));
            }
            this.dataEnd = Math.max(this.dataEnd, tocOffset + tocCompLen);
            return true;
        }

        void flushTocAndHeader() throws IOException {
            if (toc.isEmpty()) {
                writeHeader(0L, 0, 0, 0, 0);
                return;
            }
            int rawLen = 4 + toc.size() * 38;
            ByteBuffer tb = ByteBuffer.allocate(rawLen).order(ByteOrder.LITTLE_ENDIAN);
            tb.putInt(toc.size());
            for (TocEntry e : toc.values()) {
                tb.putLong(e.colKey);
                tb.putLong(e.dataOffset);
                tb.putInt(e.compressedLen);
                tb.putInt(e.uncompressedLen);
                tb.putInt(e.crc32);
                tb.putLong(e.revision);
                tb.put(e.originFlags);
                tb.put(e.entryFlags);
            }
            byte[] tocRaw = tb.array();
            int tocCrc = crc32(tocRaw);
            byte[] tocComp = Zstd.compress(tocRaw, 3);
            long tocOffset = Math.max(HEADER_BYTES, dataEnd);
            writeFully(channel, ByteBuffer.wrap(tocComp), tocOffset);
            dataEnd = tocOffset + tocComp.length;
            writeHeader(tocOffset, tocComp.length, rawLen, tocCrc, 0);
        }

        private void writeHeader(long tocOffset, int tocCompLen, int tocRawLen, int tocCrc, int flags) throws IOException {
            ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            hdr.putInt(MAGIC);
            hdr.putInt(FORMAT_VERSION);
            hdr.putLong(contentStamp);
            hdr.putLong(tocOffset);
            hdr.putInt(tocCompLen);
            hdr.putInt(tocRawLen);
            hdr.putInt(tocCrc);
            hdr.putLong(dataEnd);
            hdr.putLong(liveBytes);
            hdr.putLong(deadBytes);
            hdr.putInt(flags);
            hdr.flip();
            writeFully(channel, hdr, 0L);
        }

        void compact() throws IOException {
            Path tmp = path.resolveSibling(path.getFileName().toString() + ".compact.tmp");
            Files.deleteIfExists(tmp);
            Map<Long, TocEntry> newToc = new HashMap<>(toc.size());
            long newDataEnd = HEADER_BYTES;
            long newLive = 0L;

            try (FileChannel tmpCh = FileChannel.open(
                    tmp,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING
            )) {
                tmpCh.position(HEADER_BYTES);
                for (TocEntry e : toc.values()) {
                    if ((e.entryFlags & ENTRY_FLAG_EMPTY) != 0 || e.compressedLen <= 0) {
                        newToc.put(e.colKey, new TocEntry(e.colKey, -1L, 0, 0, 0, e.revision, e.originFlags, e.entryFlags));
                        continue;
                    }
                    byte[] buf = new byte[e.compressedLen];
                    readFully(channel, ByteBuffer.wrap(buf), e.dataOffset);
                    writeFully(tmpCh, ByteBuffer.wrap(buf), newDataEnd);
                    newToc.put(e.colKey, new TocEntry(
                            e.colKey, newDataEnd, e.compressedLen, e.uncompressedLen, e.crc32, e.revision, e.originFlags, e.entryFlags
                    ));
                    newDataEnd += e.compressedLen;
                    newLive += e.compressedLen;
                }

                this.toc.clear();
                this.toc.putAll(newToc);
                this.dataEnd = newDataEnd;
                this.liveBytes = newLive;
                this.deadBytes = 0L;

                // Write TOC + header into compacted tmp file
                if (this.toc.isEmpty()) {
                    ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                    hdr.putInt(MAGIC).putInt(FORMAT_VERSION).putLong(contentStamp)
                            .putLong(0L).putInt(0).putInt(0).putInt(0)
                            .putLong(HEADER_BYTES).putLong(0L).putLong(0L).putInt(0);
                    hdr.flip();
                    writeFully(tmpCh, hdr, 0L);
                } else {
                    int rawLen = 4 + this.toc.size() * 38;
                    ByteBuffer tb = ByteBuffer.allocate(rawLen).order(ByteOrder.LITTLE_ENDIAN);
                    tb.putInt(this.toc.size());
                    for (TocEntry e : this.toc.values()) {
                        tb.putLong(e.colKey);
                        tb.putLong(e.dataOffset);
                        tb.putInt(e.compressedLen);
                        tb.putInt(e.uncompressedLen);
                        tb.putInt(e.crc32);
                        tb.putLong(e.revision);
                        tb.put(e.originFlags);
                        tb.put(e.entryFlags);
                    }
                    byte[] tocRaw = tb.array();
                    int tocCrc = crc32(tocRaw);
                    byte[] tocComp = Zstd.compress(tocRaw, 3);
                    long tocOffset = this.dataEnd;
                    writeFully(tmpCh, ByteBuffer.wrap(tocComp), tocOffset);
                    this.dataEnd = tocOffset + tocComp.length;
                    ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                    hdr.putInt(MAGIC).putInt(FORMAT_VERSION).putLong(contentStamp)
                            .putLong(tocOffset).putInt(tocComp.length).putInt(rawLen).putInt(tocCrc)
                            .putLong(this.dataEnd).putLong(this.liveBytes).putLong(0L).putInt(0);
                    hdr.flip();
                    writeFully(tmpCh, hdr, 0L);
                }
                tmpCh.force(false);
            }

            closeQuietly();
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            this.channel = FileChannel.open(
                    path,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            );
        }

        void closeQuietly() {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
                channel = null;
            }
        }
    }
}
