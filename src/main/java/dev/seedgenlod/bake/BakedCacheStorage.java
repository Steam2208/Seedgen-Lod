package dev.seedgenlod.bake;

import dev.seedgenlod.visual.BiomeColorMap;

import dev.seedgenlod.SeedgenLodMod;

import javax.annotation.Nullable;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent binary disk cache for Stage 1 baked artifacts (BiomeColorMap, feature templates,
 * client visual quads/colors), automatically invalidated when the mod/datapack/resourcepack fingerprint changes.
 */
public final class BakedCacheStorage {
    private static final int MAGIC_WORLD_BAKE = 0x53424B31; // "SBK1"
    private static final int MAGIC_VISUAL_BAKE = 0x53564231; // "SVB1"
    private static final int CACHE_FORMAT_VERSION = 12;

    private final Path cacheRootDir;

    public BakedCacheStorage(Path gameOrServerDir) {
        this.cacheRootDir = gameOrServerDir.resolve("seedgenlod-cache").resolve("baked");
    }

    public record BakedWorldData(
            String fingerprint,
            String paletteHash,
            BiomeColorMap biomeColorMap,
            Map<String, List<BakedTemplate>> featureTemplates,
            Map<String, List<BiomeFeatureEntry>> biomeTreeEntries
    ) {
    }

    public record BiomeFeatureEntry(String featureKey, float approxPerChunk) {
    }

    public record BakedVisualData(
            String visualFingerprint,
            String paletteHash,
            int paletteSize,
            int[] avgRgba,
            long[] primaryUv,
            int[] tintIndex,
            byte[] resolvedShapes,
            float[] resolvedBounds6,
            byte[] tintModes,
            int[] fixedTintRgb
    ) {
    }

    @Nullable
    public BakedWorldData loadWorldBake(String expectedFingerprint, String expectedPaletteHash) {
        Path file = cacheRootDir.resolve("world_" + shortHash(expectedFingerprint) + ".bin");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC_WORLD_BAKE || in.readInt() != CACHE_FORMAT_VERSION) {
                return null;
            }
            String storedFp = in.readUTF();
            String storedPalHash = in.readUTF();
            if (!expectedFingerprint.equals(storedFp) || !expectedPaletteHash.equals(storedPalHash)) {
                return null;
            }
            BiomeColorMap biomeMap = BiomeColorMap.readFrom(in);

            int featCount = in.readInt();
            Map<String, List<BakedTemplate>> templates = new LinkedHashMap<>(featCount);
            for (int i = 0; i < featCount; i++) {
                String fKey = in.readUTF();
                int variantCount = in.readInt();
                List<BakedTemplate> variants = new ArrayList<>(variantCount);
                for (int v = 0; v < variantCount; v++) {
                    variants.add(BakedTemplate.readFrom(in));
                }
                templates.put(fKey, variants);
            }

            int biomeEntryCount = in.readInt();
            Map<String, List<BiomeFeatureEntry>> biomeTrees = new LinkedHashMap<>(biomeEntryCount);
            for (int i = 0; i < biomeEntryCount; i++) {
                String biomeKey = in.readUTF();
                int listCount = in.readInt();
                List<BiomeFeatureEntry> list = new ArrayList<>(listCount);
                for (int j = 0; j < listCount; j++) {
                    String fKey = in.readUTF();
                    float freq = in.readFloat();
                    list.add(new BiomeFeatureEntry(fKey, freq));
                }
                biomeTrees.put(biomeKey, list);
            }

            return new BakedWorldData(storedFp, storedPalHash, biomeMap, templates, biomeTrees);
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.warn("Failed to read cached world bake {}, re-baking", file.getFileName(), e);
            return null;
        }
    }

    public void saveWorldBake(BakedWorldData data) {
        try {
            Files.createDirectories(cacheRootDir);
            Path file = cacheRootDir.resolve("world_" + shortHash(data.fingerprint()) + ".bin");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                out.writeInt(MAGIC_WORLD_BAKE);
                out.writeInt(CACHE_FORMAT_VERSION);
                out.writeUTF(data.fingerprint());
                out.writeUTF(data.paletteHash());
                data.biomeColorMap().writeTo(out);

                out.writeInt(data.featureTemplates().size());
                for (var entry : data.featureTemplates().entrySet()) {
                    out.writeUTF(entry.getKey());
                    List<BakedTemplate> variants = entry.getValue();
                    out.writeInt(variants.size());
                    for (BakedTemplate t : variants) {
                        t.writeTo(out);
                    }
                }

                out.writeInt(data.biomeTreeEntries().size());
                for (var entry : data.biomeTreeEntries().entrySet()) {
                    out.writeUTF(entry.getKey());
                    List<BiomeFeatureEntry> list = entry.getValue();
                    out.writeInt(list.size());
                    for (BiomeFeatureEntry ref : list) {
                        out.writeUTF(ref.featureKey());
                        out.writeFloat(ref.approxPerChunk());
                    }
                }
            }
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.warn("Failed to persist world bake cache", e);
        }
    }

    @Nullable
    public BakedVisualData loadVisualBake(String expectedVisualFp, String expectedPaletteHash, int expectedPaletteSize) {
        Path file = cacheRootDir.resolve("visual_" + shortHash(expectedVisualFp) + ".bin");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC_VISUAL_BAKE || in.readInt() != CACHE_FORMAT_VERSION) {
                return null;
            }
            String storedFp = in.readUTF();
            String storedPalHash = in.readUTF();
            int size = in.readInt();
            if (!expectedVisualFp.equals(storedFp) || !expectedPaletteHash.equals(storedPalHash) || size != expectedPaletteSize) {
                return null;
            }
            int[] avgRgba = new int[size];
            long[] uvs = new long[size];
            int[] tints = new int[size];
            byte[] shapes = new byte[size];
            float[] bounds6 = new float[size * 6];
            byte[] tintModes = new byte[size];
            int[] fixedTintRgb = new int[size];
            for (int i = 0; i < size; i++) {
                avgRgba[i] = in.readInt();
                uvs[i] = in.readLong();
                tints[i] = in.readInt();
                shapes[i] = in.readByte();
                int off = i * 6;
                for (int k = 0; k < 6; k++) {
                    bounds6[off + k] = in.readFloat();
                }
                tintModes[i] = in.readByte();
                fixedTintRgb[i] = in.readInt();
            }
            return new BakedVisualData(storedFp, storedPalHash, size, avgRgba, uvs, tints, shapes, bounds6, tintModes, fixedTintRgb);
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.warn("Failed to read cached visual bake {}, re-baking", file.getFileName(), e);
            return null;
        }
    }

    public void saveVisualBake(BakedVisualData data) {
        try {
            Files.createDirectories(cacheRootDir);
            Path file = cacheRootDir.resolve("visual_" + shortHash(data.visualFingerprint()) + ".bin");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                out.writeInt(MAGIC_VISUAL_BAKE);
                out.writeInt(CACHE_FORMAT_VERSION);
                out.writeUTF(data.visualFingerprint());
                out.writeUTF(data.paletteHash());
                int n = data.paletteSize();
                out.writeInt(n);
                for (int i = 0; i < n; i++) {
                    out.writeInt(data.avgRgba()[i]);
                    out.writeLong(data.primaryUv()[i]);
                    out.writeInt(data.tintIndex()[i]);
                    out.writeByte(data.resolvedShapes()[i]);
                    int off = i * 6;
                    for (int k = 0; k < 6; k++) {
                        out.writeFloat(data.resolvedBounds6()[off + k]);
                    }
                    out.writeByte(data.tintModes()[i]);
                    out.writeInt(data.fixedTintRgb()[i]);
                }
            }
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.warn("Failed to persist visual bake cache", e);
        }
    }

    private static String shortHash(String fullHex) {
        return fullHex.length() > 16 ? fullHex.substring(0, 16) : fullHex;
    }
}

