package com.sigma.optimisation.client.hud;

import com.sigma.optimisation.network.SigmaPayloads;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Thread-safe client state holder for display calibration, vignette pacing,
 * fallback display dimming, and transient frame-pacing cues received from the server.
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

    private static volatile int proxyRemainingTicks = 0;
    private static volatile int edgeRemainingTicks = 0;
    private static volatile long flashStartEpochMs = 0L;
    private static volatile long flashEndEpochMs = 0L;

    private static volatile float fallbackBrightnessTarget = -1.0f;
    private static volatile float fallbackBrightnessBaseline = 1.0f;

    private ClientCalibrationState() {
    }

    public static void updateProxyRender(SigmaPayloads.LongRangeSightingPayload payload) {
        if (payload == null || !payload.active()) {
            proxyState = ProxyRenderState.INACTIVE;
            proxyRemainingTicks = 0;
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
            return;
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
        clearFallbackBrightness();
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
}
