package com.sigma.optimisation.client.hud;

import com.sigma.optimisation.SigmaOptimisationMod;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;

/**
 * Renders full-screen display calibration overlays (edge vignette, grain/scanline
 * overlay, FFM fallback brightness wash, and peak luminance pulse mask).
 */
public final class ClientOverlayRenderer {
    public static final Identifier VIGNETTE_TEXTURE =
            SigmaOptimisationMod.id("textures/gui/frame_vignette_a.png");
    public static final Identifier NOISE_TEXTURE =
            SigmaOptimisationMod.id("textures/gui/overlay_noise_01.png");
    public static final Identifier FLASH_MASK_TEXTURE =
            SigmaOptimisationMod.id("textures/gui/lut_calib_01.png");

    private static final int TEXTURE_SIZE = 256;

    private ClientOverlayRenderer() {
    }

    public static void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        if (graphics == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }

        int width = graphics.guiWidth();
        int height = graphics.guiHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        long nowMillis = Util.getMillis();

        // 1. Fallback brightness darkening / brightening when FFM native display access is unavailable
        float darkenAlpha = ClientCalibrationState.getFallbackDarkenAlpha();
        if (darkenAlpha > 0.005f) {
            int alpha = clampAlphaByte(darkenAlpha);
            graphics.fill(0, 0, width, height, alpha << 24);
        }
        float brightenAlpha = ClientCalibrationState.getFallbackBrightenAlpha();
        if (brightenAlpha > 0.005f) {
            int alpha = clampAlphaByte(brightenAlpha);
            graphics.fill(0, 0, width, height, (alpha << 24) | 0xFFFFFF);
        }

        // 2. Red edge vignette (pulsing crimson edge border)
        float redIntensity = ClientCalibrationState.getRedVignetteAlpha();
        if (redIntensity > 0.005f) {
            float pulse = 0.85f + 0.15f * Mth.sin((float) (nowMillis / 170.0));
            float effectiveRed = Math.min(1.0f, redIntensity * pulse);
            int vignetteColor = (clampAlphaByte(effectiveRed * 0.82f) << 24) | 0xB80810;
            graphics.blit(
                    RenderPipelines.GUI_TEXTURED,
                    VIGNETTE_TEXTURE,
                    0,
                    0,
                    0.0f,
                    0.0f,
                    width,
                    height,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    vignetteColor
            );

            int borderThickness = Math.max(8, Math.round(Math.min(width, height) * 0.032f));
            int borderColor = (clampAlphaByte(effectiveRed * 0.42f) << 24) | 0x9E0006;
            graphics.fill(0, 0, width, borderThickness, borderColor);
            graphics.fill(0, height - borderThickness, width, height, borderColor);
            graphics.fill(0, borderThickness, borderThickness, height - borderThickness, borderColor);
            graphics.fill(width - borderThickness, borderThickness, width, height - borderThickness, borderColor);
        }

        // 3. Static grain & scanline overlay (chase / plane transition vignette)
        float noiseIntensity = ClientCalibrationState.getStaticNoiseAlpha();
        if (noiseIntensity > 0.005f) {
            int edgeTunnelColor = (clampAlphaByte(noiseIntensity * 0.58f) << 24) | 0x050507;
            graphics.blit(
                    RenderPipelines.GUI_TEXTURED,
                    VIGNETTE_TEXTURE,
                    0,
                    0,
                    0.0f,
                    0.0f,
                    width,
                    height,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    edgeTunnelColor
            );

            float uJitter = (float) ((nowMillis / 33L * 29L) % 64L);
            float vJitter = (float) ((nowMillis / 41L * 19L) % 64L);
            int grainColor = (clampAlphaByte(noiseIntensity * 0.48f) << 24) | 0xD8D8DF;
            graphics.blit(
                    RenderPipelines.GUI_TEXTURED,
                    NOISE_TEXTURE,
                    0,
                    0,
                    uJitter,
                    vJitter,
                    width,
                    height,
                    192,
                    192,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    grainColor
            );

            int scanAlpha = clampAlphaByte(noiseIntensity * 0.16f);
            if (scanAlpha > 0) {
                int scanColor = (scanAlpha << 24) | 0x08080A;
                int offset = (int) ((nowMillis / 50L) % 6L);
                for (int y = offset; y < height; y += 6) {
                    graphics.fill(0, y, width, y + 1, scanColor);
                }
            }
        }

        // 4. Peak luminance pulse & centered contrast mask
        float flashIntensity = ClientCalibrationState.getFlashIntensity();
        if (flashIntensity > 0.005f) {
            int washAlpha = clampAlphaByte(flashIntensity * 0.94f);
            graphics.fill(0, 0, width, height, (washAlpha << 24) | 0xFFFFFF);

            int maskSize = Math.max(64, Math.round(Math.min(width, height) * 0.72f));
            int maskX = (width - maskSize) / 2;
            int maskY = (height - maskSize) / 2;
            int maskAlpha = clampAlphaByte(Math.min(1.0f, flashIntensity * 1.15f));
            int maskTint = (maskAlpha << 24) | 0xFFFFFF;
            graphics.blit(
                    RenderPipelines.GUI_TEXTURED,
                    FLASH_MASK_TEXTURE,
                    maskX,
                    maskY,
                    0.0f,
                    0.0f,
                    maskSize,
                    maskSize,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    TEXTURE_SIZE,
                    maskTint
            );
        }
    }

    private static int clampAlphaByte(float alpha0To1) {
        return Math.max(0, Math.min(255, Math.round(alpha0To1 * 255.0f)));
    }
}
