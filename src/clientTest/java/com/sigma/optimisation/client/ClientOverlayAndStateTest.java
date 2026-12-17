package com.sigma.optimisation.client;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.network.SigmaPayloads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientOverlayAndStateTest {

    @AfterEach
    void resetCalibrationState() {
        ClientCalibrationState.resetAll();
    }

    @Test
    void chaseOverlayTicksDownAndClearsFovVignetteAndHudSuppression() {
        ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                true, 0.80f, 0.55f, 0.85f, true, 5
        ));
        assertEquals(0.80f, ClientCalibrationState.getRedVignetteAlpha(), 1e-4f);
        assertEquals(0.55f, ClientCalibrationState.getStaticNoiseAlpha(), 1e-4f);
        assertEquals(0.85f, ClientCalibrationState.getEffectiveFovMultiplier(), 1e-4f);
        assertTrue(ClientCalibrationState.isHudSuppressed());

        for (int i = 0; i < 4; i++) {
            ClientCalibrationState.tick(1_000L + i * 50L);
            assertTrue(ClientCalibrationState.getEdgeVignetteState().active());
            assertTrue(ClientCalibrationState.isHudSuppressed());
        }

        // 5th tick completes duration and restores clean state.
        ClientCalibrationState.tick(1_250L);
        assertFalse(ClientCalibrationState.getEdgeVignetteState().active());
        assertEquals(0.0f, ClientCalibrationState.getRedVignetteAlpha(), 1e-4f);
        assertEquals(0.0f, ClientCalibrationState.getStaticNoiseAlpha(), 1e-4f);
        assertEquals(1.0f, ClientCalibrationState.getEffectiveFovMultiplier(), 1e-4f);
        assertFalse(ClientCalibrationState.isHudSuppressed());
    }

    @Test
    void fovMultiplierIsSafelyClampedWithinBounds() {
        ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                true, 0.5f, 0.0f, 0.05f, false, 20
        ));
        assertEquals(ClientCalibrationState.MIN_FOV_MULTIPLIER, ClientCalibrationState.getEffectiveFovMultiplier(), 1e-4f);

        ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                true, 0.5f, 0.0f, 3.50f, false, 20
        ));
        assertEquals(ClientCalibrationState.MAX_FOV_MULTIPLIER, ClientCalibrationState.getEffectiveFovMultiplier(), 1e-4f);
    }

    @Test
    void brightnessFlashEnvelopeDecaysAndTransientCuesExpire() {
        long start = 10_000L;
        ClientCalibrationState.recordAudioPulse(new SigmaPayloads.SawtoothFlashPayload(
                250.0f, 350.0f, 500, 1.0f, true, (byte) 0
        ), start);
        assertEquals(1.0f, ClientCalibrationState.getFlashIntensity(start), 1e-4f);
        float mid = ClientCalibrationState.getFlashIntensity(start + 250L);
        assertTrue(mid > 0.30f && mid < 0.85f, "Unexpected mid flash intensity: " + mid);
        assertEquals(0.0f, ClientCalibrationState.getFlashIntensity(start + 500L), 1e-4f);

        ClientCalibrationState.applyTransientCue(new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_TORCH,
                1, 64, 1, UUID.randomUUID(), "", 3
        ));
        assertEquals(1, ClientCalibrationState.getTransientCuesSnapshot().size());
        ClientCalibrationState.tick(start + 100L);
        ClientCalibrationState.tick(start + 200L);
        assertEquals(1, ClientCalibrationState.getTransientCuesSnapshot().size());
        ClientCalibrationState.tick(start + 550L);
        assertTrue(ClientCalibrationState.getTransientCuesSnapshot().isEmpty());
        assertFalse(ClientCalibrationState.getAudioPulseState().active());
    }

    @Test
    void resetAllImmediatelyClearsAllOverlaysFovHudHideAndFallbackBrightness() {
        ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                true, 0.90f, 0.60f, 0.75f, true, 100
        ));
        ClientCalibrationState.recordAudioPulse(new SigmaPayloads.SawtoothFlashPayload(
                250.0f, 350.0f, 950, 1.0f, true, (byte) 0
        ), 5_000L);
        ClientCalibrationState.setFallbackBrightness(0.10f, 0.85f);
        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                true, 7, 10.0, 64.0, 10.0, 0.0f, 0.0f, (byte) 0, 100
        ));

        ClientCalibrationState.resetAll();

        assertFalse(ClientCalibrationState.getEdgeVignetteState().active());
        assertEquals(0.0f, ClientCalibrationState.getRedVignetteAlpha(), 1e-4f);
        assertEquals(0.0f, ClientCalibrationState.getStaticNoiseAlpha(), 1e-4f);
        assertEquals(1.0f, ClientCalibrationState.getEffectiveFovMultiplier(), 1e-4f);
        assertFalse(ClientCalibrationState.isHudSuppressed());
        assertEquals(0.0f, ClientCalibrationState.getFlashIntensity(5_100L), 1e-4f);
        assertFalse(ClientCalibrationState.isFallbackBrightnessActive());
        assertFalse(ClientCalibrationState.getProxyState().active());
    }
}
