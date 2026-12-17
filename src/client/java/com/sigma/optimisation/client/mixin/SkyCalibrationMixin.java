package com.sigma.optimisation.client.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.SkyLunarCalibration;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.world.level.MoonPhase;
import org.joml.Matrix4f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

/**
 * Customizes lunar body rendering and nocturnal sky tinting in MC 26.3's Renderpearl
 * SkyRenderer pipeline according to synchronized display LUT sky mode.
 */
@Mixin(SkyRenderer.class)
public abstract class SkyCalibrationMixin {
    @Shadow
    @Final
    private RenderSystem.AutoStorageIndexBuffer quadIndices;

    @Shadow
    @Final
    private GpuBuffer moonBuffer;

    @Shadow
    private Matrix4f applyCelestialBodyTransform(PoseStack poseStack, float distance, float size) {
        throw new AssertionError();
    }

    @Shadow
    private void drawCelestialBody(
            Supplier<String> debugName,
            RenderPass renderPass,
            GpuBufferSlice transformSlice,
            GpuBuffer indexBuffer,
            GpuBuffer vertexBuffer,
            int indexOffset
    ) {
        throw new AssertionError();
    }

    @ModifyVariable(
            method = "renderSkyDisc(Lcom/mojang/renderpearl/api/commands/RenderPass;Lorg/joml/Vector3fc;)V",
            at = @At("HEAD"),
            argsOnly = true
    )
    private Vector3fc sigma$adjustNocturnalSkyDisc(Vector3fc skyColor) {
        ClientCalibrationState.DisplayLutState lut = ClientCalibrationState.getDisplayLutState();
        return SkyLunarCalibration.adjustSkyDiscColor(skyColor, lut.skyMode());
    }

    @Inject(
            method = "renderMoon(Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/world/level/MoonPhase;FLcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$renderCustomLunarBodies(
            RenderPass renderPass,
            MoonPhase moonPhase,
            float rainBrightness,
            PoseStack poseStack,
            CallbackInfo ci
    ) {
        ClientCalibrationState.DisplayLutState lut = ClientCalibrationState.getDisplayLutState();
        SkyLunarCalibration.LunarBodySpec spec = SkyLunarCalibration.computeSpec(lut.skyMode(), lut.skyScale());
        if (!spec.customActive()) {
            return;
        }

        int indexOffset = moonPhase.index() * 4;
        GpuBuffer indexBuf = this.quadIndices.getBuffer(6);

        Matrix4f primaryTransform = this.applyCelestialBodyTransform(poseStack, 100.0f, spec.primarySize());
        GpuBufferSlice primarySlice = RenderSystem.getDynamicUniforms().writeTransform(
                primaryTransform,
                new Vector4f(spec.primaryR(), spec.primaryG(), spec.primaryB(), rainBrightness)
        );
        this.drawCelestialBody(
                () -> "sigma_lunar_primary",
                renderPass,
                primarySlice,
                indexBuf,
                this.moonBuffer,
                indexOffset
        );

        if (spec.hasSecondary()) {
            poseStack.pushPose();
            poseStack.rotateDegrees(Axis.XP, spec.secondaryPitchOffsetDeg());
            poseStack.rotateDegrees(Axis.ZP, spec.secondaryRollOffsetDeg());
            Matrix4f secondaryTransform = this.applyCelestialBodyTransform(poseStack, 100.0f, spec.secondarySize());
            poseStack.popPose();

            GpuBufferSlice secondarySlice = RenderSystem.getDynamicUniforms().writeTransform(
                    secondaryTransform,
                    new Vector4f(
                            spec.secondaryR(),
                            spec.secondaryG(),
                            spec.secondaryB(),
                            rainBrightness * spec.secondaryAlphaScale()
                    )
            );
            this.drawCelestialBody(
                    () -> "sigma_lunar_secondary",
                    renderPass,
                    secondarySlice,
                    indexBuf,
                    this.moonBuffer,
                    indexOffset
            );
        }

        ci.cancel();
    }
}
