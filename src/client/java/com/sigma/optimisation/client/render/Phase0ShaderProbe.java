package com.sigma.optimisation.client.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Renderpearl post-effect and HUD vignette calibration helper.
 * Drives GameRenderer.END_OF_FRAME_POST_EFFECT across low/medium/high LUT
 * profiles (MC 26.3 Shaderc -> Metal/GLSL/Vulkan path) plus a zero-shader HUD fallback.
 */
public final class Phase0ShaderProbe {
    public enum Mode {
        OFF,
        POST_EFFECT,
        HUD_FALLBACK
    }

    public static final Identifier LUT_CALIB_LOW_ID = SigmaOptimisationMod.id("lut_calib_low");
    public static final Identifier LUT_CALIB_ID = SigmaOptimisationMod.id("lut_calib");
    public static final Identifier LUT_CALIB_HIGH_ID = SigmaOptimisationMod.id("lut_calib_high");
    public static final Identifier DEFAULT_END_OF_FRAME = Identifier.withDefaultNamespace("end_of_frame");
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");

    private static volatile Mode mode = Mode.OFF;
    private static volatile Mode manualMode = Mode.OFF;

    private Phase0ShaderProbe() {
    }

    public static void register() {
        // Rendered via HudCalibrationMixin so HUD suppression never hides or double-draws calibration overlays.
    }

    public static Identifier selectPostEffectForContrast(float contrastIntensity) {
        if (Float.isNaN(contrastIntensity) || contrastIntensity <= 0.02f) {
            return DEFAULT_END_OF_FRAME;
        }
        if (contrastIntensity <= 0.38f) {
            return LUT_CALIB_LOW_ID;
        }
        if (contrastIntensity <= 0.70f) {
            return LUT_CALIB_ID;
        }
        return LUT_CALIB_HIGH_ID;
    }

    public static void syncWithCalibrationState(float contrastIntensity) {
        if (manualMode != Mode.OFF) {
            return;
        }
        Identifier selected = selectPostEffectForContrast(contrastIntensity);
        mode = selected.equals(DEFAULT_END_OF_FRAME) ? Mode.OFF : Mode.POST_EFFECT;
        GameRenderer.END_OF_FRAME_POST_EFFECT = selected;
    }

    public static void setMode(Mode nextMode) {
        Mode resolved = nextMode != null ? nextMode : Mode.OFF;
        manualMode = resolved;
        mode = resolved;
        GameRenderer.END_OF_FRAME_POST_EFFECT =
                (resolved == Mode.POST_EFFECT) ? LUT_CALIB_ID : DEFAULT_END_OF_FRAME;

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer != null ? mc.gameRenderer.mainRenderTarget() : null;
        if (target != null) {
            LOGGER.info(
                    "[SigmaOptimisation] Refreshing display LUT mode={} target={}x{}",
                    resolved,
                    target.width,
                    target.height
            );
        } else {
            LOGGER.info("[SigmaOptimisation] Refreshing display LUT mode={}", resolved);
        }
    }

    public static Mode getMode() {
        return mode;
    }

    public static void renderHudFallbackIfActive(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || graphics == null) {
            return;
        }
        float contrast = ClientCalibrationState.getDisplayLutState().contrastIntensity();
        boolean postActiveNotApplied = false;
        if (mode == Mode.POST_EFFECT && contrast > 0.02f && mc.gameRenderer != null) {
            List<Identifier> applied = mc.gameRenderer.getAppliedPostEffects();
            Identifier expected = GameRenderer.END_OF_FRAME_POST_EFFECT;
            postActiveNotApplied = expected != null && !expected.equals(DEFAULT_END_OF_FRAME) && !applied.contains(expected);
        }
        if (mode != Mode.HUD_FALLBACK && !postActiveNotApplied) {
            return;
        }

        float intensity = mode == Mode.HUD_FALLBACK && contrast <= 0.02f ? 0.55f : Math.max(0.25f, Math.min(1.0f, contrast));
        int width = graphics.guiWidth();
        int height = graphics.guiHeight();
        float pulse = 0.55f + 0.45f * Mth.sin((float) (Util.getMillis() / 280.0));
        int alpha = Math.round(95.0f * intensity * pulse) & 0xFF;
        int edgeColor = (alpha << 24) | 0x7A0000;
        int border = 14;

        graphics.fill(0, 0, width, border, edgeColor);
        graphics.fill(0, height - border, width, height, edgeColor);
        graphics.fill(0, border, border, height - border, edgeColor);
        graphics.fill(width - border, border, width, height - border, edgeColor);

        int scanAlpha = Math.max(0, Math.min(48, Math.round(28.0f * intensity)));
        if (scanAlpha > 0) {
            int scanColor = (scanAlpha << 24) | 0x160404;
            int offset = (int) ((Util.getMillis() / 70L) % 8L);
            for (int y = offset; y < height; y += 8) {
                graphics.fill(0, y, width, y + 1, scanColor);
            }
        }
    }
}
