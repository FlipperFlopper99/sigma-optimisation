package com.sigma.optimisation.client.render;

/**
 * Duck interface mixed into AvatarRenderState to carry per-frame head-pose calibration roll.
 */
public interface AvatarPoseStateExtension {
    void sigma$setHeadCalibration(boolean active, float rollRad);

    boolean sigma$isHeadCalibrationActive();

    float sigma$getHeadCalibrationRoll();
}
