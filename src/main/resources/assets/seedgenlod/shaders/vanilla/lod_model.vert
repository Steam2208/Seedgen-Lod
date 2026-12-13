#version 460 core

struct SectionMeta {
    ivec4 originAndScale;
    uvec4 drawInfo;
    uvec4 modelDrawInfo;
};

struct ModelQuad {
    vec4 p0u0;
    vec4 p1u1;
    vec4 p2u2;
    vec4 p3u3;
    vec4 v0123;
    uvec4 meta; // x = colorARGB, y = sectionIdx, z = flags, w = reserved
};

layout(std430, binding = 0) readonly buffer SectionMetaBuffer {
    SectionMeta sections[];
};

layout(std430, binding = 7) readonly buffer ModelQuadBuffer {
    ModelQuad modelQuads[];
};

uniform mat4 u_ViewProj;
uniform vec3 u_CameraPos;

out vec4 v_Color;
out float v_Dist;
out vec2 v_AtlasUV;
out float v_SkyLightCoord;
out float v_BlockLightCoord;
out vec3 v_WorldPos;

const int CORNER_INDICES[6] = int[6](0, 1, 2, 2, 3, 0);

void main() {
    uint quadIdx = uint(gl_VertexID) / 6u;
    int corner = CORNER_INDICES[gl_VertexID % 6];

    ModelQuad mq = modelQuads[quadIdx];
    vec3 localPos;
    vec2 uv;
    if (corner == 0) {
        localPos = mq.p0u0.xyz;
        uv = vec2(mq.p0u0.w, mq.v0123.x);
    } else if (corner == 1) {
        localPos = mq.p1u1.xyz;
        uv = vec2(mq.p1u1.w, mq.v0123.y);
    } else if (corner == 2) {
        localPos = mq.p2u2.xyz;
        uv = vec2(mq.p2u2.w, mq.v0123.z);
    } else {
        localPos = mq.p3u3.xyz;
        uv = vec2(mq.p3u3.w, mq.v0123.w);
    }

    SectionMeta sec = sections[mq.meta.y];
    vec3 worldPos = vec3(sec.originAndScale.xyz) + localPos;
    v_WorldPos = worldPos;
    vec3 relPos = worldPos - u_CameraPos;

    gl_Position = u_ViewProj * vec4(relPos, 1.0);
    v_Dist = length(relPos);
    v_AtlasUV = uv;

    vec3 e1 = mq.p1u1.xyz - mq.p0u0.xyz;
    vec3 e2 = mq.p2u2.xyz - mq.p0u0.xyz;
    vec3 rawN = cross(e1, e2);
    float nLen = length(rawN);
    vec3 n = (nLen > 1e-5) ? (rawN / nLen) : vec3(0.0, 1.0, 0.0);
    vec3 n2 = n * n;
    float shade = n2.x * 0.60 + (n.y >= 0.0 ? n2.y * 1.00 : n2.y * 0.50) + n2.z * 0.80;

    uint c = mq.meta.x;
    bool isEmissive = ((mq.meta.z & 0x1000u) != 0u);
    uint blockLight = isEmissive ? 15u : (mq.meta.z & 0xFu);
    float effShade = isEmissive ? 1.0 : shade;
    uint skyAtten = min((mq.meta.z >> 8u) & 0xFu, 14u);
    v_SkyLightCoord = (skyAtten >= 14u)
        ? (0.5 / 16.0)
        : clamp((15.5 - float(skyAtten)) / 16.0, 0.5 / 16.0, 15.5 / 16.0);
    v_BlockLightCoord = (float(blockLight) + 0.5) / 16.0;
    float r = (float((c >> 16u) & 0xFFu) / 255.0) * effShade;
    float g = (float((c >> 8u)  & 0xFFu) / 255.0) * effShade;
    float b = (float(c          & 0xFFu) / 255.0) * effShade;
    v_Color = vec4(r, g, b, 1.0);
}

