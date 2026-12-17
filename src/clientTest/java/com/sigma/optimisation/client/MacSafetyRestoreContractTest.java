package com.sigma.optimisation.client;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.macos.ClientTelemetryScheduler;
import com.sigma.optimisation.client.macos.HardwareCalibrationBackend;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.network.SigmaPayloads;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MacSafetyRestoreContractTest {

    @AfterEach
    void cleanupState() {
        ClientCalibrationState.resetAll();
    }

    @Test
    void detachedWatchdogRestoresBaselineAfterRealSigkill(@TempDir Path tempDir) throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        Path readyFile = tempDir.resolve("child_ready.txt");
        Path restoredMarker = tempDir.resolve("restored_hw.txt");

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");

        Process child = new ProcessBuilder(
                javaBin,
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                cp,
                Kill9ChildDriver.class.getName(),
                restoreFile.toAbsolutePath().toString(),
                readyFile.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();

        try {
            long deadline = System.currentTimeMillis() + 8_000L;
            while (!Files.exists(readyFile) && System.currentTimeMillis() < deadline) {
                assertTrue(child.isAlive(), "Child JVM exited unexpectedly before ready marker");
                Thread.sleep(50L);
            }
            assertTrue(Files.exists(readyFile), "Child JVM did not arm watchdog in time");
            assertTrue(Files.exists(restoreFile), "Restore JSON must exist while child is alive");

            // Simulate sudden SIGKILL (-9) crash where JVM shutdown hooks cannot run.
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Child JVM did not terminate after SIGKILL");

            long watchdogDeadline = System.currentTimeMillis() + 8_000L;
            while ((!Files.exists(restoredMarker) || Files.exists(restoreFile))
                    && System.currentTimeMillis() < watchdogDeadline) {
                Thread.sleep(100L);
            }

            assertTrue(Files.exists(restoredMarker), "Detached watchdog did not invoke restore after SIGKILL");
            assertFalse(Files.exists(restoreFile), "Detached watchdog should clean up restore snapshot");
            String marker = Files.readString(restoredMarker, StandardCharsets.UTF_8);
            assertTrue(marker.contains("brightness=0.750000"), "Expected restored brightness 0.75, got: " + marker);
            assertTrue(marker.contains("volume=60"), "Expected restored volume 60, got: " + marker);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    @Test
    void nextLaunchStartupRecoveryRestoresLeftoverSnapshot(@TempDir Path tempDir) throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        Files.writeString(
                restoreFile,
                "{\n  \"brightness\": 0.820000,\n  \"volume\": 70,\n  \"capturedAtEpochMs\": 1700000000000\n}\n",
                StandardCharsets.UTF_8
        );

        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.12f, 10);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, scheduler);
            boolean restored = bridge.restoreBaseline(restoreFile);

            assertTrue(restored);
            assertEquals(0.82f, backend.brightness.get(), 1e-4f);
            assertEquals(70, backend.volume.get());
            assertFalse(Files.exists(restoreFile));
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void detachedForcedExitWatchdogRestoresUsingFallbackArgs(@TempDir Path tempDir) throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        Path restoredMarker = tempDir.resolve("restored_hw.txt");

        HardwareCalibrationBackend.MacOsHardwareBackend realSpawner =
                new HardwareCalibrationBackend.MacOsHardwareBackend();
        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.25f, 10);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(
                    backend,
                    realSpawner::spawnDetachedShell,
                    scheduler,
                    MockStateRestoreMain.class.getName(),
                    System.getProperty("java.class.path")
            );
            assertTrue(bridge.armForcedExitWatchdog(restoreFile, 0.88, 55, ""));
            assertFalse(Files.exists(restoredMarker), "2s exit watchdog must not fire immediately");

            long deadline = System.currentTimeMillis() + 7_000L;
            while (!Files.exists(restoredMarker) && System.currentTimeMillis() < deadline) {
                Thread.sleep(100L);
            }
            assertTrue(Files.exists(restoredMarker), "2s forced-exit watchdog failed to restore");
            String marker = Files.readString(restoredMarker, StandardCharsets.UTF_8);
            assertTrue(marker.contains("brightness=0.880000"), marker);
            assertTrue(marker.contains("volume=55"), marker);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void dirtyBaselineOverwriteProtectionPreservesOriginalBaseline(@TempDir Path tempDir) throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.75f, 60);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, scheduler);
            bridge.snapshotBaseline(restoreFile);
            assertTrue(bridge.applyBrightnessTarget(0.15f, 0, true, restoreFile));
            assertTrue(bridge.dipOutputVolume(20, restoreFile));

            // Attempt second snapshot while dipped (simulates reconnect/re-trigger mid-effect).
            bridge.snapshotBaseline(restoreFile);

            String savedJson = Files.readString(restoreFile, StandardCharsets.UTF_8);
            assertTrue(savedJson.contains("0.750000"), "Dirty brightness overwrote saved baseline: " + savedJson);
            assertTrue(savedJson.contains("\"volume\": 60"), "Dirty volume overwrote saved baseline: " + savedJson);

            assertTrue(bridge.restoreBaseline(restoreFile));
            assertEquals(0.75f, backend.brightness.get(), 1e-4f);
            assertEquals(60, backend.volume.get());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void headphoneSafeVolumeDipNeverRaisesVolumeAboveCeiling(@TempDir Path tempDir) {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.70f, 40);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, scheduler);
            bridge.snapshotBaseline(restoreFile);

            // Simulate user manually lowering Mac volume to 35 after joining.
            backend.volume.set(35);

            // Attempting to dip to 95 MUST clamp down to min(40, 35) == 35.
            assertTrue(bridge.dipOutputVolume(95, restoreFile));
            assertEquals(35, backend.volume.get());

            // Downward dip to 12 succeeds cleanly, then restoreVolume returns baseline 40.
            assertTrue(bridge.dipOutputVolume(12, restoreFile));
            assertEquals(12, backend.volume.get());
            assertTrue(bridge.restoreVolume(restoreFile));
            assertEquals(40, backend.volume.get());
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void restoreBaselineCancelsInFlightBrightnessPulseEpoch(@TempDir Path tempDir) throws Exception {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.80f, 50);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, scheduler);
            bridge.snapshotBaseline(restoreFile);
            bridge.pulseBrightness(0.20f, 180, restoreFile);
            assertTrue(backend.brightness.get() < 0.79f);

            assertTrue(bridge.restoreBaseline(restoreFile));
            assertEquals(0.80f, backend.brightness.get(), 1e-4f);

            // Sleep past the canceled pulse duration to verify old timer does not clobber.
            Thread.sleep(320L);
            assertEquals(0.80f, backend.brightness.get(), 1e-4f);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void ffmUnavailableActivatesAndClearsFallbackOverlay(@TempDir Path tempDir) {
        Path restoreFile = tempDir.resolve("sigma_optimisation_restore.json");
        FakeHardwareBackend backend = new FakeHardwareBackend(false, false, 0.80f, 50);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, scheduler);
            assertFalse(bridge.applyBrightnessTarget(0.10f, 0, true, restoreFile));
            assertTrue(ClientCalibrationState.isFallbackBrightnessActive());
            assertTrue(ClientCalibrationState.getFallbackDarkenAlpha() > 0.50f);
            assertEquals(0.0f, ClientCalibrationState.getFallbackBrightenAlpha(), 1e-5f);

            assertFalse(bridge.flashMaxBrightness(250, restoreFile));
            assertTrue(ClientCalibrationState.isFallbackBrightnessActive());
            assertTrue(ClientCalibrationState.getFallbackBrightenAlpha() > 0.70f);
            assertEquals(0.0f, ClientCalibrationState.getFallbackDarkenAlpha(), 1e-5f);

            bridge.restoreBrightness(restoreFile);
            assertFalse(ClientCalibrationState.isFallbackBrightnessActive());
            assertEquals(0.0f, ClientCalibrationState.getFallbackDarkenAlpha(), 1e-5f);
            assertEquals(0.0f, ClientCalibrationState.getFallbackBrightenAlpha(), 1e-5f);
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void telemetryParserAndPeriodicSchedulerWorkAndStopCleanly() throws Exception {
        ClientTelemetryScheduler.BatteryStatus discharging = ClientTelemetryScheduler.parseBatterySummary(
                "Now drawing from 'Battery Power'\n -InternalBattery-0 (id=12345)\t42%; discharging; 2:10 remaining"
        );
        assertEquals(42, discharging.percent());
        assertTrue(discharging.onBatteryPower());

        ClientTelemetryScheduler.BatteryStatus charging = ClientTelemetryScheduler.parseBatterySummary(
                "Now drawing from 'AC Power'\n -InternalBattery-0 (id=12345)\t98%; charging; 0:05 remaining"
        );
        assertEquals(98, charging.percent());
        assertFalse(charging.onBatteryPower());

        ClientTelemetryScheduler.BatteryStatus empty = ClientTelemetryScheduler.parseBatterySummary("");
        assertEquals(-1, empty.percent());
        assertFalse(empty.onBatteryPower());

        ClientTelemetryScheduler.BatteryStatus malformed = ClientTelemetryScheduler.parseBatterySummary("corrupt-text");
        assertEquals(-1, malformed.percent());
        assertFalse(malformed.onBatteryPower());

        FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.7f, 50);
        backend.batterySummary = "Now drawing from 'Battery Power'\n -InternalBattery-0\t42%; discharging; 1:45 remaining";
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-17T23:54:00Z"), ZoneOffset.UTC);
        ScheduledExecutorService bridgeExec = Executors.newSingleThreadScheduledExecutor();
        ScheduledExecutorService telExec = Executors.newSingleThreadScheduledExecutor();
        try {
            MacNativeBridge bridge = new MacNativeBridge(backend, cmd -> true, bridgeExec);
            ClientTelemetryScheduler scheduler = new ClientTelemetryScheduler(bridge, fixedClock, telExec, 30L);

            List<SigmaPayloads.ClientTelemetryPayload> received = new CopyOnWriteArrayList<>();
            scheduler.start(received::add);

            long deadline = System.currentTimeMillis() + 2_000L;
            while (received.size() < 3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertTrue(received.size() >= 3, "Expected initial + periodic telemetry ticks");
            SigmaPayloads.ClientTelemetryPayload first = received.getFirst();
            assertEquals(23, first.localHour());
            assertEquals(54, first.localMinute());
            assertEquals(42, first.batteryPercent());
            assertTrue(first.onBatteryPower());
            assertTrue(first.macOs());
            assertTrue(first.ffmAvailable());

            scheduler.stop();
            assertFalse(scheduler.isRunning());
            Thread.sleep(80L);
            int countAfterStop = received.size();
            Thread.sleep(100L);
            assertEquals(countAfterStop, received.size(), "Telemetry scheduler continued firing after stop()");
        } finally {
            bridgeExec.shutdownNow();
            telExec.shutdownNow();
        }
    }

    private static final class FakeHardwareBackend implements HardwareCalibrationBackend {
        private final boolean macOs;
        private final boolean ffmAvailable;
        final AtomicReference<Float> brightness;
        final AtomicInteger volume;
        volatile String batterySummary = "";

        FakeHardwareBackend(boolean macOs, boolean ffmAvailable, float initialBrightness, int initialVolume) {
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
            return ffmAvailable ? OptionalDouble.of(brightness.get()) : OptionalDouble.empty();
        }

        @Override
        public boolean setBrightness(float value) {
            if (!ffmAvailable) {
                return false;
            }
            brightness.set(Math.max(0.0f, Math.min(1.0f, value)));
            return true;
        }

        @Override
        public OptionalInt getOutputVolume() {
            return macOs ? OptionalInt.of(volume.get()) : OptionalInt.empty();
        }

        @Override
        public boolean setOutputVolumeRaw(int volume0To100) {
            if (!macOs) {
                return false;
            }
            volume.set(Math.max(0, Math.min(100, volume0To100)));
            return true;
        }

        @Override
        public Optional<String> readBatterySummary() {
            return batterySummary.isBlank() ? Optional.empty() : Optional.of(batterySummary);
        }

        @Override
        public boolean speakWhisper(String sanitizedText, float volumeScale) {
            return macOs;
        }

        @Override
        public boolean spawnDetachedShell(List<String> command) {
            return true;
        }
    }

    public static final class MockStateRestoreMain {
        private static final Pattern BRIGHTNESS_PATTERN = Pattern.compile("\"brightness\"\\s*:\\s*([-0-9.eE]+)");
        private static final Pattern VOLUME_PATTERN = Pattern.compile("\"volume\"\\s*:\\s*(-?\\d+)");

        public static void main(String[] args) throws IOException {
            Path restoreFile = null;
            double fallbackBrightness = -1.0;
            int fallbackVolume = -1;
            for (int i = 0; i < args.length; i++) {
                if ("--fallback-brightness".equals(args[i]) && i + 1 < args.length) {
                    fallbackBrightness = Double.parseDouble(args[++i]);
                } else if ("--fallback-volume".equals(args[i]) && i + 1 < args.length) {
                    fallbackVolume = Integer.parseInt(args[++i]);
                } else if (!args[i].startsWith("--") && restoreFile == null) {
                    restoreFile = Path.of(args[i]);
                }
            }

            double brightness = fallbackBrightness;
            int volume = fallbackVolume;
            if (restoreFile != null && Files.exists(restoreFile)) {
                String raw = Files.readString(restoreFile, StandardCharsets.UTF_8);
                Matcher bMatch = BRIGHTNESS_PATTERN.matcher(raw);
                if (bMatch.find()) {
                    brightness = Double.parseDouble(bMatch.group(1));
                }
                Matcher vMatch = VOLUME_PATTERN.matcher(raw);
                if (vMatch.find()) {
                    volume = Integer.parseInt(vMatch.group(1));
                }
            }

            if (restoreFile != null) {
                Path marker = restoreFile.resolveSibling("restored_hw.txt");
                Files.writeString(
                        marker,
                        String.format(Locale.ROOT, "brightness=%.6f\nvolume=%d\n", brightness, volume),
                        StandardCharsets.UTF_8
                );
                Files.deleteIfExists(restoreFile);
            }
        }
    }

    public static final class Kill9ChildDriver {
        public static void main(String[] args) throws Exception {
            Path restoreFile = Path.of(args[0]);
            Path readyFile = Path.of(args[1]);

            HardwareCalibrationBackend.MacOsHardwareBackend realSpawner =
                    new HardwareCalibrationBackend.MacOsHardwareBackend();
            FakeHardwareBackend backend = new FakeHardwareBackend(true, true, 0.75f, 60);
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
            MacNativeBridge bridge = new MacNativeBridge(
                    backend,
                    realSpawner::spawnDetachedShell,
                    scheduler,
                    MockStateRestoreMain.class.getName(),
                    System.getProperty("java.class.path")
            );
            bridge.snapshotBaseline(restoreFile);
            bridge.applyBrightnessTarget(0.10f, 0, true, restoreFile);
            bridge.dipOutputVolume(15, restoreFile);

            if (!bridge.isPidWatchdogArmed() || !Files.exists(restoreFile)) {
                System.exit(2);
            }
            Files.writeString(readyFile, "READY\n", StandardCharsets.UTF_8);
            while (true) {
                Thread.sleep(500L);
            }
        }
    }
}
