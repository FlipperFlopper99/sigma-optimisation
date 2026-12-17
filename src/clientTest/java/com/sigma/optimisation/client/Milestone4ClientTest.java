package com.sigma.optimisation.client;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.ClientTransientBlockManager;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.entity.SignText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone4ClientTest {

    @AfterEach
    void resetState() {
        ClientCalibrationState.resetAll();
    }

    @Test
    void transientSignLinesAlwaysProduceFourSafeLines() {
        List<Component> four = ClientTransientBlockManager.parseSignLines("I see you,\nAlex\nTurn around.\n");
        assertEquals(SignText.LINES, four.size());
        assertEquals("I see you,", four.get(0).getString());
        assertEquals("Alex", four.get(1).getString());
        assertEquals("Turn around.", four.get(2).getString());
        assertEquals("", four.get(3).getString());

        List<Component> empty = ClientTransientBlockManager.parseSignLines(null);
        assertEquals(SignText.LINES, empty.size());
        for (Component c : empty) {
            assertEquals("", c.getString());
        }

        List<Component> clipped = ClientTransientBlockManager.parseSignLines("012345678901234567890123456789");
        assertEquals(24, clipped.get(0).getString().length());
    }

    @Test
    void twistedNeckHeadLockTracksSubjectComputes180BackwardYawAndExpiresCleanly() {
        UUID subject = UUID.randomUUID();
        UUID bystander = UUID.randomUUID();

        ClientCalibrationState.applyTransientCue(new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.TWISTED_NECK_STARE,
                0, 64, 0, subject, "", 12
        ));
        assertTrue(ClientCalibrationState.isHeadPoseLockActive(subject));
        assertFalse(ClientCalibrationState.isHeadPoseLockActive(bystander));
        assertNotNull(ClientCalibrationState.getActiveHeadPoseCue(subject));

        // Subject at origin with body facing South (+Z, bodyRot=0), viewer standing directly behind at North (-Z)
        ClientCalibrationState.HeadPoseAngles backward = ClientCalibrationState.computeHeadLockAngles(
                0.0, 65.62, 0.0,
                0.0f,
                0.0, 65.62, -6.0,
                10.0f,
                1.0f
        );
        assertEquals(180.0f, Math.abs(backward.relYawDeg()), 1.5f,
                "Head must twist 180 degrees backward to stare at viewer behind subject's back");
        assertEquals(0.0f, backward.pitchDeg(), 1.0f);
        assertTrue(Math.abs(backward.rollRad()) > 0.35f,
                "Expected noticeable cocked-head roll in radians, got " + backward.rollRad());

        // Viewer above subject -> negative pitch (looking upward)
        ClientCalibrationState.HeadPoseAngles lookingUp = ClientCalibrationState.computeHeadLockAngles(
                0.0, 65.62, 0.0,
                0.0f,
                0.0, 71.62, 6.0,
                10.0f,
                -1.0f
        );
        assertTrue(lookingUp.pitchDeg() < -35.0f && lookingUp.pitchDeg() > -55.0f,
                "Expected upward pitch ~ -45 deg, got " + lookingUp.pitchDeg());
        assertTrue(lookingUp.rollRad() < -0.35f);

        // Tick down to expiry
        for (int i = 0; i < 11; i++) {
            ClientCalibrationState.tick(10_000L + i * 50L);
            assertTrue(ClientCalibrationState.isHeadPoseLockActive(subject));
        }
        ClientCalibrationState.tick(10_600L);
        assertFalse(ClientCalibrationState.isHeadPoseLockActive(subject));

        // CLEAR_ALL immediately cancels active head lock
        ClientCalibrationState.applyTransientCue(new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.TWISTED_NECK_STARE,
                0, 64, 0, subject, "", 80
        ));
        assertTrue(ClientCalibrationState.isHeadPoseLockActive(subject));
        ClientCalibrationState.applyTransientCue(new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.CLEAR_ALL,
                0, 0, 0, null, "", 0
        ));
        assertFalse(ClientCalibrationState.isHeadPoseLockActive(subject));
    }

    @Test
    void proxyClearRespectsSightingIdForGroupStalkerDespawn() {
        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                true, 42, 10.0, 64.0, -10.0, 90.0f, 0.0f, (byte) 0, 200
        ));
        assertTrue(ClientCalibrationState.getProxyState().active());
        assertEquals(42, ClientCalibrationState.getProxyState().proxyId());

        // Mismatched ID clear must NOT clobber active sighting #42
        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                false, 99, 0.0, 0.0, 0.0, 0.0f, 0.0f, (byte) 0, 0
        ));
        assertTrue(ClientCalibrationState.getProxyState().active());
        assertEquals(42, ClientCalibrationState.getProxyState().proxyId());

        // Matching ID clear despawns cleanly
        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                false, 42, 0.0, 0.0, 0.0, 0.0f, 0.0f, (byte) 0, 0
        ));
        assertFalse(ClientCalibrationState.getProxyState().active());
    }
}
