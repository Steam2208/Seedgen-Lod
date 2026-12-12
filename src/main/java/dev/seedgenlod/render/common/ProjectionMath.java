package dev.seedgenlod.render.common;

import org.joml.Matrix4f;

/** Pure projection-matrix math shared by all render pipelines (no GL, no mod-specific state). */
public final class ProjectionMath {
    private ProjectionMath() {
    }

    /**
     * Remaps depth planes of a Vanilla perspective*bob/shake projection matrix to [nearExt, farExt]
     * without disturbing XY screen projection (view bobbing, hurt tilt, nausea, zoom, or sprint FOV).
     */
    public static void extendProjectionDepth(Matrix4f vanillaProj, float nearExt, float farExt, Matrix4f out) {
        float r3x = vanillaProj.m03();
        float r3y = vanillaProj.m13();
        float r3z = vanillaProj.m23();
        float r3Dot = r3x * r3x + r3y * r3y + r3z * r3z;
        if (r3Dot > 1e-6f) {
            float r2DotR3 = vanillaProj.m02() * r3x + vanillaProj.m12() * r3y + vanillaProj.m22() * r3z;
            float aVan = -r2DotR3 / r3Dot;
            float bVan = vanillaProj.m32() + aVan * vanillaProj.m33();
            if (Math.abs(bVan) > 1e-6f) {
                float aExt = -(farExt + nearExt) / (farExt - nearExt);
                float bExt = -(2.0f * farExt * nearExt) / (farExt - nearExt);
                float scale = bExt / bVan;
                out.set(vanillaProj);
                out.m02(-aExt * r3x + scale * (vanillaProj.m02() + aVan * r3x));
                out.m12(-aExt * r3y + scale * (vanillaProj.m12() + aVan * r3y));
                out.m22(-aExt * r3z + scale * (vanillaProj.m22() + aVan * r3z));
                out.m32(-aExt * vanillaProj.m33() + scale * (vanillaProj.m32() + aVan * vanillaProj.m33()));
                return;
            }
        }
        float m00 = vanillaProj.m00();
        float m11 = vanillaProj.m11();
        float aspect = m11 / Math.max(1e-6f, m00);
        float fovY = (float) (2.0 * Math.atan(1.0 / Math.max(1e-6f, m11)));
        out.setPerspective(fovY, aspect, nearExt, farExt);
    }
}
