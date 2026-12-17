package com.sigma.optimisation.client.hud;

import com.sigma.optimisation.network.SigmaPayloads;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Thread-safe client state holder for display calibration, vignette pacing,
 * and transient frame-pacing cues received from the server.
 */
public final class ClientCalibrationState {
    private static final int MAX_TRANSIENT_CUES = 32;

    private static volatile ProxyRenderState proxyState = ProxyRenderState.INACTIVE;
    private static volatile EdgeVignetteState edgeVignetteState = EdgeVignetteState.INACTIVE;
    private static volatile DisplayLutState displayLutState = DisplayLutState.DEFAULT;
    private static volatile AudioPulseState audioPulseState = AudioPulseState.INACTIVE;
    private static volatile String pendingExitReason = "";
    private static final List<TransientCue> transientCues = Collections.synchronizedList(new ArrayList<>());

    private ClientCalibrationState() {
    }

    public static void updateProxyRender(SigmaPayloads.LongRangeSightingPayload payload) {
        if (!payload.active()) {
            proxyState = ProxyRenderState.INACTIVE;
            return;
        }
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
        if (!payload.active()) {
            edgeVignetteState = EdgeVignetteState.INACTIVE;
            return;
        }
        edgeVignetteState = new EdgeVignetteState(
                true,
                payload.redVignetteIntensity(),
                payload.staticNoiseIntensity(),
                payload.fovMultiplier(),
                payload.hideHud(),
                payload.durationTicks()
        );
    }

    public static void updateDisplayLut(SigmaPayloads.CorruptionStatePayload payload) {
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
        audioPulseState = new AudioPulseState(
                true,
                payload.startFreqHz(),
                payload.endFreqHz(),
                payload.durationMs(),
                payload.gainScale(),
                payload.maxBrightnessFlash(),
                payload.variant()
        );
    }

    public static void recordExitNotice(String reason) {
        pendingExitReason = reason != null ? reason : "";
    }

    public static void resetAll() {
        proxyState = ProxyRenderState.INACTIVE;
        edgeVignetteState = EdgeVignetteState.INACTIVE;
        displayLutState = DisplayLutState.DEFAULT;
        audioPulseState = AudioPulseState.INACTIVE;
        pendingExitReason = "";
        transientCues.clear();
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
