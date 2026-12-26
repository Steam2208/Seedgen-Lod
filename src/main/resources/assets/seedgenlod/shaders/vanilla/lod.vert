#version 460 core

struct SectionMeta {
    ivec4 originAndScale;
    uvec4 drawInfo;
    uvec4 modelDrawInfo;
};

layout(std430, binding = 0) readonly buffer SectionMetaBuffer {
    SectionMeta sections[];
};

layout(std430, binding = 3) readonly buffer QuadBuffer {
    uvec4 quads[];
};

layout(std430, binding = 4) readonly buffer SubBoxBuffer {
    uint subBoxes[];
};

uniform mat4 u_ViewProj;
uniform vec3 u_CameraPos;
uniform int u_RenderPass; // 0 = opaque/partial/cross (depth write on), 1 = translucent water (depth write off)
uniform float u_SeaLevel;

out vec4 v_Color;
out float v_Dist;
out vec2 v_LocalUV;
out vec2 v_AtlasMin;
out vec2 v_AtlasSize;
flat out uint v_CrispTex;
flat out float v_ScaleXZ;
out float v_SkyLightCoord;
out float v_BlockLightCoord;
out vec3 v_WorldPos;
flat out float v_LodLevel;
flat out uint v_IsWaterTop;

const int CORNER_INDICES_POS[6] = int[6](0, 1, 2, 2, 3, 0);
const int CORNER_INDICES_NEG[6] = int[6](0, 3, 2, 2, 1, 0);

float faceShade(uint face) {
    if (face == 2u) return 1.00; // +Y
    if (face == 3u) return 0.50; // -Y
    if (face == 4u || face == 5u) return 0.80; // +/-Z
    return 0.60; // +/-X
}

float waterTopLocalY(vec3 secOrigin, float qy, float scaleY, float seaLevel, uint subBox) {
    const float WATER_DROP = 1.0 / 9.0;
    if (scaleY > 1.0 && (subBox & 0x80000000u) != 0u) {
        float localBlocks = float(subBox & 0xFFu);
        if (localBlocks >= 1.0 && localBlocks <= scaleY) {
            return qy + (localBlocks - WATER_DROP) / scaleY;
        }
    }
    float voxelBot = secOrigin.y + qy * scaleY;
    float voxelTop = secOrigin.y + (qy + 1.0) * scaleY;
    if (scaleY > 1.0 && seaLevel > voxelBot && seaLevel <= voxelTop) {
        return (seaLevel - WATER_DROP - secOrigin.y) / scaleY;
    }
    return qy + (1.0 - WATER_DROP / max(1.0, scaleY));
}

void main() {
    uint quadIdx = uint(gl_VertexID) / 6u;
    int triVert = gl_VertexID % 6;

    uvec4 quad = quads[quadIdx];
    uint word0 = quad.x;
    uint color = quad.y;
    uint alphaByte = (color >> 24u) & 0xFFu;
    bool isWater = (alphaByte == 0xFAu);
    if ((u_RenderPass == 0 && isWater) || (u_RenderPass != 0 && !isWater)) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        v_Color = vec4(0.0);
        v_Dist = 0.0;
        v_LocalUV = vec2(0.0);
        v_AtlasMin = vec2(0.0);
        v_AtlasSize = vec2(0.0);
        v_CrispTex = 0u;
        v_ScaleXZ = 1.0;
        v_SkyLightCoord = 15.5 / 16.0;
        v_BlockLightCoord = 0.5 / 16.0;
        v_WorldPos = vec3(0.0);
        v_LodLevel = 0.0;
        v_IsWaterTop = 0u;
        return;
    }

    SectionMeta sec = sections[gl_BaseInstance];
    uint suppressedQuadMask = (sec.modelDrawInfo.z >> 5u) & 0xFu;
    uint quadOriginBit = ((word0 & 0xFu) >= 8u ? 1u : 0u) | (((word0 >> 8u) & 0xFu) >= 8u ? 2u : 0u);
    if ((sec.originAndScale.w & 0xFF) > 1 && (suppressedQuadMask & (1u << quadOriginBit)) != 0u) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        v_Color = vec4(0.0);
        v_Dist = 0.0;
        v_LocalUV = vec2(0.0);
        v_AtlasMin = vec2(0.0);
        v_AtlasSize = vec2(0.0);
        v_CrispTex = 0u;
        v_ScaleXZ = 1.0;
        v_SkyLightCoord = 15.5 / 16.0;
        v_BlockLightCoord = 0.5 / 16.0;
        v_WorldPos = vec3(0.0);
        v_LodLevel = 0.0;
        v_IsWaterTop = 0u;
        return;
    }
    float scaleXZ = float(sec.originAndScale.w & 0xFF);
    float scaleY = float((sec.originAndScale.w >> 8) & 0xFF);
    vec3 secOrigin = vec3(sec.originAndScale.xyz);

    float qx = float(word0 & 0xFu);
    float qy = float((word0 >> 4u) & 0xFu);
    float qz = float((word0 >> 8u) & 0xFu);
    float w  = float(((word0 >> 12u) & 0xFu) + 1u);
    float h  = float(((word0 >> 16u) & 0xFu) + 1u);
    uint face = (word0 >> 20u) & 0x7u;
    uint lodLevel = (word0 >> 23u) & 0x7u;
    uint shape = (word0 >> 26u) & 0x3u;
    uint skyAtten = min((word0 >> 28u) & 0xFu, 14u);
    bool isLava = (alphaByte == 0xFCu);
    bool isEmissive = isLava || (alphaByte == 0xFDu) || ((alphaByte >= 0xD9u) && (alphaByte <= 0xDCu));
    bool isLitNeighbor = (alphaByte >= 0xE1u && alphaByte <= 0xEFu);
    uint blockLight = isEmissive ? 15u : (isLitNeighbor ? (alphaByte & 0xFu) : 0u);
    v_SkyLightCoord = (skyAtten >= 14u)
        ? (0.5 / 16.0)
        : clamp((15.5 - float(skyAtten)) / 16.0, 0.5 / 16.0, 15.5 / 16.0);
    v_BlockLightCoord = (float(blockLight) + 0.5) / 16.0;
    v_CrispTex = (shape != 0u || face >= 6u) ? 1u : 0u;
    v_ScaleXZ = scaleXZ;
    v_LodLevel = float(lodLevel);
    v_IsWaterTop = (isWater && face == 2u) ? 1u : 0u;

    vec3 localPos;
    float shade;
    if (face >= 6u) {
        // Diagonal double-sided cross quad for grass, flowers, saplings, ferns, mushrooms
        int c = CORNER_INDICES_NEG[triVert];
        float u = (c == 2 || c == 3) ? 1.0 : 0.0;
        float v = (c == 1 || c == 2) ? 1.0 : 0.0;
        uint back = (word0 >> 12u) & 1u;
        vec2 p0;
        vec2 p1;
        shade = 0.90;
        if (face == 6u) {
            p0 = (back == 0u) ? vec2(0.1464, 0.1464) : vec2(0.8536, 0.8536);
            p1 = (back == 0u) ? vec2(0.8536, 0.8536) : vec2(0.1464, 0.1464);
        } else {
            p0 = (back == 0u) ? vec2(0.1464, 0.8536) : vec2(0.8536, 0.1464);
            p1 = (back == 0u) ? vec2(0.8536, 0.1464) : vec2(0.1464, 0.8536);
        }
        vec2 xz = mix(p0, p1, u);
        localPos = vec3(qx + xz.x, qy + v, qz + xz.y);
        v_LocalUV = vec2(u, 1.0 - v);
    } else if (shape == 3u) {
        // Custom 1/16th pixel sub-voxel box (lanterns, fences, walls, rails, top slabs, chains)
        bool usePosWinding = (face == 0u || face == 2u || face == 5u);
        int c = usePosWinding ? CORNER_INDICES_POS[triVert] : CORNER_INDICES_NEG[triVert];
        float fu = (c == 2 || c == 3) ? 1.0 : 0.0;
        float fv = (c == 1 || c == 2) ? 1.0 : 0.0;

        uint sb = subBoxes[quadIdx];
        float bx0 = float(sb & 0xFu) / 16.0;
        float bx1 = float(((sb >> 4u) & 0xFu) + 1u) / 16.0;
        float by0 = float((sb >> 8u) & 0xFu) / 16.0;
        float by1 = float(((sb >> 12u) & 0xFu) + 1u) / 16.0;
        float bz0 = float((sb >> 16u) & 0xFu) / 16.0;
        float bz1 = float(((sb >> 20u) & 0xFu) + 1u) / 16.0;

        float sx = mix(bx0, bx1, fu);
        float syPos = mix(by0, by1, fv);
        float szPos = mix(bz0, bz1, fu);
        float szTop = mix(bz0, bz1, fv);

        shade = faceShade(face);
        if (face == 0u) {        // +X
            localPos = vec3(qx + bx1, qy + syPos, qz + szPos);
            v_LocalUV = vec2(szPos * scaleXZ, (1.0 - syPos) * scaleY);
        } else if (face == 1u) { // -X
            localPos = vec3(qx + bx0, qy + syPos, qz + szPos);
            v_LocalUV = vec2(szPos * scaleXZ, (1.0 - syPos) * scaleY);
        } else if (face == 2u) { // +Y (top)
            localPos = vec3(qx + sx, qy + by1, qz + szTop);
            v_LocalUV = vec2(sx * scaleXZ, szTop * scaleXZ);
        } else if (face == 3u) { // -Y (bottom)
            localPos = vec3(qx + sx, qy + by0, qz + szTop);
            v_LocalUV = vec2(sx * scaleXZ, szTop * scaleXZ);
        } else if (face == 4u) { // +Z
            localPos = vec3(qx + sx, qy + syPos, qz + bz1);
            v_LocalUV = vec2(sx * scaleXZ, (1.0 - syPos) * scaleY);
        } else {                 // -Z
            localPos = vec3(qx + sx, qy + syPos, qz + bz0);
            v_LocalUV = vec2(sx * scaleXZ, (1.0 - syPos) * scaleY);
        }
    } else {
        bool usePosWinding = (face == 0u || face == 2u || face == 5u);
        int c = usePosWinding ? CORNER_INDICES_POS[triVert] : CORNER_INDICES_NEG[triVert];

        float u = (c == 2 || c == 3) ? w : 0.0;
        float v = (c == 1 || c == 2) ? h : 0.0;
        float boxHeight = (shape == 1u) ? 0.125 : ((shape == 2u) ? 0.5 : (isWater ? (8.0 / 9.0) : 1.0));
        uint waterSubBox = isWater ? subBoxes[quadIdx] : 0u;
        float sideTopY;
        if (isWater && face != 2u && face != 3u) {
            float topY = waterTopLocalY(secOrigin, qy + max(0.0, h - 1.0), scaleY, u_SeaLevel, waterSubBox);
            sideTopY = mix(qy, topY, v / max(1.0, h));
        } else {
            sideTopY = qy + v * boxHeight;
        }
        float waterSurfaceY = isWater ? waterTopLocalY(secOrigin, qy, scaleY, u_SeaLevel, waterSubBox) : (qy + boxHeight);

        shade = faceShade(face);
        if (face == 0u) {        // +X
            localPos = vec3(qx + 1.0, sideTopY, qz + u);
            v_LocalUV = vec2(u * scaleXZ, (h - v) * boxHeight * scaleY);
        } else if (face == 1u) { // -X
            localPos = vec3(qx, sideTopY, qz + u);
            v_LocalUV = vec2(u * scaleXZ, (h - v) * boxHeight * scaleY);
        } else if (face == 2u) { // +Y (top)
            localPos = vec3(qx + u, waterSurfaceY, qz + v);
            v_LocalUV = vec2(u * scaleXZ, v * scaleXZ);
        } else if (face == 3u) { // -Y (bottom)
            localPos = vec3(qx + u, qy, qz + v);
            v_LocalUV = vec2(u * scaleXZ, v * scaleXZ);
        } else if (face == 4u) { // +Z
            localPos = vec3(qx + u, sideTopY, qz + 1.0);
            v_LocalUV = vec2(u * scaleXZ, (h - v) * boxHeight * scaleY);
        } else {                 // -Z
            localPos = vec3(qx + u, sideTopY, qz);
            v_LocalUV = vec2(u * scaleXZ, (h - v) * boxHeight * scaleY);
        }
    }

    vec3 worldPos = secOrigin + vec3(localPos.x * scaleXZ, localPos.y * scaleY, localPos.z * scaleXZ);
    v_WorldPos = worldPos;
    vec3 relPos = worldPos - u_CameraPos;
    float estDist = length(relPos);

    gl_Position = u_ViewProj * vec4(relPos, 1.0);
    v_Dist = estDist;

    v_AtlasMin = vec2(float(quad.z & 0xFFFFu), float(quad.z >> 16u)) / 65535.0;
    v_AtlasSize = vec2(float(quad.w & 0xFFFFu), float(quad.w >> 16u)) / 65535.0;

    float a = (alphaByte == 0xFAu) ? 0.68 : ((alphaByte >= 0xD1u) ? 1.0 : float(alphaByte) / 255.0);
    float effShade = isLava ? 1.0 : shade;
    float r = (float((color >> 16u) & 0xFFu) / 255.0) * effShade;
    float g = (float((color >> 8u)  & 0xFFu) / 255.0) * effShade;
    float b = (float(color          & 0xFFu) / 255.0) * effShade;
    v_Color = vec4(r, g, b, a);
}
