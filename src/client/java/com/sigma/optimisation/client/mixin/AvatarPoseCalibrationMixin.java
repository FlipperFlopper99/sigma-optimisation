package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.AvatarPoseStateExtension;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies client-local unclamped avatar head orientation overrides when a transient
 * head-pose cue targets a remote player avatar.
 */
@Mixin(AvatarRenderer.class)
public abstract class AvatarPoseCalibrationMixin {
    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/Avatar;Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;F)V",
            at = @At("RETURN")
    )
    private void sigma$applyHeadPoseCalibration(
            Avatar entity,
            AvatarRenderState state,
            float partialTick,
            CallbackInfo ci
    ) {
        if (!(state instanceof AvatarPoseStateExtension ext)) {
            return;
        }
        ClientCalibrationState.HeadPoseCue cue = entity != null
                ? ClientCalibrationState.getActiveHeadPoseCue(entity.getUUID())
                : null;
        Minecraft mc = Minecraft.getInstance();
        if (cue == null || mc.player == null || entity == mc.player) {
            ext.sigma$setHeadCalibration(false, 0.0f);
            return;
        }

        Vec3 subjectEye = entity.getEyePosition(partialTick);
        Vec3 viewerEye = mc.player.getEyePosition(partialTick);
        ClientCalibrationState.HeadPoseAngles angles = ClientCalibrationState.computeHeadLockAngles(
                subjectEye.x,
                subjectEye.y,
                subjectEye.z,
                state.bodyRot,
                viewerEye.x,
                viewerEye.y,
                viewerEye.z,
                state.ageInTicks,
                cue.rollSign()
        );
        state.yRot = angles.relYawDeg();
        state.xRot = angles.pitchDeg();
        ext.sigma$setHeadCalibration(true, angles.rollRad());
    }
}
