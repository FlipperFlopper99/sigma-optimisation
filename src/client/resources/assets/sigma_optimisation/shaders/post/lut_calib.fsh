#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:globals.glsl>

uniform sampler2D InSampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec4 src = texture(InSampler, texCoord);
    vec2 centered = texCoord * 2.0 - 1.0;
    float dist = dot(centered, centered);
    float vignette = clamp(1.0 - dist * 0.35, 0.25, 1.0);
    vec3 graded = clamp((src.rgb - 0.5) * 1.18 + 0.5, 0.0, 1.0);
    graded *= vec3(1.04, 0.92, 0.92) * vignette;
    fragColor = vec4(graded, src.a);
}
