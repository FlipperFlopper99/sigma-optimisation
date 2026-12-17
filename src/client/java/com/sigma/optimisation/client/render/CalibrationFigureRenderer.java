package com.sigma.optimisation.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.entity.CalibrationFigureEntity;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.HumanoidMobRenderer;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;

/**
 * Client renderer for CalibrationFigureEntity supporting classic and distorted
 * calibration models with fullbright emissive eye pass.
 */
public class CalibrationFigureRenderer
        extends HumanoidMobRenderer<CalibrationFigureEntity, CalibrationFigureRenderState, HumanoidModel<CalibrationFigureRenderState>> {

    public static final Identifier MODEL_A_TEX =
            SigmaOptimisationMod.id("textures/entity/calib_model_a.png");
    public static final Identifier MODEL_A_EMISSIVE_TEX =
            SigmaOptimisationMod.id("textures/entity/calib_model_a_emissive.png");
    public static final Identifier MODEL_B_TEX =
            SigmaOptimisationMod.id("textures/entity/calib_model_b.png");
    public static final Identifier MODEL_B_EMISSIVE_TEX =
            SigmaOptimisationMod.id("textures/entity/calib_model_b_emissive.png");

    public CalibrationFigureRenderer(EntityRendererProvider.Context context) {
        super(context, new HumanoidModel<>(context.bakeLayer(ModelLayers.PLAYER)), 0.5f);
        this.addLayer(new EmissiveEyeLayer(this));
    }

    @Override
    public CalibrationFigureRenderState createRenderState() {
        return new CalibrationFigureRenderState();
    }

    @Override
    public void extractRenderState(
            CalibrationFigureEntity entity,
            CalibrationFigureRenderState state,
            float partialTick
    ) {
        super.extractRenderState(entity, state, partialTick);
        state.distortedVariant = entity.isGlitchedMode();
        state.distortionIntensity = entity.getGlitchIntensity();
        state.emissiveEyes = entity.hasGlowingEyes();
        state.nameTag = null;
    }

    @Override
    public Identifier getTextureLocation(CalibrationFigureRenderState state) {
        return state.distortedVariant ? MODEL_B_TEX : MODEL_A_TEX;
    }

    @Override
    protected void scale(CalibrationFigureRenderState state, PoseStack poseStack) {
        poseStack.scale(0.9375f, 0.9375f, 0.9375f);
    }

    @Override
    protected void setupRotations(
            CalibrationFigureRenderState state,
            PoseStack poseStack,
            float bodyRot,
            float scale
    ) {
        if (state.distortedVariant) {
            float strength = Math.max(0.25f, state.distortionIntensity);
            float t = state.ageInTicks * 2.75f;
            float jitterX = Mth.sin(t * 7.3f) * 0.045f * strength;
            float jitterZ = Mth.cos(t * 9.1f) * 0.045f * strength;
            float tiltDeg = Mth.sin(t * 5.9f) * 4.0f * strength;
            poseStack.translate(jitterX, 0.0f, jitterZ);
            poseStack.rotateDegrees(Axis.ZP, tiltDeg);
        }
        super.setupRotations(state, poseStack, bodyRot, scale);
    }

    private static final class EmissiveEyeLayer
            extends RenderLayer<CalibrationFigureRenderState, HumanoidModel<CalibrationFigureRenderState>> {

        EmissiveEyeLayer(CalibrationFigureRenderer parent) {
            super(parent);
        }

        @Override
        public void submit(
                PoseStack poseStack,
                SubmitNodeCollector collector,
                int packedLight,
                CalibrationFigureRenderState state,
                float yRot,
                float xRot
        ) {
            if (!state.emissiveEyes || state.isInvisible) {
                return;
            }
            Identifier tex = state.distortedVariant ? MODEL_B_EMISSIVE_TEX : MODEL_A_EMISSIVE_TEX;
            collector.order(1).submitModel(
                    this.getParentModel(),
                    state,
                    poseStack,
                    RenderTypes.eyes(tex),
                    LightCoordsUtil.FULL_BRIGHT,
                    OverlayTexture.NO_OVERLAY,
                    state.outlineColor
            );
        }
    }
}
