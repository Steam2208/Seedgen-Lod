package dev.seedgenlod.render.shadow;

import dev.seedgenlod.render.common.LodShaderProgram;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;

/**
 * Shared output contract of the sun-shadow subsystem.
 * Written once per frame by {@link ShadowPipeline} / {@link TerrainSunShadowClipmap} updates,
 * read by render pipelines and shader compat bridges (such as Iris uniform/sampler suppliers)
 * without coupling {@code render.shadow} to any mod-compat package.
 */
public final class ShadowResources {
    private static volatile boolean shadowEnabled = false;
    private static volatile int visNearTexId = 0;
    private static volatile int visFarTexId = 0;
    private static volatile Vector3f camPos = new Vector3f();
    private static volatile Vector2f nearOrigin = new Vector2f();
    private static volatile Vector2f farOrigin = new Vector2f();
    private static volatile float nearSpan = TerrainSunShadowClipmap.NEAR_SPAN;
    private static volatile float farSpan = TerrainSunShadowClipmap.FAR_SPAN;
    private static volatile float taaRenderScale = 1.0f;
    private static volatile float caveFactor = 0.0f;
    private static volatile boolean nearLodShadowsEnabled = false;
    private static volatile float vanillaCutoffBlocks = 64.0f;

    private ShadowResources() {
    }

    public static void updateFrameState(
            boolean enabled,
            int nearTex,
            int farTex,
            double camX,
            double camY,
            double camZ,
            float nearOrigX,
            float nearOrigZ,
            float farOrigX,
            float farOrigZ,
            float nearSpn,
            float farSpn,
            float taaScale,
            float caveSuppressFactor
    ) {
        updateFrameState(
                enabled, nearTex, farTex, camX, camY, camZ,
                nearOrigX, nearOrigZ, farOrigX, farOrigZ,
                nearSpn, farSpn, taaScale, caveSuppressFactor, false
        );
    }

    public static void updateFrameState(
            boolean enabled,
            int nearTex,
            int farTex,
            double camX,
            double camY,
            double camZ,
            float nearOrigX,
            float nearOrigZ,
            float farOrigX,
            float farOrigZ,
            float nearSpn,
            float farSpn,
            float taaScale,
            float caveSuppressFactor,
            boolean nearLodShadows
    ) {
        updateFrameState(
                enabled, nearTex, farTex, camX, camY, camZ,
                nearOrigX, nearOrigZ, farOrigX, farOrigZ,
                nearSpn, farSpn, taaScale, caveSuppressFactor, nearLodShadows, 0.0f
        );
    }

    public static void updateFrameState(
            boolean enabled,
            int nearTex,
            int farTex,
            double camX,
            double camY,
            double camZ,
            float nearOrigX,
            float nearOrigZ,
            float farOrigX,
            float farOrigZ,
            float nearSpn,
            float farSpn,
            float taaScale,
            float caveSuppressFactor,
            boolean nearLodShadows,
            float vanillaCutoff
    ) {
        shadowEnabled = enabled && nearTex > 0 && farTex > 0;
        visNearTexId = nearTex;
        visFarTexId = farTex;
        float cx = (float) camX;
        float cy = (float) camY;
        float cz = (float) camZ;
        Vector3f curCam = camPos;
        if (curCam.x != cx || curCam.y != cy || curCam.z != cz) {
            camPos = new Vector3f(cx, cy, cz);
        }
        // Iris's Vector2Uniform caches the Vector2f reference directly, so publish a fresh
        // instance on recenter instead of mutating in place (otherwise equals() stays true forever).
        Vector2f curNear = nearOrigin;
        if (curNear.x != nearOrigX || curNear.y != nearOrigZ) {
            nearOrigin = new Vector2f(nearOrigX, nearOrigZ);
        }
        Vector2f curFar = farOrigin;
        if (curFar.x != farOrigX || curFar.y != farOrigZ) {
            farOrigin = new Vector2f(farOrigX, farOrigZ);
        }
        nearSpan = nearSpn;
        farSpan = farSpn;
        taaRenderScale = Math.max(0.25f, taaScale);
        caveFactor = Math.max(0.0f, Math.min(1.0f, caveSuppressFactor));
        nearLodShadowsEnabled = nearLodShadows;
        vanillaCutoffBlocks = Math.max(0.0f, vanillaCutoff);
    }

    public static void clearFrameState() {
        shadowEnabled = false;
        caveFactor = 0.0f;
        nearLodShadowsEnabled = false;
        vanillaCutoffBlocks = 0.0f;
    }

    public static double getVanillaCutoff() {
        return vanillaCutoffBlocks;
    }

    public static int getNearLodShadowsInt() {
        return nearLodShadowsEnabled ? 1 : 0;
    }

    public static int getShadowEnabledInt() {
        return shadowEnabled ? 1 : 0;
    }

    public static int getVisNearTexId() {
        return visNearTexId;
    }

    public static int getVisFarTexId() {
        return visFarTexId;
    }

    public static Vector3f getCamPos() {
        return camPos;
    }

    public static Vector2f getNearOrigin() {
        return nearOrigin;
    }

    public static Vector2f getFarOrigin() {
        return farOrigin;
    }

    public static double getNearSpan() {
        return nearSpan;
    }

    public static double getFarSpan() {
        return farSpan;
    }

    public static double getTaaRenderScale() {
        return taaRenderScale;
    }

    public static double getCaveFactor() {
        return caveFactor;
    }

    public static int[] bindClipmapUniforms(
            LodShaderProgram shader,
            @Nullable TerrainSunShadowClipmap clipmap,
            int nearUnit,
            int farUnit
    ) {
        int prevActiveTex = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + nearUnit);
        int prevNearTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + farUnit);
        int prevFarTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        if (clipmap != null && clipmap.isEnabledAndReady()) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + nearUnit);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, clipmap.getVisNearTex());
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + farUnit);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, clipmap.getVisFarTex());
        }
        GL13C.glActiveTexture(prevActiveTex);
        uploadClipmapUniforms(shader, clipmap, nearUnit, farUnit);
        return new int[]{prevActiveTex, prevNearTex, prevFarTex};
    }

    public static void uploadClipmapUniforms(
            LodShaderProgram shader,
            @Nullable TerrainSunShadowClipmap clipmap,
            int nearUnit,
            int farUnit
    ) {
        boolean hasShadows = clipmap != null && clipmap.isEnabledAndReady();
        GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowEnabled"), hasShadows ? 1 : 0);
        if (hasShadows) {
            GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowNear"), nearUnit);
            GL20C.glUniform1i(shader.getUniformLocation("u_SunShadowFar"), farUnit);
            GL20C.glUniform2f(shader.getUniformLocation("u_ShadowNearOrigin"),
                    clipmap.getNearOriginX(), clipmap.getNearOriginZ());
            GL20C.glUniform2f(shader.getUniformLocation("u_ShadowFarOrigin"),
                    clipmap.getFarOriginX(), clipmap.getFarOriginZ());
            GL20C.glUniform1f(shader.getUniformLocation("u_ShadowNearSpan"), TerrainSunShadowClipmap.NEAR_SPAN);
            GL20C.glUniform1f(shader.getUniformLocation("u_ShadowFarSpan"), TerrainSunShadowClipmap.FAR_SPAN);
        }
    }

    public static void restoreClipmapTextures(int[] saved, int nearUnit, int farUnit) {
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + nearUnit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, saved[1]);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + farUnit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, saved[2]);
        GL13C.glActiveTexture(saved[0]);
    }
}

