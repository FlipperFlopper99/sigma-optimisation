package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.hud.ClientOverlayRenderer;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla/Fabric HUD elements cleanly during active overlay pacing without
 * mutating Hud.isHidden, and guarantees calibration overlays render above HUD/F1 state.
 */
@Mixin(Hud.class)
public abstract class HudCalibrationMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(
            method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$suppressHudWhenCalibrating(
            GuiGraphicsExtractor graphics,
            DeltaTracker deltaTracker,
            CallbackInfo ci
    ) {
        if (this.minecraft.gui.screen() instanceof LevelLoadingScreen) {
            return;
        }
        if (ClientCalibrationState.isHudSuppressed()) {
            this.minecraft.gameRenderer.gameRenderState().guiRenderState.isHudHidden = true;
            graphics.nextStratum();
            ClientOverlayRenderer.render(graphics, deltaTracker);
            Phase0ShaderProbe.renderHudFallbackIfActive(graphics, deltaTracker);
            ci.cancel();
        }
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V",
            at = @At("RETURN")
    )
    private void sigma$renderOverlaysOnReturn(
            GuiGraphicsExtractor graphics,
            DeltaTracker deltaTracker,
            CallbackInfo ci
    ) {
        if (this.minecraft.gui.screen() instanceof LevelLoadingScreen) {
            return;
        }
        if (!ClientCalibrationState.isHudSuppressed()) {
            graphics.nextStratum();
            ClientOverlayRenderer.render(graphics, deltaTracker);
            Phase0ShaderProbe.renderHudFallbackIfActive(graphics, deltaTracker);
        }
    }
}
