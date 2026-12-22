package dev.seedgenlod.lod;

import dev.seedgenlod.memory.OffHeapSlabArena;
import dev.seedgenlod.memory.OffHeapTracker;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Canonical content-addressed SVDAG leaf pool storing deduplicated 4x4x4 (64-voxel) bricks
 * inside {@link OffHeapSlabArena}. Identical sub-volumes across sections/LODs share one native block
 * via lock-striped hash-consing and atomic reference counting.
 */
public final class SvdagBrickPool implements AutoCloseable {
    public static final int BRICK_DIM = 4;
    public static final int BRICK_VOL = 64;

    private static final int NUM_BUCKETS = 4096;
    private static final int NUM_STRIPES = 256;
    private static final int BUCKET_TAG_SHIFT = 50; // uses bits 50..61 (12 bits) reserved in OffHeapSlabArena handles
    private static final long BUCKET_TAG_MASK = (long) (NUM_BUCKETS - 1) << BUCKET_TAG_SHIFT;
    private static final int FLAG_HAS_SUBBOX = 1;
    private static final int FLAG_HAS_BLOCKID = 2;

    // Native header offsets (16 bytes total)
    private static final long OFF_META = 0L; // [0..7: paletteCount-1, 8..11: bpv, 12..15: flags, 16..31: reserved]
    private static final long OFF_PAD  = 4L;
    private static final long OFF_HASH = 8L;
    private static final long HEADER_BYTES = 16L;

    private final OffHeapSlabArena arena;
    private final boolean ownsArena;
    private final boolean trackGlobally;
    private final Object[] stripeLocks = new Object[NUM_STRIPES];
    private final Entry[] buckets = new Entry[NUM_BUCKETS];
    private final AtomicInteger uniqueBrickCount = new AtomicInteger(0);
    private final AtomicBoolean closeStarted = new AtomicBoolean(false);
    private volatile boolean closed = false;

    public boolean isClosed() {
        return closed;
    }

    private static final ThreadLocal<BuildScratch> SCRATCH = ThreadLocal.withInitial(BuildScratch::new);

    public SvdagBrickPool() {
        this(new OffHeapSlabArena(true), true, true);
    }

    public SvdagBrickPool(OffHeapSlabArena arena, boolean ownsArena, boolean trackGlobally) {
        this.arena = arena;
        this.ownsArena = ownsArena;
        this.trackGlobally = trackGlobally;
        for (int i = 0; i < NUM_STRIPES; i++) {
            stripeLocks[i] = new Object();
        }
    }

    public OffHeapSlabArena getArena() {
        return arena;
    }

    public static int brickLocalIndex(int lx, int ly, int lz) {
        return (ly << 4) | (lz << 2) | lx;
    }

    /**
     * Interns a 64-voxel brick into off-heap SVDAG storage and increments its reference count.
     * Callers handle AIR (0L) and untextured uniform inline tags before calling this method.
     */
    public long acquire(
            int[] colors,
            long[] uvs,
            @Nullable int[] subBoxes,
            @Nullable int[] blockIds
    ) {
        BuildScratch s = SCRATCH.get();
        s.buildCanonical(colors, uvs, subBoxes, blockIds);

        int bucketIdx = bucketFor(s.hash);
        int stripeIdx = bucketIdx & (NUM_STRIPES - 1);
        synchronized (stripeLocks[stripeIdx]) {
            if (closed) {
                throw new IllegalStateException("SvdagBrickPool is closed");
            }
            for (Entry e = buckets[bucketIdx]; e != null; e = e.next) {
                if (e.hash == s.hash && e.payloadBytes == s.payloadBytes) {
                    long addr = arena.addressOf(e.rawArenaHandle);
                    if (addr != 0L && s.matchesNative(addr)) {
                        e.refCount++;
                        if (trackGlobally) {
                            OffHeapTracker.recordSvdagDedupHit();
                        }
                        return e.taggedHandle;
                    }
                }
            }

            long rawHandle = arena.alloc(s.payloadBytes);
            long addr = arena.addressOf(rawHandle);
            if (addr == 0L) {
                arena.free(rawHandle);
                throw new IllegalStateException("OffHeapSlabArena returned invalid address during SvdagBrickPool.acquire");
            }
            s.writeToNative(addr);
            long taggedHandle = tagHandleWithBucket(rawHandle, bucketIdx);
            Entry created = new Entry(s.hash, taggedHandle, rawHandle, s.payloadBytes, 1, buckets[bucketIdx]);
            buckets[bucketIdx] = created;
            uniqueBrickCount.incrementAndGet();
            if (trackGlobally) {
                OffHeapTracker.recordSvdagUniqueBrickDelta(1L);
            }
            return taggedHandle;
        }
    }

    /**
     * Increments reference count on an already interned brick handle.
     */
    public long retain(long handle) {
        if (closed || !OffHeapSlabArena.isValidHandle(handle)) {
            return closed ? 0L : handle;
        }
        int bucketIdx = unpackBucketIdx(handle);
        int stripeIdx = bucketIdx & (NUM_STRIPES - 1);
        synchronized (stripeLocks[stripeIdx]) {
            if (closed) {
                return 0L;
            }
            for (Entry e = buckets[bucketIdx]; e != null; e = e.next) {
                if (e.taggedHandle == handle) {
                    e.refCount++;
                    if (trackGlobally) {
                        OffHeapTracker.recordSvdagDedupHit();
                    }
                    return handle;
                }
            }
        }
        return 0L;
    }

    /**
     * Decrements reference count and frees the native slab slot when no section references the brick.
     */
    public void release(long handle) {
        if (closed || !OffHeapSlabArena.isValidHandle(handle)) {
            return;
        }
        int bucketIdx = unpackBucketIdx(handle);
        int stripeIdx = bucketIdx & (NUM_STRIPES - 1);
        synchronized (stripeLocks[stripeIdx]) {
            if (closed) {
                return;
            }
            Entry prev = null;
            for (Entry e = buckets[bucketIdx]; e != null; prev = e, e = e.next) {
                if (e.taggedHandle == handle) {
                    e.refCount--;
                    if (e.refCount <= 0) {
                        if (prev == null) {
                            buckets[bucketIdx] = e.next;
                        } else {
                            prev.next = e.next;
                        }
                        arena.free(e.rawArenaHandle);
                        uniqueBrickCount.updateAndGet(c -> Math.max(0, c - 1));
                        if (trackGlobally) {
                            OffHeapTracker.recordSvdagUniqueBrickDelta(-1L);
                        }
                    }
                    return;
                }
            }
        }
    }

    public int readVoxelColor(long handle, int localIdx) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return 0;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int flags = (meta >>> 12) & 0xF;
        int entry = readEntryIndex(addr, pCount, bpv, flags, localIdx);
        return MemoryUtil.memGetInt(addr + HEADER_BYTES + ((long) entry << 2));
    }

    public long readVoxelUv(long handle, int localIdx) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return 0L;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int flags = (meta >>> 12) & 0xF;
        int entry = readEntryIndex(addr, pCount, bpv, flags, localIdx);
        long uvBase = HEADER_BYTES + ((long) pCount << 2);
        return MemoryUtil.memGetLong(addr + uvBase + ((long) entry << 3));
    }

    public int readVoxelSubBox(long handle, int localIdx) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return 0;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int flags = (meta >>> 12) & 0xF;
        if ((flags & FLAG_HAS_SUBBOX) == 0) {
            return 0;
        }
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int entry = readEntryIndex(addr, pCount, bpv, flags, localIdx);
        long subBase = HEADER_BYTES + ((long) pCount * 12L);
        return MemoryUtil.memGetInt(addr + subBase + ((long) entry << 2));
    }

    public int readVoxelBlockId(long handle, int localIdx) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return 0;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int flags = (meta >>> 12) & 0xF;
        if ((flags & FLAG_HAS_BLOCKID) == 0) {
            return 0;
        }
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int entry = readEntryIndex(addr, pCount, bpv, flags, localIdx);
        long bidBase = HEADER_BYTES + ((long) pCount * 12L) + ((flags & FLAG_HAS_SUBBOX) != 0 ? ((long) pCount << 2) : 0L);
        return MemoryUtil.memGetInt(addr + bidBase + ((long) entry << 2));
    }

    /**
     * Unpacks a 4x4x4 native brick into 64-element scratch arrays.
     */
    public void unpackBrick64(
            long handle,
            int[] outColors,
            long[] outUvs,
            @Nullable int[] outSubBoxes,
            @Nullable int[] outBlockIds
    ) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            Arrays.fill(outColors, 0);
            Arrays.fill(outUvs, 0L);
            if (outSubBoxes != null) Arrays.fill(outSubBoxes, 0);
            if (outBlockIds != null) Arrays.fill(outBlockIds, 0);
            return;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int flags = (meta >>> 12) & 0xF;
        boolean hasSub = (flags & FLAG_HAS_SUBBOX) != 0;
        boolean hasBid = (flags & FLAG_HAS_BLOCKID) != 0;

        long colorBase = HEADER_BYTES;
        long uvBase = colorBase + ((long) pCount << 2);
        long subBase = uvBase + ((long) pCount << 3);
        long bidBase = subBase + (hasSub ? ((long) pCount << 2) : 0L);
        long idxBase = bidBase + (hasBid ? ((long) pCount << 2) : 0L);

        BuildScratch s = SCRATCH.get();
        for (int p = 0; p < pCount; p++) {
            s.palColors[p] = MemoryUtil.memGetInt(addr + colorBase + ((long) p << 2));
            s.palUvs[p] = MemoryUtil.memGetLong(addr + uvBase + ((long) p << 3));
            s.palSubBoxes[p] = hasSub ? MemoryUtil.memGetInt(addr + subBase + ((long) p << 2)) : 0;
            s.palBlockIds[p] = hasBid ? MemoryUtil.memGetInt(addr + bidBase + ((long) p << 2)) : 0;
        }

        if (bpv == 0) {
            int c = s.palColors[0];
            long uv = s.palUvs[0];
            int sb = s.palSubBoxes[0];
            int bid = s.palBlockIds[0];
            Arrays.fill(outColors, c);
            Arrays.fill(outUvs, uv);
            if (outSubBoxes != null) Arrays.fill(outSubBoxes, sb);
            if (outBlockIds != null) Arrays.fill(outBlockIds, bid);
            return;
        }

        unpackIndicesToArrays(addr + idxBase, bpv, s, outColors, outUvs, outSubBoxes, outBlockIds);
    }

    /**
     * Fast direct unpack of a 4x4x4 native brick straight into section 4096-element scratch arrays at brick origin (bx0, by0, bz0).
     */
    public void unpackBrickIntoSectionScratch(
            long handle,
            int bx0,
            int by0,
            int bz0,
            int[] secColors,
            long[] secUvs,
            @Nullable int[] secSubBoxes,
            @Nullable int[] secBlockIds
    ) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int pCount = (meta & 0xFF) + 1;
        int bpv = (meta >>> 8) & 0xF;
        int flags = (meta >>> 12) & 0xF;
        boolean hasSub = (flags & FLAG_HAS_SUBBOX) != 0;
        boolean hasBid = (flags & FLAG_HAS_BLOCKID) != 0;

        long colorBase = HEADER_BYTES;
        long uvBase = colorBase + ((long) pCount << 2);
        long subBase = uvBase + ((long) pCount << 3);
        long bidBase = subBase + (hasSub ? ((long) pCount << 2) : 0L);
        long idxBase = bidBase + (hasBid ? ((long) pCount << 2) : 0L);

        BuildScratch s = SCRATCH.get();
        for (int p = 0; p < pCount; p++) {
            s.palColors[p] = MemoryUtil.memGetInt(addr + colorBase + ((long) p << 2));
            s.palUvs[p] = MemoryUtil.memGetLong(addr + uvBase + ((long) p << 3));
            s.palSubBoxes[p] = hasSub ? MemoryUtil.memGetInt(addr + subBase + ((long) p << 2)) : 0;
            s.palBlockIds[p] = hasBid ? MemoryUtil.memGetInt(addr + bidBase + ((long) p << 2)) : 0;
        }

        if (bpv == 0) {
            int c = s.palColors[0];
            long uv = s.palUvs[0];
            int sb = s.palSubBoxes[0];
            int bid = s.palBlockIds[0];
            for (int ly = 0; ly < 4; ly++) {
                int yBase = ((by0 + ly) << 8) | bx0;
                for (int lz = 0; lz < 4; lz++) {
                    int row = yBase | ((bz0 + lz) << 4);
                    for (int lx = 0; lx < 4; lx++) {
                        int dst = row | lx;
                        secColors[dst] = c;
                        secUvs[dst] = uv;
                        if (secSubBoxes != null) secSubBoxes[dst] = sb;
                        if (secBlockIds != null) secBlockIds[dst] = bid;
                    }
                }
            }
            return;
        }

        for (int ly = 0; ly < 4; ly++) {
            int yBase = ((by0 + ly) << 8) | bx0;
            int localY = ly << 4;
            for (int lz = 0; lz < 4; lz++) {
                int row = yBase | ((bz0 + lz) << 4);
                int localYZ = localY | (lz << 2);
                for (int lx = 0; lx < 4; lx++) {
                    int entry = readPackedIndex(addr + idxBase, bpv, localYZ | lx);
                    int dst = row | lx;
                    secColors[dst] = s.palColors[entry];
                    secUvs[dst] = s.palUvs[entry];
                    if (secSubBoxes != null) secSubBoxes[dst] = s.palSubBoxes[entry];
                    if (secBlockIds != null) secBlockIds[dst] = s.palBlockIds[entry];
                }
            }
        }
    }

    /**
     * Collects distinct non-zero block IDs referenced in this brick without duplicates.
     */
    public void collectDistinctBlockIds(long handle, it.unimi.dsi.fastutil.ints.IntSet out) {
        long addr = arena.addressOf(handle);
        if (addr == 0L) {
            return;
        }
        int meta = MemoryUtil.memGetInt(addr + OFF_META);
        int flags = (meta >>> 12) & 0xF;
        if ((flags & FLAG_HAS_BLOCKID) == 0) {
            return;
        }
        int pCount = (meta & 0xFF) + 1;
        long bidBase = HEADER_BYTES + ((long) pCount * 12L) + ((flags & FLAG_HAS_SUBBOX) != 0 ? ((long) pCount << 2) : 0L);
        for (int p = 0; p < pCount; p++) {
            int bid = MemoryUtil.memGetInt(addr + bidBase + ((long) p << 2));
            if (bid != 0) {
                out.add(bid);
            }
        }
    }

    public int getUniqueBrickCount() {
        return uniqueBrickCount.get();
    }

    @Override
    public void close() {
        if (!closeStarted.compareAndSet(false, true)) {
            return;
        }
        closed = true;
        int cleared = 0;
        for (int s = 0; s < NUM_STRIPES; s++) {
            synchronized (stripeLocks[s]) {
                for (int b = s; b < NUM_BUCKETS; b += NUM_STRIPES) {
                    Entry e = buckets[b];
                    while (e != null) {
                        cleared++;
                        arena.free(e.rawArenaHandle);
                        e = e.next;
                    }
                    buckets[b] = null;
                }
            }
        }
        if (trackGlobally && cleared > 0) {
            OffHeapTracker.recordSvdagUniqueBrickDelta(-cleared);
        }
        uniqueBrickCount.set(0);
        if (ownsArena) {
            arena.close();
        }
    }

    private static int readEntryIndex(long addr, int pCount, int bpv, int flags, int localIdx) {
        if (bpv == 0) {
            return 0;
        }
        long idxBase = HEADER_BYTES
                + ((long) pCount * 12L)
                + ((flags & FLAG_HAS_SUBBOX) != 0 ? ((long) pCount << 2) : 0L)
                + ((flags & FLAG_HAS_BLOCKID) != 0 ? ((long) pCount << 2) : 0L);
        return readPackedIndex(addr + idxBase, bpv, localIdx);
    }

    private static int readPackedIndex(long idxBaseAddr, int bpv, int localIdx) {
        return switch (bpv) {
            case 1 -> {
                int b = MemoryUtil.memGetByte(idxBaseAddr + (localIdx >>> 3)) & 0xFF;
                yield (b >>> (localIdx & 7)) & 1;
            }
            case 2 -> {
                int b = MemoryUtil.memGetByte(idxBaseAddr + (localIdx >>> 2)) & 0xFF;
                yield (b >>> ((localIdx & 3) << 1)) & 3;
            }
            case 4 -> {
                int b = MemoryUtil.memGetByte(idxBaseAddr + (localIdx >>> 1)) & 0xFF;
                yield (b >>> ((localIdx & 1) << 2)) & 0xF;
            }
            case 8 -> MemoryUtil.memGetByte(idxBaseAddr + localIdx) & 0xFF;
            default -> 0;
        };
    }

    private static void unpackIndicesToArrays(
            long idxBaseAddr,
            int bpv,
            BuildScratch s,
            int[] outColors,
            long[] outUvs,
            @Nullable int[] outSubBoxes,
            @Nullable int[] outBlockIds
    ) {
        for (int i = 0; i < BRICK_VOL; i++) {
            int entry = readPackedIndex(idxBaseAddr, bpv, i);
            outColors[i] = s.palColors[entry];
            outUvs[i] = s.palUvs[entry];
            if (outSubBoxes != null) outSubBoxes[i] = s.palSubBoxes[entry];
            if (outBlockIds != null) outBlockIds[i] = s.palBlockIds[entry];
        }
    }

    private static long tagHandleWithBucket(long rawArenaHandle, int bucketIdx) {
        return (rawArenaHandle & ~BUCKET_TAG_MASK) | (((long) (bucketIdx & (NUM_BUCKETS - 1))) << BUCKET_TAG_SHIFT);
    }

    private static int unpackBucketIdx(long taggedHandle) {
        return (int) ((taggedHandle >>> BUCKET_TAG_SHIFT) & (NUM_BUCKETS - 1));
    }

    private static int bucketFor(long hash) {
        long mixed = hash ^ (hash >>> 32);
        return (int) (mixed & (NUM_BUCKETS - 1));
    }

    private static final class Entry {
        final long hash;
        final long taggedHandle;
        final long rawArenaHandle;
        final int payloadBytes;
        int refCount;
        Entry next;

        Entry(long hash, long taggedHandle, long rawArenaHandle, int payloadBytes, int refCount, Entry next) {
            this.hash = hash;
            this.taggedHandle = taggedHandle;
            this.rawArenaHandle = rawArenaHandle;
            this.payloadBytes = payloadBytes;
            this.refCount = refCount;
            this.next = next;
        }
    }

    private static final class BuildScratch {
        final int[] palColors = new int[BRICK_VOL];
        final long[] palUvs = new long[BRICK_VOL];
        final int[] palSubBoxes = new int[BRICK_VOL];
        final int[] palBlockIds = new int[BRICK_VOL];
        final byte[] voxelIndices = new byte[BRICK_VOL];
        final byte[] packedBytes = new byte[BRICK_VOL];

        int pCount;
        int bpv;
        int flags;
        int indexByteCount;
        int payloadBytes;
        long hash;

        void buildCanonical(
                int[] colors,
                long[] uvs,
                @Nullable int[] subBoxes,
                @Nullable int[] blockIds
        ) {
            int count = 0;
            boolean anySub = false;
            boolean anyBid = false;

            for (int i = 0; i < BRICK_VOL; i++) {
                int c = colors[i];
                long uv = c == 0 ? 0L : uvs[i];
                int sb = (c != 0 && subBoxes != null) ? subBoxes[i] : 0;
                int bid = (c != 0 && blockIds != null) ? blockIds[i] : 0;
                if (sb != 0) anySub = true;
                if (bid != 0) anyBid = true;

                int found = -1;
                for (int p = 0; p < count; p++) {
                    if (palColors[p] == c && palUvs[p] == uv && palSubBoxes[p] == sb && palBlockIds[p] == bid) {
                        found = p;
                        break;
                    }
                }
                if (found < 0) {
                    found = count++;
                    palColors[found] = c;
                    palUvs[found] = uv;
                    palSubBoxes[found] = sb;
                    palBlockIds[found] = bid;
                }
                voxelIndices[i] = (byte) found;
            }

            this.pCount = count;
            this.flags = (anySub ? FLAG_HAS_SUBBOX : 0) | (anyBid ? FLAG_HAS_BLOCKID : 0);

            if (count <= 1) {
                this.bpv = 0;
                this.indexByteCount = 0;
            } else if (count <= 2) {
                this.bpv = 1;
                this.indexByteCount = 8;
                Arrays.fill(packedBytes, 0, 8, (byte) 0);
                for (int i = 0; i < BRICK_VOL; i++) {
                    packedBytes[i >>> 3] |= (byte) ((voxelIndices[i] & 1) << (i & 7));
                }
            } else if (count <= 4) {
                this.bpv = 2;
                this.indexByteCount = 16;
                Arrays.fill(packedBytes, 0, 16, (byte) 0);
                for (int i = 0; i < BRICK_VOL; i++) {
                    packedBytes[i >>> 2] |= (byte) ((voxelIndices[i] & 3) << ((i & 3) << 1));
                }
            } else if (count <= 16) {
                this.bpv = 4;
                this.indexByteCount = 32;
                Arrays.fill(packedBytes, 0, 32, (byte) 0);
                for (int i = 0; i < BRICK_VOL; i++) {
                    packedBytes[i >>> 1] |= (byte) ((voxelIndices[i] & 0xF) << ((i & 1) << 2));
                }
            } else {
                this.bpv = 8;
                this.indexByteCount = BRICK_VOL;
                System.arraycopy(voxelIndices, 0, packedBytes, 0, BRICK_VOL);
            }

            int extraCols = (anySub ? count * 4 : 0) + (anyBid ? count * 4 : 0);
            this.payloadBytes = (int) HEADER_BYTES + count * 12 + extraCols + indexByteCount;

            // Compute deterministic 64-bit FNV/Murmur-mixed content hash
            long h = 0xCBF29CE484222325L;
            h = mix64(h, ((pCount - 1) & 0xFF) | ((bpv & 0xF) << 8) | ((flags & 0xF) << 12));
            for (int p = 0; p < count; p++) {
                h = mix64(h, palColors[p]);
                h = mix64(h, palUvs[p]);
                if (anySub) h = mix64(h, palSubBoxes[p]);
                if (anyBid) h = mix64(h, palBlockIds[p]);
            }
            for (int i = 0; i < indexByteCount; i += 8) {
                long word = 0L;
                int lim = Math.min(8, indexByteCount - i);
                for (int j = 0; j < lim; j++) {
                    word |= ((long) (packedBytes[i + j] & 0xFF)) << (j << 3);
                }
                h = mix64(h, word);
            }
            this.hash = h == 0L ? 1L : h;
        }

        boolean matchesNative(long addr) {
            int expectedMeta = ((pCount - 1) & 0xFF) | ((bpv & 0xF) << 8) | ((flags & 0xF) << 12);
            if (MemoryUtil.memGetInt(addr + OFF_META) != expectedMeta) {
                return false;
            }
            if (MemoryUtil.memGetLong(addr + OFF_HASH) != hash) {
                return false;
            }
            long pos = addr + HEADER_BYTES;
            for (int p = 0; p < pCount; p++) {
                if (MemoryUtil.memGetInt(pos) != palColors[p]) return false;
                pos += 4L;
            }
            for (int p = 0; p < pCount; p++) {
                if (MemoryUtil.memGetLong(pos) != palUvs[p]) return false;
                pos += 8L;
            }
            if ((flags & FLAG_HAS_SUBBOX) != 0) {
                for (int p = 0; p < pCount; p++) {
                    if (MemoryUtil.memGetInt(pos) != palSubBoxes[p]) return false;
                    pos += 4L;
                }
            }
            if ((flags & FLAG_HAS_BLOCKID) != 0) {
                for (int p = 0; p < pCount; p++) {
                    if (MemoryUtil.memGetInt(pos) != palBlockIds[p]) return false;
                    pos += 4L;
                }
            }
            for (int i = 0; i < indexByteCount; i++) {
                if (MemoryUtil.memGetByte(pos + i) != packedBytes[i]) return false;
            }
            return true;
        }

        void writeToNative(long addr) {
            int meta = ((pCount - 1) & 0xFF) | ((bpv & 0xF) << 8) | ((flags & 0xF) << 12);
            MemoryUtil.memPutInt(addr + OFF_META, meta);
            MemoryUtil.memPutInt(addr + OFF_PAD, payloadBytes);
            MemoryUtil.memPutLong(addr + OFF_HASH, hash);
            long pos = addr + HEADER_BYTES;
            for (int p = 0; p < pCount; p++) {
                MemoryUtil.memPutInt(pos, palColors[p]);
                pos += 4L;
            }
            for (int p = 0; p < pCount; p++) {
                MemoryUtil.memPutLong(pos, palUvs[p]);
                pos += 8L;
            }
            if ((flags & FLAG_HAS_SUBBOX) != 0) {
                for (int p = 0; p < pCount; p++) {
                    MemoryUtil.memPutInt(pos, palSubBoxes[p]);
                    pos += 4L;
                }
            }
            if ((flags & FLAG_HAS_BLOCKID) != 0) {
                for (int p = 0; p < pCount; p++) {
                    MemoryUtil.memPutInt(pos, palBlockIds[p]);
                    pos += 4L;
                }
            }
            for (int i = 0; i < indexByteCount; i++) {
                MemoryUtil.memPutByte(pos + i, packedBytes[i]);
            }
        }

        private static long mix64(long h, long v) {
            h ^= v;
            h *= 0xFF51AFD7ED558CCDL;
            h ^= (h >>> 33);
            h *= 0xC4CEB9FE1A85EC53L;
            h ^= (h >>> 33);
            return h;
        }
    }
}

