package dev.seedgenlod;

import dev.seedgenlod.compat.iris.IrisCompat;
import dev.seedgenlod.lod.LodSection;
import dev.seedgenlod.render.vanilla.LodRenderer;
import org.joml.Matrix4f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class ShaderResourcesVerificationTest {

    @AfterEach
    void resetDhCompatBridgeState() throws Exception {
        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.clearPipeline();
        Class<?> bridgeClass = Class.forName("dev.seedgenlod.compat.dh.DhShaderBridge");
        setStaticField(bridgeClass, "dhNearPlane", 16.0f);
        setStaticField(bridgeClass, "dhFarPlane", 4096.0f);
        setStaticField(bridgeClass, "dhClipNearDist", 16.0f);
        setStaticField(bridgeClass, "hasProjection", false);
        Field projField = bridgeClass.getDeclaredField("dhProjection");
        projField.setAccessible(true);
        ((Matrix4f) projField.get(null)).identity();
    }

    private static void setStaticField(Class<?> clazz, String name, Object value) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    @Test
    void stage4ShadersHaveMatchingVaryingsAndFeatures() throws Exception {
        try (var vIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert");
             var fIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var mfIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_model.frag");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(vIn);
            assertNotNull(fIn);
            assertNotNull(mfIn);
            assertNotNull(irisIn);

            String vert = new String(vIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String mfrag = new String(mfIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, vert.contains("out vec3 v_WorldPos;") && frag.contains("in vec3 v_WorldPos;"));
            assertEquals(true, vert.contains("flat out float v_LodLevel;") && frag.contains("flat in float v_LodLevel;"));
            assertEquals(false, vert.contains("seamPad"), "Coplanar tangent seamPad overlaps neighbor faces and causes Z-fighting");
            assertEquals(true, frag.contains("bayer4x4") && frag.contains("targetMip") && frag.contains("grainStrength"));
            assertEquals(true, frag.contains("pxPerTexel") && frag.contains("hTile") && frag.contains("seamAo"),
                    "Fragment shader must use screen-space dFdx/dFdy MIP detail, tile anti-repetition, and voxel seam AO");
            assertEquals(true, mfrag.contains("dither"));
            assertEquals(true, iris.contains("tangentSign = -1.0"));
            assertEquals(false, iris.contains("grainFactor"),
                    "Per-quad grainFactor exposes greedy-meshed rectangle seams; noise must be per-fragment");
            assertEquals(true, iris.contains("u_SolidUv") && iris.contains("texAvg / whiteSample"),
                    "Iris expand shader must bake solid averaged color on coarse LOD1..LOD7 instead of stretching textures");
            assertEquals(false, iris.contains("seamPad"), "Iris terrain expand must not overlap coplanar quad edges");
            assertEquals(true, iris.contains("allocOutputQuads"), "Expand shader must batch atomicAdd reservations");
            assertEquals(false, iris.contains("maxSub = (scaleXZ <= 2.5) ? 32"),
                    "Expand shader must not explode coarse water quads into 32x32=1024 subquads");
        }
    }

    @Test
    void cullShaderImplementsUnifiedAtomicTreeCutWithoutStaticRingBoxes() throws Exception {
        try (var in = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(in);
            String cull = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(false, cull.contains("u_RingMin"), "Stage 6 removes static ring box uniforms from cull.comp");
            assertEquals(true, cull.contains("(metaFlags & 0x10u) == 0u"),
                    "cull.comp must enforce the unified Quadtree atomic cut bit");
            assertEquals(true, cull.contains("chebDist > u_MaxLodDistSq"));
        }
    }

    @Test
    void cullShaderUsesHorizontalXzCutoffToPreventHorizontalCliffSlices() throws Exception {
        try (var in = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(in, "cull.comp resource must exist");
            String cull = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, cull.contains("length(centerRel.xz)"),
                    "cull.comp must evaluate vanilla cutoff in horizontal XZ so vertical cliff sections are not sliced at camera Y");
            assertEquals(false, cull.contains("shouldDrawLodLevel(sec.drawInfo.z, scaleXZ, radialDist"),
                    "shouldDrawLodLevel must never compare 3D spherical distance against XZ vanilla cutoff");
        }
    }

    @Test
    void shadersShadeCutoutOpaqueLeavesSolidInsteadOfDiscardingToSky() throws Exception {
        try (var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(fragIn, "lod.frag must exist");
            assertNotNull(irisIn, "expand_iris_terrain.comp must exist");
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, frag.contains("isOpaqueCube") && frag.contains("opaqueAvg * 0.56"),
                    "lod.frag must fill opaque cutout leaf gaps with darkened canopy average instead of X-ray discard");
            assertEquals(true, frag.contains("if (s.a >= 0.35)"),
                    "lod.frag must exclude transparent cutout texels when averaging leaf sprites");
            assertEquals(true, iris.contains("bakeSolidCutout") && iris.contains("if (s0.a >= 0.35)"),
                    "expand_iris_terrain.comp must neutralize cutout discard on opaque cubes and skip alpha-0 mip grime");
        }
    }

    @Test
    void terrainSunShadowClipmapRaymarchesMountainPenumbraAndBindsToShaders() throws Exception {
        int gs = 64;
        float[] heights = new float[gs * gs];
        Arrays.fill(heights, 64.0f);
        for (int gz = 10; gz < 54; gz++) {
            for (int gx = 40; gx <= 44; gx++) {
                heights[gz * gs + gx] = 190.0f; // Steep eastern mountain wall
            }
        }
        // Sun in East (+X) at moderate elevation
        float ridgePeakVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                heights, gs, 4.0f, 42, 32, 0.90f, 0.42f, 0.0f);
        float shadowValleyVis = dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.computeCpuHorizonVisibility(
                heights, gs, 4.0f, 24, 32, 0.90f, 0.42f, 0.0f);
        assertEquals(true, ridgePeakVis > 0.95f, "Exposed summit must receive full sunlight: " + ridgePeakVis);
        assertEquals(true, shadowValleyVis <= 0.42f, "Valley west of ridge must sit in mountain shadow: " + shadowValleyVis);

        assertEquals(-1024, dev.seedgenlod.render.shadow.TerrainSunShadowClipmap.snapClipmapOrigin(10.0, 2048.0f, 64));

        try (var compIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/shadow/terrain_sun_shadow.comp");
             var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(compIn);
            String comp = new String(compIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, comp.contains("sampleCascadeHeight") && comp.contains("shadowCeilingY") && comp.contains("rg16f"));
            assertEquals(true, frag.contains("sampleSunVisibility") && frag.contains("inShadowCone"));
            assertEquals(true, iris.contains("sampleSunVisibility") && iris.contains("applyIrisSunShadowColor") && iris.contains("inShadowCone"));
        }
    }

    @Test
    void dhBridgeComputeShadersAndContractsArePresent() throws Exception {
        try (var dhTerrainIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var dhModelIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp")) {
            assertNotNull(dhTerrainIn);
            assertNotNull(dhModelIn);
            String dhTerrain = new String(dhTerrainIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhModel = new String(dhModelIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhTerrain.contains("u_DhRenderOrigin"));
            assertEquals(true, dhTerrain.contains("dhNormalIndex"));
            assertEquals(true, dhTerrain.contains("inferDhMaterialId"));
            assertEquals(false, dhTerrain.contains("? 1u : 13u"),
                    "DH terrain foliage must emit solid DH_BLOCK_GRASS (13u) instead of DH_BLOCK_LEAVES (1u)");
            assertEquals(true, dhTerrain.contains("writeDhVertex"));
            assertEquals(true, dhTerrain.contains("sampleSunVisibility"));
            assertEquals(true, dhTerrain.contains("(sh.r - 0.24) / 0.76"));
            assertEquals(true, dhTerrain.contains("smoothstep(sh.g - 5.0, sh.g + 12.0, worldPos.y)"));
            assertEquals(true, dhTerrain.contains("skip cross-quad foliage"));
            assertEquals(true, dhTerrain.contains("waterTopLocalY"));
            assertEquals(true, dhTerrain.contains("0x80000000u"));
            assertEquals(true, dhTerrain.contains("waterSubBox"));
            try (var irisTerrainIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp");
                 var vanillaVertIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert")) {
                assertNotNull(irisTerrainIn);
                assertNotNull(vanillaVertIn);
                String irisTerrain = new String(irisTerrainIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                String vanillaVert = new String(vanillaVertIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertEquals(true, irisTerrain.contains("0x80000000u") && irisTerrain.contains("waterSubBox"));
                assertEquals(true, vanillaVert.contains("0x80000000u") && vanillaVert.contains("waterSubBox"));
            }
            assertEquals(true, dhModel.contains("u_DhRenderOrigin"));
            assertEquals(false, dhModel.contains("? 1u : 2u"),
                    "DH model pass must emit solid DH_BLOCK_GRASS (13u) instead of DH_BLOCK_LEAVES (1u)");
            assertEquals(true, dhModel.contains("dominantAxisNormIdx"));
            assertEquals(true, dhModel.contains("sampleSunVisibility"));
            assertEquals(true, dhModel.contains("dhLightMeta"));
            assertEquals(true, dhModel.contains("(sh.r - 0.24) / 0.76"));
        }

        try (var dhCrossIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_cross.comp");
             var dhCrossDepthIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/dh_cross_depth_merge.frag")) {
            assertNotNull(dhCrossIn);
            assertNotNull(dhCrossDepthIn);
            String dhCross = new String(dhCrossIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhCrossDepth = new String(dhCrossDepthIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhCross.contains("0x0101"));
            assertEquals(true, dhCross.contains("face < 6u"));
            assertEquals(true, dhCross.contains("u_VanillaLoadedMask"));
            assertEquals(true, dhCross.contains("u_MinCrossDist"));
            assertEquals(true, dhCross.contains("u_FoliageEntityId"));
            assertEquals(true, dhCross.contains("cross(tanVec, vec3(0.0, 1.0, 0.0))"),
                    "DH cross-foliage must emit true geometric front-face normals to prevent backlit GGX blowout");
            assertEquals(false, dhCross.contains("packSigned4(vec4(0.0, 1.0, 0.0, 0.0))"),
                    "DH cross-foliage must never fake upward (0,1,0) normals on vertical cross quads");
            assertEquals(true, dhCross.contains("baseAo"));
            assertEquals(true, dhCross.contains("sampleSunVisibility"));
            assertEquals(true, dhCross.contains("uniform int u_ShadowPass;")
                    && dhCross.contains("if (u_ShadowPass != 0 && back != 0u)"),
                    "DH cross-foliage expand shader must support shadow-pass single-sided expansion");
            assertEquals(true, dhCrossDepth.contains("u_CombinedMaskDepth"));
            assertEquals(true, dhCrossDepth.contains("u_PostCrossDepth"));
            assertNotNull(IrisCompat.class.getDeclaredMethod("getShadowTerrainCutoutShader"));
        }

        assertEquals(false, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.isDhModLoaded());
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getRenderDistanceChunks() >= 8);
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getFarPlane() > dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane());
    }

    @Test
    void dhBridgeNearClipAndCullEdgeGuardsPreventVanillaSeamGapAndFovHoles() throws Exception {
        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.updateFrameMatrices(
                new org.joml.Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 128.0f),
                128.0f,
                2048.0f
        );
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane() <= 12.0f,
                "DH near plane must stay compact for low vanilla render distances");
        assertEquals(true, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getClipNearDistance() <= 6.0f,
                "DH near clip distance must not carve a sky gap past 32m vanilla chunks");

        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.updateFrameMatrices(
                new org.joml.Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 128.0f),
                128.0f,
                2048.0f,
                true
        );
        assertEquals(1.0f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane(), 1e-6f,
                "Underground DH near plane must stay at 1.0m to cover unmeshed vanilla ceiling holes");
        assertEquals(0.5f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getClipNearDistance(), 1e-6f,
                "Underground DH clip distance must stay at 0.5m so close cave ceilings never clip to sky");

        dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.updateFrameMatrices(
                new org.joml.Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 384.0f),
                384.0f,
                2048.0f,
                false,
                0.0f
        );
        assertEquals(1.0f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getNearPlane(), 1e-6f,
                "DH near plane must drop to 1.0m when no local vanilla chunks are rendered (cutoff == 0)");
        assertEquals(0.5f, dev.seedgenlod.compat.dh.SeedgenDhCompatBridge.getClipNearDistance(), 1e-6f,
                "DH clip distance must drop to 0.5m when vanillaCutoff == 0");

        try (var dhIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var dhModelIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp")) {
            assertNotNull(dhIn, "expand_dh_terrain.comp resource must exist");
            assertNotNull(dhModelIn, "expand_dh_model.comp resource must exist");
            String dh = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhModel = new String(dhModelIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dh.contains("u_ShadowPass == 0"),
                    "Shadow pass must reject coarse quads overlapping any covered vanilla chunk");
            assertEquals(true, dh.contains("isVanillaChunkLoaded") && dh.contains("u_ShadowPass != 0"),
                    "Shadow pass must reject LOD0 and coarse overlap on built/loaded vanilla chunks without touching camera pass");
            assertEquals(true, dh.contains("gridStepU = isLod0 ? 4"),
                    "Shadow pass must subdivide greedy quads on integer boundaries to avoid shadow distortion self-shadowing");
            assertEquals(true, dhModel.contains("isVanillaChunkCoveredOrLoaded") && dhModel.contains("u_ShadowPass != 0"),
                    "Shadow pass must skip LOD0 model quads inside loaded vanilla chunks");
        }

        try (var cullIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp")) {
            assertNotNull(cullIn, "cull.comp resource must exist");
            String cull = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, cull.contains("max(6.0, 4.0 * scaleXZ)"),
                    "cull.comp must keep generous frustum padding near FOV edges");
            assertEquals(true, cull.contains("minNdc.x < -0.95 || maxNdc.x > 0.95"),
                    "cull.comp must skip Hi-Z occlusion near viewport edges");
        }
    }

    @Test
    void deepCaveTagPropagationAndDarkCaveShaderContractsHold() throws Exception {
        var downsample = dev.seedgenlod.lod.LodWorldPyramid.class.getDeclaredMethod(
                "downsampleBoxArray", int[].class, int.class, int.class, int.class, int.class);
        downsample.setAccessible(true);
        int[] child = new int[LodSection.VOLUME];
        int caveGrey = (LodSection.TAG_CAVE_OPAQUE << 24) | 0x7D7D7D;
        child[LodSection.index(0, 0, 0)] = caveGrey;
        child[LodSection.index(1, 0, 0)] = caveGrey;
        int outColor = (int) downsample.invoke(null, child, 0, 0, 0, 2);
        assertEquals(LodSection.TAG_CAVE_OPAQUE, (outColor >>> 24) & 0xFF,
                "Downsampling cave voxels to coarse LODs must preserve TAG_CAVE_OPAQUE");

        try (var dhIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(dhIn);
            assertNotNull(irisIn);
            String dhSrc = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String irisSrc = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhSrc.contains("skyAtten >= 14u") && dhSrc.contains("? 1u"),
                    "DH terrain must emit minimal cave skyLight=1 for deep cave voxels");
            assertEquals(true, dhSrc.contains("skyAtten >= 10u") && dhSrc.contains("vec3(0.88, 0.90, 0.96)"),
                    "DH terrain must apply subtle cave tint while leaving darkness control to low skyLight");
            assertEquals(true, irisSrc.contains("skyAtten >= 14u ? 1u") && irisSrc.contains("skyAtten >= 10u"),
                    "Universal Iris terrain must drop deep cave skyLight to 1 and attenuate cave brightness");
            assertEquals(true, dhSrc.contains("bool isCaveVoxel = (alphaByte == 0xFEu);")
                            && dhSrc.contains("if (!isCaveVoxel)"),
                    "DH terrain must clear non-cave skyAtten on both LOD0 and LOD1+ so floating islands and crater rims do not cast dark skylight shadows under shaders");
            assertEquals(true, irisSrc.contains("bool isCaveVoxel = (alphaByte == 0xFEu);")
                            && irisSrc.contains("if (!isCaveVoxel)"),
                    "Universal Iris terrain must clear non-cave skyAtten on both LOD0 and LOD1+ under floating islands and crater rims");
        }
        String ingestorSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java"));
        assertEquals(true, ingestorSrc.contains("passedFloatingGap") && ingestorSrc.contains("isOpenGroundOrWoodBlock"),
                "LodColumnIngestor must avoid tagging open ground/logs below floating-island air gaps as TAG_CAVE_OPAQUE");
        String rendererSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java"));
        assertEquals(true, rendererSrc.contains("boolean inOpenAir = ShadowPipeline.computeCaveSuppressFactor(")
                        && rendererSrc.contains("boolean caveVerticalFallback = computeCaveVerticalFallback(")
                        && rendererSrc.contains("altAboveGround > safeVanillaVertDist")
                        && rendererSrc.contains("undergroundCam && (groundYBelowCam - camY) > safeVanillaVertDist"),
                "LodRenderer must gate undergroundCam by inOpenAir and only enable caveVerticalFallback when camera is far above ground or deep underground");
        try (var vanIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag")) {
            assertNotNull(vanIn);
            String vanSrc = new String(vanIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(vanSrc.contains("isCaveVoxel"),
                    "Vanilla LOD fragment shader must keep skyLight darkening under floating islands without shaders");
        }

        String seedTerrainSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/worldgen/terrain/SeedTerrainGenerator.java"));
        assertEquals(true, seedTerrainSrc.contains("generateCarvedChunk(ChunkPos pos)")
                        && seedTerrainSrc.contains("chunkGenerator.applyCarvers("),
                "Custom ChunkGenerators must run applyCarvers so underground caves carve instead of leaving 16x16 solid pillars");

        String seedManagerSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java"));
        assertEquals(true, seedManagerSrc.contains("generator.generateCarvedChunkWithOverhangs(chunkPos)"),
                "Underground cave upgrade must use decorated carved chunk path with overhangs");
    }

    @Test
    void cullAndExpandShadersEnforceVanillaLoadedChunkMask() throws Exception {
        try (var cullIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp");
             var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp");
             var dhIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp")) {
            assertNotNull(cullIn);
            assertNotNull(fragIn);
            assertNotNull(irisIn);
            assertNotNull(dhIn);
            String cull = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dh = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, cull.contains("u_VanillaChunkMask") && cull.contains("isSectionCoveredByVanilla"));
            assertEquals(true, frag.contains("u_VanillaChunkMask") && frag.contains("isVanillaChunkCovered"));
            assertEquals(true, iris.contains("u_VanillaChunkMask") && iris.contains("isCoarseQuadCoveredByVanilla"));
            assertEquals(true, dh.contains("u_VanillaChunkMask") && dh.contains("isCoarseQuadCoveredByVanilla"));
            assertEquals(true, cull.contains("u_ModelMaxDist") && cull.contains("horizontalDist <= u_ModelMaxDist"),
                    "cull.comp must gate BakedQuad model draw pass by dynamic u_ModelMaxDist");
        }

        float normalModelDist = LodRenderer.computeModelMaxDist(160.0f, 771.0f, false, 1.0f);
        float spyglassModelDist = LodRenderer.computeModelMaxDist(160.0f, 771.0f, true, 6.0f);
        assertEquals(true, normalModelDist >= 256.0f, "Near LOD0 models must stay visible past vanilla cutoff");
        assertEquals(true, spyglassModelDist > normalModelDist * 4.0f,
                "Spyglass/zoom must dynamically scale model visibility distance");

        assertEquals(true, Files.exists(Path.of("src/main/java/dev/seedgenlod/client/ui/SeedlodPerfLogger.java")));
        String cmdSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/client/commands/SeedlodClientCommands.java"));
        assertEquals(true, cmdSrc.contains("Commands.literal(\"perf\")") && cmdSrc.contains("setPeriodicLogging"));
        assertEquals(true, dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.SHADOW.ordinal() >= 0);
        assertEquals(true, dev.seedgenlod.render.common.LodGpuProfiler.CpuPhase.TRANSLUCENT.ordinal() >= 0);
    }

    @Test
    void dhCutoutModelShaderPreservesFloatPositionsAtlasUvsAndSkipsFlatShadows() throws Exception {
        try (var cutoutIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_cutout_model.comp");
             var dhModelIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_model.comp")) {
            assertNotNull(cutoutIn, "expand_dh_cutout_model.comp must exist");
            assertNotNull(dhModelIn, "expand_dh_model.comp must exist");
            String cutout = new String(cutoutIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhModel = new String(dhModelIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, cutout.contains("vec3 relPos = secOrigin + positions[vtx] - u_CameraPos;"),
                    "Cutout DH model expand must emit floating-point camera-relative positions to avoid floor Z-fighting");
            assertEquals(true, cutout.contains("uvs[vtx]") && cutout.contains("u_VanillaChunkMask") && cutout.contains("u_MaxCrossDist"));
            assertEquals(true, cutout.contains("u_MinCrossDist")
                    && cutout.contains("length(centerWorld.xz - u_CameraPos.xz) < u_MinCrossDist"),
                    "Cutout DH model expand must honor u_MinCrossDist like expand_dh_cross.comp");
            assertEquals(false, cutout.contains("ivec3(round("),
                    "Cutout DH model expand must never snap model vertices to integer block coordinates");
            assertEquals(true, dhModel.contains("(maxY - baseY) < 0.25"),
                    "Shadow-only DH model expand must skip flat ground-cover models like pink petals");
            assertEquals(false, dhModel.contains("u_ShadowPass != 0 && u_VanillaMaskEnabled != 0"),
                    "Fallback DH model expand must apply u_VanillaMaskEnabled in camera pass too");
        }

        try (var dhTerrainIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp")) {
            assertNotNull(dhTerrainIn);
            String dhTerrain = new String(dhTerrainIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, dhTerrain.contains("face >= 6u || shape != 0u || (u_ShadowPass != 0 && isWater)"),
                    "DH terrain expand must skip sub-block shapes (snow/slabs/partial boxes) that round to 1x1x1 cubes");
        }
    }

    @Test
    void shadowSourceAdapterNeutralizesImageAtomicExpressionsWithMatchingUnsignedLiteral() {
        String vert = """
                #version 430 compatibility
                layout(r32ui) uniform uimage3D voxel_img;
                layout(r32i) uniform iimage3D signed_img;
                uint helper(ivec3 p) {
                    return imageAtomicAdd(voxel_img, p, 1u);
                }
                void main() {
                    uint prev = imageAtomicAdd(voxel_img, ivec3(1, 2, 3), 1u);
                    uint sum = 1u + imageAtomicMax(voxel_img, ivec3(1, 2, 3), prev);
                    int signedPrev = imageAtomicAdd(signed_img, ivec3(1, 2, 3), 1);
                    imageAtomicOr(voxel_img, ivec3(1, 2, 3), sum);
                    imageStore(voxel_img, ivec3(0), uvec4(uint(signedPrev)));
                    gl_Position = vec4(0.0);
                }
                """;
        String adapted = dev.seedgenlod.compat.dh.SeedgenDhShadowSourceAdapter.adaptShadowVertexSource(vert);
        assertFalse(adapted.contains("imageAtomic"));
        assertFalse(adapted.contains("imageStore"));
        assertEquals(true, adapted.contains("return 0u;"),
                "Unsigned imageAtomicAdd in return expression must emit 0u");
        assertEquals(true, adapted.contains("uint prev = 0u;"),
                "Unsigned imageAtomicAdd in assignment must emit 0u rather than signed 0");
        assertEquals(true, adapted.contains("uint sum = 1u + 0u;"),
                "Unsigned imageAtomicMax in binary expression must emit 0u");
        assertEquals(true, adapted.contains("int signedPrev = 0;"),
                "Signed iimage3D imageAtomicAdd in int assignment must emit signed 0");
    }

    @Test
    void deadShaderUniformsBuffersAndHelpersRemainRemoved() throws Exception {
        try (var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var dhCrossIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_cross.comp");
             var dhTerrainIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(fragIn);
            assertNotNull(dhCrossIn);
            assertNotNull(dhTerrainIn);
            assertNotNull(irisIn);

            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhCross = new String(dhCrossIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dhTerrain = new String(dhTerrainIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertFalse(frag.contains("u_ZoomScale"), "lod.frag must not declare dead u_ZoomScale uniform");
            assertFalse(frag.contains("u_VanillaLoadedMask"), "lod.frag must not declare unused u_VanillaLoadedMask");
            assertFalse(dhCross.contains("SubBoxBuffer"), "expand_dh_cross.comp must not declare unused SubBoxBuffer");
            assertFalse(dhTerrain.contains("applyDhSunShadowColor"), "expand_dh_terrain.comp must not keep unused applyDhSunShadowColor");
            assertFalse(dhTerrain.contains("allocOutputQuad"), "expand_dh_terrain.comp must not keep unused allocOutputQuad helpers");
            assertFalse(iris.contains("tilePackedColor"), "expand_iris_terrain.comp must not keep unreachable bakeSolidCutout branch inside !bakeSolidCutout");
        }
    }

    @Test
    void vanillaDepthMergeShaderReprojectsLodDepthForClouds() throws Exception {
        try (var mergeIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod_depth_merge.frag")) {
            assertNotNull(mergeIn, "vanilla/lod_depth_merge.frag resource must exist");
            String frag = new String(mergeIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, frag.contains("u_LodDepth") && frag.contains("u_LodNear") && frag.contains("u_LodFar"));
            assertEquals(true, frag.contains("u_VanNear") && frag.contains("u_VanFar"));
            assertEquals(true, frag.contains("texelFetch(u_LodDepth") && frag.contains("u_VanFar * 0.9995"));
            assertEquals(true, frag.contains("gl_FragDepth"));
        }
    }

    @Test
    void verticalCutoffBypasses2dVanillaMaskUnderFloatingIslandsAcrossShaders() throws Exception {
        try (var cullIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/common/cull.comp");
             var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var dhIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp")) {
            assertNotNull(cullIn);
            assertNotNull(fragIn);
            assertNotNull(dhIn);
            assertNotNull(irisIn);

            String cull = new String(cullIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dh = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, cull.contains("u_VanillaVertCutoff") && cull.contains("max(0.0, max(minRel.y, -maxRel.y))"),
                    "cull.comp must test nearest vertical gap against u_VanillaVertCutoff so straddling sections never leak into vanilla chunks");
            assertEquals(true, frag.contains("uniform float u_VanillaVertCutoff;")
                            && frag.contains("u_VanillaMaskEnabled != 0 && !outsideVanillaVert")
                            && frag.contains("!outsideVanillaVert && u_TransitionWidth > 0.5"),
                    "lod.frag must bypass 2D vanilla chunk mask and border dither past u_VanillaVertCutoff");
            assertEquals(true, dh.contains("uniform float u_VanillaVertCutoff;")
                            && dh.contains("u_ShadowPass == 0 && u_VanillaVertCutoff > 0.0")
                            && dh.contains("quadVertGap >= u_VanillaVertCutoff")
                            && dh.contains("!outsideVanillaVert && isCoarseQuadCoveredByVanilla(")
                            && dh.contains("isActive && u_ShadowPass == 0 && !outsideVanillaVert && isVanillaChunkCovered(lod0Cx, lod0Cz)"),
                    "expand_dh_terrain.comp must enforce vanilla chunk mask for LOD0 solids and straddling quads in camera pass");
            assertEquals(true, iris.contains("uniform float u_VanillaVertCutoff;")
                            && iris.contains("quadVertGap >= u_VanillaVertCutoff")
                            && iris.contains("!outsideVanillaVert && isCoarseQuadCoveredByVanilla(")
                            && iris.contains("isLod0 && u_VanillaMaskEnabled != 0 && !outsideVanillaVert"),
                    "expand_iris_terrain.comp must enforce vanilla chunk mask for LOD0 solids and straddling quads");
        }
    }

    @Test
    void dhDepthMaskShaderSurvivesPipelineSwitchesAndGuardsUnmaskedDraws() throws Exception {
        String maskSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/compat/dh/DhDepthMaskPass.java"));
        String bridgeSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/compat/dh/DhShaderBridge.java"));
        String pipeSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/compat/dh/DhCompatPipeline.java"));

        assertEquals(true, maskSrc.contains("static void releaseDepthTexturesForPipelineClear()"),
                "DhDepthMaskPass must expose releaseDepthTexturesForPipelineClear() so shader switches keep mask shader alive");
        assertEquals(true, maskSrc.contains("static boolean runDhDepthMaskPass("),
                "runDhDepthMaskPass must report whether masking succeeded");
        assertEquals(true, maskSrc.contains("MASK_INIT_WARNED.compareAndSet(false, true)"),
                "DhDepthMaskPass must latch init failure warnings to avoid per-frame log spam");

        assertEquals(true, bridgeSrc.contains("DhDepthMaskPass.releaseDepthTexturesForPipelineClear()"),
                "DhShaderBridge must not destroy internal mask shader during Iris pipeline clear");
        assertFalse(bridgeSrc.contains("DhDepthMaskPass.destroyAll()"),
                "DhShaderBridge must not call DhDepthMaskPass.destroyAll() on shader switch");
        assertEquals(true, bridgeSrc.contains("!DhDepthMaskPass.runDhDepthMaskPass(0, vanillaDepthTex, width, height)")
                        && bridgeSrc.contains("!DhDepthMaskPass.runDhDepthMaskPass(2, vanillaDepthTex, width, height)"),
                "DhShaderBridge must abort opaque/water DH draws when vanilla depth masking fails");
        assertEquals(true, bridgeSrc.contains("pipelineGeneration++"),
                "DhShaderBridge must bump pipelineGeneration when clearing pipeline");

        assertEquals(true, pipeSrc.contains("DhDepthMaskPass.ensureDepthMaskResources()"),
                "DhCompatPipeline must pre-warm depth mask shader resources on init");
        assertEquals(true, pipeSrc.contains("DhShaderBridge.getPipelineGeneration()")
                        && pipeSrc.contains("pipelineGen != cachedPipelineGen"),
                "DhCompatPipeline must invalidate cached Iris depth dimensions across pipeline switches");
        assertEquals(true, pipeSrc.contains("DhDepthMaskPass.destroyMaskResources()"),
                "DhCompatPipeline must destroy depth mask shader resources on shutdown");
    }

    @Test
    void irisModelExpandEnforcesVanillaChunkMaskAndRendererChecksVisibleSurfaceSections() throws Exception {
        try (var modelIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_model.comp")) {
            assertNotNull(modelIn);
            String modelSrc = new String(modelIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(true, modelSrc.contains("u_VanillaChunkMask") && modelSrc.contains("isVanillaChunkCovered"));
            assertEquals(true, modelSrc.contains("u_VanillaVertCutoff") && modelSrc.contains("outsideVanillaVert"));
        }
        String irisSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/compat/iris/IrisLodRenderer.java"));
        assertEquals(true, irisSrc.contains("FrustumHiZStage.uploadVanillaChunkMask(expandModelShader, vanillaCoverage)"),
                "IrisLodRenderer must upload vanilla chunk mask to expandModelShader");

        String rendererSrc = Files.readString(Path.of("src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java"));
        assertEquals(true, rendererSrc.contains("for (int sy = botSec; sy <= topSec; sy++)")
                        && rendererSrc.contains("loadedGrid[r0 + col - 1]"),
                "LodRenderer must check visible surface/camera/lower-gap sections rather than buried rock sections");
    }

    @Test
    void waterPassesCullBackfacingSideWallsWithoutPolygonOffset() throws Exception {
        try (var vertIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.vert");
             var fragIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/vanilla/lod.frag");
             var irisIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/iris/expand_iris_terrain.comp");
             var dhIn = ShaderResourcesVerificationTest.class.getResourceAsStream("/assets/seedgenlod/shaders/dh/expand_dh_terrain.comp")) {
            assertNotNull(vertIn);
            assertNotNull(fragIn);
            assertNotNull(irisIn);
            assertNotNull(dhIn);

            String vert = new String(vertIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String frag = new String(fragIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String iris = new String(irisIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            String dh = new String(dhIn.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            assertEquals(true, vert.contains("flat out uint v_IsWaterTop;")
                    && frag.contains("flat in uint v_IsWaterTop;")
                    && frag.contains("!gl_FrontFacing && v_IsWaterTop == 0u"),
                    "Vanilla water shader must discard backfacing vertical water walls while keeping water surface visible from underwater");
            assertEquals(true, iris.contains("isWater && shape == 0u && face != 2u && face != 3u"),
                    "Iris expand shader must backface-cull vertical water side walls");
            assertEquals(true, dh.contains("!isWater || (face != 2u && face != 3u)"),
                    "DH expand shader must backface-cull vertical water side walls");
        }

        String vanillaPipe = Files.readString(Path.of("src/main/java/dev/seedgenlod/render/vanilla/VanillaLodPipeline.java"));
        String irisPipe = Files.readString(Path.of("src/main/java/dev/seedgenlod/compat/iris/IrisLodRenderer.java"));
        assertFalse(vanillaPipe.contains("glPolygonOffset"),
                "Vanilla water pass must not apply negative polygon offset that z-fights coplanar cliffs");
        assertFalse(irisPipe.contains("glPolygonOffset"),
                "Iris water pass must not apply negative polygon offset that z-fights coplanar cliffs");
    }

}
