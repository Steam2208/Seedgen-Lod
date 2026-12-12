#version 430 core

uniform sampler2D u_VanillaDepth;
uniform int u_Mode; // 0 = seed opaque pre-pass (0.0 at vanilla, 1.0 sky), 1 = restore vanilla to 1.0 post-pass, 2 = seed translucent pre-pass (0.0 at vanilla, keep DH sky)

void main() {
    ivec2 sz = textureSize(u_VanillaDepth, 0);
    ivec2 coord = clamp(ivec2(gl_FragCoord.xy), ivec2(0), max(ivec2(0), sz - ivec2(1)));
    float vanZ = texelFetch(u_VanillaDepth, coord, 0).x;
    bool hasVanilla = vanZ < 0.999999;

    if (u_Mode == 0) {
        gl_FragDepth = hasVanilla ? 0.0 : 1.0;
    } else if (u_Mode == 1) {
        if (hasVanilla) {
            gl_FragDepth = 1.0;
        } else {
            discard;
        }
    } else {
        if (hasVanilla) {
            gl_FragDepth = 0.0;
        } else {
            discard;
        }
    }
}

