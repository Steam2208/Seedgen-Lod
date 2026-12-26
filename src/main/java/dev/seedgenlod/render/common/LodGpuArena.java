package dev.seedgenlod.render.common;

import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.lod.LodWorldPyramid;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages GPU SSBOs (QuadArena, SectionMeta, IndirectCommands, DrawCounter) with dynamic resizing
 * and free-list quad allocation. All operations must run on the render thread.
 */
public final class LodGpuArena {
    private static final int BYTES_PER_QUAD = 16;         // uvec4
    private static final int BYTES_PER_SUBBOX = 4;        // uint
    private static final int BYTES_PER_MODEL_QUAD = BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD * Integer.BYTES; // 96
    private static final int BYTES_PER_SECTION_META = 48; // ivec4 + 2*uvec4
    private static final int BYTES_PER_INDIRECT_CMD = 16; // DrawArraysIndirectCommand

    private static final int INITIAL_QUAD_CAPACITY = 4_194_304;       // 64 MB
    private static final int INITIAL_MODEL_QUAD_CAPACITY = 262_144;   // 24 MB
    private static final int INITIAL_SECTION_CAPACITY = 32_768;       // 1.5 MB meta

    private int emptyVao;
    private int sectionMetaSsbo;
    private int indirectCmdSsbo;
    private int drawCounterSsbo;
    private int quadSsbo;
    private int subBoxSsbo;
    private int modelIndirectCmdSsbo;
    private int modelDrawCounterSsbo;
    private int modelQuadSsbo;

    private int quadCapacity = INITIAL_QUAD_CAPACITY;
    private int quadUsedTail = 0;
    private int modelQuadCapacity = INITIAL_MODEL_QUAD_CAPACITY;
    private int modelQuadUsedTail = 0;
    private int sectionCapacity = INITIAL_SECTION_CAPACITY;
    private int sectionCount = 0;
    private final SectionSlotAllocator slotAllocator = new SectionSlotAllocator();
    private ByteBuffer uploadStagingBuf = MemoryUtil.memAlloc(65536);

    private final Long2IntOpenHashMap keyToSectionIdx = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap columnActiveCounts = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap columnRepSlot = new Long2IntOpenHashMap();
    private final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap columnCutDrawState =
            new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
    private final Long2IntOpenHashMap columnSuppressedQuadMask = new Long2IntOpenHashMap();
    private final Long2ObjectOpenHashMap<IntArrayList> colToSlotIndices = new Long2ObjectOpenHashMap<>();
    private final List<SectionSlot> slots = new ArrayList<>();
    private static final int FREE_BUCKET_COUNT = 26; // capacities 2^0 .. 2^25 quads
    private final IntArrayList[] freeQuadBuckets = createBuckets();
    private final IntArrayList[] freeModelQuadBuckets = createBuckets();
    private int freeQuadMask = 0;
    private int freeModelQuadMask = 0;

    private static IntArrayList[] createBuckets() {
        IntArrayList[] arr = new IntArrayList[FREE_BUCKET_COUNT];
        for (int i = 0; i < FREE_BUCKET_COUNT; i++) {
            arr[i] = new IntArrayList(4);
        }
        return arr;
    }

    private static int powerOfTwoCeil(int n) {
        if (n <= 1) return 1;
        if (n > (1 << 30)) return Integer.MAX_VALUE;
        return Integer.highestOneBit(n - 1) << 1;
    }

    private static int computeNextCapacity(int currentCapacity, long required) {
        if (required > Integer.MAX_VALUE) {
            throw new IllegalStateException("GPU arena capacity overflow: required=" + required);
        }
        long newCap = Math.max(1L, (long) currentCapacity);
        while (newCap < required) {
            if (newCap >= (Integer.MAX_VALUE / 2L)) {
                newCap = Integer.MAX_VALUE;
                break;
            }
            newCap <<= 1;
        }
        return (int) newCap;
    }

    private void pushFreeQuad(int offset, int capacity) {
        if (capacity <= 0) return;
        int order = Math.min(FREE_BUCKET_COUNT - 1, Integer.numberOfTrailingZeros(capacity));
        freeQuadBuckets[order].add(offset);
        freeQuadMask |= (1 << order);
    }

    private void pushFreeModelQuad(int offset, int capacity) {
        if (capacity <= 0) return;
        int order = Math.min(FREE_BUCKET_COUNT - 1, Integer.numberOfTrailingZeros(capacity));
        freeModelQuadBuckets[order].add(offset);
        freeModelQuadMask |= (1 << order);
    }

    public LodGpuArena() {
        keyToSectionIdx.defaultReturnValue(-1);
        columnRepSlot.defaultReturnValue(-1);
        initBuffers();
    }

    private void initBuffers() {
        emptyVao = GL30C.glGenVertexArrays();

        sectionMetaSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, sectionMetaSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) sectionCapacity * BYTES_PER_SECTION_META, GL15C.GL_DYNAMIC_DRAW);

        indirectCmdSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, indirectCmdSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) sectionCapacity * BYTES_PER_INDIRECT_CMD, GL15C.GL_DYNAMIC_DRAW);

        drawCounterSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, drawCounterSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, 32L, GL15C.GL_DYNAMIC_DRAW);

        quadSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, quadSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) quadCapacity * BYTES_PER_QUAD, GL15C.GL_DYNAMIC_DRAW);

        subBoxSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, subBoxSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) quadCapacity * BYTES_PER_SUBBOX, GL15C.GL_DYNAMIC_DRAW);

        modelIndirectCmdSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelIndirectCmdSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) sectionCapacity * BYTES_PER_INDIRECT_CMD, GL15C.GL_DYNAMIC_DRAW);

        modelDrawCounterSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelDrawCounterSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, 16L, GL15C.GL_DYNAMIC_DRAW);

        modelQuadSsbo = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelQuadSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) modelQuadCapacity * BYTES_PER_MODEL_QUAD, GL15C.GL_DYNAMIC_DRAW);

        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    public void uploadSectionMesh(LodGreedyMesher.SectionMeshData mesh) {
        long key = LodWorldPyramid.packKey(mesh.lodLevel(), mesh.sx(), mesh.sy(), mesh.sz());
        int idx = keyToSectionIdx.get(key);

        if (mesh.quadCount() == 0 && mesh.modelQuadCount() == 0) {
            if (idx >= 0) {
                SectionSlot slot = slots.get(idx);
                releaseSlotBuffers(idx, slot, key);
            }
            return;
        }

        SectionSlot slot;
        boolean wasActive;
        if (idx < 0) {
            idx = allocateSectionSlot();
            keyToSectionIdx.put(key, idx);
            slot = slots.get(idx);
            slot.lodLevel = mesh.lodLevel();
            slot.sx = mesh.sx();
            slot.sy = mesh.sy();
            slot.sz = mesh.sz();
            wasActive = false;
            long colKey = LodWorldPyramid.packKey(slot.lodLevel, slot.sx, 0, slot.sz);
            colToSlotIndices.computeIfAbsent(colKey, k -> new IntArrayList(4)).add(idx);
        } else {
            slot = slots.get(idx);
            wasActive = slot.active;
        }

        if (mesh.quadCount() > 0) {
            if (mesh.quadCount() > slot.quadCapacity) {
                if (slot.quadCapacity > 0) {
                    pushFreeQuad(slot.quadOffset, slot.quadCapacity);
                }
                int newCap = powerOfTwoCeil(mesh.quadCount());
                slot.quadOffset = allocateQuads(newCap);
                slot.quadCapacity = newCap;
            }
            slot.quadCount = mesh.quadCount();
            uploadQuadData(slot.quadOffset, mesh.packedQuads(), mesh.packedSubBoxes(), mesh.quadCount());
        } else {
            if (slot.quadCapacity > 0) {
                pushFreeQuad(slot.quadOffset, slot.quadCapacity);
            }
            slot.quadOffset = 0;
            slot.quadCount = 0;
            slot.quadCapacity = 0;
        }

        if (mesh.modelQuadCount() > 0 && mesh.packedModelQuads() != null) {
            if (mesh.modelQuadCount() > slot.modelQuadCapacity) {
                if (slot.modelQuadCapacity > 0) {
                    pushFreeModelQuad(slot.modelQuadOffset, slot.modelQuadCapacity);
                }
                int newCap = powerOfTwoCeil(mesh.modelQuadCount());
                slot.modelQuadOffset = allocateModelQuads(newCap);
                slot.modelQuadCapacity = newCap;
            }
            slot.modelQuadCount = mesh.modelQuadCount();
            uploadModelQuadData(slot.modelQuadOffset, idx, mesh.packedModelQuads(), mesh.modelQuadCount());
        } else {
            if (slot.modelQuadCapacity > 0) {
                pushFreeModelQuad(slot.modelQuadOffset, slot.modelQuadCapacity);
            }
            slot.modelQuadOffset = 0;
            slot.modelQuadCount = 0;
            slot.modelQuadCapacity = 0;
        }

        slot.childMask = computeChildMask(slot.lodLevel, slot.sx, slot.sz);
        slot.parentMetaSlot = computeParentRepSlot(slot.lodLevel, slot.sx, slot.sz);
        long colKey = LodWorldPyramid.packKey(slot.lodLevel, slot.sx, 0, slot.sz);
        slot.cutDraw = columnCutDrawState.get(colKey);
        slot.suppressedQuadMask = columnSuppressedQuadMask.get(colKey) & 0xF;
        slot.active = true;
        writeSectionMeta(idx, slot);
        if (!wasActive) {
            onSlotActivityChanged(idx, slot, true);
        }
    }

    public void removeSection(long packedKey) {
        int idx = keyToSectionIdx.get(packedKey);
        if (idx >= 0) {
            releaseSlotBuffers(idx, slots.get(idx), packedKey);
        }
    }

    private void releaseSlotBuffers(int idx, SectionSlot slot, long packedKey) {
        boolean wasActive = slot.active;
        if (slot.quadCapacity > 0) {
            pushFreeQuad(slot.quadOffset, slot.quadCapacity);
        }
        if (slot.modelQuadCapacity > 0) {
            pushFreeModelQuad(slot.modelQuadOffset, slot.modelQuadCapacity);
        }
        slot.quadOffset = 0;
        slot.quadCount = 0;
        slot.quadCapacity = 0;
        slot.modelQuadOffset = 0;
        slot.modelQuadCount = 0;
        slot.modelQuadCapacity = 0;
        slot.active = false;
        writeSectionMeta(idx, slot);
        if (wasActive) {
            onSlotActivityChanged(idx, slot, false);
        }
        keyToSectionIdx.remove(packedKey);
        long colKey = LodWorldPyramid.packKey(slot.lodLevel, slot.sx, 0, slot.sz);
        IntArrayList colSlots = colToSlotIndices.get(colKey);
        if (colSlots != null) {
            colSlots.rem(idx);
            if (colSlots.isEmpty()) {
                colToSlotIndices.remove(colKey);
                columnCutDrawState.remove(colKey);
                columnSuppressedQuadMask.remove(colKey);
            }
        }
        slot.reset();
        slotAllocator.release(idx);
    }

    private int computeParentRepSlot(int level, int sx, int sz) {
        if (level >= LodWorldPyramid.MAX_LOD_LEVEL) {
            return -1;
        }
        long parentColKey = LodWorldPyramid.packKey(level + 1, Math.floorDiv(sx, 2), 0, Math.floorDiv(sz, 2));
        return columnRepSlot.get(parentColKey);
    }

    private void propagateParentRepToChildren(int parentLevel, int psx, int psz, int repSlotIdx) {
        if (parentLevel <= 0) {
            return;
        }
        int childLevel = parentLevel - 1;
        int cx0 = psx * 2;
        int cz0 = psz * 2;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                long cColKey = LodWorldPyramid.packKey(childLevel, cx0 + dx, 0, cz0 + dz);
                IntArrayList cSlots = colToSlotIndices.get(cColKey);
                if (cSlots == null) {
                    continue;
                }
                for (int i = 0; i < cSlots.size(); i++) {
                    int cIdx = cSlots.getInt(i);
                    SectionSlot cSlot = slots.get(cIdx);
                    if (cSlot.active && cSlot.parentMetaSlot != repSlotIdx) {
                        cSlot.parentMetaSlot = repSlotIdx;
                        writeSectionMeta(cIdx, cSlot);
                    }
                }
            }
        }
    }

    private int computeChildMask(int level, int sx, int sz) {
        if (level <= 0) {
            return 0;
        }
        int childLevel = level - 1;
        int cx0 = sx * 2;
        int cz0 = sz * 2;
        int mask = 0;
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                if (columnActiveCounts.get(LodWorldPyramid.packKey(childLevel, cx0 + dx, 0, cz0 + dz)) > 0) {
                    mask |= 1 << ((dz << 1) | dx);
                }
            }
        }
        return mask;
    }

    private void onSlotActivityChanged(int slotIdx, SectionSlot slot, boolean nowActive) {
        long colKey = LodWorldPyramid.packKey(slot.lodLevel, slot.sx, 0, slot.sz);
        int prevCount = columnActiveCounts.get(colKey);
        int nextCount = Math.max(0, prevCount + (nowActive ? 1 : -1));
        if (nextCount == 0) {
            columnActiveCounts.remove(colKey);
        } else {
            columnActiveCounts.put(colKey, nextCount);
        }

        if (nowActive) {
            if (columnRepSlot.get(colKey) < 0) {
                columnRepSlot.put(colKey, slotIdx);
                propagateParentRepToChildren(slot.lodLevel, slot.sx, slot.sz, slotIdx);
            }
        } else if (columnRepSlot.get(colKey) == slotIdx) {
            int nextRep = -1;
            IntArrayList selfSlots = colToSlotIndices.get(colKey);
            if (selfSlots != null) {
                for (int i = 0; i < selfSlots.size(); i++) {
                    int candidate = selfSlots.getInt(i);
                    if (slots.get(candidate).active) {
                        nextRep = candidate;
                        break;
                    }
                }
            }
            if (nextRep >= 0) {
                columnRepSlot.put(colKey, nextRep);
            } else {
                columnRepSlot.remove(colKey);
            }
            propagateParentRepToChildren(slot.lodLevel, slot.sx, slot.sz, nextRep);
        }

        boolean prevPresent = prevCount > 0;
        boolean nextPresent = nextCount > 0;
        if (prevPresent == nextPresent || slot.lodLevel >= LodWorldPyramid.MAX_LOD_LEVEL) {
            return;
        }
        int parentLevel = slot.lodLevel + 1;
        int psx = Math.floorDiv(slot.sx, 2);
        int psz = Math.floorDiv(slot.sz, 2);
        int bit = (Math.floorMod(slot.sz, 2) << 1) | Math.floorMod(slot.sx, 2);
        int bitMask = 1 << bit;
        long parentColKey = LodWorldPyramid.packKey(parentLevel, psx, 0, psz);
        IntArrayList parentSlots = colToSlotIndices.get(parentColKey);
        if (parentSlots == null) {
            return;
        }
        for (int i = 0; i < parentSlots.size(); i++) {
            int pIdx = parentSlots.getInt(i);
            SectionSlot pSlot = slots.get(pIdx);
            int updated = nextPresent ? (pSlot.childMask | bitMask) : (pSlot.childMask & ~bitMask);
            if (updated != pSlot.childMask) {
                pSlot.childMask = updated;
                if (pSlot.active) {
                    writeSectionMeta(pIdx, pSlot);
                }
            }
        }
    }

    private int allocateSectionSlot() {
        int idx = slotAllocator.allocate();
        sectionCount = slotAllocator.highWaterCount();
        if (idx >= slots.size()) {
            if (sectionCount > sectionCapacity) {
                growSectionBuffers();
            }
            slots.add(new SectionSlot());
        }
        return idx;
    }

    private int allocateQuads(int neededQuads) {
        int reqOrder = Math.min(FREE_BUCKET_COUNT - 1, Integer.numberOfTrailingZeros(powerOfTwoCeil(neededQuads)));
        int availMask = freeQuadMask >>> reqOrder;
        if (availMask != 0) {
            int foundOrder = reqOrder + Integer.numberOfTrailingZeros(availMask);
            IntArrayList list = freeQuadBuckets[foundOrder];
            int offset = list.removeInt(list.size() - 1);
            if (list.isEmpty()) {
                freeQuadMask &= ~(1 << foundOrder);
            }
            for (int o = foundOrder - 1; o >= reqOrder; o--) {
                pushFreeQuad(offset + (1 << o), 1 << o);
            }
            return offset;
        }

        long required = (long) quadUsedTail + (long) neededQuads;
        if (required > quadCapacity) {
            int newCap = computeNextCapacity(quadCapacity, required);
            growQuadBuffer(newCap);
        }

        int offset = quadUsedTail;
        quadUsedTail += neededQuads;
        return offset;
    }

    private int allocateModelQuads(int neededQuads) {
        int reqOrder = Math.min(FREE_BUCKET_COUNT - 1, Integer.numberOfTrailingZeros(powerOfTwoCeil(neededQuads)));
        int availMask = freeModelQuadMask >>> reqOrder;
        if (availMask != 0) {
            int foundOrder = reqOrder + Integer.numberOfTrailingZeros(availMask);
            IntArrayList list = freeModelQuadBuckets[foundOrder];
            int offset = list.removeInt(list.size() - 1);
            if (list.isEmpty()) {
                freeModelQuadMask &= ~(1 << foundOrder);
            }
            for (int o = foundOrder - 1; o >= reqOrder; o--) {
                pushFreeModelQuad(offset + (1 << o), 1 << o);
            }
            return offset;
        }

        long required = (long) modelQuadUsedTail + (long) neededQuads;
        if (required > modelQuadCapacity) {
            int newCap = computeNextCapacity(modelQuadCapacity, required);
            modelQuadSsbo = growSsboCopy(
                    modelQuadSsbo,
                    (long) modelQuadUsedTail * BYTES_PER_MODEL_QUAD,
                    (long) newCap * BYTES_PER_MODEL_QUAD
            );
            modelQuadCapacity = newCap;
        }

        int offset = modelQuadUsedTail;
        modelQuadUsedTail += neededQuads;
        return offset;
    }

    private void growQuadBuffer(int newQuadCapacity) {
        quadSsbo = growSsboCopy(quadSsbo, (long) quadUsedTail * BYTES_PER_QUAD, (long) newQuadCapacity * BYTES_PER_QUAD);
        subBoxSsbo = growSsboCopy(subBoxSsbo, (long) quadUsedTail * BYTES_PER_SUBBOX, (long) newQuadCapacity * BYTES_PER_SUBBOX);
        quadCapacity = newQuadCapacity;
    }

    private static int growSsboCopy(int oldBuffer, long copyBytes, long newTotalBytes) {
        int newBuffer = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, newBuffer);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, newTotalBytes, GL15C.GL_DYNAMIC_DRAW);

        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, oldBuffer);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, newBuffer);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, copyBytes);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);

        GL15C.glDeleteBuffers(oldBuffer);
        return newBuffer;
    }

    public static long computeSectionCopyBytes(int oldCapacity, int sectionCount) {
        int clamped = Math.max(0, Math.min(oldCapacity, sectionCount));
        return (long) clamped * BYTES_PER_SECTION_META;
    }

    private void growSectionBuffers() {
        int oldCapacity = sectionCapacity;
        int newCap = computeNextCapacity(oldCapacity, Math.max((long) sectionCount, (long) oldCapacity + 1L));
        long copyBytes = computeSectionCopyBytes(oldCapacity, sectionCount);

        int newMeta = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, newMeta);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) newCap * BYTES_PER_SECTION_META, GL15C.GL_DYNAMIC_DRAW);

        if (copyBytes > 0L) {
            GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, sectionMetaSsbo);
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, newMeta);
            GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0L, 0L, copyBytes);
            GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
            GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        }
        GL15C.glDeleteBuffers(sectionMetaSsbo);
        sectionMetaSsbo = newMeta;

        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, indirectCmdSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) newCap * BYTES_PER_INDIRECT_CMD, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelIndirectCmdSsbo);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) newCap * BYTES_PER_INDIRECT_CMD, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);

        sectionCapacity = newCap;
    }

    private ByteBuffer acquireStagingBuffer(int neededBytes) {
        if (uploadStagingBuf == null || uploadStagingBuf.capacity() < neededBytes) {
            if (uploadStagingBuf != null) {
                MemoryUtil.memFree(uploadStagingBuf);
            }
            int nextCap = Math.max(65536, Integer.highestOneBit(Math.max(1, neededBytes - 1)) << 1);
            uploadStagingBuf = MemoryUtil.memAlloc(nextCap);
        }
        uploadStagingBuf.clear();
        uploadStagingBuf.limit(neededBytes);
        return uploadStagingBuf;
    }

    private void uploadQuadData(int quadOffset, int[] packedQuads, int[] packedSubBoxes, int quadCount) {
        int intCount = quadCount * 4;
        ByteBuffer buf = acquireStagingBuffer(intCount * Integer.BYTES);
        IntBuffer intBuf = buf.asIntBuffer();
        intBuf.put(packedQuads, 0, intCount);

        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, quadSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) quadOffset * BYTES_PER_QUAD, buf);

        buf.clear();
        buf.limit(quadCount * Integer.BYTES);
        intBuf = buf.asIntBuffer();
        if (packedSubBoxes != null && packedSubBoxes.length >= quadCount) {
            intBuf.put(packedSubBoxes, 0, quadCount);
        } else {
            for (int i = 0; i < quadCount; i++) {
                intBuf.put(0);
            }
        }
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, subBoxSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) quadOffset * BYTES_PER_SUBBOX, buf);

        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void uploadModelQuadData(int quadOffset, int sectionIdx, int[] packedModelQuads, int quadCount) {
        int stride = BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD;
        int intCount = quadCount * stride;
        ByteBuffer buf = acquireStagingBuffer(intCount * Integer.BYTES);
        IntBuffer intBuf = buf.asIntBuffer();
        intBuf.put(packedModelQuads, 0, intCount);
        for (int q = 0; q < quadCount; q++) {
            intBuf.put(q * stride + 21, sectionIdx);
        }
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelQuadSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) quadOffset * BYTES_PER_MODEL_QUAD, buf);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void writeSectionMeta(int idx, SectionSlot slot) {
        int scaleXZ = LodWorldPyramid.scaleXZ(slot.lodLevel);
        int scaleY = LodWorldPyramid.scaleY(slot.lodLevel);
        int originX = slot.sx * 16 * scaleXZ;
        int originY = slot.sy * 16 * scaleY;
        int originZ = slot.sz * 16 * scaleXZ;
        int packedScale = (scaleXZ & 0xFF) | ((scaleY & 0xFF) << 8);

        int packedMetaFlags = (slot.childMask & 0xF)
                | (slot.cutDraw ? 0x10 : 0)
                | ((slot.suppressedQuadMask & 0xF) << 5);
        ByteBuffer buf = acquireStagingBuffer(BYTES_PER_SECTION_META);
        IntBuffer intBuf = buf.asIntBuffer();
        intBuf.put(originX).put(originY).put(originZ).put(packedScale);
        intBuf.put(slot.quadOffset).put(slot.quadCount).put(slot.lodLevel).put(slot.active ? 1 : 0);
        intBuf.put(slot.modelQuadOffset).put(slot.modelQuadCount).put(packedMetaFlags).put(slot.parentMetaSlot);

        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, sectionMetaSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, (long) idx * BYTES_PER_SECTION_META, buf);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    public void resetDrawCounter() {
        ByteBuffer zero = acquireStagingBuffer(32);
        IntBuffer ints = zero.asIntBuffer();
        ints.put(0).put(0).put(1).put(1)
            .put(0).put(0).put(0).put(0);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, drawCounterSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zero);

        zero.limit(16);
        zero.rewind();
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, modelDrawCounterSsbo);
        GL15C.glBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, zero);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    public int readDrawCounterFallback() {
        return readCounter(drawCounterSsbo);
    }

    public int readModelDrawCounterFallback() {
        return readCounter(modelDrawCounterSsbo);
    }

    private int readCounter(int ssbo) {
        ByteBuffer buf = MemoryUtil.memAlloc(4);
        try {
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, ssbo);
            GL15C.glGetBufferSubData(GL43C.GL_SHADER_STORAGE_BUFFER, 0L, buf);
            GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
            return buf.getInt(0);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public void bindStorageBuffers() {
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, sectionMetaSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, indirectCmdSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 2, drawCounterSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 3, quadSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 4, subBoxSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 5, modelIndirectCmdSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 6, modelDrawCounterSsbo);
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 7, modelQuadSsbo);
    }

    public int getEmptyVao() {
        return emptyVao;
    }

    public int getIndirectCmdSsbo() {
        return indirectCmdSsbo;
    }

    public int getDrawCounterSsbo() {
        return drawCounterSsbo;
    }

    public int getModelIndirectCmdSsbo() {
        return modelIndirectCmdSsbo;
    }

    public int getModelDrawCounterSsbo() {
        return modelDrawCounterSsbo;
    }

    public int getSectionMetaSsbo() {
        return sectionMetaSsbo;
    }

    public int getQuadSsbo() {
        return quadSsbo;
    }

    public int getSubBoxSsbo() {
        return subBoxSsbo;
    }

    public int getModelQuadSsbo() {
        return modelQuadSsbo;
    }

    public boolean hasActiveColumn(long colKey) {
        return columnActiveCounts.get(colKey) > 0;
    }

    public void setColumnCutDraw(long colKey, boolean draw) {
        setColumnCutDraw(colKey, draw, 0);
    }

    public void setColumnCutDraw(long colKey, boolean draw, int suppressedQuadMask) {
        int clampedMask = draw ? (suppressedQuadMask & 0xF) : 0;
        columnCutDrawState.put(colKey, draw);
        columnSuppressedQuadMask.put(colKey, clampedMask);
        IntArrayList colSlots = colToSlotIndices.get(colKey);
        if (colSlots == null) {
            return;
        }
        for (int i = 0; i < colSlots.size(); i++) {
            int idx = colSlots.getInt(i);
            SectionSlot slot = slots.get(idx);
            if (slot.cutDraw != draw || slot.suppressedQuadMask != clampedMask) {
                slot.cutDraw = draw;
                slot.suppressedQuadMask = clampedMask;
                if (slot.active) {
                    writeSectionMeta(idx, slot);
                }
            }
        }
    }

    public int getSectionCount() {
        return sectionCount;
    }

    public int getColumnCount() {
        return columnActiveCounts.size();
    }

    public long getQuadCapacityBytes() {
        return (long) quadCapacity * (BYTES_PER_QUAD + BYTES_PER_SUBBOX);
    }

    public long getModelQuadCapacityBytes() {
        return (long) modelQuadCapacity * BYTES_PER_MODEL_QUAD;
    }

    public long getAllocatedMemoryBytes() {
        return getQuadCapacityBytes()
                + getModelQuadCapacityBytes()
                + (long) sectionCapacity * (BYTES_PER_SECTION_META + BYTES_PER_INDIRECT_CMD * 2L);
    }

    /**
     * Queries driver-reported available VRAM in bytes via standard vendor extensions
     * ({@code GL_NVX_gpu_memory_info} or {@code GL_ATI_meminfo}). Returns {@code -1L} when
     * unsupported so callers never rely on hardcoded GPU memory assumptions.
     */
    public static long queryAvailableVramBytes() {
        try {
            var caps = org.lwjgl.opengl.GL.getCapabilities();
            if (caps.GL_NVX_gpu_memory_info) {
                int availKb = org.lwjgl.opengl.GL11C.glGetInteger(0x9049); // GL_GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX
                if (availKb > 0) {
                    return (long) availKb * 1024L;
                }
            }
            if (caps.GL_ATI_meminfo) {
                int[] info = new int[4];
                org.lwjgl.opengl.GL11C.glGetIntegerv(0x87FB, info); // GL_VBO_FREE_MEMORY_ATI
                if (info[0] > 0) {
                    return (long) info[0] * 1024L;
                }
            }
        } catch (Throwable ignored) {
            // Extension unavailable or called outside a valid GL context
        }
        return -1L;
    }

    public long getUsedQuadMemoryBytes() {
        return (long) quadUsedTail * (BYTES_PER_QUAD + BYTES_PER_SUBBOX)
                + (long) modelQuadUsedTail * BYTES_PER_MODEL_QUAD;
    }

    public void clearAll() {
        keyToSectionIdx.clear();
        columnActiveCounts.clear();
        columnRepSlot.clear();
        columnCutDrawState.clear();
        columnSuppressedQuadMask.clear();
        colToSlotIndices.clear();
        slots.clear();
        for (int i = 0; i < FREE_BUCKET_COUNT; i++) {
            freeQuadBuckets[i].clear();
            freeModelQuadBuckets[i].clear();
        }
        freeQuadMask = 0;
        freeModelQuadMask = 0;
        slotAllocator.clear();
        sectionCount = 0;
        quadUsedTail = 0;
        modelQuadUsedTail = 0;
        if (uploadStagingBuf != null && uploadStagingBuf.capacity() > 65536) {
            MemoryUtil.memFree(uploadStagingBuf);
            uploadStagingBuf = MemoryUtil.memAlloc(65536);
        }
    }

    /**
     * Reclaims oversized GPU SSBO allocations back to initial capacities after {@link #clearAll()}
     * when switching worlds or dimensions so peak VRAM never stays pinned across sessions.
     */
    public void shrinkToInitialBuffersIfOversized() {
        if (sectionCount != 0) {
            return;
        }
        if (sectionCapacity > INITIAL_SECTION_CAPACITY) {
            sectionCapacity = INITIAL_SECTION_CAPACITY;
            resetSsboStorage(sectionMetaSsbo, (long) sectionCapacity * BYTES_PER_SECTION_META);
            resetSsboStorage(indirectCmdSsbo, (long) sectionCapacity * BYTES_PER_INDIRECT_CMD);
            resetSsboStorage(modelIndirectCmdSsbo, (long) sectionCapacity * BYTES_PER_INDIRECT_CMD);
        }
        if (quadCapacity > INITIAL_QUAD_CAPACITY) {
            quadCapacity = INITIAL_QUAD_CAPACITY;
            resetSsboStorage(quadSsbo, (long) quadCapacity * BYTES_PER_QUAD);
            resetSsboStorage(subBoxSsbo, (long) quadCapacity * BYTES_PER_SUBBOX);
        }
        if (modelQuadCapacity > INITIAL_MODEL_QUAD_CAPACITY) {
            modelQuadCapacity = INITIAL_MODEL_QUAD_CAPACITY;
            resetSsboStorage(modelQuadSsbo, (long) modelQuadCapacity * BYTES_PER_MODEL_QUAD);
        }
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    private static void resetSsboStorage(int bufferId, long bytes) {
        if (bufferId == 0) {
            return;
        }
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, bufferId);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, bytes, GL15C.GL_DYNAMIC_DRAW);
    }

    public void destroy() {
        if (uploadStagingBuf != null) {
            MemoryUtil.memFree(uploadStagingBuf);
            uploadStagingBuf = null;
        }
        GL30C.glDeleteVertexArrays(emptyVao);
        GL15C.glDeleteBuffers(sectionMetaSsbo);
        GL15C.glDeleteBuffers(indirectCmdSsbo);
        GL15C.glDeleteBuffers(drawCounterSsbo);
        GL15C.glDeleteBuffers(quadSsbo);
        GL15C.glDeleteBuffers(subBoxSsbo);
        GL15C.glDeleteBuffers(modelIndirectCmdSsbo);
        GL15C.glDeleteBuffers(modelDrawCounterSsbo);
        GL15C.glDeleteBuffers(modelQuadSsbo);
    }

    public static final class SectionSlotAllocator {
        private final IntArrayList freeSlots = new IntArrayList(256);
        private int highWater = 0;
        private int activeSlots = 0;

        public int allocate() {
            activeSlots++;
            if (!freeSlots.isEmpty()) {
                return freeSlots.removeInt(freeSlots.size() - 1);
            }
            return highWater++;
        }

        public void release(int idx) {
            freeSlots.add(idx);
            activeSlots = Math.max(0, activeSlots - 1);
        }

        public int highWaterCount() {
            return highWater;
        }

        public int activeSlotCount() {
            return activeSlots;
        }

        public void clear() {
            freeSlots.clear();
            highWater = 0;
            activeSlots = 0;
        }
    }

    private static final class SectionSlot {
        int lodLevel;
        int sx, sy, sz;
        int quadOffset;
        int quadCount;
        int quadCapacity;
        int modelQuadOffset;
        int modelQuadCount;
        int modelQuadCapacity;
        int childMask;
        int suppressedQuadMask;
        int parentMetaSlot = -1;
        boolean cutDraw;
        boolean active;

        void reset() {
            lodLevel = 0;
            sx = 0;
            sy = 0;
            sz = 0;
            quadOffset = 0;
            quadCount = 0;
            quadCapacity = 0;
            modelQuadOffset = 0;
            modelQuadCount = 0;
            modelQuadCapacity = 0;
            childMask = 0;
            suppressedQuadMask = 0;
            parentMetaSlot = -1;
            cutDraw = false;
            active = false;
        }
    }
}

