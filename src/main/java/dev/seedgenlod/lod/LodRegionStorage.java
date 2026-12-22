package dev.seedgenlod.lod;

import dev.seedgenlod.SeedgenLodMod;
import net.neoforged.fml.loading.FMLPaths;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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
    public static final int FORMAT_VERSION = 44;
    private static final int REGION_CHUNKS_SHIFT = 5; // 32 chunks = 512 blocks
    private static final int MAX_OPEN_REGIONS = 48;
    private static final int MAX_EVICTION_RETRIES = 64;
    private static final long COMPACTION_MIN_DEAD_BYTES = 256L * 1024L;

    private final Path baseDir;
    private final Path regionsDir;
    private volatile long expectedContentStamp = 0L;
    private volatile boolean closed = false;

    private final Object regionsLock = new Object();
    private final LinkedHashMap<Long, LodRegionFile> openRegions = new LinkedHashMap<>(32, 0.75f, true);
    private final Map<LodRegionFile, List<LodSection>> pendingDirtySections = new ConcurrentHashMap<>();
    private final AtomicLong compactionCount = new AtomicLong(0L);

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
        if (closed) {
            return false;
        }
        Path path = getRegionFilePath(lodLevel, sx, sz);
        if (!Files.exists(path)) {
            return false;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        for (int attempt = 0; attempt < MAX_EVICTION_RETRIES && !closed; attempt++) {
            LodRegionFile region = getOrOpenRegion(lodLevel, sx, sz, false);
            if (region == null) {
                return false;
            }
            synchronized (region) {
                if (region.evicted) {
                    continue;
                }
                return region.toc.containsKey(colKey);
            }
        }
        return false;
    }

    public void deleteColumn(int lodLevel, int sx, int sz) {
        deleteColumn(lodLevel, sx, sz, false);
    }

    public void deleteColumnDeferred(int lodLevel, int sx, int sz) {
        deleteColumn(lodLevel, sx, sz, true);
    }

    private void deleteColumn(int lodLevel, int sx, int sz, boolean deferTocFlush) {
        if (closed) {
            return;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        for (int attempt = 0; attempt < MAX_EVICTION_RETRIES && !closed; attempt++) {
            LodRegionFile region = getOrOpenRegion(lodLevel, sx, sz, false);
            if (region == null) {
                return;
            }
            synchronized (region) {
                if (region.evicted) {
                    continue;
                }
                if (region.channel == null || !region.channel.isOpen()) {
                    return;
                }
                LodRegionFile.TocEntry removed = region.toc.remove(colKey);
                if (removed == null) {
                    return;
                }
                if (removed.compressedLen > 0) {
                    region.liveBytes = Math.max(0L, region.liveBytes - removed.compressedLen);
                    region.deadBytes += removed.compressedLen;
                }
                if (deferTocFlush) {
                    region.tocDirty = true;
                    return;
                }
                try {
                    region.flushTocAndHeader();
                    maybeCompactRegionLocked(region);
                } catch (IOException e) {
                    SeedgenLodMod.LOGGER.debug("Failed to delete LOD column ({}, {}, {}) from region", lodLevel, sx, sz, e);
                }
                return;
            }
        }
    }

    public void saveColumn(int lodLevel, int sx, int sz, List<LodSection> sections) {
        saveColumn(lodLevel, sx, sz, sections, false);
    }

    public void saveColumnDeferred(int lodLevel, int sx, int sz, List<LodSection> sections) {
        saveColumn(lodLevel, sx, sz, sections, true);
    }

    private void saveColumn(int lodLevel, int sx, int sz, List<LodSection> sections, boolean deferTocFlush) {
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
        saveColumn(lodLevel, sx, sz, sections, origin, rev, deferTocFlush);
    }

    public void saveColumn(int lodLevel, int sx, int sz, List<LodSection> sections, byte originFlags, long revision) {
        saveColumn(lodLevel, sx, sz, sections, originFlags, revision, false);
    }

    public void saveColumn(
            int lodLevel,
            int sx,
            int sz,
            List<LodSection> sections,
            byte originFlags,
            long revision,
            boolean deferTocFlush
    ) {
        if (closed) {
            return;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        try {
            if (sections.isEmpty()) {
                for (int attempt = 0; attempt < MAX_EVICTION_RETRIES && !closed; attempt++) {
                    LodRegionFile region = getOrOpenRegion(lodLevel, sx, sz, true);
                    if (region == null) {
                        return;
                    }
                    synchronized (region) {
                        if (region.evicted) {
                            continue;
                        }
                        if (region.channel == null || !region.channel.isOpen()) {
                            return;
                        }
                        LodRegionFile.TocEntry old = region.toc.get(colKey);
                        if (old != null && old.compressedLen > 0) {
                            region.liveBytes = Math.max(0L, region.liveBytes - old.compressedLen);
                            region.deadBytes += old.compressedLen;
                        }
                        region.toc.put(colKey, new LodRegionFile.TocEntry(
                                colKey, -1L, 0, 0, 0, revision, originFlags, (byte) LodRegionFile.ENTRY_FLAG_EMPTY));
                        if (deferTocFlush) {
                            region.tocDirty = true;
                        } else {
                            region.flushTocAndHeader();
                            maybeCompactRegionLocked(region);
                        }
                        return;
                    }
                }
                return;
            }

            byte[] rawPayload = LodColumnCodec.serializeColumnSections(sections);
            int rawCrc = LodColumnCodec.crc32(rawPayload);
            boolean useDict = LodColumnCodec.hasSharedDict();
            byte[] compressed = LodColumnCodec.compressPayload(rawPayload, useDict);
            byte eFlags = (byte) (useDict ? LodRegionFile.ENTRY_FLAG_USED_DICT : 0);

            for (int attempt = 0; attempt < MAX_EVICTION_RETRIES && !closed; attempt++) {
                LodRegionFile region = getOrOpenRegion(lodLevel, sx, sz, true);
                if (region == null) {
                    return;
                }
                synchronized (region) {
                    if (region.evicted) {
                        continue;
                    }
                    if (region.channel == null || !region.channel.isOpen()) {
                        return;
                    }
                    long writeOffset = Math.max(LodRegionFile.HEADER_BYTES, region.dataEnd);
                    LodRegionFile.writeFully(region.channel, ByteBuffer.wrap(compressed), writeOffset);
                    LodRegionFile.TocEntry prev = region.toc.put(
                            colKey,
                            new LodRegionFile.TocEntry(
                                    colKey, writeOffset, compressed.length, rawPayload.length, rawCrc, revision, originFlags, eFlags)
                    );
                    if (prev != null && prev.compressedLen > 0) {
                        region.liveBytes = Math.max(0L, region.liveBytes - prev.compressedLen);
                        region.deadBytes += prev.compressedLen;
                    }
                    region.liveBytes += compressed.length;
                    region.dataEnd = writeOffset + compressed.length;
                    if (deferTocFlush) {
                        region.tocDirty = true;
                        pendingDirtySections.computeIfAbsent(region, k -> new ArrayList<>()).addAll(sections);
                    } else {
                        region.flushTocAndHeader();
                        clearPendingDirtySectionsLocked(region);
                        for (LodSection sec : sections) {
                            sec.clearDirtyDisk();
                        }
                        maybeCompactRegionLocked(region);
                    }
                    return;
                }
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
        if (closed) {
            return null;
        }
        Path path = getRegionFilePath(lodLevel, sx, sz);
        if (!Files.exists(path)) {
            return null;
        }
        long colKey = LodWorldPyramid.packKey(lodLevel, sx, 0, sz);
        byte[] compressed = null;
        LodRegionFile.TocEntry entry = null;
        boolean readOk = false;
        for (int attempt = 0; attempt < MAX_EVICTION_RETRIES && !closed; attempt++) {
            LodRegionFile region = getOrOpenRegion(lodLevel, sx, sz, false);
            if (region == null) {
                return null;
            }
            synchronized (region) {
                if (region.evicted) {
                    continue;
                }
                entry = region.toc.get(colKey);
                if (entry == null) {
                    return null;
                }
                if ((entry.entryFlags & LodRegionFile.ENTRY_FLAG_EMPTY) != 0) {
                    return new LoadedColumn(Collections.emptyList(), entry.originFlags, entry.revision);
                }
                if (entry.compressedLen <= 0 || entry.uncompressedLen <= 0
                        || entry.uncompressedLen > LodColumnCodec.MAX_UNCOMPRESSED_RECORD_BYTES) {
                    return null;
                }
                if (region.channel == null || !region.channel.isOpen()) {
                    return null;
                }
                compressed = new byte[entry.compressedLen];
                try {
                    LodRegionFile.readFully(region.channel, ByteBuffer.wrap(compressed), entry.dataOffset);
                    readOk = true;
                    break;
                } catch (IOException e) {
                    SeedgenLodMod.LOGGER.debug("Failed to read LOD column ({}, {}, {}) from region", lodLevel, sx, sz, e);
                    return null;
                }
            }
        }
        if (!readOk || compressed == null || entry == null) {
            return null;
        }

        try {
            byte[] rawPayload = LodColumnCodec.decompressPayload(
                    compressed, entry.uncompressedLen, (entry.entryFlags & LodRegionFile.ENTRY_FLAG_USED_DICT) != 0);
            if (rawPayload == null || LodColumnCodec.crc32(rawPayload) != entry.crc32) {
                SeedgenLodMod.LOGGER.debug("CRC mismatch loading LOD column ({}, {}, {})", lodLevel, sx, sz);
                return null;
            }
            List<LodSection> sections = LodColumnCodec.deserializeColumnSections(
                    rawPayload, lodLevel, sx, sz, targetPool, entry.originFlags, entry.revision);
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
        return compactionCount.get();
    }

    public void flushPendingTocs() {
        if (closed) {
            return;
        }
        List<LodRegionFile> snapshot;
        synchronized (regionsLock) {
            if (openRegions.isEmpty()) {
                return;
            }
            snapshot = new java.util.ArrayList<>(openRegions.values());
        }
        for (LodRegionFile region : snapshot) {
            synchronized (region) {
                if (!region.evicted) {
                    flushIfDirtyLocked(region);
                }
            }
        }
    }

    public void flushAll() {
        synchronized (regionsLock) {
            for (LodRegionFile region : openRegions.values()) {
                synchronized (region) {
                    if (region.evicted) {
                        continue;
                    }
                    flushIfDirtyLocked(region);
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
        closed = true;
        synchronized (regionsLock) {
            closeOpenRegionsLocked();
        }
    }

    private void closeOpenRegionsLocked() {
        for (LodRegionFile region : openRegions.values()) {
            synchronized (region) {
                flushIfDirtyLocked(region);
                pendingDirtySections.remove(region);
                region.evicted = true;
                region.closeQuietly();
            }
        }
        openRegions.clear();
        pendingDirtySections.clear();
    }

    private void clearPendingDirtySectionsLocked(LodRegionFile region) {
        List<LodSection> pending = pendingDirtySections.remove(region);
        if (pending != null) {
            for (LodSection sec : pending) {
                sec.clearDirtyDisk();
            }
        }
    }

    private void flushIfDirtyLocked(LodRegionFile region) {
        if (!region.tocDirty) {
            return;
        }
        try {
            if (region.channel != null && region.channel.isOpen()) {
                region.flushTocAndHeader();
                clearPendingDirtySectionsLocked(region);
                maybeCompactRegionLocked(region);
            }
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.debug("Failed to flush pending TOC for region {}", region.path, e);
        }
    }

    @Nullable
    private LodRegionFile getOrOpenRegion(int lodLevel, int sx, int sz, boolean createIfMissing) {
        long rKey = regionKey(lodLevel, sx, sz);
        synchronized (regionsLock) {
            if (closed) {
                return null;
            }
            LodRegionFile cached = openRegions.get(rKey);
            if (cached != null) {
                if (cached.contentStamp == this.expectedContentStamp || (this.expectedContentStamp == 0L)) {
                    return cached;
                }
                openRegions.remove(rKey);
                synchronized (cached) {
                    flushIfDirtyLocked(cached);
                    pendingDirtySections.remove(cached);
                    cached.evicted = true;
                    cached.closeQuietly();
                }
            }

            Path path = getRegionFilePath(lodLevel, sx, sz);
            if (!createIfMissing && !Files.exists(path)) {
                return null;
            }
            while (openRegions.size() >= MAX_OPEN_REGIONS) {
                Iterator<Map.Entry<Long, LodRegionFile>> it = openRegions.entrySet().iterator();
                if (!it.hasNext()) break;
                Map.Entry<Long, LodRegionFile> eldest = it.next();
                it.remove();
                synchronized (eldest.getValue()) {
                    flushIfDirtyLocked(eldest.getValue());
                    pendingDirtySections.remove(eldest.getValue());
                    eldest.getValue().evicted = true;
                    eldest.getValue().closeQuietly();
                }
            }

            try {
                Files.createDirectories(regionsDir);
                LodRegionFile rc = LodRegionFile.open(path, expectedContentStamp, createIfMissing);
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

    private void maybeCompactRegionLocked(LodRegionFile region) throws IOException {
        if (region.deadBytes < COMPACTION_MIN_DEAD_BYTES) {
            return;
        }
        if (region.deadBytes * 4L <= Math.max(1L, region.liveBytes)) {
            return;
        }
        region.compact();
        compactionCount.incrementAndGet();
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
}
