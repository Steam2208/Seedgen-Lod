package dev.seedgenlod;

import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher;
import dev.seedgenlod.render.shadow.ShadowResources;
import dev.seedgenlod.render.shadow.TerrainSunShadowClipmap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;


final class GlslPatchVerificationTest {

    @AfterEach
    void resetGlobalPatcherAndShadowResources() {
        IrisSodiumShadowPatcher.resetPipelineHooks();
        IrisCompat.INSTANCE.reset();
        ShadowResources.updateFrameState(
                false, 0, 0,
                0.0, 0.0, 0.0,
                0.0f, 0.0f, 0.0f, 0.0f,
                TerrainSunShadowClipmap.NEAR_SPAN, TerrainSunShadowClipmap.FAR_SPAN,
                1.0f, 0.0f, false, 64.0f
        );
    }

    @Test
    void sunShadowsDisabledWithoutShadersAndRealChunkOverlayShaderPresent() throws Exception {
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(false, true));
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(false, false));
        assertEquals(false, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(true, false));
        assertEquals(true, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.shouldRunSunShadows(true, true));

        try (var realIn = GlslPatchVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/real_sun_shadow.frag");
             var compIn = GlslPatchVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/terrain_sun_shadow.comp");
             var cullIn = GlslPatchVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp");
             var irisIn = GlslPatchVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(realIn);
            assertNotNull(compIn);
            assertNotNull(cullIn);
            assertNotNull(irisIn);
            String realFrag = new String(realIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String compSrc = new String(compIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String cullSrc = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String irisSrc = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, realFrag.contains("u_VanillaRealDepth"));
            assertEquals(true, realFrag.contains("u_HasHandDepthMask"));
            assertEquals(true, realFrag.contains("u_InvVanillaViewProj"));
            assertEquals(true, realFrag.contains("u_DepthScale"));
            assertEquals(true, realFrag.contains("sampleSunVisibility"));
            assertEquals(true, realFrag.contains("smoothstep(0.015, 0.085, luma)"));
            assertEquals(true, compSrc.contains("s < 96"));
            assertEquals(true, compSrc.contains("smoothstep(startDist, biasEndDist, dist)"));
            assertEquals(false, compSrc.contains("smoothstep(28.0, 140.0, dist)"));
            assertEquals(true, cullSrc.contains("u_HiZRenderScale") && cullSrc.contains("u_VanillaChunkMask"));
            assertEquals(true, irisSrc.contains("vec3(0.42, 0.49, 0.63)") && irisSrc.contains("u_VanillaChunkMask"));
            assertEquals(false, cullSrc.contains("u_VanillaLoadedMask"),
                    "cull.comp must not declare unused u_VanillaLoadedMask");
            assertEquals(false, irisSrc.contains("u_VanillaLoadedMask"),
                    "expand_iris_terrain.comp must not declare unused u_VanillaLoadedMask");
            assertEquals(false, cullSrc.contains("isVanillaChunkLoaded("),
                    "Model culling must follow covered vanilla chunks rather than unmeshed loaded border chunks");
            assertEquals(false, irisSrc.contains("isVanillaChunkLoaded("),
                    "Iris LOD0 foliage/models must match covered vanilla terrain chunks");
        }

        // Verify Sodium G-buffer vertex shader injection runs before deferred/TAAU and is idempotent
        String sampleSodiumVert = """
                #version 400 core
                uniform vec3 u_RegionOffset;
                vec3 _vert_position;
                vec2 _vert_tex_light_coord;
                vec4 _vert_color;
                uint _draw_id;
                vec3 _get_draw_translation(uint p) { return vec3(0.0); }
                void _vert_init() { _vert_position = vec3(0.0); _vert_color = vec4(1.0); _vert_tex_light_coord = vec2(0.0, 240.0); _draw_id = 0u; }
                void main() {
                    _vert_init();
                    gl_Position = vec4(_vert_position + u_RegionOffset, 1.0);
                }
                """;
        String patchedVert = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVertexShader(sampleSodiumVert);
        assertEquals(true, patchedVert.contains("uniform sampler2D u_SeedgenShadowNear;"));
        assertEquals(true, patchedVert.contains("uniform int u_SeedgenSubtleVertexTint;"));
        assertEquals(true, patchedVert.contains("if (u_SeedgenSubtleVertexTint != 0 || sunVis >= 0.995"));
        assertEquals(true, patchedVert.contains("smoothstep(sh.g - 5.0, sh.g + 12.0, worldPos.y)"));
        assertEquals(true, patchedVert.contains("out float v_SeedgenSunVis;"));
        assertEquals(true, patchedVert.contains("void seedgen_applySunShadow()"));
        assertEquals(true, patchedVert.contains("_vert_init(); seedgen_applySunShadow();"));
        assertEquals(false, patchedVert.contains("u_SeedgenVanillaCutoff"));
        assertEquals(patchedVert, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVertexShader(patchedVert));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("terrain"));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("terrain_cutout"));
        assertEquals(false, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("shadow"));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.shouldPatchPassName("translucent"));

        // Verify Sodium fragment shadowmap gating (Complementary & Sildur's patterns)
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());
        String compFrag = """
                #version 330 compatibility
                #extension GL_ARB_texture_query_lod : enable
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                float GetShadow(vec3 sp) {
                    return vec4(texture(shadowtex0, sp)).x * vec4(texture(shadowtex1, sp)).x;
                }
                void DoLighting(inout vec3 color, float lightmapY2) {
                    float skyLightShadowMult = pow2(pow2(lightmapY2));
                    color *= skyLightShadowMult;
                }
                void main() {
                    float s = GetShadow(vec3(0.5));
                }
                """;
        String patchedCompFrag = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(compFrag);
        assertEquals(true, patchedCompFrag.contains("seedgen_applyShadowSample(texture(shadowtex0, sp), seedgen_fragSunVis())"));
        assertEquals(true, patchedCompFrag.contains("seedgen_applyShadowSample(texture(shadowtex1, sp), seedgen_fragSunVis())"));
        assertEquals(true, patchedCompFrag.contains("float skyLightShadowMult = ((pow2(pow2(lightmapY2))) * seedgen_fragSunVis());"));
        assertEquals(true, patchedCompFrag.indexOf("#extension GL_ARB_texture_query_lod") < patchedCompFrag.indexOf("uniform int u_SeedgenShadowEnabled;"));
        assertEquals(patchedCompFrag, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(patchedCompFrag));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        String sildurFrag = """
                #version 330 compatibility
                uniform sampler2DShadow shadowtex0;
                float shadowfilter(sampler2DShadow shadowtexture, vec3 p) {
                    return vec4(texture(shadowtexture, p)).x;
                }
                void main() { float s = shadowfilter(shadowtex0, vec3(0.5)); }
                """;
        String patchedSildurFrag = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchSodiumFragmentShader(sildurFrag);
        assertEquals(true, patchedSildurFrag.contains("seedgen_applyShadowSample(texture(shadowtexture, p), seedgen_fragSunVis())"));

        // Verify Iris CompositeRenderer deferred/composite shadowmap gating (Photon & Bliss patterns)
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());
        String photonDeferred4 = """
                #version 400 compatibility
                /* Photon header comment */
                uniform sampler3D depthtex0;
                uniform sampler2D depthtex1;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                vec3 shadow_pcf(vec3 p) {
                    float blocker = texelFetch(shadowtex0, ivec2(1, 2), 0).x;
                    float vis = texture(shadowtex1, p);
                    return vec3(blocker * vis);
                }
                void main() { vec3 r = shadow_pcf(vec3(0.5)); }
                """;
        String patchedPhoton = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonDeferred4);
        assertEquals(true, patchedPhoton.contains("seedgen_applyShadowFetch(texelFetch(shadowtex0, ivec2(1, 2), 0), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedPhoton.contains("seedgen_applyShadowSample(texture(shadowtex1, p), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedPhoton.contains("texelFetch(depthtex1, seedgenTexel, 0).x"));
        assertEquals(false, patchedPhoton.contains("texelFetch(depthtex0, seedgenTexel, 0).x"));
        assertEquals(true, patchedPhoton.contains("uniform float u_SeedgenTaaScale;"));
        assertEquals(false, patchedPhoton.contains("u_SeedgenVanillaCutoff"));
        assertEquals(patchedPhoton, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("deferred4", patchedPhoton));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        String blissComposite1 = """
                #version 330 compatibility
                uniform sampler2D depthtex0;
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadow;
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                float ComputeShadowMap(vec3 pos) {
                    return vec4(texture(shadow, pos)).x * vec4(texture(shadowtex0, pos)).x;
                }
                void main() { float s = ComputeShadowMap(vec3(0.5)); }
                """;
        String patchedBliss = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", blissComposite1);
        assertEquals(true, patchedBliss.contains("seedgen_applyShadowSample(texture(shadow, pos), seedgen_sampleCompositeSunVisibility())"));
        assertEquals(true, patchedBliss.contains("seedgen_applyShadowSample(texture(shadowtex0, pos), seedgen_sampleCompositeSunVisibility())"));

        // Verify final, composite3, and TAAU passes are never surface-patched, while composite2 without TAAU is patched
        assertEquals(blissComposite1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("final", blissComposite1));
        assertEquals(blissComposite1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite3", blissComposite1));
        String patchedComp2 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite2", blissComposite1);
        assertEquals(true, patchedComp2.contains("seedgen_sampleCompositeSunVisibility()"));
        assertEquals(blissComposite1 + "// TAAU", dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite2", blissComposite1 + "// TAAU"));
        String vlPass = photonDeferred4.replace("ivec2(1, 2)", "shadow_texel")
                .replace("void main() {", "void main() { vec3 scattering = vec3(0.0); scattering += 2.0 * light_sky * vec2(isotropic_phase) * ambient_color;");
        String patchedVl = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("composite", vlPass);
        assertEquals(true, patchedVl.contains("seedgen_sampleVolumetricCaveGate()"));
        assertEquals(true, patchedVl.contains(
                "scattering += 2.0 * light_sky * vec2(isotropic_phase) * ambient_color * seedgen_sampleVolumetricCaveGate();"));

        // Verify distant ridges (>500m away) still cast valley shadows in Cascade 0 (~1.3km reach)
        int gsFar = 256;
        float[] farHeights = new float[gsFar * gsFar];
        Arrays.fill(farHeights, 64.0f);
        for (int gz = 40; gz < 210; gz++) {
            for (int gx = 190; gx <= 200; gx++) {
                farHeights[gz * gsFar + gx] = 280.0f; // High mountain 560m+ east of gx=50 (4m/cell)
            }
        }
        float distantValleyVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                farHeights, gsFar, 4.0f, 50, 128, 0.96f, 0.25f, 0.0f);
        assertEquals(true, distantValleyVis <= 0.35f,
                "Valley 560m away from blocking peak must still receive shadow: " + distantValleyVis);
    }

    @Test
    void cutoutAndSolidSodiumPatchesRemapClipmapOcclusionToZero() {
        String sodiumVert = """
                #version 330 core
                uniform vec3 u_RegionOffset;
                in vec3 _vert_position;
                in vec2 _vert_tex_light_coord;
                in vec4 _vert_color;
                void _vert_init() {}
                void main() {
                    _vert_init();
                    gl_Position = vec4(_vert_position + u_RegionOffset, 1.0);
                }
                """;
        String sodiumFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                float evalShadow(vec3 p) {
                    return shadow2D(shadowtex0, p).x * shadow2D(shadowtex1, p).x;
                }
                void main() { gl_FragColor = vec4(evalShadow(vec3(0.5))); }
                """;
        var cutoutPatched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchShaderSourceMap(
                "terrain_cutout", java.util.Map.of("VERTEX", sodiumVert, "FRAGMENT", sodiumFrag));
        String patchedVert = cutoutPatched.get("VERTEX");
        String patchedFrag = cutoutPatched.get("FRAGMENT");
        assertNotNull(patchedVert);
        assertNotNull(patchedFrag);
        assertEquals(true, patchedVert.contains("clamp((sh.r - 0.24) / 0.76, 0.0, 1.0)"));
        assertEquals(true, patchedVert.contains("smoothstep(sh.g - 5.0, sh.g + 12.0, worldPos.y)"));
        assertEquals(true, patchedVert.contains("if (u_SeedgenSubtleVertexTint != 0 || sunVis >= 0.995"));
        assertEquals(true, patchedFrag.contains("seedgen_applyShadowSample(shadow2D(shadowtex0, p), seedgen_fragSunVis())"));
        assertEquals(true, patchedFrag.contains("seedgen_applyShadowSample(shadow2D(shadowtex1, p), seedgen_fragSunVis())"));
    }

    @Test
    void dhBridgeEnvironmentMacrosInternalPlanesAndDepthMaskContractsHold() throws Exception {
        try (var maskIn = GlslPatchVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/dh_depth_mask.frag");
             var mixinsIn = GlslPatchVerificationTest.class.getResourceAsStream("/seedgenlod.mixins.json")) {
            assertNotNull(maskIn);
            assertNotNull(mixinsIn);
            String maskSrc = new String(maskIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String mixinsJson = new String(mixinsIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                + new String(GlslPatchVerificationTest.class.getResourceAsStream("/seedgenlod.iris.mixins.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                + new String(GlslPatchVerificationTest.class.getResourceAsStream("/seedgenlod.dh.mixins.json").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, maskSrc.contains("u_VanillaDepth"));
            assertEquals(true, maskSrc.contains("u_Mode"));
            assertEquals(true, maskSrc.contains("gl_FragDepth"));
            assertEquals(true, mixinsJson.contains("\"IrisStandardMacrosMixin\""));
            assertEquals(true, mixinsJson.contains("\"IrisDHCompatInternalMixin\""));
        }
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.shouldDefineDistantHorizonsMacro());

        // Sildur-style helper function taking sampler2DShadow parameter & Bliss-style composite1 lookup
        String sildurStyleVert = """
                #version 330 core
                uniform vec3 u_RegionOffset;
                in vec3 _vert_position;
                in vec2 _vert_tex_light_coord;
                in vec4 _vert_color;
                void _vert_init() {}
                void main() { _vert_init(); gl_Position = vec4(_vert_position + u_RegionOffset, 1.0); }
                """;
        String sildurStyleFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                float shadowfilter(sampler2DShadow shadowtexture) {
                    return shadow2D(shadowtexture, vec3(0.5)).x;
                }
                void main() { gl_FragColor = vec4(shadowfilter(shadowtex0)); }
                """;
        var sildurPatched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchShaderSourceMap(
                "terrain", java.util.Map.of("VERTEX", sildurStyleVert, "FRAGMENT", sildurStyleFrag));
        assertNotNull(sildurPatched.get("FRAGMENT"));
        assertEquals(true, sildurPatched.get("FRAGMENT").contains(
                "seedgen_applyShadowSample(shadow2D(shadowtexture, vec3(0.5)), seedgen_fragSunVis())"));

        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String blissComposite1 = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform sampler2DShadow shadow;
                void main() {
                    float a = shadow2D(shadowtex0, vec3(0.5)).x;
                    float b = shadow2D(shadowtex1, vec3(0.5)).x;
                    float c = shadow2D(shadow, vec3(0.5)).x;
                    gl_FragColor = vec4(a * b * c);
                }
                """;
        String patchedComp = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", blissComposite1);
        assertEquals(true, patchedComp.contains("seedgen_sampleCompositeSunVisibility()"));
        assertEquals(true, patchedComp.contains("seedgen_applyShadowSample(shadow2D(shadowtex0, vec3(0.5))"));
        assertEquals(true, patchedComp.contains("seedgen_applyShadowSample(shadow2D(shadow, vec3(0.5))"));

        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        // Default Bliss composite1 (TRANSLUCENT_COLORED_SHADOWS off): only uniform sampler2DShadow shadow + LM_shadowMapFallback
        String blissComposite1Default = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2DShadow shadow;
                void main() {
                    float lightleak = 0.5;
                    float LM_shadowMapFallback = min(max(lightleak - 0.8, 0.0) * 25.0, 1.0);
                    float c = shadow2D(shadow, vec3(0.5)).x;
                    gl_FragColor = vec4(mix(LM_shadowMapFallback, c, 0.5));
                }
                """;
        String patchedBlissDefault = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", blissComposite1Default);
        assertEquals(true, patchedBlissDefault.contains("seedgen_sampleCompositeSunVisibility()"));
        assertEquals(true, patchedBlissDefault.contains("seedgen_applyShadowSample(shadow2D(shadow, vec3(0.5))"));
        assertEquals(true, patchedBlissDefault.contains("float LM_shadowMapFallback = ((min(max(lightleak - 0.8, 0.0) * 25.0, 1.0)) * seedgen_sampleCompositeSunVisibility());"));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        // Calling onCompositeSamplerSetup mid-pipeline (isFullsize=true) must NOT reset compositeShadowHookActive
        dev.seedgenlod.compat.iris.IrisCompat.onCompositeSamplerSetup(null, true, new Object());
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());
        dev.seedgenlod.compat.iris.IrisCompat.onPipelineConstructStart();
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        // Iris TransformPatcher turns #version 120 shadow2D(shadow, p) into vec4(texture(shadow, p)) in Bliss composite2
        String blissTransformedComposite2 = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2DShadow shadow;
                void main() {
                    float lightmapY = 1.0f;
                    float LM_shadowMapFallback = min(max(lightmapY - 0.8f, 0.0f) * 25, 1.0f);
                    float c = vec4(texture(shadow, vec3(0.5f))).x;
                    iris_FragData0 = vec4(mix(LM_shadowMapFallback, c, 0.5f));
                }
                """;
        String patchedBlissComposite2 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite2", blissTransformedComposite2);
        assertEquals(true, patchedBlissComposite2.contains("vec4(seedgen_applyShadowSample(texture(shadow, vec3(0.5f)), seedgen_sampleCompositeSunVisibility())).x"));
        assertEquals(true, patchedBlissComposite2.contains("float LM_shadowMapFallback = ((min(max(lightmapY - 0.8f, 0.0f) * 25, 1.0f)) * seedgen_sampleCompositeSunVisibility());"));
        assertEquals(1, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt());

        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(false, IrisCompat.shouldSuppressDhVertexSkyLightShadow());
        String blissLightmapComposite2 = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2DShadow shadow;
                vec3 SubsurfaceScattering_sun(vec3 a, float s, float d, float lp, float sh, float ds) { return a; }
                void main() {
                    vec2 lightmap = vec2(0.0f, 1.0f);
                    float LM_shadowMapFallback = min(max(lightmap.y - 0.8f, 0.0f) * 25, 1.0f);
                    vec3 Direct_SSS = SubsurfaceScattering_sun(vec3(1.0f), 0.0f, 1.0f, 0.5f, 0.0f, 0.0f);
                    float c = vec4(texture(shadow, vec3(0.5f))).x;
                    iris_FragData0 = vec4(mix(LM_shadowMapFallback, c, 0.5f) + Direct_SSS.g);
                }
                """;
        String patchedBlissLightmap = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite2", blissLightmapComposite2);
        assertFalse(patchedBlissLightmap.contains("0.763f"));
        assertFalse(patchedBlissLightmap.contains("lightmap.y = min("));
        assertEquals(true, patchedBlissLightmap.contains(
                "float LM_shadowMapFallback = ((min(max(lightmap.y - 0.8f, 0.0f) * 25, 1.0f)) * seedgen_sampleCompositeSunVisibility());"));
        assertEquals(true, patchedBlissLightmap.contains(
                "vec3 Direct_SSS = (SubsurfaceScattering_sun(vec3(1.0f), 0.0f, 1.0f, 0.5f, 0.0f, 0.0f) * seedgen_sampleCompositeSunVisibility());"));
        assertEquals(true, IrisCompat.shouldSuppressDhVertexSkyLightShadow());

        // Bliss composite VPS blocker search pass must NOT be treated as a surface pass
        String blissCompositeBlocker = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadow;
                void main() {
                    int samples = VPS_Search_Samples;
                    float avgBlockerDepth = 0.0;
                    float blockerCount = 0.0;
                    float d = texelFetch2D(shadow, ivec2(0), 0).x;
                    gl_FragColor = vec4(d + avgBlockerDepth + blockerCount + float(samples));
                }
                """;
        assertEquals(blissCompositeBlocker, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite", blissCompositeBlocker));

        // Bliss composite2 volumetric fog pass gates shadow2D(shadow, ...) with volumetric cave gate
        String blissComposite2Vl = """
                #version 330 core
                uniform sampler2D depthtex0;
                uniform sampler2DShadow shadow;
                vec4 GetVolumetricFog(vec3 v) {
                    return vec4(shadow2D(shadow, vec3(0.5)).x);
                }
                void main() {
                    gl_FragColor = GetVolumetricFog(vec3(1.0));
                }
                """;
        String patchedBlissVl = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite2", blissComposite2Vl);
        assertEquals(true, patchedBlissVl.contains("seedgen_sampleVolumetricCaveGate()"));
        assertEquals(true, patchedBlissVl.contains("seedgen_applyShadowSample(shadow2D(shadow, vec3(0.5)), seedgen_sampleVolumetricCaveGate())"));

        // Bliss dh_terrain & dh_shadow overdraw discard neutralization
        String blissDhFrag = """
                void main() {
                    float maxOverdrawDistance = far;
                    if(clamp(1.0-length(pos.xyz)/clamp(far - 32.0,32.0,maxOverdrawDistance),0.0,1.0) > 0.0 ){
                        discard;
                        return;
                    }
                    gl_FragData[0] = vec4(1.0);
                }
                """;
        String patchedDhFrag = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                blissDhFrag, false, false, true);
        assertEquals(true, patchedDhFrag.contains("if(false ){"));
        assertEquals(blissDhFrag, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                blissDhFrag, false, true, true));

        String blissDhShadowVert = """
                void main() {
                    vec3 worldpos = mat3(shadowModelViewInverse) * position;
                    overdrawCull = 1.0 - clamp(1.0 - length(worldpos) / far,0.0,1.0);
                    gl_Position = vec4(worldpos, 1.0);
                }
                """;
        String patchedDhShadowVert = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                blissDhShadowVert, true, false, false);
        assertEquals(true, patchedDhShadowVert.contains("overdrawCull = 1.0;"));

        // Complementary dh_terrain overdraw discard neutralization + Z-prepass eligibility + invariant gl_Position
        String compDhFrag = """
                #version 400 compatibility
                void main() {
                    float lengthCylinder = max(length(playerPosAlt.xz), abs(playerPosAlt.y));
                    color.a *= smoothstep(far * 0.4, far * 0.6, lengthCylinder);
                    if (color.a < min(dither, 1.0)) discard;
                    DoLighting(color, shadowMult, playerPos, viewPos, lViewPos, geoNormal, normalM, 0.5,
                               worldGeoNormal, lmCoordM, false, false, false, false, 0, 0.0, 1.0, 0.0);
                    gl_FragData[0] = color;
                }
                """;
        String patchedCompDhFrag = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                compDhFrag, false, false, true);
        assertEquals(true, patchedCompDhFrag.contains("color.a *= 1.0;"));
        assertFalse(patchedCompDhFrag.contains("if (color.a < min(dither, 1.0)) discard;"));
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.shouldUseDepthPrepass(
                compDhFrag, false, false, false));
        assertEquals(false, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.shouldUseDepthPrepass(
                compDhFrag, false, true, false));
        assertEquals(false, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.shouldUseDepthPrepass(
                blissDhFrag, false, false, false));
        String sampleVert = "#version 400 compatibility\n#extension GL_ARB_explicit_attrib_location : enable\nvoid main() { gl_Position = vec4(0.0); }\n";
        String invVert = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.injectInvariantPosition(sampleVert);
        assertEquals(true, invVert.contains("invariant gl_Position;"));
        assertEquals(true, invVert.indexOf("#extension") < invVert.indexOf("invariant gl_Position;"));
        assertEquals(invVert, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.injectInvariantPosition(invVert));

        String cloudOnlyDeferred = """
                #version 330 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2DShadow shadowtex0;
                vec3 GetShadowOnCloudPosition(vec3 p) { return p; }
                void main() {
                    float s = shadow2D(shadowtex0, GetShadowOnCloudPosition(vec3(0.5))).z;
                    gl_FragColor = vec4(s);
                }
                """;
        assertEquals(cloudOnlyDeferred, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred1", cloudOnlyDeferred));

        String photonDeferred4 = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                void main() {
                    float a = texture(shadowtex0, vec2(0.5)).x;
                    float b = shadow2D(shadowtex1, vec3(0.5)).x;
                    gl_FragColor = vec4(a * b);
                }
                """;
        String patchedPhotonD4 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonDeferred4);
        assertEquals(true, patchedPhotonD4.contains("texelFetch(dhDepthTex, seedgenTexel, 0).x"));
        assertEquals(true, patchedPhotonD4.contains("(seedgenUseDh ? dhProjectionInverse : gbufferProjectionInverse)"));

        String photonFullD4 = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform float shadowDistance;
                uniform float far;
                float get_shadow_distance_fade() {
                    float effective_shadow_distance = min(shadowDistance, far);
                    return effective_shadow_distance;
                }
                float get_screen_space_shadows(vec2 uv, float depth) {
                    return 1.0;
                }
                void main() {
                    float a = texture(shadowtex0, vec2(0.5)).x;
                    float distant = get_screen_space_shadows(vec2(0.5), texelFetch(dhDepthTex, ivec2(0), 0).x);
                    gl_FragColor = vec4(a * distant);
                }
                """;
        String patchedFullD4 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonFullD4);
        assertEquals(true, patchedFullD4.contains("uniform int u_SeedgenNearLodShadows;"));
        assertEquals(true, patchedFullD4.contains("(u_SeedgenNearLodShadows != 0 ? shadowDistance : min(shadowDistance, far))"));
        assertEquals(true, patchedFullD4.contains("float get_screen_space_shadows(vec2 uv, float depth) {"));
        assertEquals(true, patchedFullD4.contains("(get_screen_space_shadows(vec2(0.5), texelFetch(dhDepthTex, ivec2(0), 0).x) * seedgen_sampleCompositeSunVisibility())"));

        // Verify ShadowResources replaces near/far origin Vector2f references on change so Iris Vector2Uniform updates
        dev.seedgenlod.render.shadow.ShadowResources.updateFrameState(
                true, 10, 11, 12.0, 70.0, 24.0, -1024.0f, -1024.0f, -4096.0f, -4096.0f, 2048.0f, 8192.0f, 1.0f, 0.0f);
        var nearRef1 = dev.seedgenlod.render.shadow.ShadowResources.getNearOrigin();
        var farRef1 = dev.seedgenlod.render.shadow.ShadowResources.getFarOrigin();
        var camRef1 = dev.seedgenlod.render.shadow.ShadowResources.getCamPos();

        dev.seedgenlod.render.shadow.ShadowResources.updateFrameState(
                true, 10, 11, 12.0, 70.0, 24.0, -1024.0f, -1024.0f, -4096.0f, -4096.0f, 2048.0f, 8192.0f, 1.0f, 0.0f);
        assertSame(nearRef1, dev.seedgenlod.render.shadow.ShadowResources.getNearOrigin());
        assertSame(farRef1, dev.seedgenlod.render.shadow.ShadowResources.getFarOrigin());
        assertSame(camRef1, dev.seedgenlod.render.shadow.ShadowResources.getCamPos());

        dev.seedgenlod.render.shadow.ShadowResources.updateFrameState(
                true, 10, 11, 80.0, 70.0, 24.0, -960.0f, -1024.0f, -3840.0f, -4096.0f, 2048.0f, 8192.0f, 1.0f, 0.0f);
        assertNotEquals(nearRef1, dev.seedgenlod.render.shadow.ShadowResources.getNearOrigin());
        assertFalse(nearRef1 == dev.seedgenlod.render.shadow.ShadowResources.getNearOrigin());
        assertFalse(farRef1 == dev.seedgenlod.render.shadow.ShadowResources.getFarOrigin());
        assertFalse(camRef1 == dev.seedgenlod.render.shadow.ShadowResources.getCamPos());
        assertEquals(-1024.0f, nearRef1.x, 1e-6f);
        assertEquals(-960.0f, dev.seedgenlod.render.shadow.ShadowResources.getNearOrigin().x, 1e-6f);
    }

    @Test
    void adaptsVanillaShadowShadersForFallbackDhPass() {
        String compVert = """
                #version 400 compatibility
                attribute vec4 mc_Entity;
                attribute vec4 mc_midTexCoord;
                attribute vec3 at_midBlock;
                void main() {
                    int mat = int(mc_Entity.x + 0.5);
                    if (mat == 1) {
                        imageAtomicMax(voxel_img, ivec3(1, 2, 3), uint(mat));
                    }
                    gl_Position = shadowProjection * shadowModelView * vec4(gl_Vertex.xyz, 1.0);
                    gl_Position.xy *= 1.0 / (length(gl_Position.xy) * shadowMapBias + (1.0 - shadowMapBias));
                    gl_Position.z *= 0.2;
                }
                """;
        String adaptedComp = dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.adaptShadowVertexSource(compVert);
        assertFalse(adaptedComp.contains("attribute vec4 mc_Entity"));
        assertFalse(adaptedComp.contains("attribute vec3 at_midBlock"));
        assertFalse(adaptedComp.contains("imageAtomicMax"));
        assertEquals(true, adaptedComp.contains("vec4 mc_Entity = vec4(0.0);"));
        assertEquals(true, adaptedComp.contains("vec3 at_midBlock = vec3(0.0);"));
        assertEquals(true, adaptedComp.contains("shadowMapBias"));

        String compFrag = dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.buildSyntheticShadowFragmentShader(adaptedComp);
        assertEquals(true, compFrag.startsWith("#version 400 compatibility"));
        assertEquals(true, compFrag.contains("gl_FragData[0]"));

        String photonVert = """
                #version 400 compatibility
                attribute vec3 at_midBlock;
                attribute vec4 at_tangent;
                attribute vec3 mc_Entity;
                void main() {
                    imageStore(voxel_img, ivec3(0), uvec4(1u));
                    gl_Position = distort_shadow_space(gl_ProjectionMatrix * gl_ModelViewMatrix * gl_Vertex);
                }
                """;
        String adaptedPhoton = dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.adaptShadowVertexSource(photonVert);
        assertFalse(adaptedPhoton.contains("attribute vec4 at_tangent"));
        assertFalse(adaptedPhoton.contains("imageStore"));
        assertEquals(true, adaptedPhoton.contains("vec4 at_tangent = vec4(1.0, 0.0, 0.0, 1.0);"));
        assertEquals(true, adaptedPhoton.contains("distort_shadow_space"));

        String coreVert = """
                #version 330
                in vec4 mc_Entity;
                void main() { gl_Position = ftransform(); }
                """;
        String coreFrag = dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.buildSyntheticShadowFragmentShader(
                dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.adaptShadowVertexSource(coreVert));
        assertEquals(true, coreFrag.startsWith("#version 330"));
        assertEquals(true, coreFrag.contains("layout(location = 0) out vec4"));
    }

    @Test
    void waterShadersReceiveNearLodAndMountainClipmapShadows() {
        String sodiumVert = """
                #version 330 core
                uniform vec3 u_RegionOffset;
                vec3 _vert_position;
                vec2 _vert_tex_light_coord;
                vec4 _vert_color;
                void _vert_init() {}
                void main() {
                    _vert_init();
                }
                """;
        String sodiumWaterFrag = """
                #version 330 core
                #define SHADOW
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform float shadowDistance;
                uniform float far;
                float get_shadow_distance_fade(vec3 scene_pos) {
                    float effective_shadow_distance = min(shadowDistance, far);
                    return length(scene_pos) / effective_shadow_distance;
                }
                void main() {
                    float s = texture(shadowtex1, vec3(0.5)).r;
                    float d = texelFetch(shadowtex0, ivec2(0), 0).r;
                }
                """;
        Map<?, String> patchedMap = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchShaderSourceMap(
                "translucent",
                Map.of("VERTEX", sodiumVert, "FRAGMENT", sodiumWaterFrag)
        );
        String outVert = patchedMap.get("VERTEX");
        String outFrag = patchedMap.get("FRAGMENT");
        assertEquals(true, outVert.contains("seedgen_applySunShadow();"));
        assertEquals(true, outFrag.contains("seedgen_applyShadowSample(texture(shadowtex1, vec3(0.5)), seedgen_fragSunVis())"));
        assertEquals(true, outFrag.contains("seedgen_applyShadowFetch(texelFetch(shadowtex0, ivec2(0), 0), seedgen_fragSunVis())"));
        assertEquals(true, outFrag.contains("(u_SeedgenNearLodShadows != 0 ? shadowDistance : min(shadowDistance, far))"));

        String photonComposite1 = """
                #version 400 compatibility
                #define SHADOW
                #define WORLD_OVERWORLD
                uniform sampler2D shadowtex1;
                uniform mat4 shadowModelView;
                uniform mat4 shadowProjection;
                uniform vec3 cameraPosition;
                vec4 draw_distant_water(vec3 position_screen, vec3 position_view, vec3 position_world, vec3 direction_world) {
                    vec4 water_color = vec4(0.0);
                    float cloud_shadows = 1.0;
                    mat2x3 water_fog = water_fog_simple(
                        light_color * cloud_shadows,
                        ambient_color
                    );
                    water_color.rgb += get_specular_highlight(water_material, 1.0, 1.0, 1.0, 1.0, 1.0)
                        * light_color * cloud_shadows * fog_visibility;
                    return water_color;
                }
                void main() {}
                """;
        String outC1 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", photonComposite1);
        int sunVisDefIdx = outC1.indexOf("float seedgen_sampleSunVisibility(");
        int distantWaterCallIdx = outC1.indexOf("seedgen_sampleSunVisibility(position_world");
        int distantWaterHelperCallIdx = outC1.indexOf("seedgen_sampleSunVisibility(worldPos)");
        assertEquals(true, sunVisDefIdx >= 0);
        assertEquals(true, distantWaterHelperCallIdx > sunVisDefIdx,
                "seedgen_sampleSunVisibility must be defined before seedgen_sampleDistantWaterSunVis calls it");
        assertEquals(true, distantWaterCallIdx < 0 || distantWaterCallIdx > sunVisDefIdx);
        assertEquals(true, outC1.contains("seedgen_sampleDistantWaterSunVis(position_world)"));
        assertEquals(true, outC1.contains("(light_color * cloud_shadows * seedgen_dhWaterSunVis)"));
        assertEquals(true, outC1.contains("* light_color * cloud_shadows * seedgen_dhWaterSunVis * fog_visibility;"));

        // Photon deferred4 & composite1 cave cloud bleed gating
        String photonCaveClouds = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                void main() {
                    vec2 light_levels = vec2(0.0, 0.13);
                    float a = texture(shadowtex0, vec2(0.5)).x;
                    float b = shadow2D(shadowtex1, vec3(0.5)).x;
                    if (sqr(clouds_apparent_distance) < length_squared(position_view)) {
                        fragment_color = fragment_color * clouds_and_aurora.w + clouds_and_aurora.xyz;
                    }
                }
                """;
        String patchedCaveClouds = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonCaveClouds);
        assertEquals(true, patchedCaveClouds.contains(
                "if (sqr(clouds_apparent_distance) < length_squared(position_view) && u_SeedgenCaveFactor < 0.5 && light_levels.y > 0.25)"));
        assertEquals(patchedCaveClouds, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", patchedCaveClouds));

        String photonTransClouds = """
                #version 400 compatibility
                void main() {
                    if (clouds_apparent_distance < view_distance) {
                        fragment_color = fragment_color * clouds_and_aurora.w + clouds_and_aurora.xyz;
                    }
                }
                """;
        String patchedTransClouds = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", photonTransClouds);
        assertEquals(true, patchedTransClouds.contains("uniform float u_SeedgenCaveFactor;"));
        assertEquals(true, patchedTransClouds.contains("if (clouds_apparent_distance < view_distance && u_SeedgenCaveFactor < 0.5)"));
        assertEquals(patchedTransClouds, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite1", patchedTransClouds));

        // Verify Bliss composite2 preserves lightmap.y (no underwater or above-water ambient dimming)
        String blissUnderwaterComposite2 = """
                #version 330 core
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2DShadow shadow;
                uniform int isEyeInWater;
                void main() {
                    vec2 lightmap = vec2(0.0f, 1.0f);
                    float LM_shadowMapFallback = min(max(lightmap.y - 0.8f, 0.0f) * 25, 1.0f);
                    float c = vec4(texture(shadow, vec3(0.5f))).x;
                    iris_FragData0 = vec4(mix(LM_shadowMapFallback, c, 0.5f));
                }
                """;
        String patchedBlissUnderwater = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite2", blissUnderwaterComposite2);
        assertFalse(patchedBlissUnderwater.contains("0.763f"));
        assertFalse(patchedBlissUnderwater.contains("lightmap.y = min("));
        assertEquals(true, patchedBlissUnderwater.contains(
                "float LM_shadowMapFallback = ((min(max(lightmap.y - 0.8f, 0.0f) * 25, 1.0f)) * seedgen_sampleCompositeSunVisibility());"));

        // Verify Complementary deferred1 GetLODShadows neutralizes multiplicative 0.5x ambient darkening and suppresses DH vertex skyLight shadows
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertEquals(false, IrisCompat.shouldSuppressDhVertexSkyLightShadow());
        String complementaryDeferred1 = """
                #version 330 compatibility
                uniform sampler2D depthtex0;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjection;
                uniform mat4 dhProjectionInverse;
                float GetLODShadows(vec3 vp, vec3 nvp, sampler2D dt, mat4 p, mat4 pi, float d) { return 1.0; }
                void main() {
                    vec4 color = vec4(1.0);
                    color.rgb *= 0.5 + 0.5 * GetLODShadows(vec3(0.0), vec3(0.0), dhDepthTex, dhProjection, dhProjectionInverse, 0.5);
                    gl_FragData[0] = color;
                }
                """;
        String patchedCompDeferred1 = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred1", complementaryDeferred1);
        assertEquals(true, patchedCompDeferred1.contains("color.rgb *= 1.0;"));
        assertFalse(patchedCompDeferred1.contains("0.5 + 0.5 * GetLODShadows"));
        assertEquals(true, IrisCompat.shouldSuppressDhVertexSkyLightShadow());

        // Verify Complementary dh_terrain fragment shader routes clipmap sun shadows into shadowMult before DoLighting
        String complementaryDhTerrain = """
                #version 130
                in vec3 playerPos;
                void DoLighting(inout vec4 color, inout vec3 shadowMult, vec3 pp) {}
                void main() {
                    vec4 color = vec4(1.0);
                    vec3 shadowMult = vec3(1.0);
                    vec3 playerPosAlt = playerPos;
                    DoLighting(color, shadowMult, playerPos);
                    gl_FragData[0] = color;
                }
                """;
        String patchedCompDhTerrain = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                complementaryDhTerrain, false, false, true);
        assertEquals(true, patchedCompDhTerrain.contains("float seedgen_sampleDhSunVisibility(vec3 worldPos)"));
        assertEquals(true, patchedCompDhTerrain.contains("shadowMult *= vec3(seedgen_sampleDhSunVisibility(playerPosAlt + u_SeedgenCamPos));"));
        assertEquals(patchedCompDhTerrain, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                patchedCompDhTerrain, false, false, true));
        assertEquals(complementaryDhTerrain, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                complementaryDhTerrain, false, true, true));
        assertEquals(complementaryDhTerrain, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                complementaryDhTerrain, true, false, true));

        // Verify Complementary dh_terrain with shadowtex0 also samples near-LOD shadow map into shadowMult
        String complementaryDhTerrainWithShadowMap = """
                #version 130
                uniform sampler2DShadow shadowtex0;
                const float shadowDistance = 192.0;
                const float shadowMapBias = 0.866;
                in vec3 playerPos;
                in vec3 normal;
                vec3 lightVec = vec3(0.0, 1.0, 0.0);
                vec3 PlayerToShadow(vec3 p) { return p; }
                void DoLighting(inout vec4 color, inout vec3 shadowMult, vec3 pp) {}
                void main() {
                    vec4 color = vec4(1.0);
                    vec3 shadowMult = vec3(1.0);
                    vec3 worldGeoNormal = vec3(0.0, 1.0, 0.0);
                    float lViewPos = length(playerPos);
                    vec3 playerPosAlt = playerPos;
                    DoLighting(color, shadowMult, playerPos);
                    gl_FragData[0] = color;
                }
                """;
        String patchedCompDhSm = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                complementaryDhTerrainWithShadowMap, false, false, true);
        assertEquals(true, patchedCompDhSm.contains("float seedgen_sampleDhNearShadowMap("));
        assertEquals(true, patchedCompDhSm.contains("shadow2D(shadowtex0, shPos).x"));
        assertEquals(true, patchedCompDhSm.contains(
                "shadowMult *= vec3(min(seedgen_sampleDhSunVisibility(playerPosAlt + u_SeedgenCamPos), "
                        + "seedgen_sampleDhNearShadowMap(playerPos, worldGeoNormal, lViewPos, dot(normal, lightVec))));"));
        assertEquals(patchedCompDhSm, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                patchedCompDhSm, false, false, true));

        // Verify Sildur-style composite (godrays only, no shadowtex and no GetLODShadows) keeps DH vertex skyLight shadows enabled
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String sildurComposite = """
                #version 120
                uniform sampler2D depthtex0;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                void main() {
                    float d = texture2D(dhDepthTex, vec2(0.5)).x;
                    gl_FragData[0] = vec4(d);
                }
                """;
        assertEquals(sildurComposite, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "composite", sildurComposite));
        assertEquals(false, IrisCompat.shouldSuppressDhVertexSkyLightShadow());

        // Verify Photon deferred4 deferred DH lighting pass suppresses DH vertex skyLight darkening
        String photonDhCheck = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform mat4 dhProjectionInverse;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                void main() {
                    float a = texture(shadowtex0, vec2(0.5)).x;
                    float b = shadow2D(shadowtex1, vec3(0.5)).x;
                    gl_FragColor = vec4(a * b);
                }
                """;
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader("deferred4", photonDhCheck);
        assertEquals(true, IrisCompat.shouldSuppressDhVertexSkyLightShadow());

        // Verify Photon dh_terrain.fsh overdraw fade discard is neutralized without touching dh_water
        String photonDhTerrain = """
                #version 400 compatibility
                #define DH_OVERDRAW_DISTANCE 16.0
                #define DH_OVERDRAW_FADE_LENGTH 16.0
                void main() {
                    float dh_fade_start_distance = max(0.0, far - DH_OVERDRAW_DISTANCE - DH_OVERDRAW_FADE_LENGTH);
                    float dh_fade_end_distance = max(0.0, far - DH_OVERDRAW_DISTANCE);
                    float view_distance = length(scene_pos);
                    float dither = 0.5;
                    float fade = smoothstep(
                        dh_fade_start_distance,
                        dh_fade_end_distance,
                        view_distance
                    );
                    if (dither > fade) {
                        discard;
                        return;
                    }
                }
                """;
        String patchedPhotonDh = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                photonDhTerrain, false, false, true);
        assertEquals(true, patchedPhotonDh.contains("float fade = 1.0;"));
        assertFalse(patchedPhotonDh.contains("smoothstep("));
        assertEquals(photonDhTerrain, dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.neutralizeDhOverdrawDiscard(
                photonDhTerrain, false, true, true));
    }

    @Test
    void vanillaTerrainCutoutShadersReceiveMountainClipmapShadows() throws Exception {
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String vanillaCutoutVert = """
                #version 330 core
                in vec3 iris_Position;
                in ivec2 iris_UV2;
                uniform vec3 iris_ChunkOffset;
                void main() {
                    gl_Position = vec4(iris_Position + iris_ChunkOffset, 1.0);
                }
                """;
        String complementaryCutoutFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                void DoLighting(inout vec4 color, inout vec3 shadowMult, float lightmapY2, float shadowMixer) {
                    float skyLightShadowMult = pow2(pow2(lightmapY2));
                    float s = shadow2D(shadowtex0, vec3(0.5)).x;
                    shadowMult = mix(vec3(skyLightShadowMult), vec3(s), shadowMixer);
                }
                void main() {
                    vec4 color = vec4(1.0);
                    vec3 shadowMult = vec3(1.0);
                    DoLighting(color, shadowMult, 1.0, 0.5);
                }
                """;

        // Deferred pack (no DoLighting, no shadow sampler): neither stage may be modified.
        String deferredFrag = """
                #version 330 core
                out vec4 fragColor;
                void main() {
                    fragColor = vec4(1.0);
                }
                """;
        String[] deferredRes = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "terrain_cutout", vanillaCutoutVert, deferredFrag);
        assertEquals(vanillaCutoutVert, deferredRes[0]);
        assertEquals(deferredFrag, deferredRes[1]);
        assertFalse(dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.isVanillaTerrainShadowFragActive());

        // Non-terrain and shadow passes must not be patched.
        String[] shadowRes = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "shadow_terrain_cutout", vanillaCutoutVert, complementaryCutoutFrag);
        assertEquals(vanillaCutoutVert, shadowRes[0]);
        assertEquals(complementaryCutoutFrag, shadowRes[1]);
        String[] entityRes = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "entities", vanillaCutoutVert, complementaryCutoutFrag);
        assertEquals(vanillaCutoutVert, entityRes[0]);
        assertEquals(complementaryCutoutFrag, entityRes[1]);

        // Complementary-style DoLighting path: clipmap sampled in fragment shader, zero vertex texture fetches.
        String[] patchedComp = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "terrain_cutout", vanillaCutoutVert, complementaryCutoutFrag);
        assertEquals(true, patchedComp[0].contains("out vec3 v_SeedgenRelPos;"));
        assertEquals(true, patchedComp[0].contains("out float v_SeedgenCaveBlock;"));
        assertFalse(patchedComp[0].contains("textureLod("), "Vertex shader must not sample clipmap textures");
        assertEquals(true, patchedComp[1].contains("in vec3 v_SeedgenRelPos;"));
        assertEquals(true, patchedComp[1].contains("seedgen_sampleSunVisibility(seedgenWorldPos)"));
        assertEquals(true, patchedComp[1].contains("shadowMult *= vec3(seedgen_fragSunVis());"));
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.isVanillaTerrainShadowFragActive());
        assertEquals(0, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.getSubtleVertexTintInt(),
                "Vanilla terrain patch must not mutate sodiumShadowFragActive");

        String[] patchedTwice = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "terrain_cutout", patchedComp[0], patchedComp[1]);
        assertEquals(patchedComp[0], patchedTwice[0], "Vanilla terrain vertex patch must be idempotent");
        assertEquals(patchedComp[1], patchedTwice[1], "Vanilla terrain fragment patch must be idempotent");

        // Generic forward shadow2D pack without DoLighting: rewrites shadow2D and skyLightShadowMult in fragment shader.
        String forwardFrag = """
                #version 330 core
                uniform sampler2DShadow shadowtex0;
                void main() {
                    float skyLightShadowMult = pow2(1.0);
                    float s = shadow2D(shadowtex0, vec3(0.5)).x;
                    gl_FragColor = vec4(skyLightShadowMult * s);
                }
                """;
        String[] patchedFwd = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchVanillaTerrainShaders(
                "terrain_cutout", vanillaCutoutVert, forwardFrag);
        assertEquals(true, patchedFwd[1].contains("seedgen_applyShadowSample(shadow2D(shadowtex0, vec3(0.5)), seedgen_fragSunVis())"));
        assertEquals(true, patchedFwd[1].contains("float skyLightShadowMult = ((pow2(1.0)) * seedgen_fragSunVis());"));

        String mixinsJson = Files.readString(Path.of("src/main/resources/seedgenlod.iris.mixins.json"));
        assertEquals(true, mixinsJson.contains("\"IrisShaderCreatorMixin\""));
    }

    @Test
    void photonDeferredVpsSssIsGatedByCompositeSunClipmap() {
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String photonDeferred4 = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 dhProjectionInverse;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                vec3 get_diffuse_lighting(vec3 diffuse, vec3 shadows, vec3 bounced, vec3 sss) {
                    vec3 lighting = vec3(0.0);
                    // lighting += diffuse * shadows + bounced + sss;
                    lighting += diffuse * shadows + bounced + sss;
                    return lighting;
                }
                void main() {
                    float sh = texture(shadowtex1, vec3(0.5)).x;
                    float dist = get_screen_space_shadows(vec2(0.5));
                    vec3 col = get_diffuse_lighting(vec3(1.0), vec3(sh * dist), vec3(0.0), vec3(2.0));
                    gl_FragColor = vec4(col, 1.0);
                }
                """;
        String patched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonDeferred4);
        assertEquals(true, patched.contains("lighting += diffuse * shadows + bounced + sss * seedgen_sampleCompositeSunVisibility();"));
        assertEquals(true, patched.contains("// lighting += diffuse * shadows + bounced + sss;"),
                "Commented line must stay untouched");
        assertEquals(true, patched.contains("float seedgen_sampleCompositeSunVisibility() {\n"),
                "Composite helper must remain cleanly placed before main()");
        assertFalse(patched.contains("seedgenCaveGate"),
                "Composite sun visibility must not globally darken the whole screen under floating islands");
        assertEquals(patched, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", patched), "Patch must be idempotent");
    }

    @Test
    void dhTerrainSunVisibilityDoesNotGloballyApplyCaveFactor() {
        String compDhTerrain = """
                #version 130
                in vec3 playerPos;
                void DoLighting(inout vec4 color, inout vec3 shadowMult, vec3 pp) {}
                void main() {
                    vec4 color = vec4(1.0);
                    vec3 shadowMult = vec3(1.0);
                    DoLighting(color, shadowMult, playerPos);
                    gl_FragData[0] = color;
                }
                """;
        String patched = dev.seedgenlod.compat.dh.SeedgenDhShaderProgram.patchDhTerrainShadows(
                compDhTerrain, false, false, true);
        assertEquals(true, patched.contains("float seedgen_sampleDhSunVisibility(vec3 worldPos)"));
        assertFalse(patched.contains("u_SeedgenCaveFactor") || patched.contains("caveGate"),
                "DH terrain sun visibility must not darken all distant LODs when camera enters a shadowed overhang");
    }

    @Test
    void photonDhPixelsBypassFlickeringSsrtAndBiasBlockerSearch() {
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String photonDeferred4 = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D dhDepthTex;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 dhProjectionInverse;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                uniform float shadowDistance;
                uniform float far;
                float get_lightmap_light_leak_prevention(float skylight) {
                    return smoothstep(0.0, 2.0 / 15.0, skylight);
                }
                vec2 blocker_search(vec3 scene_pos, float dither, bool has_sss) {
                    return vec2(texelFetch(shadowtex0, ivec2(0), 0).x, 0.0);
                }
                vec3 get_filtered_shadows(vec3 scene_pos, vec3 flat_normal, float NoL, float skylight, float dither, bool has_sss) {
                    vec3 bias = get_shadow_bias(scene_pos, flat_normal, NoL, skylight);
                    // blocker_search(scene_pos, dither, has_sss);
                    vec2 bs = blocker_search(scene_pos, dither, has_sss);
                    return vec3(texture(shadowtex1, vec3(0.5)) * bs.x);
                }
                float get_screen_space_shadows(vec2 uv, float depth) {
                    return 1.0;
                }
                void main() {
                    vec2 light_levels = vec2(0.0, 1.0);
                    vec3 near = get_filtered_shadows(vec3(0.0), vec3(0.0, 1.0, 0.0), 1.0, 1.0, 0.5, false);
                    float dist = get_screen_space_shadows(vec2(0.5), texelFetch(dhDepthTex, ivec2(0), 0).x);
                    gl_FragColor = vec4(near * dist, 1.0);
                }
                """;
        String patched = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", photonDeferred4);
        assertEquals(true, patched.contains("int seedgen_cachedIsDh = -1;"));
        assertEquals(true, patched.contains("bool seedgen_isDhPixel();"));
        assertEquals(true, patched.contains("bool seedgen_shouldBypassDhSsrt();"));
        assertEquals(true, patched.contains("bool seedgen_isDhPixel() {"));
        assertEquals(true, patched.contains("bool seedgen_shouldBypassDhSsrt() {"));
        assertEquals(true, patched.contains("return u_SeedgenShadowEnabled != 0 && seedgen_isDhPixel();"));
        assertEquals(true, patched.contains(
                "(seedgen_shouldBypassDhSsrt() ? (seedgen_sampleCompositeSunVisibility() * get_lightmap_light_leak_prevention(light_levels.y)) : (get_screen_space_shadows(vec2(0.5), texelFetch(dhDepthTex, ivec2(0), 0).x) * seedgen_sampleCompositeSunVisibility()))"),
                "DH/LOD pixels must bypass SSRT and keep cave light-leak prevention while preserving vanilla SSRT");
        assertEquals(true, patched.contains(
                "vec2 bs = blocker_search(scene_pos + (seedgen_isDhPixel() ? bias : vec3(0.0)), dither, has_sss);"),
                "Photon VPS blocker_search must apply normal bias on DH/LOD pixels only");
        assertEquals(true, patched.contains("// blocker_search(scene_pos, dither, has_sss);"),
                "Commented blocker_search call must remain untouched");
        assertEquals(patched.indexOf("bool seedgen_isDhPixel();") < patched.indexOf("vec2 bs = blocker_search("), true,
                "seedgen_isDhPixel() must be forward-declared before get_filtered_shadows uses it");
        assertEquals(patched.indexOf("uniform int u_SeedgenShadowEnabled;"),
                patched.lastIndexOf("uniform int u_SeedgenShadowEnabled;"),
                "u_SeedgenShadowEnabled must not be declared twice");
        assertEquals(patched, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", patched), "Patch must be idempotent");

        // Non-DH deferred pass must NOT inject DH helpers or bypass vanilla SSRT
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        String nonDhDeferred4 = """
                #version 400 compatibility
                uniform sampler2D depthtex1;
                uniform sampler2D shadowtex0;
                uniform sampler2DShadow shadowtex1;
                uniform mat4 gbufferProjectionInverse;
                uniform mat4 gbufferModelViewInverse;
                float get_screen_space_shadows(vec2 uv, float depth) { return 1.0; }
                void main() {
                    float a = texture(shadowtex0, vec2(0.5)).x;
                    float dist = get_screen_space_shadows(vec2(0.5), 0.5);
                    gl_FragColor = vec4(a * dist);
                }
                """;
        String patchedNonDh = dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.patchCompositeFragmentShader(
                "deferred4", nonDhDeferred4);
        assertFalse(patchedNonDh.contains("seedgen_isDhPixel"), "Non-DH pass must not inject seedgen_isDhPixel");
        assertFalse(patchedNonDh.contains("seedgen_shouldBypassDhSsrt"), "Non-DH pass must not bypass SSRT");
        assertEquals(true, patchedNonDh.contains(
                "(get_screen_space_shadows(vec2(0.5), 0.5) * seedgen_sampleCompositeSunVisibility())"));
    }

    @Test
    void resetPipelineHooksClearsSodiumHookActiveFlag() {
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.markSodiumHookInstalled();
        assertEquals(true, dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.isSodiumHookActive());
        dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.resetPipelineHooks();
        assertFalse(dev.seedgenlod.compat.iris.IrisSodiumShadowPatcher.isSodiumHookActive(),
                "resetPipelineHooks must clear sodiumHookActive on shader pipeline reload");
    }

}
