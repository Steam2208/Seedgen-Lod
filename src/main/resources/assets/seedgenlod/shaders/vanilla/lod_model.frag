#version 430 core

in vec4 v_Color;
in float v_Dist;
in vec2 v_AtlasUV;
in float v_SkyLightCoord;
in float v_BlockLightCoord;

uniform sampler2D u_BlockAtlas;
uniform sampler2D u_VanillaDepth;
uniform sampler2D u_LightMap;
uniform int u_ClipVanillaDepth;
uniform vec4 u_FogColor;
uniform float u_FogStart;
uniform float u_FogEnd;
uniform int u_HasLightMap;
uniform float u_SkyBrightness;

out vec4 fragColor;

void main() {
    if (u_ClipVanillaDepth != 0) {
        float vanillaDepth = texelFetch(u_VanillaDepth, ivec2(gl_FragCoord.xy), 0).r;
        if (vanillaDepth < 0.99995) {
            discard;
        }
    }

    vec4 texel = textureLod(u_BlockAtlas, v_AtlasUV, 0.0);
    if (texel.a < 0.1) {
        discard;
    }

    bool isEmissive = v_BlockLightCoord > 0.5;
    float lightNorm = (v_SkyLightCoord <= (0.6 / 16.0))
        ? 0.105
        : clamp((v_SkyLightCoord * 16.0 - 0.5) / 15.0, 0.105, 1.0);
    vec3 skyLight = (u_HasLightMap != 0)
        ? max(texture(u_LightMap, vec2(v_BlockLightCoord, v_SkyLightCoord)).rgb, vec3(isEmissive ? 0.92 : 0.095))
        : vec3(isEmissive ? 1.0 : (u_SkyBrightness * lightNorm));
    vec3 rgb = v_Color.rgb * texel.rgb * skyLight;
    float fogFactor = clamp((v_Dist - u_FogStart) / max(1.0, u_FogEnd - u_FogStart), 0.0, 1.0);
    ivec2 fc = ivec2(gl_FragCoord.xy) & 3;
    float dither = (mod(float((fc.x * 3 + fc.y * 5) & 15), 16.0) / 16.0 - 0.5) / 255.0;
    fragColor = vec4(clamp(mix(rgb, u_FogColor.rgb, fogFactor) + dither, 0.0, 1.0), 1.0);
}

