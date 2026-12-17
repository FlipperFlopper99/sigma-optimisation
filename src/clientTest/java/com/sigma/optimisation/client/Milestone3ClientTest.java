package com.sigma.optimisation.client;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.SkyLunarCalibration;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.client.sounds.JOrbisAudioStream;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFormat;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone3ClientTest {
    private static final List<String> FORBIDDEN_TERMS = List.of(
            "herobrine",
            "jumpscare",
            "haunt",
            "dossier"
    );

    @AfterEach
    void resetState() {
        ClientCalibrationState.resetAll();
    }

    @Test
    void stealthEntityTexturesExistAre64x64AndLeakZeroForbiddenTerms() throws IOException {
        List<String> files = List.of(
                "calib_model_a.png",
                "calib_model_a_emissive.png",
                "calib_model_b.png",
                "calib_model_b_emissive.png"
        );
        Path dir = Path.of("src/client/resources/assets/sigma_optimisation/textures/entity");
        for (String name : files) {
            Path file = dir.resolve(name);
            assertTrue(Files.exists(file), "Missing texture: " + file);
            BufferedImage img = ImageIO.read(file.toFile());
            assertNotNull(img, "Unreadable PNG: " + file);
            assertEquals(64, img.getWidth(), "Expected 64px width on " + name);
            assertEquals(64, img.getHeight(), "Expected 64px height on " + name);

            // Verify classic white eye pixel at (9, 12) is opaque white
            int eyeArgb = img.getRGB(9, 12);
            assertEquals(0xFFFFFFFF, eyeArgb, "Expected white eye pixel at (9,12) in " + name);

            String asciiLower = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
                    .toLowerCase(Locale.ROOT);
            for (String term : FORBIDDEN_TERMS) {
                assertFalse(asciiLower.contains(term), name + " leaked forbidden term: " + term);
            }
        }
    }

    @Test
    void skyLunarCalibrationComputesCrimsonDualAndNocturnalSkyTints() {
        SkyLunarCalibration.LunarBodySpec normal = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_NORMAL, 1.0f);
        assertFalse(normal.customActive());
        assertFalse(normal.hasSecondary());

        SkyLunarCalibration.LunarBodySpec crimson = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_CRIMSON, 1.0f);
        assertTrue(crimson.customActive());
        assertFalse(crimson.hasSecondary());
        assertTrue(crimson.primaryR() > 0.9f && crimson.primaryG() < 0.35f);

        SkyLunarCalibration.LunarBodySpec dual = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_DUAL, 1.5f);
        assertTrue(dual.customActive());
        assertTrue(dual.hasSecondary());
        assertTrue(dual.secondarySize() > 10.0f && dual.secondarySize() < dual.primarySize());

        SkyLunarCalibration.LunarBodySpec dualCrimson =
                SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_DUAL_CRIMSON, 1.5f);
        assertTrue(dualCrimson.customActive());
        assertTrue(dualCrimson.hasSecondary());
        assertTrue(dualCrimson.primaryR() > 0.9f && dualCrimson.secondaryR() > 0.8f);

        // Dark nocturnal sky gets crimson tint; bright daytime sky stays unchanged
        Vector3fc nightSky = new Vector3f(0.02f, 0.03f, 0.08f);
        Vector3fc tintedNight = SkyLunarCalibration.adjustSkyDiscColor(nightSky, SkyLunarCalibration.SKY_CRIMSON);
        assertTrue(tintedNight.x() > nightSky.x());
        assertTrue(tintedNight.z() < nightSky.z());

        Vector3fc daySky = new Vector3f(0.45f, 0.65f, 0.95f);
        Vector3fc untouchedDay = SkyLunarCalibration.adjustSkyDiscColor(daySky, SkyLunarCalibration.SKY_CRIMSON);
        assertEquals(daySky.x(), untouchedDay.x(), 1e-5f);
        assertEquals(daySky.y(), untouchedDay.y(), 1e-5f);
        assertEquals(daySky.z(), untouchedDay.z(), 1e-5f);
    }

    @Test
    void clientCalibrationStateTracksLunarModeAndFarProxyLifetime() {
        ClientCalibrationState.updateDisplayLut(new SigmaPayloads.CorruptionStatePayload(
                2, 0.0f, 0L, 0.0f, 1.5f, SkyLunarCalibration.SKY_DUAL
        ));
        assertEquals(SkyLunarCalibration.SKY_DUAL, ClientCalibrationState.getDisplayLutState().skyMode());
        assertEquals(1.5f, ClientCalibrationState.getDisplayLutState().skyScale(), 1e-4f);

        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                true, 11, 40.0, 64.0, -25.0, 90.0f, 0.0f, (byte) 1, 3
        ));
        assertTrue(ClientCalibrationState.getProxyState().active());
        assertEquals((byte) 1, ClientCalibrationState.getProxyState().variant());

        ClientCalibrationState.tick(1_000L);
        ClientCalibrationState.tick(1_050L);
        assertTrue(ClientCalibrationState.getProxyState().active());

        ClientCalibrationState.tick(1_100L);
        assertFalse(ClientCalibrationState.getProxyState().active());
    }

    @Test
    void dankSheepSoundAssetIsMonoOggVorbisAndDecodesViaJOrbis() throws IOException {
        Path soundsJson = Path.of("src/client/resources/assets/sigma_optimisation/sounds.json");
        Path oggFile = Path.of("src/client/resources/assets/sigma_optimisation/sounds/calib_chime_01.ogg");
        assertTrue(Files.exists(soundsJson), "Missing sounds.json");
        assertTrue(Files.exists(oggFile), "Missing calib_chime_01.ogg");

        String jsonText = Files.readString(soundsJson, StandardCharsets.UTF_8);
        assertTrue(jsonText.contains("\"calib_chime_01\""));
        assertTrue(jsonText.contains("\"sigma_optimisation:calib_chime_01\""));

        byte[] rawBytes = Files.readAllBytes(oggFile);
        assertTrue(rawBytes.length > 100);
        assertEquals('O', (char) rawBytes[0]);
        assertEquals('g', (char) rawBytes[1]);
        assertEquals('g', (char) rawBytes[2]);
        assertEquals('S', (char) rawBytes[3]);

        String latin1 = new String(rawBytes, StandardCharsets.ISO_8859_1);
        int vorbisIdx = latin1.indexOf("\u0001vorbis");
        assertTrue(vorbisIdx >= 0, "Expected Ogg Vorbis identification header");
        int channels = rawBytes[vorbisIdx + 11] & 0xFF;
        assertEquals(1, channels, "Expected mono Ogg Vorbis for 3D spatialization");

        String asciiLower = latin1.toLowerCase(Locale.ROOT);
        String jsonLower = jsonText.toLowerCase(Locale.ROOT);
        for (String term : FORBIDDEN_TERMS) {
            assertFalse(asciiLower.contains(term), "calib_chime_01.ogg leaked forbidden term: " + term);
            assertFalse(jsonLower.contains(term), "sounds.json leaked forbidden term: " + term);
        }

        try (InputStream in = Files.newInputStream(oggFile);
             JOrbisAudioStream stream = new JOrbisAudioStream(in)) {
            AudioFormat fmt = stream.getFormat();
            assertEquals(1, fmt.getChannels());
            assertEquals(44_100.0f, fmt.getSampleRate(), 1.0f);
            ByteBuffer decoded = stream.readAll();
            assertTrue(decoded.remaining() > 16_000, "Expected non-empty decoded PCM samples, got " + decoded.remaining());
        }
    }
}
