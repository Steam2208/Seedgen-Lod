package dev.seedgenlod;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * Server-side configuration for Seedgen LOD (dedicated & integrated servers).
 */
public final class ServerConfig {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.BooleanValue SERVER_LOD_ENABLED = BUILDER
            .comment("Enable server-side LOD generation, caching, and network sync.")
            .define("serverLodEnabled", true);

    public static final ModConfigSpec.BooleanValue ALLOW_CLIENT_UPLOADS = BUILDER
            .comment("Allow connected players to upload missing seedgen LOD sections to the server.")
            .define("allowClientUploads", true);

    public static final ModConfigSpec.IntValue MAX_UPLOAD_KB_PER_SEC = BUILDER
            .comment("Per-player bandwidth limit (KB/s) for uploaded LOD sections.")
            .defineInRange("maxUploadKbPerSec", 512, 32, 8192);

    public static final ModConfigSpec SPEC = BUILDER.build();

    private ServerConfig() {
    }
}

