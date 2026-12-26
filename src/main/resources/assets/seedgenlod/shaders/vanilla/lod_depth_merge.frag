#version 430 core

uniform sampler2D u_LodDepth;
uniform float u_LodNear;
uniform float u_LodFar;
uniform float u_VanNear;
uniform float u_VanFar;

in vec2 v_Uv;

void main() {
    float ld = texelFetch(u_LodDepth, ivec2(gl_FragCoord.xy), 0).r;
    if (ld <= 0.000001 || ld >= 0.999999) {
        discard;
    }
    float denom = max(1e-6, u_LodFar - ld * (u_LodFar - u_LodNear));
    float linDist = (u_LodNear * u_LodFar) / denom;
    if (linDist >= u_VanFar * 0.9995) {
        discard;
    }
    float clampedDist = max(u_VanNear * 1.001, linDist);
    float vanDepth = 1.0 - (u_VanNear * (u_VanFar - clampedDist)) / (clampedDist * (u_VanFar - u_VanNear));
    gl_FragDepth = clamp(vanDepth, 0.0, 0.999999);
}

