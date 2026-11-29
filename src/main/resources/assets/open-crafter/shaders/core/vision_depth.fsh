#version 330
#extension GL_ARB_separate_shader_objects : require

#include <open-crafter:vision_flow.glsl>

// Depth of the current frame, top row first: planar view-space depth in blocks (distance along
// the view axis). The first-person hand is measured in its own view space, the world in the
// world's; +inf where nothing was rendered (sky, void, no level); 0 under the HUD and menus.

uniform sampler2D CurWorldDepth;
uniform sampler2D CurHandDepth;
uniform sampler2D CurHudMask;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 depthOut;

// +inf (bit pattern, so no compiler folds it into a large finite number)
float infiniteDepth() {
    return uintBitsToFloat(0x7F800000u);
}

float viewDepth(mat4 invProj, ivec2 texel, float depth) {
    return -vision_unproject(invProj, vision_pixelToNdc(vec2(texel) + 0.5), depth).z;
}

float depthAt(ivec2 texel) {
    if (texelFetch(CurHudMask, texel, 0).r > 0.5) {
        return 0.0;
    }
    float hand = texelFetch(CurHandDepth, texel, 0).r;
    if (!vision_isClear(hand, DepthInfo.z)) {
        return viewDepth(CurInvHandProj, texel, hand);
    }
    float world = texelFetch(CurWorldDepth, texel, 0).r;
    if (Flags.y < 0.5 || vision_isClear(world, DepthInfo.z)) {
        return infiniteDepth();
    }
    return viewDepth(CurInvProj, texel, world);
}

void main() {
    ivec2 size = textureSize(CurWorldDepth, 0);
    ivec2 texel = clamp(ivec2(texCoord * vec2(size)), ivec2(0), size - 1);
    depthOut = vec4(depthAt(texel), 0.0, 0.0, 0.0);
}
