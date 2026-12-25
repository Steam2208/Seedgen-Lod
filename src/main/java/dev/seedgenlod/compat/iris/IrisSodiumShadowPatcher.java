package dev.seedgenlod.compat.iris;



import dev.seedgenlod.SeedgenLodMod;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Patches Iris's Sodium terrain shaders (solid/cutout) and deferred/composite surface-lighting
 * passes so real loaded chunks both inside and beyond {@code shadowDistance} receive accurate
 * long-range mountain shadows before specular/SSS/TAAU passes.
 */
public final class IrisSodiumShadowPatcher {
    private static final Pattern MAIN_PATTERN = Pattern.compile("(?m)^\\s*void\\s+main\\s*\\(");
    private static final Pattern MAIN_ANYWHERE_PATTERN = Pattern.compile("\\bvoid\\s+main\\s*\\(");
    private static final Pattern SHADOW_SAMPLER_NAME_PATTERN =
            Pattern.compile("\\bsampler2DShadow\\s+([A-Za-z_]\\w*)");
    private static final Pattern SHADOW_2D_ALIAS_PATTERN =
            Pattern.compile("\\buniform\\s+sampler2D\\s+(shadow)\\b");
    private static final Pattern DEPTH_TEX1_PATTERN =
            Pattern.compile("\\buniform\\s+sampler2D\\s+depthtex1\\b");
    private static final Pattern DEPTH_TEX0_PATTERN =
            Pattern.compile("\\buniform\\s+sampler2D\\s+depthtex0\\b");
    private static final Pattern SHADOW_CALL_PATTERN = Pattern.compile(
            "\\b(texture2DLod|textureLod|textureProj|textureOffset|textureGrad|texture2D|texture|shadow2DLod|shadow2D|texelFetchOffset|texelFetch2D|texelFetch)\\s*\\("
    );
    private static final Pattern DISTANT_SHADOW_CALL_PATTERN = Pattern.compile(
            "\\b(get_screen_space_shadows|get_lightmap_shadows|SubsurfaceScattering_sun)\\s*\\("
    );
    private static final Pattern PHOTON_BLOCKER_SEARCH_CALL_PATTERN = Pattern.compile(
            "\\bblocker_search\\s*\\(\\s*scene_pos\\s*,\\s*dither\\s*,"
    );
    private static final Pattern BLISS_FALLBACK_DECL_PATTERN = Pattern.compile(
            "\\bfloat\\s+LM_shadowMapFallback\\s*=\\s*([^;]+);"
    );
    private static final Pattern COMPLEMENTARY_SKYLIGHT_FALLBACK_PATTERN = Pattern.compile(
            "\\bfloat\\s+skyLightShadowMult\\s*=\\s*([^;]+);"
    );
    private static final Pattern MIN_SHADOW_FAR_PATTERN = Pattern.compile(
            "\\bmin\\s*\\(\\s*shadowDistance\\s*,\\s*far\\s*\\)"
    );
    private static final Pattern DRAW_DISTANT_WATER_DEF_PATTERN = Pattern.compile(
            "(?m)^\\s*vec4\\s+draw_distant_water\\s*\\("
    );
    private static final Pattern WATER_FOG_SIMPLE_CALL_PATTERN = Pattern.compile(
            "(?m)^(\\s*)mat2x3\\s+water_fog\\s*=\\s*water_fog_simple\\s*\\("
    );
    private static final Pattern DH_SCREEN_SPACE_SHADOW_PATTERN = Pattern.compile(
            "\\bGetLODShadows\\s*\\("
    );
    private static final Pattern PHOTON_VL_SKY_SCATTER_PATTERN = Pattern.compile(
            "scattering\\s*\\+=\\s*2\\.0\\s*\\*\\s*light_sky\\s*\\*\\s*vec2\\s*\\(\\s*isotropic_phase\\s*\\)\\s*\\*\\s*ambient_color\\s*;"
    );
    private static final Pattern COMPLEMENTARY_DH_LOD_SHADOW_MUL_PATTERN = Pattern.compile(
            "color\\.rgb\\s*\\*=\\s*0\\.5f?\\s*\\+\\s*0\\.5f?\\s*\\*\\s*GetLODShadows\\s*\\([^;]+dhDepthTex[^;]+\\)\\s*;"
    );
    private static final Pattern COMPLEMENTARY_DO_LIGHTING_CALL_PATTERN = Pattern.compile(
            "(?m)^([ \\t]*)DoLighting\\s*\\(\\s*color\\s*,\\s*shadowMult\\s*,"
    );
    private static final Pattern PHOTON_VPS_SSS_ADD_PATTERN = Pattern.compile(
            "lighting\\s*\\+=\\s*diffuse\\s*\\*\\s*shadows\\s*\\+\\s*bounced\\s*\\+\\s*sss\\s*;"
    );
    private static final Pattern PHOTON_TERRAIN_CLOUDS_IF_PATTERN = Pattern.compile(
            "if\\s*\\(\\s*sqr\\s*\\(\\s*clouds_apparent_distance\\s*\\)\\s*<\\s*length_squared\\s*\\(\\s*position_view\\s*\\)\\s*\\)"
    );
    private static final Pattern PHOTON_TRANSLUCENT_CLOUDS_IF_PATTERN = Pattern.compile(
            "if\\s*\\(\\s*clouds_apparent_distance\\s*<\\s*view_distance\\s*\\)"
    );

    private static final String VERT_INIT_CALL = "_vert_init();";
    private static final String SENTINEL = "seedgen_applySunShadow";
    private static final String FRAG_SENTINEL = "seedgen_applyShadowSample";

    private static final String CLIPMAP_SAMPLING_HELPERS = """
            uniform int u_SeedgenShadowEnabled;
            uniform int u_SeedgenSubtleVertexTint;
            uniform sampler2D u_SeedgenShadowNear;
            uniform sampler2D u_SeedgenShadowFar;
            uniform vec3 u_SeedgenCamPos;
            uniform vec2 u_SeedgenNearOrigin;
            uniform vec2 u_SeedgenFarOrigin;
            uniform float u_SeedgenNearSpan;
            uniform float u_SeedgenFarSpan;

            float seedgen_sampleSunVisibility(vec3 worldPos) {
                if (u_SeedgenShadowEnabled == 0) {
                    return 1.0;
                }
                vec2 sh = vec2(1.0, -2048.0);
                vec2 nearUv = (worldPos.xz - u_SeedgenNearOrigin) / max(1.0, u_SeedgenNearSpan);
                if (nearUv.x >= 0.02 && nearUv.x <= 0.98 && nearUv.y >= 0.02 && nearUv.y <= 0.98) {
                    vec2 sNear = textureLod(u_SeedgenShadowNear, nearUv, 0.0).rg;
                    vec2 farUv = (worldPos.xz - u_SeedgenFarOrigin) / max(1.0, u_SeedgenFarSpan);
                    if (farUv.x >= 0.01 && farUv.x <= 0.99 && farUv.y >= 0.01 && farUv.y <= 0.99) {
                        float edge = min(min(nearUv.x, 1.0 - nearUv.x), min(nearUv.y, 1.0 - nearUv.y));
                        float blend = smoothstep(0.02, 0.22, edge);
                        vec2 sFar = textureLod(u_SeedgenShadowFar, farUv, 0.0).rg;
                        sh = mix(sFar, sNear, blend);
                    } else {
                        sh = sNear;
                    }
                } else {
                    vec2 farUv = (worldPos.xz - u_SeedgenFarOrigin) / max(1.0, u_SeedgenFarSpan);
                    if (farUv.x >= 0.005 && farUv.x <= 0.995 && farUv.y >= 0.005 && farUv.y <= 0.995) {
                        sh = textureLod(u_SeedgenShadowFar, farUv, 0.0).rg;
                    }
                }
                if (sh.g <= -1500.0) {
                    return 1.0;
                }
                float inShadowCone = 1.0 - smoothstep(sh.g - 5.0, sh.g + 12.0, worldPos.y);
                // Clipmap encodes sh.r in [0.24..1.0]; remap to [0..1] so shadowtex0 gating blocks leaked sunlight
                float sunOcc = clamp((sh.r - 0.24) / 0.76, 0.0, 1.0);
                return mix(1.0, sunOcc, inShadowCone);
            }
            """;

    private static final String VERTEX_SHADOW_HELPERS = CLIPMAP_SAMPLING_HELPERS + """
            uniform float u_SeedgenCaveFactor;
            out float v_SeedgenSunVis;

            void seedgen_applySunShadow() {
                v_SeedgenSunVis = 1.0;
                float caveBlock = 1.0 - u_SeedgenCaveFactor * (1.0 - smoothstep(48.0, 192.0, _vert_tex_light_coord.y));
                if (u_SeedgenShadowEnabled == 0) {
                    v_SeedgenSunVis = caveBlock;
                    return;
                }
                vec3 seedgenWorldPos = (_vert_position + u_RegionOffset + _get_draw_translation(_draw_id)) + u_SeedgenCamPos;
                float sunVis = seedgen_sampleSunVisibility(seedgenWorldPos);
                v_SeedgenSunVis = sunVis * caveBlock;
                // When the shaderpack shadow/composite sampler is gated directly, keep native vertex color and
                // skyLight untouched so sky ambient fill matches native shaderpack shadows.
                if (u_SeedgenSubtleVertexTint != 0 || sunVis >= 0.995 || _vert_tex_light_coord.y <= 88.0) {
                    return;
                }
                float skyFade = smoothstep(88.0, 144.0, _vert_tex_light_coord.y);
                vec3 tintMin = vec3(0.42, 0.49, 0.63);
                float lmDrop = 112.0;
                _vert_color.rgb *= mix(tintMin, vec3(1.0), sunVis);
                _vert_tex_light_coord.y = max(88.0, _vert_tex_light_coord.y - (1.0 - sunVis) * lmDrop * skyFade);
            }
            """;

    private static final String SODIUM_FRAGMENT_HELPERS = """
            uniform int u_SeedgenShadowEnabled;
            uniform int u_SeedgenNearLodShadows;
            uniform float u_SeedgenCaveFactor;
            in float v_SeedgenSunVis;

            float seedgen_fragSunVis() {
                if (u_SeedgenShadowEnabled == 0 && u_SeedgenCaveFactor <= 0.001) {
                    return 1.0;
                }
                return clamp(v_SeedgenSunVis, 0.0, 1.0);
            }

            float seedgen_applyShadowSample(float s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowSample(vec4 s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowFetch(vec4 s, float gate) {
                return mix(vec4(0.01), s, gate);
            }
            """;

    private static final String VANILLA_TERRAIN_FRAGMENT_HELPERS = CLIPMAP_SAMPLING_HELPERS + """
            uniform int u_SeedgenNearLodShadows;
            uniform float u_SeedgenCaveFactor;
            in vec3 v_SeedgenRelPos;
            in float v_SeedgenCaveBlock;
            float seedgen_cachedVanillaSunVis = -1.0;

            float seedgen_fragSunVis() {
                if (seedgen_cachedVanillaSunVis >= 0.0) {
                    return seedgen_cachedVanillaSunVis;
                }
                if (u_SeedgenShadowEnabled == 0 && u_SeedgenCaveFactor <= 0.001) {
                    seedgen_cachedVanillaSunVis = 1.0;
                    return 1.0;
                }
                float caveGate = clamp(v_SeedgenCaveBlock, 0.0, 1.0);
                if (u_SeedgenShadowEnabled == 0) {
                    seedgen_cachedVanillaSunVis = caveGate;
                    return seedgen_cachedVanillaSunVis;
                }
                vec3 seedgenWorldPos = v_SeedgenRelPos + u_SeedgenCamPos;
                seedgen_cachedVanillaSunVis = clamp(seedgen_sampleSunVisibility(seedgenWorldPos) * caveGate, 0.0, 1.0);
                return seedgen_cachedVanillaSunVis;
            }

            float seedgen_applyShadowSample(float s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowSample(vec4 s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowFetch(vec4 s, float gate) {
                return mix(vec4(0.01), s, gate);
            }
            """;

    private static final String DISTANT_WATER_SHADOW_HELPER = """
            float seedgen_sampleDistantWaterSunVis(vec3 worldPos) {
                float vis = seedgen_sampleSunVisibility(worldPos);
            #if defined SHADOW && (defined WORLD_OVERWORLD || defined WORLD_END)
                if (u_SeedgenNearLodShadows != 0) {
                    vec3 shScenePos = worldPos - cameraPosition + vec3(0.0, 0.25, 0.0);
                    vec4 shView = shadowModelView * vec4(shScenePos, 1.0);
                    vec4 shClip4 = shadowProjection * shView;
                    vec3 shClip = shClip4.xyz / max(1e-5, shClip4.w);
                    float maxAbs = max(abs(shClip.x), abs(shClip.y));
                    if (maxAbs < 0.99) {
            #ifdef SHADOW_DISTORTION
                        float seedgen_distort = SHADOW_DISTORTION;
            #else
                        float seedgen_distort = 0.85;
            #endif
            #ifdef SHADOW_DEPTH_SCALE
                        float seedgen_depthScale = SHADOW_DEPTH_SCALE;
            #else
                        float seedgen_depthScale = 0.2;
            #endif
                        float x2 = shClip.x * shClip.x;
                        float y2 = shClip.y * shClip.y;
                        float ql = sqrt(sqrt(x2 * x2 + y2 * y2));
                        float df = ql * seedgen_distort + (1.0 - seedgen_distort);
                        vec2 shUv = (shClip.xy / max(1e-4, df)) * 0.5 + 0.5;
                        float shZ = (shClip.z * seedgen_depthScale) * 0.5 + 0.5;
                        float px = 1.0 / max(1024.0, float(textureSize(shadowtex1, 0).x));
                        float lit = 0.0;
                        lit += (shZ - 0.0008 <= textureLod(shadowtex1, shUv + vec2(-px, -px), 0.0).x) ? 1.0 : 0.0;
                        lit += (shZ - 0.0008 <= textureLod(shadowtex1, shUv + vec2( px, -px), 0.0).x) ? 1.0 : 0.0;
                        lit += (shZ - 0.0008 <= textureLod(shadowtex1, shUv + vec2(-px,  px), 0.0).x) ? 1.0 : 0.0;
                        lit += (shZ - 0.0008 <= textureLod(shadowtex1, shUv + vec2( px,  px), 0.0).x) ? 1.0 : 0.0;
                        lit *= 0.25;
                        float edgeFade = smoothstep(0.84, 0.98, maxAbs);
                        vis = min(vis, mix(lit, 1.0, edgeFade));
                    }
                }
            #endif
                return vis;
            }
            """;

    private static final String COMPOSITE_TOP_HELPERS = """
            uniform int u_SeedgenNearLodShadows;
            uniform float u_SeedgenTaaScale;
            uniform float u_SeedgenCaveFactor;
            float seedgen_cachedSunVis = -1.0;
            float seedgen_sampleCompositeSunVisibility();

            float seedgen_applyShadowSample(float s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowSample(vec4 s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowFetch(vec4 s, float gate) {
                return mix(vec4(0.01), s, gate);
            }
            """;

    private static final String COMPOSITE_DH_TOP_HELPERS = """
            int seedgen_cachedIsDh = -1;
            bool seedgen_isDhPixel();
            bool seedgen_shouldBypassDhSsrt();
            """;

    private static final String VOLUMETRIC_TOP_HELPERS = """
            uniform float u_SeedgenCaveFactor;

            float seedgen_sampleVolumetricCaveGate() {
                return clamp(1.0 - u_SeedgenCaveFactor, 0.0, 1.0);
            }

            float seedgen_applyShadowSample(float s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowSample(vec4 s, float gate) {
                return s * gate;
            }

            vec4 seedgen_applyShadowFetch(vec4 s, float gate) {
                return mix(vec4(0.01), s, gate);
            }
            """;

    private static volatile boolean sodiumHookActive = false;
    private static volatile boolean sodiumShadowFragActive = false;
    private static volatile boolean vanillaTerrainShadowFragActive = false;
    private static volatile boolean compositeShadowHookActive = false;
    private static volatile boolean compositeDhShadowHookActive = false;
    private static volatile boolean dhScreenSpaceShadowActive = false;

    private IrisSodiumShadowPatcher() {
    }

    public static void markSodiumHookInstalled() {
        sodiumHookActive = true;
    }

    public static boolean isSodiumHookActive() {
        return sodiumHookActive;
    }

    public static boolean isVanillaTerrainShadowFragActive() {
        return vanillaTerrainShadowFragActive;
    }

    public static void resetPipelineHooks() {
        sodiumHookActive = false;
        sodiumShadowFragActive = false;
        vanillaTerrainShadowFragActive = false;
        compositeShadowHookActive = false;
        compositeDhShadowHookActive = false;
        dhScreenSpaceShadowActive = false;
    }

    public static int getSubtleVertexTintInt() {
        return (sodiumShadowFragActive || compositeShadowHookActive) ? 1 : 0;
    }

    /**
     * Returns {@code true} when DH LOD vertex {@code skyLight} should stay unattenuated by the
     * mountain clipmap: either a deferred/composite lighting pass already gates direct sunlight on
     * DH pixels via {@code dhDepthTex} (preserving native sky ambient in Bliss, Photon, etc.), or
     * the shaderpack already applies its own screen-space DH shadows (e.g. Complementary
     * {@code GetLODShadows}), where lowering vertex {@code skyLight} would double-darken shadows.
     */
    public static boolean shouldSuppressDhVertexSkyLightShadow() {
        return compositeDhShadowHookActive || dhScreenSpaceShadowActive;
    }

    public static boolean shouldPatchPassName(String passName) {
        return "terrain".equals(passName)
                || "terrain_cutout".equals(passName)
                || "translucent".equals(passName);
    }

    public static boolean shouldPatchVanillaTerrainPassName(String passName) {
        return "terrain_cutout".equals(passName)
                || "terrain_solid".equals(passName);
    }

    /**
     * Coordinated vertex+fragment patch for Iris's non-Sodium {@code TERRAIN_CUTOUT}/{@code TERRAIN_SOLID}
     * programs (used by {@code DhCrossFoliagePass} and {@code IrisLodRenderer}). Passes camera-relative
     * world position from the vertex shader and samples the mountain sun-shadow clipmap in the fragment
     * shader (matching {@code dh_terrain} 1:1 with zero vertex texture fetches). Skips both stages on
     * deferred shaderpacks where sun shadows are applied later in composite/deferred passes.
     *
     * @return {@code String[]{patchedVert, patchedFrag}}
     */
    public static String[] patchVanillaTerrainShaders(String passName, String vertSrc, String fragSrc) {
        if (!shouldPatchVanillaTerrainPassName(passName)
                || vertSrc == null || vertSrc.isEmpty()
                || fragSrc == null || fragSrc.isEmpty()
                || vertSrc.contains("v_SeedgenRelPos")
                || vertSrc.contains(SENTINEL)
                || fragSrc.contains(FRAG_SENTINEL)
                || fragSrc.contains("seedgen_fragSunVis")) {
            return new String[]{vertSrc, fragSrc};
        }

        Matcher fragMainMatcher = MAIN_PATTERN.matcher(fragSrc);
        if (!fragMainMatcher.find()) {
            fragMainMatcher = MAIN_ANYWHERE_PATTERN.matcher(fragSrc);
            if (!fragMainMatcher.find()) {
                return new String[]{vertSrc, fragSrc};
            }
        }
        int fragMainPos = fragMainMatcher.start();
        Matcher doLightingMatcher = COMPLEMENTARY_DO_LIGHTING_CALL_PATTERN.matcher(fragSrc);
        doLightingMatcher.region(fragMainPos, fragSrc.length());
        boolean hasDoLighting = doLightingMatcher.find();

        if (!hasDoLighting && !hasShadowSampler(fragSrc)) {
            return new String[]{vertSrc, fragSrc};
        }

        boolean hasIrisPos = vertSrc.contains("iris_Position");
        Matcher vertMainMatcher = MAIN_PATTERN.matcher(vertSrc);
        boolean hasVertMain = vertMainMatcher.find();
        if (!hasVertMain) {
            vertMainMatcher = MAIN_ANYWHERE_PATTERN.matcher(vertSrc);
            hasVertMain = vertMainMatcher.find();
        }
        if (!hasIrisPos || !hasVertMain) {
            SeedgenLodMod.LOGGER.warn("Skipped Iris vanilla '{}' shader patch (hasIrisPos={}, hasVertMain={})",
                    passName, hasIrisPos, hasVertMain);
            return new String[]{vertSrc, fragSrc};
        }
        int vertBracePos = vertSrc.indexOf('{', vertMainMatcher.end());
        if (vertBracePos < 0) {
            return new String[]{vertSrc, fragSrc};
        }

        String rewrittenFrag;
        String mode;
        if (hasDoLighting) {
            String indent = doLightingMatcher.group(1);
            StringBuilder fb = new StringBuilder(fragSrc.length() + 64);
            fb.append(fragSrc, 0, doLightingMatcher.start());
            fb.append(indent).append("shadowMult *= vec3(seedgen_fragSunVis());\n");
            fb.append(fragSrc, doLightingMatcher.start(), fragSrc.length());
            rewrittenFrag = fb.toString();
            Matcher mainAfter = MAIN_PATTERN.matcher(rewrittenFrag);
            if (mainAfter.find()) {
                rewrittenFrag = rewriteMinShadowDistanceFar(rewrittenFrag, mainAfter.start());
            }
            mode = "doLighting";
        } else {
            Set<String> shadowSamplers = collectShadowSamplerNames(fragSrc);
            rewrittenFrag = rewriteShadowSamplerCalls(fragSrc, shadowSamplers, "seedgen_fragSunVis()");
            if (rewrittenFrag.equals(fragSrc)) {
                return new String[]{vertSrc, fragSrc};
            }
            Matcher mainAfter = MAIN_PATTERN.matcher(rewrittenFrag);
            if (mainAfter.find()) {
                rewrittenFrag = rewriteMinShadowDistanceFar(rewrittenFrag, mainAfter.start());
            }
            rewrittenFrag = rewriteComplementarySkyLightFallback(rewrittenFrag, "seedgen_fragSunVis()");
            mode = "shadowSampler";
        }

        int fragInsertPos = findTopPreambleEnd(rewrittenFrag);
        if (fragInsertPos < 0) {
            return new String[]{vertSrc, fragSrc};
        }
        String patchedFrag = rewrittenFrag.substring(0, fragInsertPos)
                + "\n" + VANILLA_TERRAIN_FRAGMENT_HELPERS + "\n"
                + rewrittenFrag.substring(fragInsertPos);

        String posExpr = vertSrc.contains("iris_ChunkOffset")
                ? "(iris_Position + iris_ChunkOffset)"
                : "iris_Position";
        boolean hasUv2 = vertSrc.contains("iris_UV2");
        String caveBlockExpr = hasUv2
                ? "1.0 - u_SeedgenCaveFactor * (1.0 - smoothstep(48.0, 192.0, float(iris_UV2.y)))"
                : "clamp(1.0 - u_SeedgenCaveFactor, 0.0, 1.0)";
        String vanillaVertHelpers = """
                uniform float u_SeedgenCaveFactor;
                out vec3 v_SeedgenRelPos;
                out float v_SeedgenCaveBlock;

                void seedgen_passVanillaWorldPos() {
                    v_SeedgenRelPos = %POS_EXPR%;
                    v_SeedgenCaveBlock = %CAVE_BLOCK%;
                }
                """.replace("%POS_EXPR%", posExpr).replace("%CAVE_BLOCK%", caveBlockExpr);

        int vertMainPos = vertMainMatcher.start();
        StringBuilder vertOut = new StringBuilder(vertSrc.length() + vanillaVertHelpers.length() + 48);
        vertOut.append(vertSrc, 0, vertMainPos);
        vertOut.append('\n').append(vanillaVertHelpers).append('\n');
        vertOut.append(vertSrc, vertMainPos, vertBracePos + 1);
        vertOut.append("\n    seedgen_passVanillaWorldPos();");
        vertOut.append(vertSrc, vertBracePos + 1, vertSrc.length());

        vanillaTerrainShadowFragActive = true;
        SeedgenLodMod.LOGGER.info(
                "Patched Iris vanilla '{}' shaders for fragment-stage mountain sun-shadow clipmap (mode={}, pos={}, uv2={})",
                passName, mode, posExpr, hasUv2);
        return new String[]{vertOut.toString(), patchedFrag};
    }

    public static String patchVertexShader(String src) {
        if (src == null || src.isEmpty() || src.contains(SENTINEL)) {
            return src;
        }
        if (!src.contains(VERT_INIT_CALL)
                || !src.contains("u_RegionOffset")
                || !src.contains("_vert_position")
                || !src.contains("_vert_tex_light_coord")
                || !src.contains("_vert_color")) {
            return src;
        }
        Matcher mainMatcher = MAIN_PATTERN.matcher(src);
        if (!mainMatcher.find()) {
            return src;
        }

        int mainPos = mainMatcher.start();
        String patched = src.substring(0, mainPos)
                + "\n" + VERTEX_SHADOW_HELPERS + "\n"
                + src.substring(mainPos);

        int callPos = patched.indexOf(VERT_INIT_CALL, mainPos);
        if (callPos < 0) {
            return src;
        }
        return patched.substring(0, callPos)
                + VERT_INIT_CALL + " " + SENTINEL + "();"
                + patched.substring(callPos + VERT_INIT_CALL.length());
    }

    public static String patchSodiumFragmentShader(String fragSrc) {
        return patchSodiumFragmentShader("terrain", fragSrc);
    }

    public static String patchSodiumFragmentShader(String passName, String fragSrc) {
        if (fragSrc == null || fragSrc.isEmpty() || fragSrc.contains(FRAG_SENTINEL)) {
            return fragSrc;
        }
        if (!hasShadowSampler(fragSrc)) {
            return fragSrc;
        }
        Set<String> shadowSamplers = collectShadowSamplerNames(fragSrc);
        String rewritten = rewriteShadowSamplerCalls(fragSrc, shadowSamplers, "seedgen_fragSunVis()");
        if (rewritten.equals(fragSrc)) {
            return fragSrc;
        }
        Matcher mainAfterRewrite = MAIN_PATTERN.matcher(rewritten);
        if (mainAfterRewrite.find()) {
            rewritten = rewriteMinShadowDistanceFar(rewritten, mainAfterRewrite.start());
        }
        String beforeSkyFallback = rewritten;
        rewritten = rewriteComplementarySkyLightFallback(rewritten, "seedgen_fragSunVis()");
        boolean skyFallbackPatched = !rewritten.equals(beforeSkyFallback);
        int insertPos = findTopPreambleEnd(rewritten);
        if (insertPos < 0) {
            return fragSrc;
        }
        String injected = rewritten.substring(0, insertPos)
                + "\n" + SODIUM_FRAGMENT_HELPERS + "\n"
                + rewritten.substring(insertPos);
        if (!"translucent".equals(passName)) {
            sodiumShadowFragActive = true;
        }
        SeedgenLodMod.LOGGER.info("Patched Iris Sodium '{}' fragment shader shadowmap lookups (skyLightFallback={})",
                passName, skyFallbackPatched);
        return injected;
    }

    public static String patchCompositeFragmentShader(String passName, String fragSrc) {
        if (passName == null || fragSrc == null || fragSrc.isEmpty()) {
            return fragSrc;
        }
        String result = fragSrc;
        if ((passName.startsWith("deferred") || passName.startsWith("composite"))
                && result.contains("dhDepthTex")
                && DH_SCREEN_SPACE_SHADOW_PATTERN.matcher(result).find()) {
            if (!dhScreenSpaceShadowActive) {
                dhScreenSpaceShadowActive = true;
                SeedgenLodMod.LOGGER.info(
                        "Detected native screen-space DH shadows in '{}'; suppressing duplicate DH vertex skyLight darkening",
                        passName);
            }
            Matcher lodMul = COMPLEMENTARY_DH_LOD_SHADOW_MUL_PATTERN.matcher(result);
            if (lodMul.find()) {
                result = lodMul.replaceAll("color.rgb *= 1.0;");
                SeedgenLodMod.LOGGER.info(
                        "Neutralized multiplicative DH GetLODShadows in '{}' (shadows routed to dh_terrain shadowMult)",
                        passName);
            }
        }
        if (!result.contains(FRAG_SENTINEL)) {
            result = patchCompositeShadowPasses(passName, result);
        }
        result = patchDistantWaterComposite(passName, result);
        result = patchCaveCloudBleed(passName, result);
        return result;
    }

    private static String patchCompositeShadowPasses(String passName, String fragSrc) {
        boolean surfacePass = isSurfaceCompositePass(passName, fragSrc);
        boolean volumetricCavePass = !surfacePass && isVolumetricCavePass(passName, fragSrc);
        if (!surfacePass && !volumetricCavePass) {
            return fragSrc;
        }
        if (!hasShadowSampler(fragSrc)) {
            return fragSrc;
        }
        String depthSampler = surfacePass ? findSceneDepthSamplerName(fragSrc) : "";
        if (surfacePass && depthSampler == null) {
            return fragSrc;
        }
        Matcher mainMatcher = MAIN_PATTERN.matcher(fragSrc);
        if (!mainMatcher.find()) {
            return fragSrc;
        }
        Set<String> shadowSamplers = collectShadowSamplerNames(fragSrc);
        String gateFn = surfacePass ? "seedgen_sampleCompositeSunVisibility()" : "seedgen_sampleVolumetricCaveGate()";
        String rewritten = rewriteShadowSamplerCalls(fragSrc, shadowSamplers, gateFn);
        if (volumetricCavePass) {
            Matcher vlSkyMatcher = PHOTON_VL_SKY_SCATTER_PATTERN.matcher(rewritten);
            if (vlSkyMatcher.find()) {
                rewritten = vlSkyMatcher.replaceAll(
                        "scattering += 2.0 * light_sky * vec2(isotropic_phase) * ambient_color * " + gateFn + ";");
            }
        }
        if (rewritten.equals(fragSrc)) {
            return fragSrc;
        }

        Matcher mainAfterRewrite = MAIN_PATTERN.matcher(rewritten);
        if (!mainAfterRewrite.find()) {
            return fragSrc;
        }
        int mainPos = mainAfterRewrite.start();
        boolean hasDhDepthFallback = rewritten.contains("dhDepthTex") && rewritten.contains("dhProjectionInverse");
        if (surfacePass) {
            // Photon skips shadowtex lookups past min(shadowDistance, far); extend distance fade to shadowDistance
            // when near-LOD shadows are active and gate distant SSRT/lightmap shadows with the mountain clipmap.
            if (hasDhDepthFallback) {
                rewritten = rewriteMinShadowDistanceFar(rewritten, mainPos);
                mainAfterRewrite = MAIN_PATTERN.matcher(rewritten);
                if (!mainAfterRewrite.find()) {
                    return fragSrc;
                }
                mainPos = mainAfterRewrite.start();
            }
            rewritten = rewriteDistantShadowCalls(rewritten, mainPos, gateFn, hasDhDepthFallback);
            Matcher mainAfterDistant = MAIN_PATTERN.matcher(rewritten);
            if (!mainAfterDistant.find()) {
                return fragSrc;
            }
            mainPos = mainAfterDistant.start();
        }
        int topInsert = findTopPreambleEnd(rewritten);
        if (topInsert < 0) {
            return fragSrc;
        }
        String topHelpers = surfacePass
                ? (hasDhDepthFallback ? COMPOSITE_TOP_HELPERS + COMPOSITE_DH_TOP_HELPERS : COMPOSITE_TOP_HELPERS)
                : VOLUMETRIC_TOP_HELPERS;
        String compositeImpl = surfacePass
                ? buildCompositeMainHelper(rewritten, depthSampler)
                : "";

        StringBuilder sb = new StringBuilder(rewritten.length() + topHelpers.length() + compositeImpl.length() + 16);
        sb.append(rewritten, 0, topInsert);
        sb.append('\n').append(topHelpers).append('\n');
        sb.append(rewritten, topInsert, mainPos);
        if (!compositeImpl.isEmpty()) {
            sb.append('\n').append(compositeImpl).append('\n');
        }
        sb.append(rewritten, mainPos, rewritten.length());

        if (surfacePass) {
            compositeShadowHookActive = true;
            if (hasDhDepthFallback) {
                compositeDhShadowHookActive = true;
            }
            SeedgenLodMod.LOGGER.info("Patched Iris composite fragment shader '{}' shadowmap lookups (depth={}, dhFallback={})",
                    passName, depthSampler, hasDhDepthFallback);
        } else {
            SeedgenLodMod.LOGGER.info("Patched Iris volumetric/deferred pass '{}' cave godray gate", passName);
        }
        return sb.toString();
    }

    private static String patchDistantWaterComposite(String passName, String fragSrc) {
        if (!passName.startsWith("composite")
                || fragSrc.contains("seedgen_sampleDistantWaterSunVis")
                || !fragSrc.contains("draw_distant_water")
                || !fragSrc.contains("water_fog_simple")
                || !fragSrc.contains("get_specular_highlight(water_material")) {
            return fragSrc;
        }
        Matcher defMatcher = DRAW_DISTANT_WATER_DEF_PATTERN.matcher(fragSrc);
        if (!defMatcher.find()) {
            return fragSrc;
        }
        int defPos = defMatcher.start();
        Matcher fogCallMatcher = WATER_FOG_SIMPLE_CALL_PATTERN.matcher(fragSrc);
        fogCallMatcher.region(defPos, fragSrc.length());
        if (!fogCallMatcher.find()) {
            return fragSrc;
        }
        String specTarget = "* light_color * cloud_shadows * fog_visibility;";
        int specIdx = fragSrc.indexOf(specTarget, fogCallMatcher.end());
        if (specIdx < 0) {
            return fragSrc;
        }
        String fogLightTarget = "light_color * cloud_shadows";
        int fogLightIdx = fragSrc.indexOf(fogLightTarget, fogCallMatcher.end());
        if (fogLightIdx < 0 || fogLightIdx > specIdx) {
            return fragSrc;
        }

        StringBuilder body = new StringBuilder(fragSrc.length() + 256);
        body.append(fragSrc, 0, fogCallMatcher.start());
        body.append(fogCallMatcher.group(1)).append("float seedgen_dhWaterSunVis = seedgen_sampleDistantWaterSunVis(position_world);\n");
        body.append(fragSrc, fogCallMatcher.start(), fogLightIdx);
        body.append("(light_color * cloud_shadows * seedgen_dhWaterSunVis)");
        body.append(fragSrc, fogLightIdx + fogLightTarget.length(), specIdx);
        body.append("* light_color * cloud_shadows * seedgen_dhWaterSunVis * fog_visibility;");
        body.append(fragSrc, specIdx + specTarget.length(), fragSrc.length());

        String rewritten = body.toString();
        boolean hasSunVisDef = rewritten.contains("float seedgen_sampleSunVisibility(");
        int sunVisDefPos = hasSunVisDef ? rewritten.indexOf("float seedgen_sampleSunVisibility(") : -1;
        if (!hasSunVisDef) {
            int topInsert = findTopPreambleEnd(rewritten);
            if (topInsert < 0) {
                return fragSrc;
            }
            rewritten = rewritten.substring(0, topInsert)
                    + "\n" + CLIPMAP_SAMPLING_HELPERS + "\n"
                    + rewritten.substring(topInsert);
        }

        defMatcher = DRAW_DISTANT_WATER_DEF_PATTERN.matcher(rewritten);
        if (!defMatcher.find()) {
            return fragSrc;
        }
        defPos = defMatcher.start();

        String forwardDecl = (hasSunVisDef && sunVisDefPos > defPos)
                ? "float seedgen_sampleSunVisibility(vec3 worldPos);\n"
                : "";
        String nearUniform = rewritten.contains("u_SeedgenNearLodShadows")
                ? ""
                : "uniform int u_SeedgenNearLodShadows;\n";
        String helperBlock = forwardDecl + nearUniform + DISTANT_WATER_SHADOW_HELPER;
        String withHelper = rewritten.substring(0, defPos)
                + "\n" + helperBlock + "\n"
                + rewritten.substring(defPos);
        SeedgenLodMod.LOGGER.info("Patched Iris composite pass '{}' distant LOD water shadows", passName);
        return withHelper;
    }

    /**
     * Prevents Photon's low-altitude cloud layer ({@code clouds_apparent_distance < view_distance})
     * from compositing sky clouds directly over distant underground LOD cave walls and pillars.
     */
    private static String patchCaveCloudBleed(String passName, String fragSrc) {
        if ((!passName.startsWith("deferred") && !passName.startsWith("composite"))
                || !fragSrc.contains("clouds_apparent_distance")) {
            return fragSrc;
        }
        String rewritten = fragSrc;
        boolean changed = false;
        Matcher terrainClouds = PHOTON_TERRAIN_CLOUDS_IF_PATTERN.matcher(rewritten);
        if (terrainClouds.find()) {
            String lightCheck = rewritten.contains("light_levels") ? " && light_levels.y > 0.25" : "";
            rewritten = terrainClouds.replaceAll(
                    "if (sqr(clouds_apparent_distance) < length_squared(position_view) && u_SeedgenCaveFactor < 0.5" + lightCheck + ")");
            changed = true;
        }
        Matcher transClouds = PHOTON_TRANSLUCENT_CLOUDS_IF_PATTERN.matcher(rewritten);
        if (transClouds.find()) {
            rewritten = transClouds.replaceAll(
                    "if (clouds_apparent_distance < view_distance && u_SeedgenCaveFactor < 0.5)");
            changed = true;
        }
        if (!changed) {
            return fragSrc;
        }
        if (!rewritten.contains("u_SeedgenCaveFactor;") && !rewritten.contains("uniform float u_SeedgenCaveFactor")) {
            int topInsert = findTopPreambleEnd(rewritten);
            if (topInsert < 0) {
                return fragSrc;
            }
            rewritten = rewritten.substring(0, topInsert)
                    + "\nuniform float u_SeedgenCaveFactor;\n"
                    + rewritten.substring(topInsert);
        }
        SeedgenLodMod.LOGGER.info("Patched Iris pass '{}' to suppress sky cloud bleed over underground caves", passName);
        return rewritten;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Map<?, String> patchShaderSourceMap(String passName, Map<?, String> sources) {
        if (sources == null || !shouldPatchPassName(passName)) {
            return sources;
        }
        Object vertexKey = null;
        String vertexSrc = null;
        Object fragmentKey = null;
        String fragmentSrc = null;
        for (Map.Entry<?, String> entry : sources.entrySet()) {
            Object key = entry.getKey();
            if (key == null) {
                continue;
            }
            String keyStr = key.toString();
            if ("VERTEX".equals(keyStr)) {
                vertexKey = key;
                vertexSrc = entry.getValue();
            } else if ("FRAGMENT".equals(keyStr)) {
                fragmentKey = key;
                fragmentSrc = entry.getValue();
            }
        }
        if (vertexKey == null || vertexSrc == null) {
            return sources;
        }
        String patchedVertex = patchVertexShader(vertexSrc);
        if (patchedVertex.equals(vertexSrc)) {
            return sources;
        }
        markSodiumHookInstalled();
        // Copy so we never mutate TransformPatcher's shared cache entry across shadow/gbuffer passes
        Map copy = new HashMap<>(sources);
        copy.put(vertexKey, patchedVertex);
        if (fragmentKey != null && fragmentSrc != null) {
            String patchedFrag = patchSodiumFragmentShader(passName, fragmentSrc);
            if (!patchedFrag.equals(fragmentSrc)) {
                copy.put(fragmentKey, patchedFrag);
            }
        }
        return copy;
    }

    private static boolean hasShadowSampler(String fragSrc) {
        return fragSrc.contains("shadowtex0")
                || fragSrc.contains("shadowtex1")
                || SHADOW_SAMPLER_NAME_PATTERN.matcher(fragSrc).find()
                || SHADOW_2D_ALIAS_PATTERN.matcher(fragSrc).find();
    }

    private static boolean isVolumetricShader(String fragSrc) {
        return fragSrc.contains("rayStart")
                || fragSrc.contains("shadow_texel")
                || fragSrc.contains("volumetricLight")
                || fragSrc.contains("water_fog_vl")
                || fragSrc.contains("GetVolumetricFog")
                || fragSrc.contains("atmosphereVolumeCoeff");
    }

    private static boolean isSurfaceCompositePass(String passName, String fragSrc) {
        if (passName.startsWith("shadow") || passName.startsWith("final")) {
            return false;
        }
        // Skip 3D volumetric godrays/fog, TAAU, and shadow-blocker search pre-passes
        if (isVolumetricShader(fragSrc)
                || fragSrc.contains("VPS_Search_Samples")
                || (fragSrc.contains("avgBlockerDepth") && fragSrc.contains("blockerCount"))
                || (fragSrc.contains("GetShadowOnCloudPosition") && !fragSrc.contains("GetShadowPos"))) {
            return false;
        }
        if (passName.startsWith("deferred")) {
            return true;
        }
        if (passName.startsWith("composite")) {
            if ("composite3".equals(passName) || fragSrc.contains("TAAU")) {
                return false;
            }
            // Forward-lit packs (Complementary, Sildur's) already handle surface shadowtex in Sodium fragment
            return !sodiumShadowFragActive
                    && ("composite".equals(passName) || "composite1".equals(passName) || "composite2".equals(passName));
        }
        return false;
    }

    private static boolean isVolumetricCavePass(String passName, String fragSrc) {
        if (passName.startsWith("shadow") || passName.startsWith("final")) {
            return false;
        }
        if (!passName.startsWith("deferred") && !passName.startsWith("composite")) {
            return false;
        }
        // Bliss/Chocapic deferred.fsh bakes the distant sky+cloud LUT (cartToSphere) into colortex4; keep sky LUT un-gated
        if (passName.startsWith("deferred") && fragSrc.contains("cartToSphere")) {
            return false;
        }
        return isVolumetricShader(fragSrc);
    }

    private static String findSceneDepthSamplerName(String fragSrc) {
        // Photon declares sampler3D depthtex0 (atmosphere LUT) + sampler2D depthtex1 (scene depth)
        if (DEPTH_TEX1_PATTERN.matcher(fragSrc).find()) {
            return "depthtex1";
        }
        if (DEPTH_TEX0_PATTERN.matcher(fragSrc).find()) {
            return "depthtex0";
        }
        return null;
    }

    private static String buildCompositeMainHelper(String src, String depthSampler) {
        StringBuilder sb = new StringBuilder();
        sb.append(CLIPMAP_SAMPLING_HELPERS);
        if (!src.contains("gbufferProjectionInverse")) {
            sb.append("uniform mat4 gbufferProjectionInverse;\n");
        }
        if (!src.contains("gbufferModelViewInverse")) {
            sb.append("uniform mat4 gbufferModelViewInverse;\n");
        }
        boolean hasDhFallback = src.contains("dhDepthTex") && src.contains("dhProjectionInverse");
        String dhDepthFetch = hasDhFallback
                ? """
                        bool seedgenUseDh = (seedgenDepth >= 0.99999);
                        if (seedgenUseDh) {
                            seedgenDepth = texelFetch(dhDepthTex, seedgenTexel, 0).x;
                        }
                        seedgen_cachedIsDh = (seedgenUseDh && seedgenDepth < 0.99999) ? 1 : 0;
                        if (seedgenDepth >= 0.99999 || (!seedgenUseDh && seedgenDepth < 0.50)) {
                """
                : """
                        if (seedgenDepth >= 0.99999 || seedgenDepth < 0.50) {
                """;
        String dhHelperFns = hasDhFallback
                ? """

                bool seedgen_isDhPixel() {
                    if (seedgen_cachedIsDh >= 0) {
                        return seedgen_cachedIsDh != 0;
                    }
                    ivec2 seedgenTexSize = textureSize(%DEPTH%, 0);
                    ivec2 seedgenTexel = clamp(ivec2(gl_FragCoord.xy), ivec2(0), max(ivec2(0), seedgenTexSize - ivec2(1)));
                    float seedgenVanillaDepth = texelFetch(%DEPTH%, seedgenTexel, 0).x;
                    bool seedgenIsDh = (seedgenVanillaDepth >= 0.99999)
                            && (texelFetch(dhDepthTex, seedgenTexel, 0).x < 0.99999);
                    seedgen_cachedIsDh = seedgenIsDh ? 1 : 0;
                    return seedgenIsDh;
                }

                bool seedgen_shouldBypassDhSsrt() {
                    return u_SeedgenShadowEnabled != 0 && seedgen_isDhPixel();
                }
                """.replace("%DEPTH%", depthSampler)
                : "";
        String projInvExpr = hasDhFallback
                ? "(seedgenUseDh ? dhProjectionInverse : gbufferProjectionInverse)"
                : "gbufferProjectionInverse";
        sb.append("""

                float seedgen_sampleCompositeSunVisibility() {
                    if (seedgen_cachedSunVis >= 0.0) {
                        return seedgen_cachedSunVis;
                    }
                    if (u_SeedgenShadowEnabled == 0) {
                        seedgen_cachedSunVis = 1.0;
                        return 1.0;
                    }
                    ivec2 seedgenTexSize = textureSize(%DEPTH%, 0);
                    ivec2 seedgenTexel = clamp(ivec2(gl_FragCoord.xy), ivec2(0), max(ivec2(0), seedgenTexSize - ivec2(1)));
                    float seedgenDepth = texelFetch(%DEPTH%, seedgenTexel, 0).x;
                %DH_CHECK%
                        seedgen_cachedSunVis = 1.0;
                        return 1.0;
                    }
                    vec2 seedgenUv = clamp(
                            gl_FragCoord.xy / max(vec2(1.0), vec2(seedgenTexSize) * max(0.25, u_SeedgenTaaScale)),
                            vec2(0.0),
                            vec2(1.0)
                    );
                    vec4 seedgenClip = vec4(seedgenUv * 2.0 - 1.0, seedgenDepth * 2.0 - 1.0, 1.0);
                    vec4 seedgenViewH = %PROJ_INV% * seedgenClip;
                    vec3 seedgenView = seedgenViewH.xyz / seedgenViewH.w;
                    vec3 seedgenScene = (gbufferModelViewInverse * vec4(seedgenView, 1.0)).xyz;
                    vec3 seedgenWorldPos = seedgenScene + u_SeedgenCamPos;
                    seedgen_cachedSunVis = seedgen_sampleSunVisibility(seedgenWorldPos);
                    return seedgen_cachedSunVis;
                }
                %DH_HELPERS%"""
                .replace("%DEPTH%", depthSampler)
                .replace("%DH_CHECK%", dhDepthFetch.stripTrailing())
                .replace("%PROJ_INV%", projInvExpr)
                .replace("%DH_HELPERS%", dhHelperFns));
        return sb.toString();
    }

    private static Set<String> collectShadowSamplerNames(String fragSrc) {
        Set<String> names = new LinkedHashSet<>();
        names.add("shadowtex0");
        names.add("shadowtex1");
        Matcher shadowSamplerMatcher = SHADOW_SAMPLER_NAME_PATTERN.matcher(fragSrc);
        while (shadowSamplerMatcher.find()) {
            names.add(shadowSamplerMatcher.group(1));
        }
        Matcher aliasMatcher = SHADOW_2D_ALIAS_PATTERN.matcher(fragSrc);
        while (aliasMatcher.find()) {
            names.add(aliasMatcher.group(1));
        }
        return names;
    }

    private static String rewriteShadowSamplerCalls(String src, Set<String> shadowSamplers, String gateExpr) {
        boolean[] commentMask = buildCommentMask(src);
        Matcher matcher = SHADOW_CALL_PATTERN.matcher(src);
        StringBuilder out = null;
        int lastCopyEnd = 0;

        while (matcher.find()) {
            int callStart = matcher.start();
            if (callStart < lastCopyEnd || commentMask[callStart]) {
                continue;
            }
            String fnName = matcher.group(1);
            int openParen = matcher.end() - 1;
            int firstArgComma = findFirstArgTerminator(src, openParen + 1, commentMask);
            if (firstArgComma < 0) {
                continue;
            }
            String firstArg = stripComments(src.substring(openParen + 1, firstArgComma)).trim();
            if (!shadowSamplers.contains(firstArg)) {
                continue;
            }
            int closeParen = findMatchingCloseParen(src, openParen, commentMask);
            if (closeParen < 0) {
                continue;
            }

            if (out == null) {
                out = new StringBuilder(src.length() + 512);
            }
            out.append(src, lastCopyEnd, callStart);
            String wrapper = fnName.startsWith("texelFetch")
                    ? "seedgen_applyShadowFetch"
                    : "seedgen_applyShadowSample";
            out.append(wrapper).append('(');
            out.append(src, callStart, closeParen + 1);
            out.append(", ").append(gateExpr).append(')');
            lastCopyEnd = closeParen + 1;
        }

        if (out == null) {
            return src;
        }
        out.append(src, lastCopyEnd, src.length());
        return out.toString();
    }

    private static String rewriteMinShadowDistanceFar(String src, int mainPos) {
        String prefix = src.substring(0, mainPos);
        Matcher m = MIN_SHADOW_FAR_PATTERN.matcher(prefix);
        if (!m.find()) {
            return src;
        }
        String replaced = m.replaceAll("(u_SeedgenNearLodShadows != 0 ? shadowDistance : min(shadowDistance, far))");
        return replaced + src.substring(mainPos);
    }

    private static String rewriteDistantShadowCalls(String src, int mainPos, String gateExpr, boolean hasDhDepthFallback) {
        boolean[] commentMask = buildCommentMask(src);
        Matcher matcher = DISTANT_SHADOW_CALL_PATTERN.matcher(src);
        matcher.region(mainPos, src.length());
        // Photon's ssrt.glsl raymarches with per-frame r1() dither and a 10-block z_tolerance, causing
        // severe flickering salt-and-pepper shadow static on vertical distant LOD cliff faces. Bypass
        // SSRT on DH/LOD pixels and use the stable mountain clipmap directly (preserving vanilla SSRT).
        boolean hasLightLeakHelper = hasDhDepthFallback
                && src.contains("get_lightmap_light_leak_prevention(")
                && src.substring(mainPos).contains("vec2 light_levels");
        String dhSsrtBypassExpr = hasLightLeakHelper
                ? "(" + gateExpr + " * get_lightmap_light_leak_prevention(light_levels.y))"
                : gateExpr;
        StringBuilder out = null;
        int lastCopyEnd = 0;

        while (matcher.find()) {
            int callStart = matcher.start();
            if (callStart < lastCopyEnd || commentMask[callStart]) {
                continue;
            }
            int openParen = matcher.end() - 1;
            int closeParen = findMatchingCloseParen(src, openParen, commentMask);
            if (closeParen < 0) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(src.length() + 192);
            }
            out.append(src, lastCopyEnd, callStart);
            if (hasDhDepthFallback && "get_screen_space_shadows".equals(matcher.group(1))) {
                out.append("(seedgen_shouldBypassDhSsrt() ? ").append(dhSsrtBypassExpr).append(" : (");
                out.append(src, callStart, closeParen + 1);
                out.append(" * ").append(gateExpr).append("))");
            } else {
                out.append('(');
                out.append(src, callStart, closeParen + 1);
                out.append(" * ").append(gateExpr).append(')');
            }
            lastCopyEnd = closeParen + 1;
        }

        String result = out != null ? out.append(src, lastCopyEnd, src.length()).toString() : src;
        if (hasDhDepthFallback && result.contains("vec3 bias = get_shadow_bias(")) {
            // Photon's SHADOW_VPS blocker_search compares an unbiased ref_z against shadowtex0 while rotating
            // a 3-sample Vogel disc every frame. On coarse near LODs this causes self-shadow acne flicker;
            // apply the same normal bias that shadow_pcf already uses for DH pixels only.
            boolean[] bsComments = buildCommentMask(result);
            Matcher bsMatcher = PHOTON_BLOCKER_SEARCH_CALL_PATTERN.matcher(result);
            StringBuilder bsOut = null;
            int bsLastEnd = 0;
            while (bsMatcher.find()) {
                if (bsComments[bsMatcher.start()]) {
                    continue;
                }
                if (bsOut == null) {
                    bsOut = new StringBuilder(result.length() + 96);
                }
                bsOut.append(result, bsLastEnd, bsMatcher.start());
                bsOut.append("blocker_search(scene_pos + (seedgen_isDhPixel() ? bias : vec3(0.0)), dither,");
                bsLastEnd = bsMatcher.end();
            }
            if (bsOut != null) {
                result = bsOut.append(result, bsLastEnd, result.length()).toString();
            }
        }
        Matcher fbMatcher = BLISS_FALLBACK_DECL_PATTERN.matcher(result);
        fbMatcher.region(mainPos, result.length());
        if (fbMatcher.find()) {
            String rhs = fbMatcher.group(1).trim();
            // Gate direct sunlight fallback without lowering lightmap.y so Bliss's pow(lightmap.y, 15.0)
            // indirect sky ambient matches native shadowmap shadows on both vanilla terrain and DH LODs.
            result = result.substring(0, fbMatcher.start())
                    + "float LM_shadowMapFallback = ((" + rhs + ") * " + gateExpr + ");"
                    + result.substring(fbMatcher.end());
        }
        // Photon's SHADOW_VPS branch adds direct-sun SSS + sheen without multiplying by `shadows`,
        // causing LOD0 cross-foliage grass/flowers (revealed by spyglass refinement) to glow inside
        // macro mountain clipmap shadows.
        boolean[] sssComments = buildCommentMask(result);
        Matcher sssMatcher = PHOTON_VPS_SSS_ADD_PATTERN.matcher(result);
        StringBuilder sssOut = null;
        int sssLastEnd = 0;
        while (sssMatcher.find()) {
            if (sssComments[sssMatcher.start()]) {
                continue;
            }
            if (sssOut == null) {
                sssOut = new StringBuilder(result.length() + 64);
            }
            sssOut.append(result, sssLastEnd, sssMatcher.start());
            sssOut.append("lighting += diffuse * shadows + bounced + sss * ").append(gateExpr).append(';');
            sssLastEnd = sssMatcher.end();
        }
        if (sssOut != null) {
            result = sssOut.append(result, sssLastEnd, result.length()).toString();
        }
        return result;
    }

    private static String rewriteComplementarySkyLightFallback(String src, String gateExpr) {
        Matcher matcher = COMPLEMENTARY_SKYLIGHT_FALLBACK_PATTERN.matcher(src);
        if (!matcher.find()) {
            return src;
        }
        StringBuilder out = new StringBuilder(src.length() + 64);
        int lastEnd = 0;
        matcher.reset();
        while (matcher.find()) {
            String rhs = matcher.group(1).trim();
            out.append(src, lastEnd, matcher.start());
            out.append("float skyLightShadowMult = ((").append(rhs).append(") * ").append(gateExpr).append(");");
            lastEnd = matcher.end();
        }
        out.append(src, lastEnd, src.length());
        return out.toString();
    }

    private static boolean[] buildCommentMask(String src) {
        int n = src.length();
        boolean[] mask = new boolean[n];
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = src.charAt(i + 1);
                if (next == '/') {
                    while (i < n && src.charAt(i) != '\n') {
                        mask[i++] = true;
                    }
                    continue;
                }
                if (next == '*') {
                    mask[i++] = true;
                    mask[i++] = true;
                    while (i < n) {
                        if (src.charAt(i) == '*' && i + 1 < n && src.charAt(i + 1) == '/') {
                            mask[i++] = true;
                            mask[i++] = true;
                            break;
                        }
                        mask[i++] = true;
                    }
                    continue;
                }
            }
            i++;
        }
        return mask;
    }

    private static String stripComments(String s) {
        if (!s.contains("/*") && !s.contains("//")) {
            return s;
        }
        boolean[] mask = buildCommentMask(s);
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            if (!mask[i]) {
                sb.append(s.charAt(i));
            }
        }
        return sb.toString();
    }

    private static int findFirstArgTerminator(String src, int startIdx, boolean[] commentMask) {
        int depth = 0;
        for (int i = startIdx; i < src.length(); i++) {
            if (commentMask[i]) {
                continue;
            }
            char c = src.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth == 0) {
                    return -1;
                }
                depth--;
            } else if (c == ',' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int findMatchingCloseParen(String src, int openParenIdx, boolean[] commentMask) {
        int depth = 0;
        for (int i = openParenIdx; i < src.length(); i++) {
            if (commentMask[i]) {
                continue;
            }
            char c = src.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int findTopPreambleEnd(String src) {
        int n = src.length();
        int i = 0;
        int ppDepth = 0;
        boolean ppHadDirective = false;
        int lastTopDirectiveEnd = -1;
        boolean[] commentMask = buildCommentMask(src);

        while (i < n) {
            int lineStart = i;
            int lineEnd = src.indexOf('\n', i);
            if (lineEnd < 0) {
                lineEnd = n;
            } else {
                lineEnd++; // include '\n'
            }
            if (lineStart < n && commentMask[lineStart]) {
                // Find whether any non-comment character exists on this line
                StringBuilder uncom = new StringBuilder();
                for (int k = lineStart; k < lineEnd; k++) {
                    if (!commentMask[k]) {
                        uncom.append(src.charAt(k));
                    }
                }
                String rem = uncom.toString().trim();
                if (rem.isEmpty()) {
                    i = lineEnd;
                    continue;
                }
            }
            String trimmed = stripComments(src.substring(lineStart, lineEnd)).trim();
            if (trimmed.isEmpty()) {
                i = lineEnd;
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#if")) {
                    ppDepth++;
                } else if (trimmed.startsWith("#endif")) {
                    ppDepth = Math.max(0, ppDepth - 1);
                    if (ppDepth == 0 && ppHadDirective) {
                        lastTopDirectiveEnd = lineEnd;
                        ppHadDirective = false;
                    }
                } else if (trimmed.startsWith("#version") || trimmed.startsWith("#extension")) {
                    if (ppDepth == 0) {
                        lastTopDirectiveEnd = lineEnd;
                    } else {
                        ppHadDirective = true;
                    }
                }
                i = lineEnd;
                continue;
            }
            if (ppDepth == 0) {
                if (lastTopDirectiveEnd < 0) {
                    lastTopDirectiveEnd = lineStart;
                }
                break;
            }
            i = lineEnd;
        }
        return lastTopDirectiveEnd >= 0 ? lastTopDirectiveEnd : 0;
    }
}
