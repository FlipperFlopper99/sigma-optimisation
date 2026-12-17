package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.render.AvatarPoseStateExtension;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies per-frame head roll onto PlayerModel during active client-local head-pose cues.
 */
@Mixin(PlayerModel.class)
public abstract class PlayerModelCalibrationMixin extends HumanoidModel<AvatarRenderState> {
    protected PlayerModelCalibrationMixin(ModelPart root) {
        super(root);
    }

    @Inject(
            method = "setupAnim(Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;)V",
            at = @At("RETURN")
    )
    private void sigma$applyHeadRoll(AvatarRenderState state, CallbackInfo ci) {
        if (state instanceof AvatarPoseStateExtension ext && ext.sigma$isHeadCalibrationActive()) {
            this.head.zRot = ext.sigma$getHeadCalibrationRoll();
        }
    }
}
