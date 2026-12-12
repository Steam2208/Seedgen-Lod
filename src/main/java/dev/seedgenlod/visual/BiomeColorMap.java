package dev.seedgenlod.visual;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Headless flat primitive color & climate table for all registered biomes (vanilla + modded + datapacks).
 */
public final class BiomeColorMap {
    private final String[] biomeKeys;
    private final int[] grassColors;
    private final int[] foliageColors;
    private final int[] waterColors;
    private final float[] baseTemperatures;
    private final boolean[] hasPrecipitation;
    private final Object2IntOpenHashMap<String> keyToId;

    public BiomeColorMap(
            String[] biomeKeys,
            int[] grassColors,
            int[] foliageColors,
            int[] waterColors,
            float[] baseTemperatures,
            boolean[] hasPrecipitation
    ) {
        this.biomeKeys = biomeKeys;
        this.grassColors = grassColors;
        this.foliageColors = foliageColors;
        this.waterColors = waterColors;
        this.baseTemperatures = baseTemperatures;
        this.hasPrecipitation = hasPrecipitation;
        this.keyToId = new Object2IntOpenHashMap<>(biomeKeys.length);
        this.keyToId.defaultReturnValue(-1);
        for (int i = 0; i < biomeKeys.length; i++) {
            this.keyToId.put(biomeKeys[i], i);
        }
    }

    public static BiomeColorMap bakeFromRegistry(Registry<Biome> biomeRegistry) {
        List<Map.Entry<ResourceLocation, Biome>> entries = new ArrayList<>();
        for (var entry : biomeRegistry.entrySet()) {
            entries.add(Map.entry(entry.getKey().location(), entry.getValue()));
        }
        entries.sort(Comparator.comparing(e -> e.getKey().toString()));

        int n = entries.size();
        String[] keys = new String[n];
        int[] grass = new int[n];
        int[] foliage = new int[n];
        int[] water = new int[n];
        float[] temps = new float[n];
        boolean[] precip = new boolean[n];

        for (int i = 0; i < n; i++) {
            ResourceLocation loc = entries.get(i).getKey();
            Biome biome = entries.get(i).getValue();
            keys[i] = loc.toString();
            grass[i] = 0xFF000000 | (biome.getGrassColor(0.0, 0.0) & 0x00FFFFFF);
            foliage[i] = 0xFF000000 | (biome.getFoliageColor() & 0x00FFFFFF);
            water[i] = 0xFF000000 | (biome.getWaterColor() & 0x00FFFFFF);
            temps[i] = biome.getBaseTemperature();
            precip[i] = biome.hasPrecipitation();
        }
        return new BiomeColorMap(keys, grass, foliage, water, temps, precip);
    }

    public int size() {
        return biomeKeys.length;
    }

    public int getBiomeId(ResourceLocation location) {
        return location == null ? -1 : keyToId.getInt(location.toString());
    }

    public int getBiomeId(String key) {
        return key == null ? -1 : keyToId.getInt(key);
    }

    public String getBiomeKey(int id) {
        return (id >= 0 && id < biomeKeys.length) ? biomeKeys[id] : "minecraft:plains";
    }

    public int getGrassColor(int id) {
        return (id >= 0 && id < grassColors.length) ? grassColors[id] : 0xFF79C05A;
    }

    public int getFoliageColor(int id) {
        return (id >= 0 && id < foliageColors.length) ? foliageColors[id] : 0xFF59AE30;
    }

    public int getWaterColor(int id) {
        return (id >= 0 && id < waterColors.length) ? waterColors[id] : 0xFF3F76E4;
    }

    public float getBaseTemperature(int id) {
        return (id >= 0 && id < baseTemperatures.length) ? baseTemperatures[id] : 0.8f;
    }

    public boolean hasPrecipitation(int id) {
        return id >= 0 && id < hasPrecipitation.length && hasPrecipitation[id];
    }

    public void writeTo(DataOutputStream out) throws IOException {
        out.writeInt(biomeKeys.length);
        for (int i = 0; i < biomeKeys.length; i++) {
            out.writeUTF(biomeKeys[i]);
            out.writeInt(grassColors[i]);
            out.writeInt(foliageColors[i]);
            out.writeInt(waterColors[i]);
            out.writeFloat(baseTemperatures[i]);
            out.writeBoolean(hasPrecipitation[i]);
        }
    }

    public static BiomeColorMap readFrom(DataInputStream in) throws IOException {
        int n = in.readInt();
        String[] keys = new String[n];
        int[] grass = new int[n];
        int[] foliage = new int[n];
        int[] water = new int[n];
        float[] temps = new float[n];
        boolean[] precip = new boolean[n];
        for (int i = 0; i < n; i++) {
            keys[i] = in.readUTF();
            grass[i] = in.readInt();
            foliage[i] = in.readInt();
            water[i] = in.readInt();
            temps[i] = in.readFloat();
            precip[i] = in.readBoolean();
        }
        return new BiomeColorMap(keys, grass, foliage, water, temps, precip);
    }
}

