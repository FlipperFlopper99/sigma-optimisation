package com.sigma.optimisation.client.hud;

import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe client state holder for display calibration, vignette pacing,
 * fallback display dimming, avatar head-pose calibration, and transient frame-pacing cues.
 */
public final class ClientCalibrationState {
    public static final float MIN_FOV_MULTIPLIER = 0.45f;
    public static final float MAX_FOV_MULTIPLIER = 1.35f;
    private static final int MAX_TRANSIENT_CUES = 32;

    private static volatile ProxyRenderState proxyState = ProxyRenderState.INACTIVE;
    private static volatile EdgeVignetteState edgeVignetteState = EdgeVignetteState.INACTIVE;
    private static volatile DisplayLutState displayLutState = DisplayLutState.DEFAULT;
    private static volatile AudioPulseState audioPulseState = AudioPulseState.INACTIVE;
    private static volatile String pendingExitReason = "";
    private static final List<TransientCue> transientCues = Collections.synchronizedList(new ArrayList<>());
    private static final Map<UUID, HeadPoseCue> headPoseCues = new ConcurrentHashMap<>();

    private static volatile int proxyRemainingTicks = 0;
    private static volatile int edgeRemainingTicks = 0;
    private static volatile long flashStartEpochMs = 0L;
    private static volatile long flashEndEpochMs = 0L;

    private static volatile float fallbackBrightnessTarget = -1.0f;
    private static volatile float fallbackBrightnessBaseline = 1.0f;

    private ClientCalibrationState() {
    }

    public static void updateProxyRender(SigmaPayloads.LongRangeSightingPayload payload) {
        if (payload == null) {
            proxyState = ProxyRenderState.INACTIVE;
            proxyRemainingTicks = 0;
            return;
        }
        if (!payload.active()) {
            int targetId = payload.sightingId();
            if (targetId <= 0 || proxyState.proxyId() == targetId) {
                proxyState = ProxyRenderState.INACTIVE;
                proxyRemainingTicks = 0;
            }
            return;
        }
        proxyRemainingTicks = payload.durationTicks();
        proxyState = new ProxyRenderState(
                true,
                payload.sightingId(),
                payload.x(),
                payload.y(),
                payload.z(),
                payload.yaw(),
                payload.pitch(),
                payload.variant(),
                payload.durationTicks()
        );
    }

    public static void applyTransientCue(SigmaPayloads.ParanoiaHallucinationPayload payload) {
        if (payload == null) {
            return;
        }
        if (payload.kind() == SigmaPayloads.ParanoiaHallucinationPayload.Kind.CLEAR_ALL) {
            transientCues.clear();
            headPoseCues.clear();
            return;
        }
        if (payload.kind() == SigmaPayloads.ParanoiaHallucinationPayload.Kind.TWISTED_NECK_STARE
                && payload.subjectPlayerUuid() != null
                && !payload.subjectPlayerUuid().equals(new UUID(0L, 0L))) {
            int ticks = Math.max(10, payload.durationTicks());
            float rollSign = (payload.subjectPlayerUuid().getLeastSignificantBits() & 1L) == 0L ? 1.0f : -1.0f;
            headPoseCues.put(payload.subjectPlayerUuid(), new HeadPoseCue(payload.subjectPlayerUuid(), ticks, 0, rollSign));
        }
        synchronized (transientCues) {
            if (transientCues.size() >= MAX_TRANSIENT_CUES) {
                transientCues.remove(0);
            }
            transientCues.add(new TransientCue(
                    payload.kind().name(),
                    payload.blockX(),
                    payload.blockY(),
                    payload.blockZ(),
                    payload.subjectPlayerUuid(),
                    payload.text(),
                    payload.durationTicks()
            ));
        }
    }

    public static void updateEdgeVignette(SigmaPayloads.ChaseOverlayPayload payload) {
        if (payload == null || !payload.active()) {
            edgeVignetteState = EdgeVignetteState.INACTIVE;
            edgeRemainingTicks = 0;
            return;
        }
        float red = clamp01(payload.redVignetteIntensity());
        float noise = clamp01(payload.staticNoiseIntensity());
        float rawFov = payload.fovMultiplier() > 0.0f ? payload.fovMultiplier() : 1.0f;
        float fov = clamp(rawFov, MIN_FOV_MULTIPLIER, MAX_FOV_MULTIPLIER);
        edgeRemainingTicks = payload.durationTicks();
        edgeVignetteState = new EdgeVignetteState(
                true,
                red,
                noise,
                fov,
                payload.hideHud(),
                payload.durationTicks()
        );
    }

    public static void updateDisplayLut(SigmaPayloads.CorruptionStatePayload payload) {
        if (payload == null) {
            return;
        }
        displayLutState = new DisplayLutState(
                payload.actNumber(),
                payload.cameraRollDegrees(),
                payload.itemTextureSwapSeed(),
                payload.deepFryIntensity(),
                payload.moonScale(),
                payload.moonMode()
        );
    }

    public static void recordAudioPulse(SigmaPayloads.SawtoothFlashPayload payload) {
        recordAudioPulse(payload, System.currentTimeMillis());
    }

    public static void recordAudioPulse(SigmaPayloads.SawtoothFlashPayload payload, long nowEpochMs) {
        if (payload == null) {
            return;
        }
        audioPulseState = new AudioPulseState(
                true,
                payload.startFreqHz(),
                payload.endFreqHz(),
                payload.durationMs(),
                payload.gainScale(),
                payload.maxBrightnessFlash(),
                payload.variant()
        );
        if (payload.maxBrightnessFlash()) {
            int clampedMs = Math.max(120, Math.min(4_000, payload.durationMs() > 0 ? payload.durationMs() : 950));
            flashStartEpochMs = nowEpochMs;
            flashEndEpochMs = nowEpochMs + clampedMs;
        } else {
            flashStartEpochMs = 0L;
            flashEndEpochMs = 0L;
        }
    }

    public static void recordExitNotice(String reason) {
        pendingExitReason = reason != null ? reason : "";
    }

    public static void setFallbackBrightness(float target0To1, float baseline0To1) {
        fallbackBrightnessTarget = clamp01(target0To1);
        fallbackBrightnessBaseline = clamp01(baseline0To1);
    }

    public static void clearFallbackBrightness() {
        fallbackBrightnessTarget = -1.0f;
        fallbackBrightnessBaseline = 1.0f;
    }

    public static void tick() {
        tick(System.currentTimeMillis());
    }

    public static void tick(long nowEpochMs) {
        if (edgeVignetteState.active() && edgeRemainingTicks > 0) {
            int next = --edgeRemainingTicks;
            if (next <= 0) {
                edgeVignetteState = EdgeVignetteState.INACTIVE;
                edgeRemainingTicks = 0;
            }
        }
        if (proxyState.active() && proxyRemainingTicks > 0) {
            int next = --proxyRemainingTicks;
            if (next <= 0) {
                proxyState = ProxyRenderState.INACTIVE;
                proxyRemainingTicks = 0;
            }
        }
        if (audioPulseState.active() && flashEndEpochMs > 0L && nowEpochMs >= flashEndEpochMs) {
            audioPulseState = AudioPulseState.INACTIVE;
            flashStartEpochMs = 0L;
            flashEndEpochMs = 0L;
        }
        synchronized (transientCues) {
            for (int i = transientCues.size() - 1; i >= 0; i--) {
                TransientCue cue = transientCues.get(i);
                if (cue.durationTicks() > 0) {
                    int remaining = cue.durationTicks() - 1;
                    if (remaining <= 0) {
                        transientCues.remove(i);
                    } else {
                        transientCues.set(i, new TransientCue(
                                cue.cueKind(),
                                cue.blockX(),
                                cue.blockY(),
                                cue.blockZ(),
                                cue.subjectUuid(),
                                cue.text(),
                                remaining
                        ));
                    }
                }
            }
        }
        if (!headPoseCues.isEmpty()) {
            Iterator<Map.Entry<UUID, HeadPoseCue>> it = headPoseCues.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, HeadPoseCue> entry = it.next();
                HeadPoseCue cur = entry.getValue();
                int nextRemaining = cur.remainingTicks() - 1;
                if (nextRemaining <= 0) {
                    it.remove();
                } else {
                    entry.setValue(new HeadPoseCue(
                            cur.subjectUuid(),
                            nextRemaining,
                            cur.elapsedTicks() + 1,
                            cur.rollSign()
                    ));
                }
            }
        }
    }

    public static void resetAll() {
        proxyState = ProxyRenderState.INACTIVE;
        proxyRemainingTicks = 0;
        edgeVignetteState = EdgeVignetteState.INACTIVE;
        edgeRemainingTicks = 0;
        displayLutState = DisplayLutState.DEFAULT;
        audioPulseState = AudioPulseState.INACTIVE;
        flashStartEpochMs = 0L;
        flashEndEpochMs = 0L;
        pendingExitReason = "";
        transientCues.clear();
        headPoseCues.clear();
        clearFallbackBrightness();
    }

    public static HeadPoseCue getActiveHeadPoseCue(UUID subjectUuid) {
        return subjectUuid != null ? headPoseCues.get(subjectUuid) : null;
    }

    public static boolean isHeadPoseLockActive(UUID subjectUuid) {
        return subjectUuid != null && headPoseCues.containsKey(subjectUuid);
    }

    /**
     * Computes unclamped relative head yaw, pitch, and tilted neck roll (radians)
     * so the subject's head locks directly onto the local viewer regardless of body facing.
     */
    public static HeadPoseAngles computeHeadLockAngles(
            double subjectEyeX,
            double subjectEyeY,
            double subjectEyeZ,
            float subjectBodyRotDeg,
            double viewerEyeX,
            double viewerEyeY,
            double viewerEyeZ,
            float ageTicks,
            float rollSign
    ) {
        double dx = viewerEyeX - subjectEyeX;
        double dy = viewerEyeY - subjectEyeY;
        double dz = viewerEyeZ - subjectEyeZ;
        double horiz = Math.hypot(dx, dz);
        if (horiz < 1.0E-4 && Math.abs(dy) < 1.0E-4) {
            return new HeadPoseAngles(0.0f, 0.0f, 0.0f);
        }
        float worldYawDeg = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float relYawDeg = Mth.wrapDegrees(worldYawDeg - subjectBodyRotDeg);
        float pitchDeg = (float) (-Math.toDegrees(Math.atan2(dy, Math.max(1.0E-4, horiz))));
        pitchDeg = clamp(pitchDeg, -85.0f, 85.0f);

        float sign = rollSign < 0.0f ? -1.0f : 1.0f;
        float twitch = Mth.sin(ageTicks * 1.9f) * 0.045f;
        float rollRad = sign * 0.44f + twitch; // ~25 degrees cocked head + subtle tremor
        return new HeadPoseAngles(relYawDeg, pitchDeg, rollRad);
    }

    public static float getRedVignetteAlpha() {
        EdgeVignetteState state = edgeVignetteState;
        return state.active() ? clamp01(state.primaryEdgeIntensity()) : 0.0f;
    }

    public static float getStaticNoiseAlpha() {
        EdgeVignetteState state = edgeVignetteState;
        return state.active() ? clamp01(state.grainIntensity()) : 0.0f;
    }

    public static float getEffectiveFovMultiplier() {
        EdgeVignetteState state = edgeVignetteState;
        if (!state.active()) {
            return 1.0f;
        }
        return clamp(state.fovScale(), MIN_FOV_MULTIPLIER, MAX_FOV_MULTIPLIER);
    }

    public static boolean isHudSuppressed() {
        EdgeVignetteState state = edgeVignetteState;
        return state.active() && state.suppressHud();
    }

    public static float getFlashIntensity() {
        return getFlashIntensity(System.currentTimeMillis());
    }

    public static float getFlashIntensity(long nowEpochMs) {
        AudioPulseState pulse = audioPulseState;
        long start = flashStartEpochMs;
        long end = flashEndEpochMs;
        if (!pulse.active() || !pulse.fullBrightnessPulse() || end <= start || nowEpochMs >= end) {
            return 0.0f;
        }
        if (nowEpochMs <= start) {
            return 1.0f;
        }
        double progress = (double) (nowEpochMs - start) / (double) (end - start);
        double decayed = Math.pow(Math.max(0.0, 1.0 - progress), 0.75);
        return clamp01((float) decayed);
    }

    public static boolean isFallbackBrightnessActive() {
        return fallbackBrightnessTarget >= 0.0f;
    }

    public static float getFallbackDarkenAlpha() {
        float target = fallbackBrightnessTarget;
        float baseline = fallbackBrightnessBaseline;
        if (target < 0.0f || target >= baseline) {
            return 0.0f;
        }
        float denom = Math.max(0.05f, baseline);
        float deltaRatio = clamp01((baseline - target) / denom);
        return Math.min(0.88f, deltaRatio * 0.88f);
    }

    public static float getFallbackBrightenAlpha() {
        float target = fallbackBrightnessTarget;
        float baseline = fallbackBrightnessBaseline;
        if (target < 0.0f || target <= baseline) {
            return 0.0f;
        }
        if (target >= 0.99f) {
            return 0.85f;
        }
        float denom = Math.max(0.05f, 1.0f - baseline);
        float deltaRatio = clamp01((target - baseline) / denom);
        return Math.min(0.65f, deltaRatio * 0.65f);
    }

    public static ProxyRenderState getProxyState() {
        return proxyState;
    }

    public static EdgeVignetteState getEdgeVignetteState() {
        return edgeVignetteState;
    }

    public static DisplayLutState getDisplayLutState() {
        return displayLutState;
    }

    public static float getEffectiveCameraRollDegrees() {
        return getEffectiveCameraRollDegrees(System.currentTimeMillis());
    }

    public static float getEffectiveCameraRollDegrees(long nowMillis) {
        float base = displayLutState.rollDegrees();
        if (Float.isNaN(base) || Math.abs(base) <= 1.0e-4f) {
            return 0.0f;
        }
        float drift = 0.85f + 0.15f * Mth.sin((float) (nowMillis / 1400.0));
        return clamp(base * drift, -12.0f, 12.0f);
    }

    public static boolean isItemAtlasGlitchActive() {
        return displayLutState.atlasSeed() != 0L;
    }

    public static long getAtlasSeed() {
        return displayLutState.atlasSeed();
    }

    public static AudioPulseState getAudioPulseState() {
        return audioPulseState;
    }

    public static String getPendingExitReason() {
        return pendingExitReason;
    }

    public static List<TransientCue> getTransientCuesSnapshot() {
        synchronized (transientCues) {
            return List.copyOf(transientCues);
        }
    }

    private static float clamp01(float value) {
        if (Float.isNaN(value)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    public record ProxyRenderState(
            boolean active,
            int proxyId,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            byte variant,
            int durationTicks
    ) {
        public static final ProxyRenderState INACTIVE =
                new ProxyRenderState(false, 0, 0.0, 0.0, 0.0, 0.0f, 0.0f, (byte) 0, 0);
    }

    public record TransientCue(
            String cueKind,
            int blockX,
            int blockY,
            int blockZ,
            UUID subjectUuid,
            String text,
            int durationTicks
    ) {
    }

    public record EdgeVignetteState(
            boolean active,
            float primaryEdgeIntensity,
            float grainIntensity,
            float fovScale,
            boolean suppressHud,
            int durationTicks
    ) {
        public static final EdgeVignetteState INACTIVE =
                new EdgeVignetteState(false, 0.0f, 0.0f, 1.0f, false, 0);
    }

    public record DisplayLutState(
            int stageIndex,
            float rollDegrees,
            long atlasSeed,
            float contrastIntensity,
            float skyScale,
            byte skyMode
    ) {
        public static final DisplayLutState DEFAULT =
                new DisplayLutState(1, 0.0f, 0L, 0.0f, 1.0f, (byte) 0);
    }

    public record AudioPulseState(
            boolean active,
            float startFreqHz,
            float endFreqHz,
            int durationMs,
            float gainScale,
            boolean fullBrightnessPulse,
            byte variant
    ) {
        public static final AudioPulseState INACTIVE =
                new AudioPulseState(false, 0.0f, 0.0f, 0, 0.0f, false, (byte) 0);
    }

    public record HeadPoseCue(
            UUID subjectUuid,
            int remainingTicks,
            int elapsedTicks,
            float rollSign
    ) {
    }

    public record HeadPoseAngles(
            float relYawDeg,
            float pitchDeg,
            float rollRad
    ) {
    }
}
