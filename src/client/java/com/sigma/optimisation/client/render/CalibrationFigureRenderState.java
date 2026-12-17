package com.sigma.optimisation.client.render;

import net.minecraft.client.renderer.entity.state.HumanoidRenderState;

/**
 * Render state snapshot for CalibrationFigureRenderer holding visual calibration
 * variant flags and emissive mask toggles.
 */
public class CalibrationFigureRenderState extends HumanoidRenderState {
    public boolean distortedVariant;
    public float distortionIntensity;
    public boolean emissiveEyes;
}
