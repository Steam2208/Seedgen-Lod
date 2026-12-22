package dev.seedgenlod.lod;

import com.github.luben.zstd.Zstd;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/**
 * Crash-safe append-only {@code .sreg} region container file with compressed trailing TOC,
 * 64-byte atomic header commit, and background compaction.
 */
final class LodRegionFile {
    static final int MAGIC = 0x53524547; // "SREG"
    static final int HEADER_BYTES = 64;
    static final int ENTRY_FLAG_EMPTY = 1;
    static final int ENTRY_FLAG_USED_DICT = 2;

    static final class TocEntry {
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

    final Path path;
    final long contentStamp;
    final Map<Long, TocEntry> toc = new HashMap<>(64);
    FileChannel channel;
    long dataEnd = HEADER_BYTES;
    long liveBytes = 0L;
    long deadBytes = 0L;
    boolean tocDirty = false;
    boolean evicted = false;

    private LodRegionFile(Path path, long contentStamp, FileChannel channel) {
        this.path = path;
        this.contentStamp = contentStamp;
        this.channel = channel;
    }

    @Nullable
    static LodRegionFile open(Path path, long expectedStamp, boolean createIfMissing) throws IOException {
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
        LodRegionFile rc = new LodRegionFile(path, expectedStamp, ch);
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
        rc.resetEmpty();
        return rc;
    }

    void reopen(long expectedStamp) throws IOException {
        if (evicted) {
            throw new IOException("Cannot reopen evicted region file " + path);
        }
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
        resetEmpty();
    }

    private void resetEmpty() throws IOException {
        toc.clear();
        dataEnd = HEADER_BYTES;
        liveBytes = 0L;
        deadBytes = 0L;
        tocDirty = false;
        channel.truncate(HEADER_BYTES);
        writeHeaderTo(channel, 0L, 0, 0, 0, 0);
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
        hdr.getInt(); // flags

        if (magic != MAGIC || version != LodRegionStorage.FORMAT_VERSION) {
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
        if (tocOffset < HEADER_BYTES || tocCompLen < 0 || tocRawLen <= 0 || tocRawLen > LodColumnCodec.MAX_UNCOMPRESSED_RECORD_BYTES) {
            return false;
        }
        if (tocOffset + (long) tocCompLen > channel.size()) {
            return false;
        }
        byte[] tocComp = new byte[tocCompLen];
        readFully(channel, ByteBuffer.wrap(tocComp), tocOffset);
        byte[] tocRaw = new byte[tocRawLen];
        long res = Zstd.decompress(tocRaw, tocComp);
        if (Zstd.isError(res) || (int) res != tocRawLen || LodColumnCodec.crc32(tocRaw) != tocCrc) {
            return false;
        }

        ByteBuffer tb = ByteBuffer.wrap(tocRaw).order(ByteOrder.LITTLE_ENDIAN);
        if (tb.remaining() < 4) {
            return false;
        }
        int entryCount = tb.getInt();
        if (entryCount < 0 || (long) entryCount * 38L > (long) tb.remaining()) {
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
        this.tocDirty = false;
        return true;
    }

    void flushTocAndHeader() throws IOException {
        if (channel == null || !channel.isOpen()) {
            throw new IOException("Region channel is closed: " + path);
        }
        this.dataEnd = writeTocAndHeaderFor(channel, this.toc, Math.max(HEADER_BYTES, dataEnd), this.liveBytes, this.deadBytes);
        this.tocDirty = false;
    }

    private long writeTocAndHeaderFor(
            FileChannel targetCh,
            Map<Long, TocEntry> tocMap,
            long tocOffset,
            long live,
            long dead
    ) throws IOException {
        if (tocMap.isEmpty()) {
            writeHeaderTo(targetCh, 0L, 0, 0, 0, HEADER_BYTES, live, dead, 0);
            return HEADER_BYTES;
        }
        int rawLen = 4 + tocMap.size() * 38;
        ByteBuffer tb = ByteBuffer.allocate(rawLen).order(ByteOrder.LITTLE_ENDIAN);
        tb.putInt(tocMap.size());
        for (TocEntry e : tocMap.values()) {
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
        int tocCrc = LodColumnCodec.crc32(tocRaw);
        byte[] tocComp = Zstd.compress(tocRaw, 3);
        writeFully(targetCh, ByteBuffer.wrap(tocComp), tocOffset);
        long updatedDataEnd = tocOffset + tocComp.length;
        writeHeaderTo(targetCh, tocOffset, tocComp.length, rawLen, tocCrc, updatedDataEnd, live, dead, 0);
        return updatedDataEnd;
    }

    private void writeHeaderTo(
            FileChannel targetCh,
            long tocOffset,
            int tocCompLen,
            int tocRawLen,
            int tocCrc,
            int flags
    ) throws IOException {
        writeHeaderTo(targetCh, tocOffset, tocCompLen, tocRawLen, tocCrc, this.dataEnd, this.liveBytes, this.deadBytes, flags);
    }

    private void writeHeaderTo(
            FileChannel targetCh,
            long tocOffset,
            int tocCompLen,
            int tocRawLen,
            int tocCrc,
            long headerDataEnd,
            long headerLiveBytes,
            long headerDeadBytes,
            int flags
    ) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(MAGIC);
        hdr.putInt(LodRegionStorage.FORMAT_VERSION);
        hdr.putLong(contentStamp);
        hdr.putLong(tocOffset);
        hdr.putInt(tocCompLen);
        hdr.putInt(tocRawLen);
        hdr.putInt(tocCrc);
        hdr.putLong(headerDataEnd);
        hdr.putLong(headerLiveBytes);
        hdr.putLong(headerDeadBytes);
        hdr.putInt(flags);
        hdr.flip();
        writeFully(targetCh, hdr, 0L);
    }

    void compact() throws IOException {
        if (channel == null || !channel.isOpen()) {
            throw new IOException("Cannot compact closed region file: " + path);
        }
        Path tmp = path.resolveSibling(path.getFileName().toString() + ".compact.tmp");
        Files.deleteIfExists(tmp);
        Map<Long, TocEntry> newToc = new HashMap<>(toc.size());
        long newDataEnd = HEADER_BYTES;
        long newLive = 0L;
        long finalDataEnd;

        try {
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

                finalDataEnd = writeTocAndHeaderFor(tmpCh, newToc, newToc.isEmpty() ? 0L : newDataEnd, newLive, 0L);
                tmpCh.force(false);
            }

            closeQuietly();
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            FileChannel reopened = FileChannel.open(
                    path,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE
            );
            this.channel = reopened;
            this.toc.clear();
            this.toc.putAll(newToc);
            this.dataEnd = finalDataEnd;
            this.liveBytes = newLive;
            this.deadBytes = 0L;
            this.tocDirty = false;
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            if (!evicted && (this.channel == null || !this.channel.isOpen())) {
                try {
                    this.channel = FileChannel.open(
                            path,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.READ,
                            StandardOpenOption.WRITE
                    );
                } catch (IOException ignored) {
                }
            }
            throw e;
        }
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

    static void writeFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long cur = pos;
        while (buf.hasRemaining()) {
            cur += ch.write(buf, cur);
        }
    }

    static void readFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
        long cur = pos;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, cur);
            if (n < 0) {
                throw new IOException("Unexpected EOF at offset " + cur);
            }
            cur += n;
        }
    }
}

