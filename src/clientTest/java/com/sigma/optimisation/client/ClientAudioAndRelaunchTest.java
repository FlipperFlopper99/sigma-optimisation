package com.sigma.optimisation.client;

import com.sigma.optimisation.client.audio.AudioCacheCalibrationHook;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.audio.VanillaMutationProbe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientAudioAndRelaunchTest {
    private static final List<String> FORBIDDEN_TERMS = List.of(
            "herobrine",
            "jumpscare",
            "haunt",
            "dossier"
    );

    @AfterEach
    void cleanupHook() {
        AudioCacheCalibrationHook.resetForTest();
    }

    @Test
    void sawtoothSynthEnforcesStrictMinus6DbfsCeilingAcrossExtremeGains() {
        assertEquals(16_422, ProceduralSawtoothSynth.MAX_PCM_SAMPLE);

        float[] extremeGains = {0.5f, 1.0f, 5.0f, 100.0f};
        for (float gain : extremeGains) {
            short[] pcm = ProceduralSawtoothSynth.generateSweptSawtooth(250.0, 350.0, 0.95, gain);
            assertTrue(pcm.length > 40_000);
            for (short s : pcm) {
                assertTrue(Math.abs((int) s) <= ProceduralSawtoothSynth.MAX_PCM_SAMPLE,
                        "Sample exceeded -6 dBFS ceiling: " + s);
            }
            double peakDbfs = ProceduralSawtoothSynth.measurePeakDbfs(pcm);
            double rmsDbfs = ProceduralSawtoothSynth.measureRmsDbfs(pcm);
            assertTrue(peakDbfs <= -5.9999, "Peak exceeded -6 dBFS: " + peakDbfs);
            double minExpectedRms = gain < 0.99f ? -22.0 : -16.0;
            assertTrue(rmsDbfs > minExpectedRms, "Sawtooth output unexpectedly quiet: " + rmsDbfs);
            assertTrue(Math.abs((int) pcm[0]) <= 64, "Leading edge click detected");
            assertTrue(Math.abs((int) pcm[pcm.length - 1]) <= 64, "Trailing edge click detected");
        }
    }

    @Test
    void mutationDspSkipsQuietIntroAppliesTapeDriftAndCapsAtMinus6Dbfs() {
        float sampleRate = 44_100.0f;
        int channels = 2;
        int totalSeconds = 32;
        int totalFrames = (int) (sampleRate * totalSeconds);
        short[] input = new short[totalFrames * channels];

        // 0..12s: -48 dBFS quiet intro; 12..32s: -20 dBFS audible passage.
        for (int f = 0; f < totalFrames; f++) {
            double t = f / (double) sampleRate;
            double amp = (t < 12.0) ? 0.004 : 0.10;
            short sample = (short) Math.round(Math.sin(2.0 * Math.PI * 220.0 * t) * amp * 32767.0);
            input[f * channels] = sample;
            input[f * channels + 1] = sample;
        }

        VanillaMutationProbe.CalibrationResult probeRes =
                VanillaMutationProbe.applyCalibrationDsp(input, channels, sampleRate);
        assertTrue(probeRes.samples().length > 0);
        assertTrue(probeRes.startSeconds() >= 10.0, "Failed to skip quiet intro: " + probeRes.startSeconds());
        assertTrue(probeRes.makeupGain() <= 12.0, "Exceeded max makeup gain: " + probeRes.makeupGain());
        assertTrue(probeRes.peakDbfs() <= -5.9999, "Probe peak exceeded -6 dBFS: " + probeRes.peakDbfs());
        assertTrue(probeRes.rmsDbfs() > -22.0, "Probe RMS too quiet: " + probeRes.rmsDbfs());

        VanillaMutationProbe.CalibrationResult relaunchRes =
                VanillaMutationProbe.applyCalibrationDsp(input, channels, sampleRate, 14.0, true);
        assertTrue(relaunchRes.samples().length > 0);
        assertTrue(relaunchRes.startSeconds() >= 10.0, "Relaunch failed to skip quiet intro: " + relaunchRes.startSeconds());
        assertTrue(relaunchRes.makeupGain() <= 12.0);
        assertTrue(relaunchRes.peakDbfs() <= -5.9999, "Relaunch peak exceeded -6 dBFS: " + relaunchRes.peakDbfs());
        assertTrue(relaunchRes.rmsDbfs() > -22.0);
    }

    @Test
    void opaqueBinaryCacheFlagRoundTripsConsumesOnceAndTriggersOnTitleScreen(@TempDir Path tempDir) throws Exception {
        Path cacheFile = tempDir.resolve(AudioCacheCalibrationHook.CACHE_FILE_NAME);
        assertTrue(AudioCacheCalibrationHook.writeArmedFlag(cacheFile));
        assertTrue(Files.exists(cacheFile));
        assertEquals(AudioCacheCalibrationHook.FLAG_SIZE_BYTES, Files.size(cacheFile));

        byte[] raw = Files.readAllBytes(cacheFile);
        String asciiLower = new String(raw, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        for (String term : FORBIDDEN_TERMS) {
            assertFalse(asciiLower.contains(term), "Cache flag leaked forbidden term: " + term);
        }

        assertTrue(AudioCacheCalibrationHook.isArmedFlagValid(cacheFile));

        // State machine waits until overlay clears AND TitleScreen is active.
        AudioCacheCalibrationHook.onClientInit(cacheFile);
        assertTrue(AudioCacheCalibrationHook.isPendingRelaunchPlayback());

        AtomicInteger startCount = new AtomicInteger();
        assertFalse(AudioCacheCalibrationHook.tryTriggerRelaunch(false, true, cacheFile, startCount::incrementAndGet));
        assertFalse(AudioCacheCalibrationHook.tryTriggerRelaunch(true, false, cacheFile, startCount::incrementAndGet));
        assertTrue(AudioCacheCalibrationHook.isPendingRelaunchPlayback());
        assertEquals(0, startCount.get());

        // Triggers exactly once on TitleScreen with no overlay, deleting cache file.
        assertTrue(AudioCacheCalibrationHook.tryTriggerRelaunch(true, true, cacheFile, startCount::incrementAndGet));
        assertEquals(1, startCount.get());
        assertFalse(Files.exists(cacheFile));
        assertFalse(AudioCacheCalibrationHook.isPendingRelaunchPlayback());

        // Second call never repeats.
        assertFalse(AudioCacheCalibrationHook.tryTriggerRelaunch(true, true, cacheFile, startCount::incrementAndGet));
        assertEquals(1, startCount.get());

        // Corrupted or truncated flags are cleanly rejected.
        assertTrue(AudioCacheCalibrationHook.writeArmedFlag(cacheFile));
        byte[] corrupted = Files.readAllBytes(cacheFile);
        corrupted[10] ^= 0x5A;
        Files.write(cacheFile, corrupted);
        assertFalse(AudioCacheCalibrationHook.isArmedFlagValid(cacheFile));
        assertFalse(AudioCacheCalibrationHook.consumeArmedFlag(cacheFile));

        Files.write(cacheFile, new byte[]{1, 2, 3, 4});
        assertFalse(AudioCacheCalibrationHook.isArmedFlagValid(cacheFile));
        assertFalse(AudioCacheCalibrationHook.consumeArmedFlag(cacheFile));
    }
}
