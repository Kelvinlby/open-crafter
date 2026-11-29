#version 330
#extension GL_ARB_separate_shader_objects : require

// Spreads an RGBA image over a target three times as wide, one component per texel:
// texel (3x + c, y) = component c of pixel (x, y). Rows keep their order.

uniform sampler2D InSampler;

layout(location = 0) out vec4 fragColor;

void main() {
    ivec2 texel = ivec2(gl_FragCoord.xy);
    vec4 value = texelFetch(InSampler, ivec2(texel.x / 3, texel.y), 0);
    int component = texel.x - texel.x / 3 * 3;
    fragColor = vec4(component == 0 ? value.x : (component == 1 ? value.y : value.z), 0.0, 0.0, 0.0);
}
