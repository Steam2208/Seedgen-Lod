#version 430 core

in vec4 v_Color;
in float v_Dist;
in vec2 v_LocalUV;
in vec2 v_AtlasMin;
in vec2 v_AtlasSize;
flat in uint v_CrispTex;
flat in float v_ScaleXZ;
in float v_SkyLightCoord;
in float v_BlockLightCoord;
in vec3 v_WorldPos;
flat in float v_LodLevel;
flat in uint v_IsWaterTop;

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
uniform int u_SunShadowEnabled;
uniform sampler2D u_SunShadowNear;
uniform sampler2D u_SunShadowFar;
uniform vec2 u_ShadowNearOrigin;
uniform vec2 u_ShadowFarOrigin;
uniform float u_ShadowNearSpan;
uniform float u_ShadowFarSpan;

out vec4 fragColor;

float sampleSunVisibility(vec3 worldPos) {
    if (u_SunShadowEnabled == 0) {
        return 1.0;
    }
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

float bayer4x4(ivec2 p) {
    const float m[16] = float[16](
         0.0,  8.0,  2.0, 10.0,
        12.0,  4.0, 14.0,  6.0,
         3.0, 11.0,  1.0,  9.0,
        15.0,  7.0, 13.0,  5.0
    );
    return (m[(p.y & 3) * 4 + (p.x & 3)] + 0.5) / 16.0;
}

float hash31(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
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

vec3 sampleOpaqueAvg(vec2 atlasMin, vec2 atlasSize) {
    // Alpha-weighted opaque sprite average prevents cutout leaves (rgba=0,0,0,0) from blackening mips
    vec3 opaqueSum = vec3(0.0);
    float opaqueWeight = 0.0;
    const vec2 OFFSETS[4] = vec2[4](
        vec2(0.25, 0.25),
        vec2(0.75, 0.25),
        vec2(0.25, 0.75),
        vec2(0.75, 0.75)
    );
    for (int i = 0; i < 4; i++) {
        vec4 s = textureLod(u_BlockAtlas, atlasMin + OFFSETS[i] * atlasSize, 0.0);
        if (s.a >= 0.35) {
            opaqueSum += s.rgb * s.a;
            opaqueWeight += s.a;
        }
    }
    vec4 centerSample = textureLod(u_BlockAtlas, atlasMin + vec2(0.5) * atlasSize, 0.0);
    if (centerSample.a >= 0.35) {
        opaqueSum += centerSample.rgb * centerSample.a;
        opaqueWeight += centerSample.a;
    }
    return (opaqueWeight > 0.001) ? (opaqueSum / opaqueWeight) : centerSample.rgb;
}

void main() {
    bool outsideVanillaVert = (u_VanillaVertCutoff > 0.0 && abs(v_WorldPos.y - u_CameraPos.y) >= u_VanillaVertCutoff);
    if (u_VanillaMaskEnabled != 0 && !outsideVanillaVert) {
        ivec2 cXZ = ivec2(floor(v_WorldPos.xz)) >> 4;
        if (isVanillaChunkCovered(cXZ.x, cXZ.y)) {
            discard;
        }
    }
    float bayer = bayer4x4(ivec2(gl_FragCoord.xy));
    if (u_ClipVanillaDepth != 0) {
        float vanillaDepth = texelFetch(u_VanillaDepth, ivec2(gl_FragCoord.xy), 0).r;
        if (vanillaDepth < 0.99995) {
            discard;
        }
        // Soften jagged chunk cutoffs on the inner border when vanilla geometry already sits nearby
        if (!outsideVanillaVert && u_TransitionWidth > 0.5 && u_VanillaCutoff > 16.0) {
            float radialXZ = length(v_WorldPos.xz - u_CameraPos.xz);
            if (radialXZ < u_VanillaCutoff) {
                float fade = clamp((radialXZ - (u_VanillaCutoff - u_TransitionWidth)) / u_TransitionWidth, 0.0, 1.0);
                if (fade <= bayer) {
                    discard;
                }
            }
        }
    }

    vec4 baseColor = v_Color;
    bool isTranslucentWater = v_Color.a < 0.85;
    if (isTranslucentWater && !gl_FrontFacing && v_IsWaterTop == 0u) {
        discard;
    }
    bool isOpaqueCube = !isTranslucentWater && (v_CrispTex == 0u);
    float pxPerTexel = 2.0;
    if (v_AtlasSize.x > 0.0 && v_AtlasSize.y > 0.0) {
        vec2 rawDx = dFdx(v_LocalUV);
        vec2 rawDy = dFdy(v_LocalUV);
        vec2 uvSample = fract(v_LocalUV);
        // Stochastic per-block horizontal mirror on coarse LODs breaks wallpaper tiling while keeping grass sides upright
        if (v_LodLevel >= 0.5 && v_CrispTex == 0u && !isTranslucentWater) {
            vec2 tileId = floor(v_LocalUV);
            float hTile = hash31(vec3(tileId.x, floor(v_WorldPos.y * 0.5), tileId.y));
            if (hTile > 0.5) {
                uvSample.x = 1.0 - uvSample.x;
            }
        }
        // Clamp slightly inside texel center to prevent atlas neighbor bleeding
        vec2 atlasUV = v_AtlasMin + (uvSample * 0.96 + 0.02) * v_AtlasSize;
        vec2 uvGradScale = v_AtlasSize * 0.96;
        vec4 texel = textureGrad(u_BlockAtlas, atlasUV, rawDx * uvGradScale, rawDy * uvGradScale);

        bool hasOpaqueAvg = false;
        vec3 opaqueAvg = vec3(0.0);
        if (!isTranslucentWater && texel.a < 0.4) {
            if (isOpaqueCube) {
                // Never punch sky X-ray holes into full cubes whose neighbors were culled; shade inner canopy gaps instead
                opaqueAvg = sampleOpaqueAvg(v_AtlasMin, v_AtlasSize);
                hasOpaqueAvg = true;
                texel = vec4(opaqueAvg * 0.56, 1.0);
            } else {
                discard;
            }
        }
        // True screen-space MIP anti-aliasing: crisp 16x16 textures when close/zoomed on LOD1..3, smooth mip only at sub-pixel range
        pxPerTexel = max(length(rawDx), length(rawDy)) * 16.0;
        float smoothAmt = (v_CrispTex == 0u) ? smoothstep(1.15, 4.25, pxPerTexel) : 0.0;
        float detailMask = (v_LodLevel >= 0.5 && v_CrispTex == 0u && !isTranslucentWater)
            ? (1.0 - smoothstep(0.9, 2.8, pxPerTexel))
            : 0.0;
        // Clamp mip level to <= 2.0 (4x4 within each 16x16 sprite) so high-altitude LODs never bleed adjacent atlas sprites into gray
        float targetMip = clamp(v_LodLevel * 0.55 + log2(max(1.0, v_Dist / 96.0)) * 0.45, 0.0, 2.0);
        vec3 coarseRgb = texel.rgb;
        if (smoothAmt > 0.001 || detailMask > 0.01) {
            vec4 mipCenter = textureLod(u_BlockAtlas, v_AtlasMin + vec2(0.5) * v_AtlasSize, targetMip);
            if (mipCenter.a < 0.90) {
                // Cutout/foliage texture: blend toward clean alpha-weighted solid average instead of black-alpha mips
                if (!hasOpaqueAvg) {
                    opaqueAvg = sampleOpaqueAvg(v_AtlasMin, v_AtlasSize);
                }
                coarseRgb = opaqueAvg;
            } else {
                float centerWeight = clamp((v_LodLevel - 1.0) * 0.35 + smoothstep(128.0, 512.0, v_Dist) * 0.65, 0.0, 1.0);
                if (smoothAmt > 0.001 && centerWeight < 0.99) {
                    float qMip = min(2.0, targetMip);
                    vec3 quarterAvg = (
                        textureLod(u_BlockAtlas, v_AtlasMin + vec2(0.25, 0.25) * v_AtlasSize, qMip).rgb +
                        textureLod(u_BlockAtlas, v_AtlasMin + vec2(0.75, 0.25) * v_AtlasSize, qMip).rgb +
                        textureLod(u_BlockAtlas, v_AtlasMin + vec2(0.25, 0.75) * v_AtlasSize, qMip).rgb +
                        textureLod(u_BlockAtlas, v_AtlasMin + vec2(0.75, 0.75) * v_AtlasSize, qMip).rgb
                    ) * 0.25;
                    coarseRgb = mix(quarterAvg, mipCenter.rgb, centerWeight);
                } else {
                    coarseRgb = mipCenter.rgb;
                }
            }
            if (smoothAmt > 0.001) {
                texel.rgb = mix(texel.rgb, coarseRgb, smoothAmt);
            }
        }
        baseColor.rgb *= texel.rgb;

        // Zero-cost id-style micro-bump & subtle voxel seam bevel on close/zoomed coarse LODs
        if (detailMask > 0.01) {
            const vec3 LUMA = vec3(0.299, 0.587, 0.114);
            float bump = clamp((dot(texel.rgb, LUMA) - dot(coarseRgb, LUMA)) * 0.42, -0.09, 0.09);
            float seamDist = min(min(uvSample.x, 1.0 - uvSample.x), min(uvSample.y, 1.0 - uvSample.y));
            float seamAo = smoothstep(0.0, 0.09, seamDist);
            baseColor.rgb *= (1.0 + bump * detailMask) * mix(1.0, 0.96 + 0.04 * seamAo, detailMask);
        }
        if (isOpaqueCube || v_Color.a > 0.99) {
            baseColor.a = 1.0;
        } else if (isTranslucentWater) {
            baseColor.a = v_Color.a;
        } else {
            baseColor.a *= texel.a;
        }
        if (baseColor.a < 0.05) {
            discard;
        }
    }

    // Procedural world-space micro-grain on sub-pixel distant coarse LODs so horizons avoid plastic flatness
    float grainStrength = (!isTranslucentWater && v_CrispTex == 0u)
        ? clamp(max((v_LodLevel - 0.5) * 0.025, smoothstep(96.0, 320.0, v_Dist) * 0.035), 0.0, 0.075) * smoothstep(1.0, 3.0, pxPerTexel)
        : 0.0;
    if (grainStrength > 0.001) {
        float cellSize = max(1.0, v_ScaleXZ * 0.5);
        vec3 p0 = floor(v_WorldPos / cellSize + 0.001);
        vec3 p1 = floor(v_WorldPos / max(1.0, v_ScaleXZ * 2.0) + 0.001);
        float g0 = hash31(p0) - 0.5;
        float g1 = hash31(p1) - 0.5;
        baseColor.rgb *= clamp(1.0 + (g0 * 0.65 + g1 * 0.35) * grainStrength * 2.0, 0.85, 1.15);
    }

    bool isEmissive = v_BlockLightCoord > 0.95;
    float blockLightNorm = clamp((v_BlockLightCoord * 16.0 - 0.5) / 15.0, 0.0, 1.0);
    if (u_SunShadowEnabled != 0 && !isTranslucentWater && !isEmissive) {
        float sunVis = sampleSunVisibility(v_WorldPos);
        baseColor.rgb *= mix(vec3(0.46, 0.54, 0.68), vec3(1.0), sunVis);
    }

    float lightNorm = (v_SkyLightCoord <= (0.6 / 16.0))
        ? 0.105
        : clamp((v_SkyLightCoord * 16.0 - 0.5) / 15.0, 0.105, 1.0);
    lightNorm = max(lightNorm, blockLightNorm);
    vec3 skyLight = (u_HasLightMap != 0)
        ? max(texture(u_LightMap, vec2(v_BlockLightCoord, v_SkyLightCoord)).rgb, vec3(0.095))
        : vec3(max(u_SkyBrightness * lightNorm, blockLightNorm));
    baseColor.rgb *= skyLight;

    float fogFactor = clamp((v_Dist - u_FogStart) / max(1.0, u_FogEnd - u_FogStart), 0.0, 1.0);
    vec3 rgb = mix(baseColor.rgb, u_FogColor.rgb, fogFactor) + ((bayer - 0.5) / 255.0);
    fragColor = vec4(clamp(rgb, 0.0, 1.0), baseColor.a);
}
