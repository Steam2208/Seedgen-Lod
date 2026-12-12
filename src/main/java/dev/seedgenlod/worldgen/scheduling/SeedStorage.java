package dev.seedgenlod.worldgen.scheduling;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.neoforged.fml.loading.FMLPaths;

import javax.annotation.Nullable;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves and persists world seeds per singleplayer world or multiplayer server.
 */
public final class SeedStorage {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type MAP_TYPE = new TypeToken<Map<String, Long>>() {}.getType();
    private static final Path CONFIG_FILE = FMLPaths.CONFIGDIR.get().resolve("seedgenlod-seeds.json");

    private final Map<String, Long> multiplayerSeeds = new ConcurrentHashMap<>();

    public SeedStorage() {
        load();
    }

    /**
     * Returns a stable key for the currently connected world/server, or null if not in a world.
     */
    @Nullable
    public String getCurrentWorldKey(Minecraft mc) {
        if (mc.level == null) {
            return null;
        }
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            return "sp:" + singleplayer.getWorldData().getLevelName();
        }
        ServerData server = mc.getCurrentServer();
        if (server != null) {
            return "mp:" + server.ip;
        }
        return "local:unknown";
    }

    @Nullable
    public Path getSingleplayerWorldDir(Minecraft mc) {
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer == null) {
            return null;
        }
        try {
            return singleplayer.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                    .toAbsolutePath()
                    .normalize();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns an isolated disk-cache key combining world identity, save folder (in SP), and world seed
     * so recreated or identically named worlds (e.g. "Новый мир") never load stale .slod cache files.
     */
    @Nullable
    public String getCurrentCacheWorldKey(Minecraft mc) {
        String baseKey = getCurrentWorldKey(mc);
        if (baseKey == null) {
            return null;
        }
        Long seed = getEffectiveSeed(mc);
        Path worldDir = getSingleplayerWorldDir(mc);
        if (worldDir != null) {
            String seedPart = seed != null ? Long.toUnsignedString(seed, 36) : "noseed";
            return "spdir:" + worldDir + "#s" + seedPart;
        }
        return seed != null ? (baseKey + "#s" + Long.toUnsignedString(seed, 36)) : baseKey;
    }

    /**
     * Resolves the seed for the active world (automatic in singleplayer, stored in multiplayer).
     */
    @Nullable
    public Long getEffectiveSeed(Minecraft mc) {
        if (mc.level == null) {
            return null;
        }
        IntegratedServer singleplayer = mc.getSingleplayerServer();
        if (singleplayer != null) {
            return singleplayer.getWorldData().worldGenOptions().seed();
        }
        String key = getCurrentWorldKey(mc);
        return key != null ? multiplayerSeeds.get(key) : null;
    }

    public void setSeed(String worldKey, long seed) {
        multiplayerSeeds.put(worldKey, seed);
        save();
    }

    public void clearSeed(String worldKey) {
        if (multiplayerSeeds.remove(worldKey) != null) {
            save();
        }
    }

    private void load() {
        if (!Files.exists(CONFIG_FILE)) {
            return;
        }
        try {
            String json = Files.readString(CONFIG_FILE);
            Map<String, Long> loaded = GSON.fromJson(json, MAP_TYPE);
            if (loaded != null) {
                multiplayerSeeds.putAll(loaded);
            }
        } catch (Exception e) {
            SeedgenLodMod.LOGGER.warn("Failed to load seed storage from {}", CONFIG_FILE, e);
        }
    }

    private void save() {
        try {
            Files.createDirectories(CONFIG_FILE.getParent());
            Files.writeString(CONFIG_FILE, GSON.toJson(multiplayerSeeds, MAP_TYPE));
        } catch (IOException e) {
            SeedgenLodMod.LOGGER.warn("Failed to save seed storage to {}", CONFIG_FILE, e);
        }
    }
}

