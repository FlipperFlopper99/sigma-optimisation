package com.sigma.optimisation.client.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.sigma.optimisation.SigmaOptimisationMod;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Phase 0.2 Renderpearl post-effect and HUD vignette probe.
 * Exercises GameRenderer.END_OF_FRAME_POST_EFFECT (MC 26.3 Shaderc -> Metal/GLSL/Vulkan path)
 * plus a zero-shader HudElementRegistry fallback vignette.
 */
public final class Phase0ShaderProbe {
    public enum Mode {
        OFF,
        POST_EFFECT,
        HUD_FALLBACK
    }

    public static final Identifier LUT_CALIB_ID = SigmaOptimisationMod.id("lut_calib");
    private static final Identifier DEFAULT_END_OF_FRAME = GameRenderer.END_OF_FRAME_POST_EFFECT;
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");

    private static volatile Mode mode = Mode.OFF;

    private Phase0ShaderProbe() {
    }

    public static void register() {
        HudElementRegistry.addLast(
                SigmaOptimisationMod.id("calib_vignette"),
                Phase0ShaderProbe::renderHudFallback
        );
    }

    public static void setMode(Mode nextMode) {
        mode = nextMode;
        GameRenderer.END_OF_FRAME_POST_EFFECT =
                (nextMode == Mode.POST_EFFECT) ? LUT_CALIB_ID : DEFAULT_END_OF_FRAME;

        Minecraft mc = Minecraft.getInstance();
        RenderTarget target = mc.gameRenderer != null ? mc.gameRenderer.mainRenderTarget() : null;
        if (target != null) {
            LOGGER.info(
                    "[SigmaOptimisation] Refreshing display LUT mode={} target={}x{}",
                    nextMode,
                    target.width,
                    target.height
            );
        } else {
            LOGGER.info("[SigmaOptimisation] Refreshing display LUT mode={}", nextMode);
        }
    }

    public static Mode getMode() {
        return mode;
    }

    private static void renderHudFallback(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        if (mode != Mode.HUD_FALLBACK) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        int width = graphics.guiWidth();
        int height = graphics.guiHeight();
        float pulse = 0.55f + 0.45f * Mth.sin((float) (Util.getMillis() / 280.0));
        int alpha = Math.round(90.0f * pulse) & 0xFF;
        int edgeColor = (alpha << 24) | 0x7A0000;
        int border = 14;

        graphics.fill(0, 0, width, border, edgeColor);
        graphics.fill(0, height - border, width, height, edgeColor);
        graphics.fill(0, border, border, height - border, edgeColor);
        graphics.fill(width - border, border, width, height - border, edgeColor);
    }
}
