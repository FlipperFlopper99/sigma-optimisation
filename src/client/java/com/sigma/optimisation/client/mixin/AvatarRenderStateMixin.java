package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.render.AvatarPoseStateExtension;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds client-local head-pose calibration fields onto AvatarRenderState.
 */
@Mixin(AvatarRenderState.class)
public abstract class AvatarRenderStateMixin implements AvatarPoseStateExtension {
    @Unique
    private boolean sigma$headCalibrationActive = false;

    @Unique
    private float sigma$headCalibrationRoll = 0.0f;

    @Override
    public void sigma$setHeadCalibration(boolean active, float rollRad) {
        this.sigma$headCalibrationActive = active;
        this.sigma$headCalibrationRoll = active ? rollRad : 0.0f;
    }

    @Override
    public boolean sigma$isHeadCalibrationActive() {
        return this.sigma$headCalibrationActive;
    }

    @Override
    public float sigma$getHeadCalibrationRoll() {
        return this.sigma$headCalibrationRoll;
    }
}
