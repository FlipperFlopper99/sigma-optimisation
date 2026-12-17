#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:globals.glsl>

uniform sampler2D InSampler;

layout(std140) uniform SamplerInfo {
    vec2 OutSize;
    vec2 InSize;
};

layout(std140) uniform LutConfig {
    float Intensity;
    float ChromaticShift;
    float QuantizeSteps;
    float VignetteStrength;
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    vec2 safeSize = max(InSize, vec2(1.0, 1.0));
    vec2 oneTexel = vec2(1.0, 1.0) / safeSize;
    vec2 centered = texCoord * 2.0 - 1.0;
    float distSq = dot(centered, centered);

    vec2 shift = oneTexel * ChromaticShift * (0.35 + distSq * 0.85);
    vec2 uvR = clamp(texCoord + vec2(shift.x, shift.y * 0.35), vec2(0.0, 0.0), vec2(1.0, 1.0));
    vec2 uvB = clamp(texCoord - vec2(shift.x, shift.y * 0.35), vec2(0.0, 0.0), vec2(1.0, 1.0));

    vec4 baseSample = texture(InSampler, texCoord);
    float r = texture(InSampler, uvR).r;
    float g = baseSample.g;
    float b = texture(InSampler, uvB).b;
    vec3 rgb = vec3(r, g, b);

    // High-contrast grading and subtle posterization for deep LUT calibration
    float contrast = 1.0 + Intensity * 0.55;
    vec3 graded = clamp((rgb - 0.5) * contrast + 0.5, 0.0, 1.0);
    float luma = dot(graded, vec3(0.299, 0.587, 0.114));
    graded = clamp(mix(vec3(luma, luma, luma), graded, 1.0 + Intensity * 0.65), 0.0, 1.0);

    float steps = max(4.0, QuantizeSteps);
    vec3 quantized = floor(graded * steps + 0.5) / steps;
    graded = mix(graded, quantized, clamp(Intensity * 0.72, 0.0, 0.72));

    // Warm/crimson tint + subtle temporal sensor grain
    graded *= mix(vec3(1.0, 1.0, 1.0), vec3(1.06, 0.90, 0.88), Intensity);
    float grain = (hash12(texCoord * safeSize + vec2(GameTime * 37.0, GameTime * 19.0)) - 0.5) * (0.045 * Intensity);
    graded = clamp(graded + vec3(grain, grain, grain), 0.0, 1.0);

    float vignette = clamp(1.0 - distSq * VignetteStrength, 0.22, 1.0);
    vec3 finalRgb = mix(baseSample.rgb, graded * vignette, clamp(Intensity, 0.0, 1.0));
    fragColor = vec4(finalRgb, baseSample.a);
}
