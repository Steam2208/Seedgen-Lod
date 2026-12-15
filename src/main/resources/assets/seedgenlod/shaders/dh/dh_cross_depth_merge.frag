#version 430 core

uniform sampler2D u_VanillaDepth;
uniform sampler2D u_DhDepth;
uniform sampler2D u_CombinedMaskDepth;
uniform sampler2D u_PostCrossDepth;
uniform int u_Mode; // 0 = min(vanilla, reprojected DH) pre-pass, 1 = restore non-cross pixels post-pass
uniform float u_DhNear;
uniform float u_DhFar;
uniform float u_VanNear;
uniform float u_VanFar;

void main() {
    ivec2 sz = textureSize(u_VanillaDepth, 0);
    ivec2 coord = clamp(ivec2(gl_FragCoord.xy), ivec2(0), max(ivec2(0), sz - ivec2(1)));
    float vanZ = texelFetch(u_VanillaDepth, coord, 0).r;

    if (u_Mode == 0) {
        float dhZ = texelFetch(u_DhDepth, coord, 0).r;
        float reprojZ = 1.0;
        if (dhZ > 0.000001 && dhZ < 0.999999) {
            float denom = max(1e-6, u_DhFar - dhZ * (u_DhFar - u_DhNear));
            float linDist = ((u_DhNear * u_DhFar) / denom) + 0.15;
            if (linDist < u_VanFar) {
                linDist = max(linDist, u_VanNear * 1.001);
                float mapped = 1.0 - (u_VanNear * (u_VanFar - linDist)) / (linDist * (u_VanFar - u_VanNear));
                reprojZ = clamp(mapped, 0.0, 0.999998);
            }
        }
        gl_FragDepth = min(vanZ, reprojZ);
    } else {
        float combZ = texelFetch(u_CombinedMaskDepth, coord, 0).r;
        float postZ = texelFetch(u_PostCrossDepth, coord, 0).r;
        bool crossWroteHere = (postZ < combZ - 1e-6);
        gl_FragDepth = crossWroteHere ? postZ : vanZ;
    }
}

