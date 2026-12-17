package com.sigma.optimisation.client;

import com.sigma.optimisation.client.audio.AudioCacheCalibrationHook;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.hud.ForcedExitController;
import com.sigma.optimisation.client.macos.HardwareCalibrationBackend;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.event.Tier3PunishmentManager;
import com.sigma.optimisation.network.SigmaPayloads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone5ClientTest {
    private static final List<String> FORBIDDEN_TERMS = List.of(
            "herobrine",
            "jumpscare",
            "haunt",
            "dossier"
    );

    @AfterEach
    void cleanup() {
        ForcedExitController.cancelPendingExit();
        ClientCalibrationState.resetAll();
        AudioCacheCalibrationHook.resetForTest();
    }

    @Test
    void oakDoorBrightnessDimFlashAndCleanRestoreRoundTrips(@TempDir Path tempDir) {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        FakeBackend ffmBackend = new FakeBackend(true, true, 0.75f, 60);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(ffmBackend, cmd -> true, scheduler);
            bridge.snapshotBaseline(restoreFile);

            // 1. Oak Door entry dims brightness to 0.18 while holding indefinitely (duration=0)
            assertTrue(bridge.applyBrightnessTarget(0.18f, 0, true, restoreFile));
            assertEquals(0.18f, ffmBackend.brightness.get(), 1e-4f);
            assertFalse(ClientCalibrationState.isFallbackBrightnessActive());

            // 2. Oak Door climax flashes 100% brightness + records sawtooth audio strictly <= -6 dBFS
            SigmaPayloads.SawtoothFlashPayload flash = new SigmaPayloads.SawtoothFlashPayload(
                    250.0f, 350.0f, 950, 1.0f, true, (byte) 0
            );
            ClientCalibrationState.recordAudioPulse(flash, 10_000L);
            assertTrue(bridge.flashMaxBrightness(950, restoreFile));
            assertEquals(1.0f, ffmBackend.brightness.get(), 1e-4f);
            assertTrue(ClientCalibrationState.getFlashIntensity(10_000L) > 0.99f);
            short[] pcm = ProceduralSawtoothSynth.generateSweptSawtooth(250.0, 350.0, 0.95, 1.0f);
            assertTrue(ProceduralSawtoothSynth.measurePeakDbfs(pcm) <= -5.9999);

            // 3. Round-trip return restores exact baseline 0.75
            assertTrue(bridge.restoreBrightness(restoreFile));
            assertEquals(0.75f, ffmBackend.brightness.get(), 1e-4f);
        } finally {
            scheduler.shutdownNow();
        }

        // Verify software fallback path when FFM native access is unavailable
        FakeBackend fallbackBackend = new FakeBackend(true, false, 0.80f, 50);
        ScheduledExecutorService fallbackSched = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge fallbackBridge = new MacNativeBridge(fallbackBackend, cmd -> true, fallbackSched);
            assertFalse(fallbackBridge.applyBrightnessTarget(0.18f, 0, true, restoreFile));
            assertTrue(ClientCalibrationState.isFallbackBrightnessActive());
            assertTrue(ClientCalibrationState.getFallbackDarkenAlpha() > 0.50f);

            assertFalse(fallbackBridge.flashMaxBrightness(950, restoreFile));
            assertTrue(ClientCalibrationState.getFallbackBrightenAlpha() > 0.70f);

            fallbackBridge.restoreBrightness(restoreFile);
            assertFalse(ClientCalibrationState.isFallbackBrightnessActive());
        } finally {
            fallbackSched.shutdownNow();
        }
    }

    @Test
    void forcedExitPunishmentArmsCacheWatchdogRestoresHardwareAndTriggersMutationOnRelaunch(@TempDir Path tempDir)
            throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        Path cacheFlag = tempDir.resolve(AudioCacheCalibrationHook.CACHE_FILE_NAME);
        FakeBackend backend = new FakeBackend(true, true, 0.78f, 55);
        List<List<String>> launchedWatchdogs = new CopyOnWriteArrayList<>();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> {
                launchedWatchdogs.add(cmd);
                return true;
            }, scheduler);
            bridge.snapshotBaseline(restoreFile);
            bridge.applyBrightnessTarget(0.20f, 0, true, restoreFile);
            bridge.dipOutputVolume(20, restoreFile);

            SigmaSettings settings = new SigmaSettings();
            SigmaPayloads.ForcedExitPayload payload =
                    Tier3PunishmentManager.buildForcedExitPayload("Alex", settings);
            assertEquals("you failed", payload.disconnectMessage());
            assertTrue(payload.writeCacheFlag());
            assertEquals("you failed, Alex", payload.postExitWhisper());

            ForcedExitController.triggerForcedExit(null, payload, bridge, restoreFile, cacheFlag);

            assertTrue(ForcedExitController.isExiting());
            assertEquals("you failed", ClientCalibrationState.getPendingExitReason());
            assertEquals(0.78f, backend.brightness.get(), 1e-4f);
            assertEquals(55, backend.volume.get());
            assertTrue(Files.exists(cacheFlag));
            assertTrue(AudioCacheCalibrationHook.isArmedFlagValid(cacheFlag));

            String cacheBytesLower = new String(Files.readAllBytes(cacheFlag), StandardCharsets.ISO_8859_1)
                    .toLowerCase(Locale.ROOT);
            for (String term : FORBIDDEN_TERMS) {
                assertFalse(cacheBytesLower.contains(term), "Cache flag leaked forbidden term: " + term);
            }

            assertFalse(launchedWatchdogs.isEmpty());
            String lastWatchdogScript = String.join(" ", launchedWatchdogs.get(launchedWatchdogs.size() - 1));
            assertTrue(lastWatchdogScript.contains("you failed, Alex"),
                    "Expected personalized post-exit whisper in detached watchdog: " + lastWatchdogScript);

            ForcedExitController.cancelPendingExit();

            // Simulate next-launch TitleScreen consumption triggering distorted Mutation
            AudioCacheCalibrationHook.onClientInit(cacheFlag);
            assertTrue(AudioCacheCalibrationHook.isPendingRelaunchPlayback());
            AtomicInteger mutationTriggers = new AtomicInteger();
            assertTrue(AudioCacheCalibrationHook.tryTriggerRelaunch(true, true, cacheFlag, mutationTriggers::incrementAndGet));
            assertEquals(1, mutationTriggers.get());
            assertFalse(Files.exists(cacheFlag));
        } finally {
            scheduler.shutdownNow();
        }
    }

    private static final class FakeBackend implements HardwareCalibrationBackend {
        final boolean macOs;
        final boolean ffmAvailable;
        final AtomicReference<Float> brightness;
        final AtomicInteger volume;

        FakeBackend(boolean macOs, boolean ffmAvailable, float initialBrightness, int initialVolume) {
            this.macOs = macOs;
            this.ffmAvailable = ffmAvailable;
            this.brightness = new AtomicReference<>(initialBrightness);
            this.volume = new AtomicInteger(initialVolume);
        }

        @Override
        public boolean isMacOs() {
            return macOs;
        }

        @Override
        public boolean isFfmAvailable() {
            return ffmAvailable;
        }

        @Override
        public OptionalDouble getBrightness() {
            return OptionalDouble.of(brightness.get());
        }

        @Override
        public boolean setBrightness(float value) {
            brightness.set(Math.max(0.0f, Math.min(1.0f, value)));
            return ffmAvailable;
        }

        @Override
        public OptionalInt getOutputVolume() {
            return OptionalInt.of(volume.get());
        }

        @Override
        public boolean setOutputVolumeRaw(int volume0To100) {
            volume.set(Math.max(0, Math.min(100, volume0To100)));
            return true;
        }

        @Override
        public Optional<String> readBatterySummary() {
            return Optional.of("88% AC");
        }

        @Override
        public boolean speakWhisper(String text, float volumeScale) {
            return true;
        }

        @Override
        public boolean spawnDetachedShell(List<String> command) {
            return true;
        }
    }
}
