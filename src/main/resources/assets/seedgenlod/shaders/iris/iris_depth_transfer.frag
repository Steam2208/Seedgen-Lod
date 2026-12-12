#version 430 core

uniform sampler2D u_LodDepth;
uniform float u_LodNear;
uniform float u_LodFar;
uniform float u_VanNear;
uniform float u_VanFar;
uniform float u_LodHorizon;

in vec2 v_Uv;

void main() {
    float ld = texture(u_LodDepth, v_Uv).r;
    if (ld <= 0.000001 || ld >= 0.999999) {
        discard;
    }
    float denom = max(1e-6, u_LodFar - ld * (u_LodFar - u_LodNear));
    float linDist = (u_LodNear * u_LodFar) / denom;

    // Preserve 1:1 linear meters inside safe 24-bit depth range; only apply smooth shoulder
    // compression if the LOD horizon exceeds ~75% of the extended vanilla sky-safe distance.
    float vanSpan = max(u_VanFar - u_VanNear, 1.0);
    float safeSkyMaxDist = (u_VanFar * u_VanNear) / (u_VanNear + vanSpan * 3.0e-6);
    float cMax = min(u_VanFar * 0.97, safeSkyMaxDist * 0.95);
    float cStart = min(cMax * 0.85, max(u_VanFar * 0.25, cMax * 0.75));
    float mappedDist = linDist;
    if (u_LodHorizon > cStart && linDist > cStart && cMax > cStart + 1.0) {
        float t = linDist - cStart;
        float tMax = max(1.0, u_LodHorizon - cStart);
        float k = 0.35 * tMax;
        float norm = (t / (t + k)) / (tMax / (tMax + k));
        mappedDist = cStart + (cMax - cStart) * min(1.0, norm);
    }
    mappedDist = clamp(mappedDist, u_VanNear * 1.01, cMax);

    float vanDepth = 1.0 - (u_VanNear * (u_VanFar - mappedDist)) / (mappedDist * (u_VanFar - u_VanNear));
    gl_FragDepth = clamp(vanDepth, 0.0, 0.999998);
}

