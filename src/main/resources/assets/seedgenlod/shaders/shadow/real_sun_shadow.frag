#version 430 core

in vec2 v_Uv;

uniform sampler2D u_SceneColor;
uniform sampler2D u_VanillaRealDepth;
uniform sampler2D u_IrisCurrentDepth;
uniform sampler2D u_IrisNoHandDepth;
uniform int u_HasHandDepthMask;
uniform float u_DepthScale;

uniform mat4 u_InvVanillaViewProj;
uniform vec3 u_CameraPos;

uniform sampler2D u_SunShadowNear;
uniform sampler2D u_SunShadowFar;
uniform vec2 u_ShadowNearOrigin;
uniform vec2 u_ShadowFarOrigin;
uniform float u_ShadowNearSpan;
uniform float u_ShadowFarSpan;

out vec4 fragColor;

float sampleSunVisibility(vec3 worldPos) {
    vec2 sh = vec2(1.0, -2048.0);
    vec2 nearUv = (worldPos.xz - u_ShadowNearOrigin) / u_ShadowNearSpan;
    if (nearUv.x >= 0.02 && nearUv.x <= 0.98 && nearUv.y >= 0.02 && nearUv.y <= 0.98) {
        vec2 sNear = textureLod(u_SunShadowNear, nearUv, 0.0).rg;
        vec2 farUv = (worldPos.xz - u_ShadowFarOrigin) / u_ShadowFarSpan;
        if (farUv.x >= 0.01 && farUv.x <= 0.99 && farUv.y >= 0.01 && farUv.y <= 0.99) {
            float edge = min(min(nearUv.x, 1.0 - nearUv.x), min(nearUv.y, 1.0 - nearUv.y));
            float blend = smoothstep(0.02, 0.22, edge);
            vec2 sFar = textureLod(u_SunShadowFar, farUv, 0.0).rg;
            sh = mix(sFar, sNear, blend);
        } else {
            sh = sNear;
        }
    } else {
        vec2 farUv = (worldPos.xz - u_ShadowFarOrigin) / u_ShadowFarSpan;
        if (farUv.x >= 0.005 && farUv.x <= 0.995 && farUv.y >= 0.005 && farUv.y <= 0.995) {
            sh = textureLod(u_SunShadowFar, farUv, 0.0).rg;
        }
    }
    if (sh.g <= -1500.0) {
        return 1.0;
    }
    float inShadowCone = 1.0 - smoothstep(sh.g - 14.0, sh.g + 2.0, worldPos.y);
    return mix(1.0, sh.r, inShadowCone);
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    float scale = clamp(u_DepthScale, 0.25, 1.0);
    vec2 depthUv = v_Uv * scale;
    float d = textureLod(u_VanillaRealDepth, depthUv, 0.0).r;
    if (d <= 0.000001 || d >= 0.99999) {
        discard;
    }

    if (u_HasHandDepthMask != 0) {
        float curD = textureLod(u_IrisCurrentDepth, depthUv, 0.0).r;
        float noHandD = textureLod(u_IrisNoHandDepth, depthUv, 0.0).r;
        if (noHandD > 0.000001 && noHandD < 0.99999 && curD < noHandD - 0.00002) {
            discard;
        }
    }

    vec4 ndc = vec4(v_Uv * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
    vec4 relPosH = u_InvVanillaViewProj * ndc;
    if (relPosH.w <= 1e-5) {
        discard;
    }
    vec3 worldPos = u_CameraPos + (relPosH.xyz / relPosH.w);

    float sunVis = sampleSunVisibility(worldPos);
    if (sunVis >= 0.998) {
        discard;
    }

    vec4 src = texelFetch(u_SceneColor, px, 0);
    float luma = dot(src.rgb, vec3(0.2126, 0.7152, 0.0722));
    // Guard caves and pitch-black interiors from double-darkening while preserving full foliage/grass shadow
    float litMask = smoothstep(0.015, 0.085, luma);
    float shadowAmt = clamp((1.0 - sunVis) / 0.76, 0.0, 1.0) * litMask;
    if (shadowAmt <= 0.002) {
        discard;
    }

    vec3 shadowTint = mix(vec3(1.0), vec3(0.46, 0.54, 0.68), shadowAmt);
    fragColor = vec4(clamp(src.rgb * shadowTint, 0.0, 1.0), src.a);
}
