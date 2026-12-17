package com.sigma.optimisation.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.EntityModelSet;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Renders the server-synchronized far-plane calibration proxy in world space
 * beyond vanilla entity tracking distances using MC 26.3 LevelRenderEvents.COLLECT_SUBMITS.
 */
public final class FarProxyRenderer {
    private static final double MAX_PROXY_RENDER_DIST_SQ = 512.0 * 512.0;
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private static EntityModelSet cachedModelSet;
    private static HumanoidModel<HumanoidRenderState> cachedModel;
    private static final HumanoidRenderState SHARED_STATE = new HumanoidRenderState();

    private FarProxyRenderer() {
    }

    public static void register() {
        if (REGISTERED.compareAndSet(false, true)) {
            LevelRenderEvents.COLLECT_SUBMITS.register(FarProxyRenderer::onCollectSubmits);
        }
    }

    private static void onCollectSubmits(LevelRenderContext context) {
        ClientCalibrationState.ProxyRenderState proxy = ClientCalibrationState.getProxyState();
        if (proxy == null || !proxy.active()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }

        Vec3 camPos = context.levelState().cameraRenderState.pos;
        if (camPos == null) {
            return;
        }

        double dx = proxy.x() - camPos.x;
        double dy = proxy.y() - camPos.y;
        double dz = proxy.z() - camPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq > MAX_PROXY_RENDER_DIST_SQ || distSq < 0.25) {
            return;
        }

        HumanoidModel<HumanoidRenderState> model = getOrBakeModel(mc);
        if (model == null) {
            return;
        }

        boolean distorted = proxy.variant() == 1;
        float ageTicks = (float) (context.levelState().gameTime % 24_000L) + context.levelState().worldPartialTicks;

        SHARED_STATE.ageInTicks = ageTicks;
        SHARED_STATE.bodyRot = proxy.yaw();
        SHARED_STATE.yRot = 0.0f;
        SHARED_STATE.xRot = proxy.pitch();
        SHARED_STATE.scale = 1.0f;
        SHARED_STATE.ageScale = 1.0f;
        SHARED_STATE.walkAnimationPos = 0.0f;
        SHARED_STATE.walkAnimationSpeed = 0.0f;
        SHARED_STATE.isCrouching = false;

        BlockPos proxyBlock = BlockPos.containing(proxy.x(), proxy.y() + 1.0, proxy.z());
        int packedLight = mc.level.hasChunkAt(proxyBlock)
                ? LightCoordsUtil.getLightCoords(mc.level, proxyBlock)
                : LightCoordsUtil.pack(0, 12);
        SHARED_STATE.lightCoords = packedLight;
        model.setupAnim(SHARED_STATE);

        Identifier bodyTex = distorted
                ? CalibrationFigureRenderer.MODEL_B_TEX
                : CalibrationFigureRenderer.MODEL_A_TEX;
        Identifier eyeTex = distorted
                ? CalibrationFigureRenderer.MODEL_B_EMISSIVE_TEX
                : CalibrationFigureRenderer.MODEL_A_EMISSIVE_TEX;

        PoseStack poseStack = context.poseStack();
        SubmitNodeCollector collector = context.submitNodeCollector();
        poseStack.pushPose();
        poseStack.translate(dx, dy, dz);
        if (distorted) {
            poseStack.translate(
                    Mth.sin(ageTicks * 3.1f) * 0.045f,
                    0.0f,
                    Mth.cos(ageTicks * 3.7f) * 0.045f
            );
        }
        poseStack.rotateDegrees(Axis.YP, 180.0f - proxy.yaw());
        poseStack.scale(-0.9375f, -0.9375f, 0.9375f);
        poseStack.translate(0.0f, -1.501f, 0.0f);

        collector.order(0).submitModel(
                model,
                SHARED_STATE,
                poseStack,
                RenderTypes.entityCutout(bodyTex),
                packedLight,
                OverlayTexture.NO_OVERLAY,
                0
        );
        collector.order(1).submitModel(
                model,
                SHARED_STATE,
                poseStack,
                RenderTypes.eyes(eyeTex),
                LightCoordsUtil.FULL_BRIGHT,
                OverlayTexture.NO_OVERLAY,
                0
        );
        poseStack.popPose();
    }

    private static HumanoidModel<HumanoidRenderState> getOrBakeModel(Minecraft mc) {
        EntityModelSet modelSet = mc.getEntityModels();
        if (modelSet == null) {
            return null;
        }
        if (cachedModel == null || cachedModelSet != modelSet) {
            cachedModel = new HumanoidModel<>(modelSet.bakeLayer(ModelLayers.PLAYER));
            cachedModelSet = modelSet;
        }
        return cachedModel;
    }
}
