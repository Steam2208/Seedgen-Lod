#version 430 core

in vec4 v_Color;
in float v_Dist;
in vec2 v_AtlasUV;
in float v_SkyLightCoord;
in float v_BlockLightCoord;
in vec3 v_WorldPos;

uniform sampler2D u_BlockAtlas;
uniform sampler2D u_VanillaDepth;
uniform sampler2D u_LightMap;
uniform int u_ClipVanillaDepth;
uniform vec4 u_FogColor;
uniform float u_FogStart;
uniform float u_FogEnd;
uniform int u_HasLightMap;
uniform float u_SkyBrightness;
uniform float u_VanillaCutoff;
uniform float u_TransitionWidth;
uniform vec3 u_CameraPos;
uniform int u_VanillaMaskEnabled;
uniform ivec2 u_VanillaMaskOrigin;
uniform uint u_VanillaChunkMask[128];
uniform float u_VanillaVertCutoff;

out vec4 fragColor;

float bayer4x4(ivec2 p) {
    const float m[16] = float[16](
         0.0,  8.0,  2.0, 10.0,
        12.0,  4.0, 14.0,  6.0,
         3.0, 11.0,  1.0,  9.0,
        15.0,  7.0, 13.0,  5.0
    );
    return (m[(p.y & 3) * 4 + (p.x & 3)] + 0.5) / 16.0;
}

bool isVanillaChunkCovered(int cx, int cz) {
    int dx = cx - u_VanillaMaskOrigin.x;
    int dz = cz - u_VanillaMaskOrigin.y;
    if (dx < 0 || dx >= 64 || dz < 0 || dz >= 64) {
        return false;
    }
    uint bitIdx = uint((dz << 6) | dx);
    return (u_VanillaChunkMask[bitIdx >> 5u] & (1u << (bitIdx & 31u))) != 0u;
}

void main() {
    bool outsideVanillaVert = (u_VanillaVertCutoff > 0.0 && abs(v_WorldPos.y - u_CameraPos.y) >= u_VanillaVertCutoff);
    if (u_VanillaMaskEnabled != 0 && !outsideVanillaVert) {
        ivec2 cXZ = ivec2(floor(v_WorldPos.xz)) >> 4;
        if (isVanillaChunkCovered(cXZ.x, cXZ.y)) {
            discard;
        }
    }
    if (u_ClipVanillaDepth != 0) {
        float vanillaDepth = texelFetch(u_VanillaDepth, ivec2(gl_FragCoord.xy), 0).r;
        if (vanillaDepth < 0.99995) {
            discard;
        }
        if (!outsideVanillaVert && u_TransitionWidth > 0.5 && u_VanillaCutoff > 16.0) {
            float radialXZ = length(v_WorldPos.xz - u_CameraPos.xz);
            if (radialXZ < u_VanillaCutoff) {
                float fade = clamp((radialXZ - (u_VanillaCutoff - u_TransitionWidth)) / u_TransitionWidth, 0.0, 1.0);
                if (fade <= bayer4x4(ivec2(gl_FragCoord.xy))) {
                    discard;
                }
            }
        }
    }

    vec4 texel = textureLod(u_BlockAtlas, v_AtlasUV, 0.0);
    if (texel.a < 0.1) {
        discard;
    }

    float blockLightNorm = clamp((v_BlockLightCoord * 16.0 - 0.5) / 15.0, 0.0, 1.0);
    float lightNorm = (v_SkyLightCoord <= (0.6 / 16.0))
        ? 0.105
        : clamp((v_SkyLightCoord * 16.0 - 0.5) / 15.0, 0.105, 1.0);
    vec3 skyLight = (u_HasLightMap != 0)
        ? max(texture(u_LightMap, vec2(v_BlockLightCoord, v_SkyLightCoord)).rgb, vec3(0.095))
        : vec3(max(u_SkyBrightness * lightNorm, blockLightNorm));
    vec3 rgb = v_Color.rgb * texel.rgb * skyLight;
    float fogFactor = clamp((v_Dist - u_FogStart) / max(1.0, u_FogEnd - u_FogStart), 0.0, 1.0);
    ivec2 fc = ivec2(gl_FragCoord.xy) & 3;
    float dither = (mod(float((fc.x * 3 + fc.y * 5) & 15), 16.0) / 16.0 - 0.5) / 255.0;
    fragColor = vec4(clamp(mix(rgb, u_FogColor.rgb, fogFactor) + dither, 0.0, 1.0), 1.0);
}

