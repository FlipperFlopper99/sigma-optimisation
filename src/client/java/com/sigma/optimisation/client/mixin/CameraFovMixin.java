package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import net.minecraft.client.Camera;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies active FOV calibration scaling inside MC 26.3's Camera#calculateFov pipeline.
 */
@Mixin(Camera.class)
public abstract class CameraFovMixin {
    @Shadow
    private boolean isPanoramicMode;

    @Inject(method = "calculateFov(F)F", at = @At("RETURN"), cancellable = true)
    private void sigma$applyCalibrationFov(float partialTicks, CallbackInfoReturnable<Float> cir) {
        if (this.isPanoramicMode) {
            return;
        }
        float multiplier = ClientCalibrationState.getEffectiveFovMultiplier();
        if (Math.abs(multiplier - 1.0f) > 1.0e-4f) {
            float adjusted = Mth.clamp(cir.getReturnValueF() * multiplier, 20.0f, 150.0f);
            cir.setReturnValue(adjusted);
        }
    }
}
