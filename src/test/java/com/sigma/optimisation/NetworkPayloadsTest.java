package com.sigma.optimisation;

import com.sigma.optimisation.network.SigmaPayloads;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkPayloadsTest {

    @Test
    void wireIdentifiersMatchArchitectureSpec() {
        assertEquals("sigma_optimisation:mac_directive", SigmaPayloads.MAC_DIRECTIVE_ID.toString());
        assertEquals("sigma_optimisation:client_telemetry", SigmaPayloads.CLIENT_TELEMETRY_ID.toString());
        assertEquals("sigma_optimisation:long_range_sighting", SigmaPayloads.LONG_RANGE_SIGHTING_ID.toString());
        assertEquals("sigma_optimisation:paranoia_hallucination", SigmaPayloads.PARANOIA_HALLUCINATION_ID.toString());
        assertEquals("sigma_optimisation:chase_overlay", SigmaPayloads.CHASE_OVERLAY_ID.toString());
        assertEquals("sigma_optimisation:corruption_state", SigmaPayloads.CORRUPTION_STATE_ID.toString());
        assertEquals("sigma_optimisation:sawtooth_jumpscare", SigmaPayloads.SAWTOOTH_FLASH_ID.toString());
        assertEquals("sigma_optimisation:forced_exit", SigmaPayloads.FORCED_EXIT_ID.toString());
    }

    @Test
    void allPayloadsRoundTripOverFriendlyByteBuf() {
        // 1. MacDirectivePayload (including overlong string truncation)
        String longText = "x".repeat(700);
        SigmaPayloads.MacDirectivePayload macIn = new SigmaPayloads.MacDirectivePayload(
                SigmaPayloads.MacDirectivePayload.Action.SET_WINDOW_TITLE,
                0.35f,
                1200,
                longText
        );
        FriendlyByteBuf buf1 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.MacDirectivePayload.STREAM_CODEC.encode(buf1, macIn);
        SigmaPayloads.MacDirectivePayload macOut = SigmaPayloads.MacDirectivePayload.STREAM_CODEC.decode(buf1);
        assertEquals(macIn.action(), macOut.action());
        assertEquals(0.35f, macOut.floatParam(), 1e-5f);
        assertEquals(1200, macOut.intParam());
        assertEquals(SigmaPayloads.MAX_STRING_LEN, macOut.textParam().length());

        // 2. ClientTelemetryPayload
        SigmaPayloads.ClientTelemetryPayload telIn = new SigmaPayloads.ClientTelemetryPayload(23, 45, 19, true, true, true);
        FriendlyByteBuf buf2 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.ClientTelemetryPayload.STREAM_CODEC.encode(buf2, telIn);
        SigmaPayloads.ClientTelemetryPayload telOut = SigmaPayloads.ClientTelemetryPayload.STREAM_CODEC.decode(buf2);
        assertEquals(telIn, telOut);

        // 3. LongRangeSightingPayload
        SigmaPayloads.LongRangeSightingPayload sightIn = new SigmaPayloads.LongRangeSightingPayload(
                true, 42, -120.5, 64.0, 310.25, 135.5f, -5.0f, (byte) 1, 140
        );
        FriendlyByteBuf buf3 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.LongRangeSightingPayload.STREAM_CODEC.encode(buf3, sightIn);
        SigmaPayloads.LongRangeSightingPayload sightOut = SigmaPayloads.LongRangeSightingPayload.STREAM_CODEC.decode(buf3);
        assertEquals(sightIn, sightOut);

        // 4. ParanoiaHallucinationPayload
        UUID subject = UUID.randomUUID();
        SigmaPayloads.ParanoiaHallucinationPayload paraIn = new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN,
                10, 64, -22, subject, "I see you", 200
        );
        FriendlyByteBuf buf4 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.ParanoiaHallucinationPayload.STREAM_CODEC.encode(buf4, paraIn);
        SigmaPayloads.ParanoiaHallucinationPayload paraOut = SigmaPayloads.ParanoiaHallucinationPayload.STREAM_CODEC.decode(buf4);
        assertEquals(paraIn, paraOut);

        // 5. ChaseOverlayPayload
        SigmaPayloads.ChaseOverlayPayload chaseIn = new SigmaPayloads.ChaseOverlayPayload(true, 0.8f, 0.5f, 0.85f, true, 90);
        FriendlyByteBuf buf5 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.ChaseOverlayPayload.STREAM_CODEC.encode(buf5, chaseIn);
        SigmaPayloads.ChaseOverlayPayload chaseOut = SigmaPayloads.ChaseOverlayPayload.STREAM_CODEC.decode(buf5);
        assertEquals(chaseIn, chaseOut);

        // 6. CorruptionStatePayload
        SigmaPayloads.CorruptionStatePayload corrIn = new SigmaPayloads.CorruptionStatePayload(3, 2.25f, 99887766L, 0.65f, 1.5f, (byte) 3);
        FriendlyByteBuf buf6 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.CorruptionStatePayload.STREAM_CODEC.encode(buf6, corrIn);
        SigmaPayloads.CorruptionStatePayload corrOut = SigmaPayloads.CorruptionStatePayload.STREAM_CODEC.decode(buf6);
        assertEquals(corrIn, corrOut);

        // 7. SawtoothFlashPayload
        SigmaPayloads.SawtoothFlashPayload sawIn = new SigmaPayloads.SawtoothFlashPayload(250.0f, 350.0f, 950, 1.0f, true, (byte) 2);
        FriendlyByteBuf buf7 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.SawtoothFlashPayload.STREAM_CODEC.encode(buf7, sawIn);
        SigmaPayloads.SawtoothFlashPayload sawOut = SigmaPayloads.SawtoothFlashPayload.STREAM_CODEC.decode(buf7);
        assertEquals(sawIn, sawOut);

        // 8. ForcedExitPayload (including empty/null normalization)
        SigmaPayloads.ForcedExitPayload exitIn = new SigmaPayloads.ForcedExitPayload("you failed", true, null);
        FriendlyByteBuf buf8 = new FriendlyByteBuf(Unpooled.buffer());
        SigmaPayloads.ForcedExitPayload.STREAM_CODEC.encode(buf8, exitIn);
        SigmaPayloads.ForcedExitPayload exitOut = SigmaPayloads.ForcedExitPayload.STREAM_CODEC.decode(buf8);
        assertEquals("you failed", exitOut.disconnectMessage());
        assertTrue(exitOut.writeCacheFlag());
        assertEquals("", exitOut.postExitWhisper());
        assertFalse(exitOut.postExitWhisper().contains("error"));
    }
}
