package dev.seedgenlod.bake;

import net.neoforged.fml.ModList;
import net.neoforged.neoforgespi.language.IModInfo;

import javax.annotation.Nullable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * Computes deterministic SHA-256 fingerprints over loaded mods, datapack registries,
 * and client resource packs so baked caches automatically re-bake whenever mods or packs change.
 */
public final class BakedFingerprint {
    private BakedFingerprint() {
    }

    public static List<String> getLoadedModSignatures() {
        try {
            ModList modList = ModList.get();
            if (modList == null) {
                return Collections.emptyList();
            }
            List<IModInfo> mods = modList.getMods();
            List<String> list = new ArrayList<>(mods.size());
            for (IModInfo info : mods) {
                list.add(info.getModId() + "=" + info.getVersion());
            }
            Collections.sort(list);
            return list;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    public static String computeWorldBakeHash(
            List<String> modSignatures,
            String paletteHash,
            Collection<String> biomeKeys,
            @Nullable Collection<String> featureKeys
    ) {
        MessageDigest sha = newSha256();
        feedSorted(sha, "mods", modSignatures);
        sha.update("pal:".getBytes(StandardCharsets.UTF_8));
        sha.update(paletteHash.getBytes(StandardCharsets.UTF_8));
        sha.update((byte) '\n');
        feedSorted(sha, "biomes", biomeKeys);
        if (featureKeys != null) {
            feedSorted(sha, "features", featureKeys);
        }
        return toHex(sha.digest());
    }

    public static String computeClientVisualHash(
            List<String> modSignatures,
            String paletteHash,
            Collection<String> resourcePackIds
    ) {
        return computeClientVisualHash(modSignatures, paletteHash, resourcePackIds, "");
    }

    public static String computeClientVisualHash(
            List<String> modSignatures,
            String paletteHash,
            Collection<String> resourcePackIds,
            @Nullable String atlasModelDigest
    ) {
        MessageDigest sha = newSha256();
        feedSorted(sha, "mods", modSignatures);
        sha.update("pal:".getBytes(StandardCharsets.UTF_8));
        sha.update(paletteHash.getBytes(StandardCharsets.UTF_8));
        sha.update((byte) '\n');
        feedSorted(sha, "packs", resourcePackIds);
        if (atlasModelDigest != null && !atlasModelDigest.isEmpty()) {
            sha.update("atlas:".getBytes(StandardCharsets.UTF_8));
            sha.update(atlasModelDigest.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) '\n');
        }
        return toHex(sha.digest());
    }

    private static void feedSorted(MessageDigest sha, String tag, Collection<String> items) {
        List<String> sorted = new ArrayList<>(items);
        Collections.sort(sorted);
        sha.update(tag.getBytes(StandardCharsets.UTF_8));
        sha.update((byte) ':');
        for (String item : sorted) {
            sha.update(item.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) '\n');
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}

