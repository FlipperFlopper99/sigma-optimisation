package com.sigma.optimisation.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies synchronized horizon roll calibration inside GameRenderer#bobHurt so
 * both level projection and first-person viewmodel roll smoothly together.
 */
@Mixin(GameRenderer.class)
public abstract class CameraRollCalibrationMixin {
    @Inject(
            method = "bobHurt(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD")
    )
    private void sigma$applyHorizonRoll(CameraRenderState cameraState, PoseStack poseStack, CallbackInfo ci) {
        float rollDeg = ClientCalibrationState.getEffectiveCameraRollDegrees();
        if (Math.abs(rollDeg) > 1.0e-4f) {
            poseStack.rotateDegrees(Axis.ZP, rollDeg);
        }
    }
}
