package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BlockPalette;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Compact primitive-array template of a baked tree or structure (no air, no chest loot, no entities).
 */
public final class BakedTemplate {
    public final short[] dx;
    public final short[] dy;
    public final short[] dz;
    public final int[] blockIds;
    public final short minX, minY, minZ;
    public final short maxX, maxY, maxZ;

    public BakedTemplate(
            short[] dx, short[] dy, short[] dz, int[] blockIds,
            short minX, short minY, short minZ,
            short maxX, short maxY, short maxZ
    ) {
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
        this.blockIds = blockIds;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.maxX = maxX;
        this.maxY = maxY;
        this.maxZ = maxZ;
    }

    public int blockCount() {
        return blockIds.length;
    }

    /**
     * Converts a vanilla structure .nbt CompoundTag directly into primitive offsets,
     * discarding air blocks, entities, and chest/container loot NBT.
     */
    public static BakedTemplate fromStructureNbt(CompoundTag root, BlockPalette palette) {
        ListTag paletteTag = root.getList("palette", Tag.TAG_COMPOUND);
        if (paletteTag.isEmpty()) {
            ListTag palettesTag = root.getList("palettes", Tag.TAG_LIST);
            if (!palettesTag.isEmpty()) {
                paletteTag = palettesTag.getList(0);
            }
        }

        HolderGetter<Block> blockLookup = BuiltInRegistries.BLOCK.asLookup();
        int[] mappedPalette = new int[paletteTag.size()];
        for (int i = 0; i < paletteTag.size(); i++) {
            BlockState state = NbtUtils.readBlockState(blockLookup, paletteTag.getCompound(i));
            // Keep chests as empty chest block IDs; container loot NBT is intentionally dropped
            mappedPalette[i] = state.isAir() || state.is(Blocks.STRUCTURE_VOID)
                    ? BlockPalette.AIR_ID
                    : palette.toInternalId(state);
        }

        ListTag blocksTag = root.getList("blocks", Tag.TAG_COMPOUND);
        ShortArrayList dxList = new ShortArrayList(blocksTag.size());
        ShortArrayList dyList = new ShortArrayList(blocksTag.size());
        ShortArrayList dzList = new ShortArrayList(blocksTag.size());
        IntArrayList idList = new IntArrayList(blocksTag.size());

        int minX = Short.MAX_VALUE, minY = Short.MAX_VALUE, minZ = Short.MAX_VALUE;
        int maxX = Short.MIN_VALUE, maxY = Short.MIN_VALUE, maxZ = Short.MIN_VALUE;

        for (int i = 0; i < blocksTag.size(); i++) {
            CompoundTag bTag = blocksTag.getCompound(i);
            int stateIdx = bTag.getInt("state");
            if (stateIdx < 0 || stateIdx >= mappedPalette.length) {
                continue;
            }
            int blockId = mappedPalette[stateIdx];
            if (blockId == BlockPalette.AIR_ID) {
                continue;
            }
            ListTag posTag = bTag.getList("pos", Tag.TAG_INT);
            if (posTag.size() < 3) {
                continue;
            }
            short x = (short) posTag.getInt(0);
            short y = (short) posTag.getInt(1);
            short z = (short) posTag.getInt(2);
            dxList.add(x);
            dyList.add(y);
            dzList.add(z);
            idList.add(blockId);

            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }

        if (idList.isEmpty()) {
            return new BakedTemplate(new short[0], new short[0], new short[0], new int[0],
                    (short) 0, (short) 0, (short) 0, (short) 0, (short) 0, (short) 0);
        }

        return new BakedTemplate(
                dxList.toShortArray(), dyList.toShortArray(), dzList.toShortArray(), idList.toIntArray(),
                (short) minX, (short) minY, (short) minZ,
                (short) maxX, (short) maxY, (short) maxZ
        );
    }

    public static BakedTemplate fromBlocks(List<int[]> entries) {
        if (entries.isEmpty()) {
            return new BakedTemplate(new short[0], new short[0], new short[0], new int[0],
                    (short) 0, (short) 0, (short) 0, (short) 0, (short) 0, (short) 0);
        }
        int n = entries.size();
        short[] dx = new short[n];
        short[] dy = new short[n];
        short[] dz = new short[n];
        int[] ids = new int[n];
        int minX = Short.MAX_VALUE, minY = Short.MAX_VALUE, minZ = Short.MAX_VALUE;
        int maxX = Short.MIN_VALUE, maxY = Short.MIN_VALUE, maxZ = Short.MIN_VALUE;

        for (int i = 0; i < n; i++) {
            int[] e = entries.get(i);
            short x = (short) e[0];
            short y = (short) e[1];
            short z = (short) e[2];
            dx[i] = x;
            dy[i] = y;
            dz[i] = z;
            ids[i] = e[3];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        return new BakedTemplate(dx, dy, dz, ids,
                (short) minX, (short) minY, (short) minZ,
                (short) maxX, (short) maxY, (short) maxZ);
    }

    public void writeTo(DataOutputStream out) throws IOException {
        out.writeShort(minX);
        out.writeShort(minY);
        out.writeShort(minZ);
        out.writeShort(maxX);
        out.writeShort(maxY);
        out.writeShort(maxZ);
        out.writeInt(blockIds.length);
        for (int i = 0; i < blockIds.length; i++) {
            out.writeShort(dx[i]);
            out.writeShort(dy[i]);
            out.writeShort(dz[i]);
            out.writeInt(blockIds[i]);
        }
    }

    public static BakedTemplate readFrom(DataInputStream in) throws IOException {
        short minX = in.readShort();
        short minY = in.readShort();
        short minZ = in.readShort();
        short maxX = in.readShort();
        short maxY = in.readShort();
        short maxZ = in.readShort();
        int n = in.readInt();
        short[] dx = new short[n];
        short[] dy = new short[n];
        short[] dz = new short[n];
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) {
            dx[i] = in.readShort();
            dy[i] = in.readShort();
            dz[i] = in.readShort();
            ids[i] = in.readInt();
        }
        return new BakedTemplate(dx, dy, dz, ids, minX, minY, minZ, maxX, maxY, maxZ);
    }
}

