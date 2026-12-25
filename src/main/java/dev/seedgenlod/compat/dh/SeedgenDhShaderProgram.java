package dev.seedgenlod.compat.dh;

import dev.seedgenlod.SeedgenLodMod;
import net.minecraft.client.Minecraft;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-reflection equivalent of Iris's {@code IrisLodRenderProgram} with zero hard dependency
 * on Distant Horizons API classes, compiling shaderpack {@code dh_terrain}, {@code dh_water}, and
 * {@code dh_shadow} programs directly through {@code TransformPatcher.patchDHTerrain}.
 */
public final class SeedgenDhShaderProgram {
    private static boolean bridgeInit = false;
    private static boolean bridgeReady = false;

    private static Method patchDhTerrainMethod;
    private static Object typeVertex;
    private static Object typeTessCtrl;
    private static Object typeTessEval;
    private static Object typeGeometry;
    private static Object typeFragment;

    private static Constructor<?> glShaderCtor;
    private static Method glShaderGetHandle;
    private static Method glShaderDestroy;
    private static Object shaderTypeVertex;
    private static Object shaderTypeTessCtrl;
    private static Object shaderTypeTessEval;
    private static Object shaderTypeGeometry;
    private static Object shaderTypeFragment;

    private static Method psGetName;
    private static Method psGetVert;
    private static Method psGetTessCtrl;
    private static Method psGetTessEval;
    private static Method psGetGeom;
    private static Method psGetFrag;
    private static Method psGetDirectives;

    private static Method pdGetBlendModeOverride;
    private static Method pdGetBufferBlendOverrides;
    private static Method pdGetDrawBuffers;
    private static Method bbiIndex;
    private static Method bbiBlendMode;
    private static Constructor<?> bufferBlendOverrideCtor;
    private static Method bufferBlendOverrideApply;
    private static Method blendModeApply;
    private static Method blendModeRestore;

    private static Method programUniformsBuilder;
    private static Method programUniformsBuild;
    private static Method programUniformsUpdate;
    private static Method programUniformsClear;

    private static Method programSamplersBuilder;
    private static Method programSamplersBuild;
    private static Method programSamplersUpdate;
    private static Method programSamplersClear;
    private static Set<?> worldReservedUnits;

    private static Method programImagesBuilder;
    private static Method programImagesBuild;
    private static Method programImagesUpdate;

    private static Method commonAddDynamicUniforms;
    private static Object fogModePerVertex;
    private static Method builtinAddUniforms;

    private static Method customAssignTo;
    private static Method customMapHolderToPass;
    private static Method customPush;

    private static Method pipeGetTextureMap;
    private static Method pipeGetCustomUniforms;
    private static Method pipeAddGbufferOrShadowSamplers;
    private static Method pipeGetFlippedBeforeShadow;
    private static Method pipeGetFlippedAfterPrepare;
    private static Method pipeGetFlippedAfterTranslucent;

    private final int programId;
    private final Object uniforms;
    private final Object customUniforms;
    private final Object samplers;
    private final Object images;
    @Nullable
    private final Object blendOverride;
    private final Object[] bufferBlendOverrides;
    @Nullable
    private final DepthPrepassProgram depthPrepass;

    private final int modelOffsetUniform;
    private final int worldYOffsetUniform;
    private final int mircoOffsetUniform;
    private final int projectionUniform;
    private final int projectionInverseUniform;
    private final int modelViewUniform;
    private final int modelViewInverseUniform;
    private final int normalMatrix3fUniform;
    private final int clipDistanceUniform;

    private FloatBuffer mat4Scratch = MemoryUtil.memAllocFloat(16);
    private FloatBuffer mat3Scratch = MemoryUtil.memAllocFloat(9);
    private boolean destroyed = false;
    private final Matrix4f invScratch = new Matrix4f();
    private final Matrix3f normScratch = new Matrix3f();

    private static final class DepthPrepassProgram {
        final int programId;
        final Object uniforms;
        final Object customUniforms;
        final Object customPassKey;
        final int modelOffsetUniform;
        final int worldYOffsetUniform;
        final int mircoOffsetUniform;
        final int projectionUniform;
        final int projectionInverseUniform;
        final int modelViewUniform;
        final int modelViewInverseUniform;
        final int normalMatrix3fUniform;
        final int clipDistanceUniform;

        DepthPrepassProgram(int programId, Object uniforms, Object customUniforms, Object customPassKey) {
            this.programId = programId;
            this.uniforms = uniforms;
            this.customUniforms = customUniforms;
            this.customPassKey = customPassKey;
            this.modelOffsetUniform = GL20C.glGetUniformLocation(programId, "modelOffset");
            this.worldYOffsetUniform = GL20C.glGetUniformLocation(programId, "worldYOffset");
            this.mircoOffsetUniform = GL20C.glGetUniformLocation(programId, "mircoOffset");
            this.projectionUniform = GL20C.glGetUniformLocation(programId, "iris_ProjectionMatrix");
            this.projectionInverseUniform = GL20C.glGetUniformLocation(programId, "iris_ProjectionMatrixInverse");
            this.modelViewUniform = GL20C.glGetUniformLocation(programId, "iris_ModelViewMatrix");
            this.modelViewInverseUniform = GL20C.glGetUniformLocation(programId, "iris_ModelViewMatrixInverse");
            this.normalMatrix3fUniform = GL20C.glGetUniformLocation(programId, "iris_NormalMatrix");
            this.clipDistanceUniform = GL20C.glGetUniformLocation(programId, "clipDistance");
        }

        void destroy() {
            GL20C.glDeleteProgram(programId);
        }
    }

    private SeedgenDhShaderProgram(
            int programId,
            Object uniforms,
            Object customUniforms,
            Object samplers,
            Object images,
            @Nullable Object blendOverride,
            Object[] bufferBlendOverrides,
            @Nullable DepthPrepassProgram depthPrepass
    ) {
        this.programId = programId;
        this.uniforms = uniforms;
        this.customUniforms = customUniforms;
        this.samplers = samplers;
        this.images = images;
        this.blendOverride = blendOverride;
        this.bufferBlendOverrides = bufferBlendOverrides;
        this.depthPrepass = depthPrepass;

        this.modelOffsetUniform = GL20C.glGetUniformLocation(programId, "modelOffset");
        this.worldYOffsetUniform = GL20C.glGetUniformLocation(programId, "worldYOffset");
        this.mircoOffsetUniform = GL20C.glGetUniformLocation(programId, "mircoOffset");
        this.projectionUniform = GL20C.glGetUniformLocation(programId, "iris_ProjectionMatrix");
        this.projectionInverseUniform = GL20C.glGetUniformLocation(programId, "iris_ProjectionMatrixInverse");
        this.modelViewUniform = GL20C.glGetUniformLocation(programId, "iris_ModelViewMatrix");
        this.modelViewInverseUniform = GL20C.glGetUniformLocation(programId, "iris_ModelViewMatrixInverse");
        this.normalMatrix3fUniform = GL20C.glGetUniformLocation(programId, "iris_NormalMatrix");
        this.clipDistanceUniform = GL20C.glGetUniformLocation(programId, "clipDistance");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static synchronized boolean ensureBridge() {
        if (bridgeInit) {
            return bridgeReady;
        }
        bridgeInit = true;
        try {
            Class<?> tpClass = Class.forName("net.irisshaders.iris.pipeline.transform.TransformPatcher");
            Class<?> texMapClass = Class.forName("it.unimi.dsi.fastutil.objects.Object2ObjectMap");
            patchDhTerrainMethod = tpClass.getMethod("patchDHTerrain",
                    String.class, String.class, String.class, String.class, String.class, String.class, texMapClass);

            Class<Enum> pstClass = (Class<Enum>) Class.forName("net.irisshaders.iris.pipeline.transform.PatchShaderType");
            typeVertex = Enum.valueOf(pstClass, "VERTEX");
            typeTessCtrl = Enum.valueOf(pstClass, "TESS_CONTROL");
            typeTessEval = Enum.valueOf(pstClass, "TESS_EVAL");
            typeGeometry = Enum.valueOf(pstClass, "GEOMETRY");
            typeFragment = Enum.valueOf(pstClass, "FRAGMENT");

            Class<?> gsClass = Class.forName("net.irisshaders.iris.gl.shader.GlShader");
            Class<Enum> stClass = (Class<Enum>) Class.forName("net.irisshaders.iris.gl.shader.ShaderType");
            glShaderCtor = gsClass.getConstructor(stClass, String.class, String.class);
            glShaderGetHandle = gsClass.getMethod("getHandle");
            glShaderDestroy = gsClass.getMethod("destroy");
            shaderTypeVertex = Enum.valueOf(stClass, "VERTEX");
            shaderTypeTessCtrl = Enum.valueOf(stClass, "TESSELATION_CONTROL");
            shaderTypeTessEval = Enum.valueOf(stClass, "TESSELATION_EVAL");
            shaderTypeGeometry = Enum.valueOf(stClass, "GEOMETRY");
            shaderTypeFragment = Enum.valueOf(stClass, "FRAGMENT");

            Class<?> psClass = Class.forName("net.irisshaders.iris.shaderpack.programs.ProgramSource");
            psGetName = psClass.getMethod("getName");
            psGetVert = psClass.getMethod("getVertexSource");
            psGetTessCtrl = psClass.getMethod("getTessControlSource");
            psGetTessEval = psClass.getMethod("getTessEvalSource");
            psGetGeom = psClass.getMethod("getGeometrySource");
            psGetFrag = psClass.getMethod("getFragmentSource");
            psGetDirectives = psClass.getMethod("getDirectives");

            Class<?> pdClass = Class.forName("net.irisshaders.iris.shaderpack.properties.ProgramDirectives");
            pdGetBlendModeOverride = pdClass.getMethod("getBlendModeOverride");
            pdGetBufferBlendOverrides = pdClass.getMethod("getBufferBlendOverrides");
            pdGetDrawBuffers = pdClass.getMethod("getDrawBuffers");

            Class<?> bbiClass = Class.forName("net.irisshaders.iris.gl.blending.BufferBlendInformation");
            bbiIndex = bbiClass.getMethod("index");
            bbiBlendMode = bbiClass.getMethod("blendMode");

            Class<?> blendModeClass = Class.forName("net.irisshaders.iris.gl.blending.BlendMode");
            Class<?> bmoClass = Class.forName("net.irisshaders.iris.gl.blending.BlendModeOverride");
            Class<?> bboClass = Class.forName("net.irisshaders.iris.gl.blending.BufferBlendOverride");
            bufferBlendOverrideCtor = bboClass.getConstructor(int.class, blendModeClass);
            bufferBlendOverrideApply = bboClass.getMethod("apply");
            blendModeApply = bmoClass.getMethod("apply");
            blendModeRestore = bmoClass.getMethod("restore");

            Class<?> puClass = Class.forName("net.irisshaders.iris.gl.program.ProgramUniforms");
            Class<?> puBuilderClass = Class.forName("net.irisshaders.iris.gl.program.ProgramUniforms$Builder");
            programUniformsBuilder = puClass.getMethod("builder", String.class, int.class);
            programUniformsBuild = puBuilderClass.getMethod("buildUniforms");
            programUniformsUpdate = puClass.getMethod("update");
            programUniformsClear = puClass.getMethod("clearActiveUniforms");

            Class<?> psamClass = Class.forName("net.irisshaders.iris.gl.program.ProgramSamplers");
            Class<?> psamBuilderClass = Class.forName("net.irisshaders.iris.gl.program.ProgramSamplers$Builder");
            programSamplersBuilder = psamClass.getMethod("builder", int.class, Set.class);
            programSamplersBuild = psamBuilderClass.getMethod("build");
            programSamplersUpdate = psamClass.getMethod("update");
            programSamplersClear = psamClass.getMethod("clearActiveSamplers");

            Class<?> irisSamplersClass = Class.forName("net.irisshaders.iris.samplers.IrisSamplers");
            Field reservedField = irisSamplersClass.getField("WORLD_RESERVED_TEXTURE_UNITS");
            worldReservedUnits = (Set<?>) reservedField.get(null);

            Class<?> pimgClass = Class.forName("net.irisshaders.iris.gl.program.ProgramImages");
            Class<?> pimgBuilderClass = Class.forName("net.irisshaders.iris.gl.program.ProgramImages$Builder");
            programImagesBuilder = pimgClass.getMethod("builder", int.class);
            programImagesBuild = pimgBuilderClass.getMethod("build");
            programImagesUpdate = pimgClass.getMethod("update");

            Class<?> uniformHolderClass = Class.forName("net.irisshaders.iris.gl.uniform.UniformHolder");
            Class<?> dynHolderClass = Class.forName("net.irisshaders.iris.gl.uniform.DynamicUniformHolder");
            Class<?> locHolderClass = Class.forName("net.irisshaders.iris.gl.uniform.LocationalUniformHolder");
            Class<?> cuClass = Class.forName("net.irisshaders.iris.uniforms.CommonUniforms");
            Class<Enum> fogClass = (Class<Enum>) Class.forName("net.irisshaders.iris.gl.state.FogMode");
            fogModePerVertex = Enum.valueOf(fogClass, "PER_VERTEX");
            commonAddDynamicUniforms = cuClass.getMethod("addDynamicUniforms", dynHolderClass, fogClass);

            Class<?> bruClass = Class.forName("net.irisshaders.iris.uniforms.builtin.BuiltinReplacementUniforms");
            builtinAddUniforms = bruClass.getMethod("addBuiltinReplacementUniforms", uniformHolderClass);

            Class<?> custClass = Class.forName("net.irisshaders.iris.uniforms.custom.CustomUniforms");
            customAssignTo = custClass.getMethod("assignTo", locHolderClass);
            customMapHolderToPass = custClass.getMethod("mapholderToPass", locHolderClass, Object.class);
            customPush = custClass.getMethod("push", Object.class);

            Class<?> pipeClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            Class<?> shHolderClass = Class.forName("net.irisshaders.iris.gl.sampler.SamplerHolder");
            Class<?> ihHolderClass = Class.forName("net.irisshaders.iris.gl.image.ImageHolder");
            pipeGetTextureMap = pipeClass.getMethod("getTextureMap");
            pipeGetCustomUniforms = pipeClass.getMethod("getCustomUniforms");
            pipeAddGbufferOrShadowSamplers = pipeClass.getMethod(
                    "addGbufferOrShadowSamplers",
                    shHolderClass, ihHolderClass, Supplier.class,
                    boolean.class, boolean.class, boolean.class, boolean.class
            );
            pipeGetFlippedBeforeShadow = pipeClass.getMethod("getFlippedBeforeShadow");
            pipeGetFlippedAfterPrepare = pipeClass.getMethod("getFlippedAfterPrepare");
            pipeGetFlippedAfterTranslucent = pipeClass.getMethod("getFlippedAfterTranslucent");

            bridgeReady = true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed to initialize Iris DH shader bridge", t);
            bridgeReady = false;
        }
        return bridgeReady;
    }

    @Nullable
    public static SeedgenDhShaderProgram compile(
            Object pipeline,
            Object programSource,
            boolean isShadowPass,
            boolean isTranslucent
    ) {
        if (pipeline == null || programSource == null || !ensureBridge()) {
            return null;
        }
        try {
            String name = (String) psGetName.invoke(programSource);
            @SuppressWarnings("unchecked")
            Optional<String> vertOpt = (Optional<String>) psGetVert.invoke(programSource);
            @SuppressWarnings("unchecked")
            Optional<String> fragOpt = (Optional<String>) psGetFrag.invoke(programSource);
            if (vertOpt.isEmpty() || fragOpt.isEmpty()) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Optional<String> tCtrlOpt = (Optional<String>) psGetTessCtrl.invoke(programSource);
            @SuppressWarnings("unchecked")
            Optional<String> tEvalOpt = (Optional<String>) psGetTessEval.invoke(programSource);
            @SuppressWarnings("unchecked")
            Optional<String> geomOpt = (Optional<String>) psGetGeom.invoke(programSource);
            Object directives = psGetDirectives.invoke(programSource);
            return compileInternal(
                    pipeline, name, vertOpt.get(),
                    tCtrlOpt.orElse(null), tEvalOpt.orElse(null), geomOpt.orElse(null),
                    fragOpt.get(), directives, isShadowPass, isTranslucent
            );
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error preparing Iris DH shader program source", t);
            return null;
        }
    }

    @Nullable
    static SeedgenDhShaderProgram compileAdaptedShadow(
            Object pipeline,
            SeedgenDhShadowSourceAdapter.AdaptedShadowSource adapted
    ) {
        if (pipeline == null || adapted == null || !ensureBridge()) {
            return null;
        }
        return compileInternal(
                pipeline,
                adapted.name(),
                adapted.vertexSource(),
                null,
                null,
                null,
                adapted.fragmentSource(),
                adapted.directives(),
                true,
                false
        );
    }

    private static final Pattern BLISS_DH_OVERDRAW_DISCARD_PATTERN = Pattern.compile(
            "clamp\\s*\\(\\s*1\\.0\\s*-\\s*length\\s*\\([^)]+\\)\\s*/\\s*clamp\\s*\\(\\s*far\\s*-\\s*32\\.0\\s*,\\s*32\\.0\\s*,\\s*maxOverdrawDistance\\s*\\)\\s*,\\s*0\\.0\\s*,\\s*1\\.0\\s*\\)\\s*>\\s*0\\.0"
    );
    private static final Pattern BLISS_DH_SHADOW_OVERDRAW_PATTERN = Pattern.compile(
            "overdrawCull\\s*=\\s*1\\.0\\s*-\\s*clamp\\s*\\(\\s*1\\.0\\s*-\\s*length\\s*\\([^)]+\\)\\s*/\\s*far\\s*,\\s*0\\.0\\s*,\\s*1\\.0\\s*\\)\\s*;"
    );
    private static final Pattern PHOTON_DH_VERTEX_SNAP_PATTERN = Pattern.compile(
            "pos\\s*=\\s*floor\\s*\\(\\s*pos\\s*\\+\\s*camera_offset\\s*\\+\\s*0\\.5\\s*\\)\\s*-\\s*camera_offset\\s*;"
    );
    private static final Pattern PHOTON_DH_OVERDRAW_FADE_PATTERN = Pattern.compile(
            "smoothstep\\s*\\(\\s*dh_fade_start_distance\\s*,\\s*dh_fade_end_distance\\s*,\\s*view_distance\\s*\\)"
    );
    private static final Pattern COMPLEMENTARY_DH_OVERDRAW_ALPHA_PATTERN = Pattern.compile(
            "color\\s*\\.\\s*a\\s*\\*=\\s*smoothstep\\s*\\(\\s*far\\s*\\*\\s*0\\.\\d+\\s*,\\s*far\\s*\\*\\s*0\\.\\d+\\s*,\\s*lengthCylinder\\s*\\)\\s*;"
    );
    private static final Pattern COMPLEMENTARY_DH_OVERDRAW_DISCARD_PATTERN = Pattern.compile(
            "if\\s*\\(\\s*color\\s*\\.\\s*a\\s*<\\s*min\\s*\\(\\s*dither\\s*,\\s*1\\.0\\s*\\)\\s*\\)\\s*discard\\s*;"
    );
    private static final Pattern VERSION_OR_EXTENSION_LINE = Pattern.compile(
            "(?m)^[ \\t]*#(?:version|extension)\\b[^\\r\\n]*(?:\\r?\\n|$)"
    );
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#version\\s+([^\\r\\n]+)$");
    private static final Pattern MAIN_PATTERN = Pattern.compile("(?m)^\\s*void\\s+main\\s*\\(");
    private static final Pattern COMPLEMENTARY_DO_LIGHTING_CALL_PATTERN = Pattern.compile(
            "(?m)^([ \\t]*)DoLighting\\s*\\(\\s*color\\s*,\\s*shadowMult\\s*,"
    );
    private static final String DH_TERRAIN_CLIPMAP_HELPER = """
            uniform int u_SeedgenShadowEnabled;
            uniform sampler2D u_SeedgenShadowNear;
            uniform sampler2D u_SeedgenShadowFar;
            uniform vec3 u_SeedgenCamPos;
            uniform vec2 u_SeedgenNearOrigin;
            uniform vec2 u_SeedgenFarOrigin;
            uniform float u_SeedgenNearSpan;
            uniform float u_SeedgenFarSpan;

            float seedgen_sampleDhSunVisibility(vec3 worldPos) {
                if (u_SeedgenShadowEnabled == 0) {
                    return 1.0;
                }
                vec2 sh = vec2(1.0, -2048.0);
                vec2 nearUv = (worldPos.xz - u_SeedgenNearOrigin) / max(1.0, u_SeedgenNearSpan);
                if (nearUv.x >= 0.02 && nearUv.x <= 0.98 && nearUv.y >= 0.02 && nearUv.y <= 0.98) {
                    vec2 sNear = textureLod(u_SeedgenShadowNear, nearUv, 0.0).rg;
                    float edge = min(min(nearUv.x, 1.0 - nearUv.x), min(nearUv.y, 1.0 - nearUv.y));
                    if (edge < 0.22) {
                        vec2 farUv = (worldPos.xz - u_SeedgenFarOrigin) / max(1.0, u_SeedgenFarSpan);
                        if (farUv.x >= 0.01 && farUv.x <= 0.99 && farUv.y >= 0.01 && farUv.y <= 0.99) {
                            float blend = smoothstep(0.02, 0.22, edge);
                            vec2 sFar = textureLod(u_SeedgenShadowFar, farUv, 0.0).rg;
                            sh = mix(sFar, sNear, blend);
                        } else {
                            sh = sNear;
                        }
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
                float sunOcc = clamp((sh.r - 0.24) / 0.76, 0.0, 1.0);
                return mix(1.0, sunOcc, inShadowCone);
            }
            """;
    private static final String DH_TERRAIN_SHADOWMAP_HELPER = """
            uniform int u_SeedgenNearLodShadows;

            float seedgen_sampleDhNearShadowMap(vec3 playerPosRel, vec3 wGeoNormal, float dist, float ndotl) {
                if (u_SeedgenNearLodShadows == 0 || ndotl <= 0.001) {
                    return 1.0;
                }
                float shadowLength = shadowDistance * 0.9166667 - dist;
                if (shadowLength <= 0.0001) {
                    return 1.0;
                }
                float biasScale = (0.28 + 0.0014 * dist) * (2.0 - 0.95 * clamp(ndotl, 0.0, 1.0));
                vec3 shPos = PlayerToShadow(playerPosRel + wGeoNormal * biasScale);
                float distb = sqrt(shPos.x * shPos.x + shPos.y * shPos.y);
                float df = distb * shadowMapBias + (1.0 - shadowMapBias);
                shPos.xy /= df;
                shPos.z *= 0.2;
                shPos = shPos * 0.5 + 0.5;
                if (shPos.x <= 0.002 || shPos.x >= 0.998 || shPos.y <= 0.002 || shPos.y >= 0.998 || shPos.z <= 0.0 || shPos.z >= 1.0) {
                    return 1.0;
                }
                float sm = shadow2D(shadowtex0, shPos).x;
                if (dist < shadowDistance * 0.65) {
                    float off = 0.00065;
                    sm += shadow2D(shadowtex0, vec3(shPos.x + off, shPos.y, shPos.z)).x;
                    sm += shadow2D(shadowtex0, vec3(shPos.x - off, shPos.y, shPos.z)).x;
                    sm += shadow2D(shadowtex0, vec3(shPos.x, shPos.y + off, shPos.z)).x;
                    sm += shadow2D(shadowtex0, vec3(shPos.x, shPos.y - off, shPos.z)).x;
                    sm *= 0.2;
                }
                float smFade = clamp(shadowLength / 16.0, 0.0, 1.0);
                return mix(1.0, sm, smFade);
            }
            """;

    public static String patchDhTerrainShadows(String src, boolean isShadowPass, boolean isTranslucent, boolean isFragment) {
        if (src == null || src.isEmpty() || isShadowPass || isTranslucent || !isFragment
                || src.contains("seedgen_sampleDhSunVisibility")) {
            return src;
        }
        Matcher mainMatcher = MAIN_PATTERN.matcher(src);
        if (!mainMatcher.find()) {
            return src;
        }
        int mainPos = mainMatcher.start();
        Matcher callMatcher = COMPLEMENTARY_DO_LIGHTING_CALL_PATTERN.matcher(src);
        callMatcher.region(mainPos, src.length());
        if (!callMatcher.find()) {
            return src;
        }
        String posExpr = src.indexOf("playerPosAlt", mainPos) >= 0 && src.indexOf("playerPosAlt", mainPos) < callMatcher.start()
                ? "playerPosAlt"
                : (src.contains("playerPos") ? "playerPos" : null);
        if (posExpr == null) {
            return src;
        }
        boolean hasShadowMap = src.contains("shadowtex0")
                && src.contains("PlayerToShadow")
                && src.contains("shadowMapBias")
                && src.contains("shadowDistance")
                && src.contains("worldGeoNormal")
                && src.contains("lViewPos")
                && src.contains("lightVec")
                && src.contains("normal");
        String smPosExpr = src.contains("playerPos") ? "playerPos" : posExpr;
        String indent = callMatcher.group(1);
        String helpers = hasShadowMap
                ? (DH_TERRAIN_CLIPMAP_HELPER + "\n" + DH_TERRAIN_SHADOWMAP_HELPER)
                : DH_TERRAIN_CLIPMAP_HELPER;
        String injectCall = hasShadowMap
                ? (indent + "shadowMult *= vec3(min(seedgen_sampleDhSunVisibility(" + posExpr + " + u_SeedgenCamPos), "
                + "seedgen_sampleDhNearShadowMap(" + smPosExpr + ", worldGeoNormal, lViewPos, dot(normal, lightVec))));\n")
                : (indent + "shadowMult *= vec3(seedgen_sampleDhSunVisibility(" + posExpr + " + u_SeedgenCamPos));\n");
        StringBuilder sb = new StringBuilder(src.length() + helpers.length() + injectCall.length() + 16);
        sb.append(src, 0, mainPos);
        sb.append('\n').append(helpers).append('\n');
        sb.append(src, mainPos, callMatcher.start());
        sb.append(injectCall);
        sb.append(src, callMatcher.start(), src.length());
        SeedgenLodMod.LOGGER.info("Patched Iris DH terrain fragment shader to apply clipmap{} sun shadows into shadowMult",
                hasShadowMap ? " + near shadowmap" : "");
        return sb.toString();
    }

    public static String neutralizeDhOverdrawDiscard(String src, boolean isShadowPass, boolean isTranslucent, boolean isFragment) {
        if (src == null || src.isEmpty()) {
            return src;
        }
        if (!isShadowPass && !isTranslucent && isFragment) {
            Matcher bliss = BLISS_DH_OVERDRAW_DISCARD_PATTERN.matcher(src);
            if (bliss.find()) {
                return bliss.replaceAll("false");
            }
            if (src.contains("DH_OVERDRAW_DISTANCE")) {
                Matcher photon = PHOTON_DH_OVERDRAW_FADE_PATTERN.matcher(src);
                if (photon.find()) {
                    return photon.replaceAll("1.0");
                }
            }
            Matcher compAlpha = COMPLEMENTARY_DH_OVERDRAW_ALPHA_PATTERN.matcher(src);
            if (compAlpha.find()) {
                String out = compAlpha.replaceAll("color.a *= 1.0;");
                Matcher compDiscard = COMPLEMENTARY_DH_OVERDRAW_DISCARD_PATTERN.matcher(out);
                if (compDiscard.find()) {
                    out = compDiscard.replaceAll("/* seedgen: overdraw discard neutralized */");
                }
                return out;
            }
        } else if (isShadowPass && !isFragment) {
            Matcher m = BLISS_DH_SHADOW_OVERDRAW_PATTERN.matcher(src);
            if (m.find()) {
                return m.replaceAll("overdrawCull = 1.0;");
            }
        } else if (!isShadowPass && !isTranslucent && !isFragment) {
            // Photon dh_terrain.vsh snaps vertices with floor(pos + fract(cam) + 0.5) - fract(cam),
            // shifting integer world-minus-origin LOD quads up to ±0.5m relative to shadow.vsh and causing
            // near-ring SHADOW_VPS self-shadow acne flicker. Neutralize it to align 1:1 with the shadow pass.
            Matcher snap = PHOTON_DH_VERTEX_SNAP_PATTERN.matcher(src);
            if (snap.find()) {
                return snap.replaceAll("/* seedgen: aligned with shadow pass origin */");
            }
        }
        return src;
    }

    /**
     * Heavy forward-lit DH terrain shaders (such as Complementary with DoLighting + cloud shadows)
     * benefit significantly from a depth-only Z-prepass so overdrawn distant terrain hills run the
     * fragment shader strictly once per screen pixel.
     */
    public static boolean shouldUseDepthPrepass(
            String rawFrag,
            boolean isShadowPass,
            boolean isTranslucent,
            boolean hasOptionalStages
    ) {
        if (isShadowPass || isTranslucent || hasOptionalStages || rawFrag == null || rawFrag.isEmpty()) {
            return false;
        }
        return rawFrag.contains("DoLighting(") || rawFrag.contains("GetCloudShadow(");
    }

    /**
     * Inserts {@code invariant gl_Position;} after leading {@code #version}/{@code #extension}
     * directives so a companion depth-only Z-prepass vertex shader produces bit-identical depth.
     */
    public static String injectInvariantPosition(String vertSrc) {
        if (vertSrc == null || vertSrc.isEmpty() || vertSrc.contains("invariant gl_Position")) {
            return vertSrc;
        }
        Matcher m = VERSION_OR_EXTENSION_LINE.matcher(vertSrc);
        int insertAt = 0;
        while (m.find()) {
            insertAt = m.end();
        }
        return vertSrc.substring(0, insertAt) + "invariant gl_Position;\n" + vertSrc.substring(insertAt);
    }

    private static String buildEmptyDepthFragmentShader(String vertSrc) {
        Matcher m = VERSION_LINE.matcher(vertSrc);
        String header = m.find() ? ("#version " + m.group(1).trim()) : "#version 330 core";
        return header + "\nvoid main() {}\n";
    }

    @Nullable
    private static DepthPrepassProgram compileDepthPrepass(
            Object pipeline,
            String name,
            String invariantVertSrc
    ) {
        int prepassId = 0;
        List<Object> created = new ArrayList<>(2);
        try {
            prepassId = GL20C.glCreateProgram();
            GL20C.glBindAttribLocation(prepassId, 0, "vPosition");
            GL20C.glBindAttribLocation(prepassId, 1, "iris_color");
            GL20C.glBindAttribLocation(prepassId, 2, "irisExtra");

            attachShader(prepassId, shaderTypeVertex, name + "_zprepass.vsh", invariantVertSrc, created);
            attachShader(prepassId, shaderTypeFragment, name + "_zprepass.fsh",
                    buildEmptyDepthFragmentShader(invariantVertSrc), created);

            GL20C.glLinkProgram(prepassId);
            int linkStatus = GL20C.glGetProgrami(prepassId, GL20C.GL_LINK_STATUS);
            for (Object sh : created) {
                glShaderDestroy.invoke(sh);
            }
            created.clear();
            if (linkStatus == GL11C.GL_FALSE) {
                String info = GL20C.glGetProgramInfoLog(prepassId);
                SeedgenLodMod.LOGGER.warn("Disabling DH depth prepass for {}: {}", name, info);
                GL20C.glDeleteProgram(prepassId);
                return null;
            }

            Object customUniforms = pipeGetCustomUniforms.invoke(pipeline);
            Object uniformBuilder = programUniformsBuilder.invoke(null, name + "_zprepass", prepassId);
            commonAddDynamicUniforms.invoke(null, uniformBuilder, fogModePerVertex);
            customAssignTo.invoke(customUniforms, uniformBuilder);
            builtinAddUniforms.invoke(null, uniformBuilder);

            Object passKey = new Object();
            Object builtUniforms;
            GL20C.glUseProgram(prepassId);
            try {
                customMapHolderToPass.invoke(customUniforms, uniformBuilder, passKey);
                builtUniforms = programUniformsBuild.invoke(uniformBuilder);
            } finally {
                GL20C.glUseProgram(0);
            }
            SeedgenLodMod.LOGGER.info("Compiled Iris DH depth Z-prepass for '{}' (programId={})", name, prepassId);
            return new DepthPrepassProgram(prepassId, builtUniforms, customUniforms, passKey);
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed compiling DH depth Z-prepass for {}", name, t);
            for (Object sh : created) {
                try {
                    glShaderDestroy.invoke(sh);
                } catch (Throwable ignored) {
                }
            }
            if (prepassId != 0) {
                GL20C.glDeleteProgram(prepassId);
            }
            return null;
        }
    }

    @Nullable
    private static SeedgenDhShaderProgram compileInternal(
            Object pipeline,
            String name,
            String rawVert,
            @Nullable String rawTessCtrl,
            @Nullable String rawTessEval,
            @Nullable String rawGeom,
            String rawFrag,
            Object directives,
            boolean isShadowPass,
            boolean isTranslucent
    ) {
        int id = 0;
        List<Object> createdShaders = new ArrayList<>(5);
        try {
            String effectiveVert = neutralizeDhOverdrawDiscard(rawVert, isShadowPass, isTranslucent, false);
            String effectiveFrag = neutralizeDhOverdrawDiscard(rawFrag, isShadowPass, isTranslucent, true);
            effectiveFrag = patchDhTerrainShadows(effectiveFrag, isShadowPass, isTranslucent, true);
            Object textureMap = pipeGetTextureMap.invoke(pipeline);
            @SuppressWarnings("unchecked")
            Map<Object, String> patched = (Map<Object, String>) patchDhTerrainMethod.invoke(
                    null,
                    name,
                    effectiveVert,
                    rawTessCtrl,
                    rawTessEval,
                    rawGeom,
                    effectiveFrag,
                    textureMap
            );

            String vertSrc = patched.get(typeVertex);
            String tCtrlSrc = patched.get(typeTessCtrl);
            String tEvalSrc = patched.get(typeTessEval);
            String geomSrc = patched.get(typeGeometry);
            String fragSrc = patched.get(typeFragment);
            if (vertSrc == null || fragSrc == null) {
                return null;
            }

            boolean wantsDepthPrepass = shouldUseDepthPrepass(
                    rawFrag, isShadowPass, isTranslucent,
                    tCtrlSrc != null || tEvalSrc != null || geomSrc != null)
                    && !vertSrc.contains("gl_PerVertex");
            if (wantsDepthPrepass) {
                vertSrc = injectInvariantPosition(vertSrc);
            }

            id = GL20C.glCreateProgram();
            GL20C.glBindAttribLocation(id, 0, "vPosition");
            GL20C.glBindAttribLocation(id, 1, "iris_color");
            GL20C.glBindAttribLocation(id, 2, "irisExtra");

            attachShader(id, shaderTypeVertex, name + ".vsh", vertSrc, createdShaders);
            if (tCtrlSrc != null) attachShader(id, shaderTypeTessCtrl, name + ".tcs", tCtrlSrc, createdShaders);
            if (tEvalSrc != null) attachShader(id, shaderTypeTessEval, name + ".tes", tEvalSrc, createdShaders);
            if (geomSrc != null) attachShader(id, shaderTypeGeometry, name + ".gsh", geomSrc, createdShaders);
            attachShader(id, shaderTypeFragment, name + ".fsh", fragSrc, createdShaders);

            GL20C.glLinkProgram(id);
            int linkStatus = GL20C.glGetProgrami(id, GL20C.GL_LINK_STATUS);
            for (Object sh : createdShaders) {
                glShaderDestroy.invoke(sh);
            }
            createdShaders.clear();

            if (linkStatus == GL11C.GL_FALSE) {
                String info = GL20C.glGetProgramInfoLog(id);
                SeedgenLodMod.LOGGER.warn("Failed linking DH program {}: {}", name, info);
                GL20C.glDeleteProgram(id);
                return null;
            }
            @SuppressWarnings("unchecked")
            Optional<Object> blendOpt = (Optional<Object>) pdGetBlendModeOverride.invoke(directives);
            int[] drawBuffers = (int[]) pdGetDrawBuffers.invoke(directives);
            @SuppressWarnings("unchecked")
            List<Object> bufBlends = (List<Object>) pdGetBufferBlendOverrides.invoke(directives);
            List<Object> resolvedBufBlends = new ArrayList<>();
            if (drawBuffers != null && bufBlends != null) {
                for (Object bbi : bufBlends) {
                    int idx = (Integer) bbiIndex.invoke(bbi);
                    int slot = indexOf(drawBuffers, idx);
                    if (slot >= 0) {
                        resolvedBufBlends.add(bufferBlendOverrideCtor.newInstance(slot, bbiBlendMode.invoke(bbi)));
                    }
                }
            }
            Object[] bboArray = resolvedBufBlends.toArray(
                    (Object[]) Array.newInstance(bufferBlendOverrideCtor.getDeclaringClass(), 0));

            Object customUniforms = pipeGetCustomUniforms.invoke(pipeline);
            Object uniformBuilder = programUniformsBuilder.invoke(null, name, id);
            Object samplerBuilder = programSamplersBuilder.invoke(null, id, worldReservedUnits);
            Object imageBuilder = programImagesBuilder.invoke(null, id);

            commonAddDynamicUniforms.invoke(null, uniformBuilder, fogModePerVertex);
            customAssignTo.invoke(customUniforms, uniformBuilder);
            builtinAddUniforms.invoke(null, uniformBuilder);

            Supplier<?> flippedSupplier = () -> {
                try {
                    if (isShadowPass) {
                        return pipeGetFlippedBeforeShadow.invoke(pipeline);
                    }
                    return isTranslucent
                            ? pipeGetFlippedAfterTranslucent.invoke(pipeline)
                            : pipeGetFlippedAfterPrepare.invoke(pipeline);
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            };
            pipeAddGbufferOrShadowSamplers.invoke(
                    pipeline, samplerBuilder, imageBuilder, flippedSupplier, isShadowPass, false, true, false);

            Object passKey = new Object();
            Object builtUniforms;
            Object builtSamplers;
            Object builtImages;
            GL20C.glUseProgram(id);
            try {
                customMapHolderToPass.invoke(customUniforms, uniformBuilder, passKey);
                builtUniforms = programUniformsBuild.invoke(uniformBuilder);
                builtSamplers = programSamplersBuild.invoke(samplerBuilder);
                builtImages = programImagesBuild.invoke(imageBuilder);
            } finally {
                GL20C.glUseProgram(0);
            }

            DepthPrepassProgram prepass = wantsDepthPrepass
                    ? compileDepthPrepass(pipeline, name, vertSrc)
                    : null;

            SeedgenDhShaderProgram prog = new SeedgenDhShaderProgram(
                    id, builtUniforms, customUniforms, builtSamplers, builtImages,
                    blendOpt.orElse(null), bboArray, prepass
            );
            // Store passKey? Note: customMapHolderToPass uses IdentityHashMap<Object, ...> on customUniforms.push(passKey);
            // keep passKey in uniform passKey slot below!
            prog.customPassKey = passKey;
            SeedgenLodMod.LOGGER.info("Compiled Iris DH shader program '{}' (shadow={}, translucent={}, programId={})",
                    name, isShadowPass, isTranslucent, id);
            return prog;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error compiling Iris DH shader program", t);
            for (Object sh : createdShaders) {
                try {
                    glShaderDestroy.invoke(sh);
                } catch (Throwable ignored) {
                }
            }
            if (id != 0) {
                GL20C.glDeleteProgram(id);
            }
            return null;
        }
    }

    private Object customPassKey;

    private static void attachShader(
            int programId, Object shaderType, String name, String source, List<Object> created
    ) throws Exception {
        Object shader = glShaderCtor.newInstance(shaderType, name, source);
        created.add(shader);
        int handle = (Integer) glShaderGetHandle.invoke(shader);
        GL20C.glAttachShader(programId, handle);
    }

    private static int indexOf(int[] arr, int target) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == target) {
                return i;
            }
        }
        return -1;
    }

    public void bindAndFillUniforms(
            Matrix4fc projection,
            Matrix4fc modelView,
            float modelOffsetX,
            float modelOffsetY,
            float modelOffsetZ,
            float nearClipDist,
            int worldYOffset
    ) {
        if (destroyed) {
            return;
        }
        GL20C.glUseProgram(programId);
        try {
            if (blendOverride != null) {
                blendModeApply.invoke(blendOverride);
            }
            for (Object bbo : bufferBlendOverrides) {
                bufferBlendOverrideApply.invoke(bbo);
            }

            Minecraft mc = Minecraft.getInstance();
            if (mc.gameRenderer != null) {
                mc.gameRenderer.lightTexture().turnOnLightLayer();
            }
            int lightTex = com.mojang.blaze3d.systems.RenderSystem.getShaderTexture(2);
            if (lightTex > 0) {
                GL13C.glActiveTexture(GL13C.GL_TEXTURE2);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, lightTex);
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
            }

            uploadMat4(modelViewUniform, modelView);
            if (modelViewInverseUniform >= 0) {
                modelView.invert(invScratch);
                uploadMat4(modelViewInverseUniform, invScratch);
            }
            uploadMat4(projectionUniform, projection);
            if (projectionInverseUniform >= 0) {
                projection.invert(invScratch);
                uploadMat4(projectionInverseUniform, invScratch);
            }
            if (normalMatrix3fUniform >= 0) {
                invScratch.set(modelView).invert().transpose3x3(normScratch);
                mat3Scratch.clear();
                normScratch.get(mat3Scratch);
                GL20C.glUniformMatrix3fv(normalMatrix3fUniform, false, mat3Scratch);
            }
            if (mircoOffsetUniform >= 0) {
                GL20C.glUniform1f(mircoOffsetUniform, 0.01f);
            }
            if (worldYOffsetUniform >= 0) {
                GL20C.glUniform1f(worldYOffsetUniform, (float) worldYOffset);
            }
            if (clipDistanceUniform >= 0) {
                GL20C.glUniform1f(clipDistanceUniform, nearClipDist);
            }
            if (modelOffsetUniform >= 0) {
                GL20C.glUniform3f(modelOffsetUniform, modelOffsetX, modelOffsetY, modelOffsetZ);
            }

            programSamplersUpdate.invoke(samplers);
            programUniformsUpdate.invoke(uniforms);
            if (customPassKey != null) {
                customPush.invoke(customUniforms, customPassKey);
            }
            programImagesUpdate.invoke(images);
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error binding DH shader uniforms", t);
        }
    }

    public static void unbindDepthPrepass() {
        GL20C.glUseProgram(0);
        if (!bridgeReady) {
            return;
        }
        try {
            programUniformsClear.invoke(null);
        } catch (Throwable ignored) {
        }
    }

    public static void unbind() {
        GL20C.glUseProgram(0);
        if (!bridgeReady) {
            return;
        }
        try {
            programUniformsClear.invoke(null);
            programSamplersClear.invoke(null);
            blendModeRestore.invoke(null);
        } catch (Throwable ignored) {
        }
    }

    public boolean hasDepthPrepass() {
        return depthPrepass != null;
    }

    public boolean bindDepthPrepassUniforms(
            Matrix4fc projection,
            Matrix4fc modelView,
            float modelOffsetX,
            float modelOffsetY,
            float modelOffsetZ,
            float nearClipDist,
            int worldYOffset
    ) {
        if (destroyed || depthPrepass == null) {
            return false;
        }
        GL20C.glUseProgram(depthPrepass.programId);
        try {
            uploadMat4(depthPrepass.modelViewUniform, modelView);
            if (depthPrepass.modelViewInverseUniform >= 0) {
                modelView.invert(invScratch);
                uploadMat4(depthPrepass.modelViewInverseUniform, invScratch);
            }
            uploadMat4(depthPrepass.projectionUniform, projection);
            if (depthPrepass.projectionInverseUniform >= 0) {
                projection.invert(invScratch);
                uploadMat4(depthPrepass.projectionInverseUniform, invScratch);
            }
            if (depthPrepass.normalMatrix3fUniform >= 0) {
                invScratch.set(modelView).invert().transpose3x3(normScratch);
                mat3Scratch.clear();
                normScratch.get(mat3Scratch);
                GL20C.glUniformMatrix3fv(depthPrepass.normalMatrix3fUniform, false, mat3Scratch);
            }
            if (depthPrepass.mircoOffsetUniform >= 0) {
                GL20C.glUniform1f(depthPrepass.mircoOffsetUniform, 0.01f);
            }
            if (depthPrepass.worldYOffsetUniform >= 0) {
                GL20C.glUniform1f(depthPrepass.worldYOffsetUniform, (float) worldYOffset);
            }
            if (depthPrepass.clipDistanceUniform >= 0) {
                GL20C.glUniform1f(depthPrepass.clipDistanceUniform, nearClipDist);
            }
            if (depthPrepass.modelOffsetUniform >= 0) {
                GL20C.glUniform3f(depthPrepass.modelOffsetUniform, modelOffsetX, modelOffsetY, modelOffsetZ);
            }
            programUniformsUpdate.invoke(depthPrepass.uniforms);
            if (depthPrepass.customPassKey != null) {
                customPush.invoke(depthPrepass.customUniforms, depthPrepass.customPassKey);
            }
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Error binding DH depth prepass uniforms", t);
            return false;
        }
    }

    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        if (depthPrepass != null) {
            depthPrepass.destroy();
        }
        GL20C.glDeleteProgram(programId);
        if (mat4Scratch != null) {
            MemoryUtil.memFree(mat4Scratch);
            mat4Scratch = null;
        }
        if (mat3Scratch != null) {
            MemoryUtil.memFree(mat3Scratch);
            mat3Scratch = null;
        }
    }

    private void uploadMat4(int loc, Matrix4fc mat) {
        if (loc < 0 || mat4Scratch == null) {
            return;
        }
        mat4Scratch.clear();
        mat.get(mat4Scratch);
        GL20C.glUniformMatrix4fv(loc, false, mat4Scratch);
    }
}
