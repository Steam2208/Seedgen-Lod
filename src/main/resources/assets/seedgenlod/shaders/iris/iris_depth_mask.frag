#version 430 core

uniform sampler2D u_VanillaDepth;
uniform sampler2D u_VanillaSolidDepth;
uniform sampler2D u_PrevLodSolidDepth;
uniform int u_Mode; // 0 = opaque mask, 1 = translucent mask
uniform float u_LodNear;
uniform float u_LodFar;
uniform float u_VanNear;
uniform float u_VanFar;

in vec2 v_Uv;

void main() {
    if (u_Mode == 0) {
        float vd = texture(u_VanillaDepth, v_Uv).r;
        gl_FragDepth = (vd < 0.9999985) ? 0.0 : 1.0;
    } else {
        float vanCur = texture(u_VanillaDepth, v_Uv).r;
        float postLod = texture(u_VanillaSolidDepth, v_Uv).r;
        float prevLod = texture(u_PrevLodSolidDepth, v_Uv).r;
        // Mask out vanilla terrain/entities/hand/water; reproject opaque LOD depth into vanillaProj for water testing
        if (prevLod <= 0.000001 || vanCur < postLod - 1e-6) {
            gl_FragDepth = 0.0;
        } else if (prevLod >= 0.999999) {
            gl_FragDepth = 1.0;
        } else {
            float denom = max(1e-6, u_LodFar - prevLod * (u_LodFar - u_LodNear));
            float linDist = (u_LodNear * u_LodFar) / denom;
            if (linDist >= u_VanFar * 0.995) {
                gl_FragDepth = 1.0;
            } else {
                linDist = max(linDist, u_VanNear * 1.01);
                float vanDepth = 1.0 - (u_VanNear * (u_VanFar - linDist)) / (linDist * (u_VanFar - u_VanNear));
                gl_FragDepth = clamp(vanDepth, 0.0, 0.9999985);
            }
        }
    }
}

