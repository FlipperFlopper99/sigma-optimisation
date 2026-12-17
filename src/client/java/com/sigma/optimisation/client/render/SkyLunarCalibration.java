package com.sigma.optimisation.client.render;

import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * Pure math helper computing primary/secondary lunar body transforms and nocturnal
 * sky disc color adjustments for custom sky modes:
 * 0 = normal, 1 = crimson, 2 = dual, 3 = dual crimson.
 */
public final class SkyLunarCalibration {
    public static final byte SKY_NORMAL = 0;
    public static final byte SKY_CRIMSON = 1;
    public static final byte SKY_DUAL = 2;
    public static final byte SKY_DUAL_CRIMSON = 3;

    private SkyLunarCalibration() {
    }

    public static LunarBodySpec computeSpec(byte skyMode, float skyScale) {
        float scaleBoost = skyScale > 1.0f ? Math.min(2.2f, skyScale * 0.78f) : 1.0f;
        return switch (skyMode) {
            case SKY_CRIMSON -> new LunarBodySpec(
                    true,
                    20.0f * 1.10f * scaleBoost,
                    1.0f,
                    0.24f,
                    0.20f,
                    false,
                    0.0f,
                    0.0f,
                    0.0f,
                    1.0f,
                    1.0f,
                    1.0f,
                    1.0f
            );
            case SKY_DUAL -> new LunarBodySpec(
                    true,
                    20.0f * scaleBoost,
                    0.94f,
                    0.97f,
                    1.0f,
                    true,
                    13.5f * scaleBoost,
                    14.0f,
                    -16.0f,
                    0.76f,
                    0.85f,
                    1.0f,
                    0.90f
            );
            case SKY_DUAL_CRIMSON -> new LunarBodySpec(
                    true,
                    22.0f * scaleBoost,
                    1.0f,
                    0.20f,
                    0.16f,
                    true,
                    14.5f * scaleBoost,
                    14.5f,
                    -16.5f,
                    0.95f,
                    0.34f,
                    0.20f,
                    0.92f
            );
            default -> {
                if (skyScale > 1.01f) {
                    float warpedScale = Math.min(2.6f, skyScale);
                    yield new LunarBodySpec(
                            true,
                            20.0f * warpedScale,
                            0.94f,
                            0.96f,
                            1.0f,
                            false,
                            0.0f,
                            0.0f,
                            0.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f
                    );
                }
                yield new LunarBodySpec(
                        false,
                        20.0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        false,
                        0.0f,
                        0.0f,
                        0.0f,
                        1.0f,
                        1.0f,
                        1.0f,
                        1.0f
                );
            }
        };
    }

    public static Vector3fc adjustSkyDiscColor(Vector3fc baseSkyColor, byte skyMode) {
        if (baseSkyColor == null) {
            return null;
        }
        if (skyMode != SKY_CRIMSON && skyMode != SKY_DUAL_CRIMSON) {
            return baseSkyColor;
        }
        // Only apply subtle crimson atmosphere wash when sky is dark/nocturnal.
        if (baseSkyColor.lengthSquared() >= 0.25f) {
            return baseSkyColor;
        }
        float r = Math.min(1.0f, baseSkyColor.x() * 1.45f + 0.048f);
        float g = Math.max(0.0f, baseSkyColor.y() * 0.55f);
        float b = Math.max(0.0f, baseSkyColor.z() * 0.55f);
        return new Vector3f(r, g, b);
    }

    public record LunarBodySpec(
            boolean customActive,
            float primarySize,
            float primaryR,
            float primaryG,
            float primaryB,
            boolean hasSecondary,
            float secondarySize,
            float secondaryPitchOffsetDeg,
            float secondaryRollOffsetDeg,
            float secondaryR,
            float secondaryG,
            float secondaryB,
            float secondaryAlphaScale
    ) {
    }
}
