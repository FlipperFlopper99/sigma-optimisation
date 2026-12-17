package com.sigma.optimisation.client.macos;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 25 FFM display and audio calibration controller with a crash-proof
 * baseline snapshot & detached watchdog restore contract.
 */
public final class MacNativeBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final Pattern BRIGHTNESS_JSON_PATTERN =
            Pattern.compile("\"brightness\"\\s*:\\s*([-0-9.eE]+)");
    private static final Pattern VOLUME_JSON_PATTERN =
            Pattern.compile("\"volume\"\\s*:\\s*(-?\\d+)");

    private static final int MIN_HOLD_DURATION_MS = 50;
    private static final int MAX_HOLD_DURATION_MS = 30_000;
    private static final int PULSE_STEP_DELAY_MS = 50;
    private static final float DEFAULT_WHISPER_VOLUME = 0.15f;

    @FunctionalInterface
    public interface WatchdogLauncher {
        boolean launch(List<String> command);
    }

    private final HardwareCalibrationBackend backend;
    private final WatchdogLauncher watchdogLauncher;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private final String restoreMainClass;
    private final String restoreClasspathOverride;

    private final AtomicLong brightnessEpoch = new AtomicLong(0L);
    private final AtomicBoolean shutdownHookRegistered = new AtomicBoolean(false);

    private volatile Double baselineBrightnessSnapshot;
    private volatile Integer baselineVolumeSnapshot;
    private volatile boolean hardwareModified = false;
    private volatile boolean pidWatchdogArmed = false;
    private volatile Path lastRestoreFile;

    public MacNativeBridge() {
        this(new HardwareCalibrationBackend.MacOsHardwareBackend());
    }

    public MacNativeBridge(HardwareCalibrationBackend backend) {
        this(
                backend,
                backend::spawnDetachedShell,
                createDefaultScheduler(),
                true,
                CalibrationRestoreMain.class.getName(),
                null
        );
    }

    public MacNativeBridge(
            HardwareCalibrationBackend backend,
            WatchdogLauncher watchdogLauncher,
            ScheduledExecutorService scheduler
    ) {
        this(
                backend,
                watchdogLauncher,
                scheduler,
                false,
                CalibrationRestoreMain.class.getName(),
                null
        );
    }

    public MacNativeBridge(
            HardwareCalibrationBackend backend,
            WatchdogLauncher watchdogLauncher,
            ScheduledExecutorService scheduler,
            String restoreMainClass,
            String restoreClasspathOverride
    ) {
        this(backend, watchdogLauncher, scheduler, false, restoreMainClass, restoreClasspathOverride);
    }

    private MacNativeBridge(
            HardwareCalibrationBackend backend,
            WatchdogLauncher watchdogLauncher,
            ScheduledExecutorService scheduler,
            boolean ownsScheduler,
            String restoreMainClass,
            String restoreClasspathOverride
    ) {
        this.backend = backend != null ? backend : new HardwareCalibrationBackend.MacOsHardwareBackend();
        this.watchdogLauncher = watchdogLauncher != null ? watchdogLauncher : this.backend::spawnDetachedShell;
        this.scheduler = scheduler != null ? scheduler : createDefaultScheduler();
        this.ownsScheduler = ownsScheduler || scheduler == null;
        this.restoreMainClass = (restoreMainClass == null || restoreMainClass.isBlank())
                ? CalibrationRestoreMain.class.getName()
                : restoreMainClass;
        this.restoreClasspathOverride = restoreClasspathOverride;
    }

    private static ScheduledExecutorService createDefaultScheduler() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sigma-mac-calib-timer");
            thread.setDaemon(true);
            return thread;
        });
    }

    public boolean isMacOs() {
        return backend.isMacOs();
    }

    public boolean isFfmAvailable() {
        return backend.isFfmAvailable();
    }

    public OptionalDouble getBrightness() {
        return backend.getBrightness();
    }

    public boolean setBrightness(float value) {
        return backend.setBrightness(clamp01(value));
    }

    public OptionalInt getOutputVolume() {
        return backend.getOutputVolume();
    }

    /**
     * Headphone safety contract: never sets macOS output volume higher than the
     * initial baseline or current system volume.
     */
    public boolean dipOutputVolume(int targetVolume) {
        return dipOutputVolume(targetVolume, this.lastRestoreFile);
    }

    public synchronized boolean dipOutputVolume(int targetVolume, Path restoreFile) {
        if (!backend.isMacOs()) {
            return false;
        }
        ensureBaselineSnapshotted(restoreFile);
        OptionalInt currentOpt = backend.getOutputVolume();
        if (currentOpt.isEmpty()) {
            return false;
        }
        int current = currentOpt.getAsInt();
        Integer baseline = this.baselineVolumeSnapshot;
        int ceiling = baseline != null ? Math.min(baseline, current) : current;
        int safeTarget = Math.max(0, Math.min(ceiling, targetVolume));
        this.hardwareModified = true;
        armCrashGuardWatchdog(restoreFile != null ? restoreFile : this.lastRestoreFile);
        return backend.setOutputVolumeRaw(safeTarget);
    }

    public synchronized boolean restoreVolume(Path restoreFile) {
        Path targetPath = restoreFile != null ? restoreFile : this.lastRestoreFile;
        Integer targetVol = readVolumeFromSnapshot(targetPath);
        if (targetVol == null) {
            targetVol = this.baselineVolumeSnapshot;
        }
        if (targetVol == null || targetVol < 0 || targetVol > 100) {
            return false;
        }
        return backend.setOutputVolumeRaw(targetVol);
    }

    public Optional<String> readBatterySummary() {
        return backend.readBatterySummary();
    }

    public boolean speakWhisper(String text) {
        return speakWhisper(text, DEFAULT_WHISPER_VOLUME);
    }

    public boolean speakWhisper(String text, float volumeScale) {
        if (!backend.isMacOs() || text == null || text.isBlank()) {
            return false;
        }
        String sanitized = sanitizeSpeechText(text);
        if (sanitized.isEmpty()) {
            return false;
        }
        float clampedVol = Math.max(0.02f, Math.min(0.20f, volumeScale));
        if (!scheduler.isShutdown()) {
            scheduler.execute(() -> backend.speakWhisper(sanitized, clampedVol));
            return true;
        }
        return backend.speakWhisper(sanitized, clampedVol);
    }

    public synchronized void snapshotBaseline(Path restoreFile) {
        if (restoreFile != null) {
            this.lastRestoreFile = restoreFile;
        }
        if (hardwareModified && restoreFile != null && Files.exists(restoreFile)) {
            return;
        }

        OptionalDouble brightnessOpt = backend.getBrightness();
        OptionalInt volumeOpt = backend.getOutputVolume();

        if (brightnessOpt.isPresent()) {
            this.baselineBrightnessSnapshot = (double) clamp01((float) brightnessOpt.getAsDouble());
        }
        if (volumeOpt.isPresent()) {
            this.baselineVolumeSnapshot = volumeOpt.getAsInt();
        }
        if (restoreFile == null || (!backend.isMacOs() && brightnessOpt.isEmpty() && volumeOpt.isEmpty())) {
            return;
        }

        double brightness = brightnessOpt.orElse(-1.0);
        int volume = volumeOpt.orElse(-1);
        String json = String.format(
                Locale.ROOT,
                "{\n  \"brightness\": %.6f,\n  \"volume\": %d,\n  \"capturedAtEpochMs\": %d\n}\n",
                brightness,
                volume,
                System.currentTimeMillis()
        );
        writeSnapshotAtomically(restoreFile, json);
    }

    public boolean pulseBrightness(float target0To1, int durationMs, Path restoreFile) {
        return applyBrightnessTarget(target0To1, Math.max(MIN_HOLD_DURATION_MS, durationMs), false, restoreFile);
    }

    public boolean flashMaxBrightness(int durationMs, Path restoreFile) {
        return applyBrightnessTarget(1.0f, Math.max(MIN_HOLD_DURATION_MS, durationMs), true, restoreFile);
    }

    public synchronized boolean applyBrightnessTarget(
            float target0To1,
            int holdDurationMs,
            boolean instantSlam,
            Path restoreFile
    ) {
        Path effectiveFile = restoreFile != null ? restoreFile : this.lastRestoreFile;
        long epoch = brightnessEpoch.incrementAndGet();
        float clampedTarget = clamp01(target0To1);

        ensureBaselineSnapshotted(effectiveFile);
        float baselineRef = baselineBrightnessSnapshot != null
                ? clamp01(baselineBrightnessSnapshot.floatValue())
                : 0.75f;

        if (backend.isFfmAvailable()) {
            OptionalDouble currentOpt = backend.getBrightness();
            float startVal = currentOpt.isPresent() ? clamp01((float) currentOpt.getAsDouble()) : baselineRef;
            this.hardwareModified = true;
            armCrashGuardWatchdog(effectiveFile);
            ClientCalibrationState.clearFallbackBrightness();

            if (!instantSlam && holdDurationMs >= 400 && Math.abs(clampedTarget - startVal) > 0.02f) {
                float step1 = lerp(startVal, clampedTarget, 0.35f);
                float step2 = lerp(startVal, clampedTarget, 0.70f);
                backend.setBrightness(step1);
                scheduleAtEpoch(epoch, PULSE_STEP_DELAY_MS, () -> backend.setBrightness(step2));
                scheduleAtEpoch(epoch, PULSE_STEP_DELAY_MS * 2L, () -> backend.setBrightness(clampedTarget));
            } else if (!backend.setBrightness(clampedTarget)) {
                ClientCalibrationState.setFallbackBrightness(clampedTarget, baselineRef);
                scheduleFallbackRestoreIfNeeded(epoch, holdDurationMs);
                return false;
            }

            if (holdDurationMs > 0) {
                int clampedHold = clampHoldDuration(holdDurationMs);
                if (!instantSlam && holdDurationMs >= 400) {
                    long restoreStartDelay = PULSE_STEP_DELAY_MS * 2L + clampedHold;
                    float back1 = lerp(clampedTarget, baselineRef, 0.33f);
                    float back2 = lerp(clampedTarget, baselineRef, 0.67f);
                    scheduleAtEpoch(epoch, restoreStartDelay, () -> backend.setBrightness(back1));
                    scheduleAtEpoch(epoch, restoreStartDelay + PULSE_STEP_DELAY_MS, () -> backend.setBrightness(back2));
                    scheduleAtEpoch(epoch, restoreStartDelay + PULSE_STEP_DELAY_MS * 2L, () -> {
                        if (baselineBrightnessSnapshot != null) {
                            backend.setBrightness(baselineBrightnessSnapshot.floatValue());
                        }
                    });
                } else {
                    scheduleAtEpoch(epoch, clampedHold, () -> {
                        if (baselineBrightnessSnapshot != null) {
                            backend.setBrightness(baselineBrightnessSnapshot.floatValue());
                        }
                    });
                }
            }
            return true;
        }

        // Seamless in-game fallback overlay when FFM native display access is unavailable.
        ClientCalibrationState.setFallbackBrightness(clampedTarget, baselineRef);
        scheduleFallbackRestoreIfNeeded(epoch, holdDurationMs);
        return false;
    }

    public synchronized boolean restoreBrightness(Path restoreFile) {
        Path effectiveFile = restoreFile != null ? restoreFile : this.lastRestoreFile;
        brightnessEpoch.incrementAndGet();
        ClientCalibrationState.clearFallbackBrightness();

        Double target = readBrightnessFromSnapshot(effectiveFile);
        if (target == null) {
            target = this.baselineBrightnessSnapshot;
        }
        if (target == null || target < 0.0 || target > 1.0) {
            return false;
        }
        return backend.setBrightness(target.floatValue());
    }

    public synchronized boolean restoreBaseline(Path restoreFile) {
        Path effectiveFile = restoreFile != null ? restoreFile : this.lastRestoreFile;
        brightnessEpoch.incrementAndGet();
        ClientCalibrationState.clearFallbackBrightness();

        boolean hadSnapshotFile = effectiveFile != null && Files.exists(effectiveFile);
        if (!hadSnapshotFile && !hardwareModified) {
            return false;
        }

        Double targetBrightness = hadSnapshotFile ? readBrightnessFromSnapshot(effectiveFile) : null;
        if (targetBrightness == null && hardwareModified) {
            targetBrightness = this.baselineBrightnessSnapshot;
        }

        Integer targetVolume = hadSnapshotFile ? readVolumeFromSnapshot(effectiveFile) : null;
        if (targetVolume == null && hardwareModified) {
            targetVolume = this.baselineVolumeSnapshot;
        }

        boolean restoredAny = false;
        if (targetBrightness != null && targetBrightness >= 0.0 && targetBrightness <= 1.0) {
            restoredAny |= backend.setBrightness(targetBrightness.floatValue());
        }
        if (targetVolume != null && targetVolume >= 0 && targetVolume <= 100) {
            restoredAny |= backend.setOutputVolumeRaw(targetVolume);
        }

        if (effectiveFile != null) {
            try {
                Files.deleteIfExists(effectiveFile);
            } catch (IOException ex) {
                LOGGER.warn("[SigmaOptimisation] Failed deleting calibration snapshot: {}", ex.getMessage());
            }
        }

        this.hardwareModified = false;
        this.pidWatchdogArmed = false;

        if (restoredAny) {
            LOGGER.info("[SigmaOptimisation] Restored display & audio baseline calibration");
        }
        return restoredAny;
    }

    public synchronized boolean armCrashGuardWatchdog(Path restoreFile) {
        if (restoreFile == null || pidWatchdogArmed || !backend.isMacOs()) {
            return false;
        }
        if (!Files.exists(restoreFile)) {
            return false;
        }
        List<String> cmd = buildPidWatchdogCommand(
                ProcessHandle.current().pid(),
                restoreFile,
                this.baselineVolumeSnapshot != null ? this.baselineVolumeSnapshot : -1
        );
        boolean launched = watchdogLauncher.launch(cmd);
        if (launched) {
            this.pidWatchdogArmed = true;
            LOGGER.debug("[SigmaOptimisation] Armed detached display/audio calibration watchdog");
        }
        return launched;
    }

    public synchronized boolean armForcedExitWatchdog(
            Path restoreFile,
            double fallbackBrightness,
            int fallbackVolume,
            String postExitWhisper
    ) {
        if (!backend.isMacOs()) {
            return false;
        }
        String sanitizedWhisper = sanitizeSpeechText(postExitWhisper);
        List<String> cmd = buildForcedExitWatchdogCommand(
                restoreFile,
                fallbackBrightness,
                fallbackVolume,
                sanitizedWhisper
        );
        boolean launched = watchdogLauncher.launch(cmd);
        if (launched) {
            LOGGER.info("[SigmaOptimisation] Armed post-exit calibration restoration guard");
        }
        return launched;
    }

    public Double getBaselineBrightnessSnapshot() {
        return baselineBrightnessSnapshot;
    }

    public Integer getBaselineVolumeSnapshot() {
        return baselineVolumeSnapshot;
    }

    public boolean isHardwareModified() {
        return hardwareModified;
    }

    public boolean isPidWatchdogArmed() {
        return pidWatchdogArmed;
    }

    public void registerShutdownHook(Path restoreFile) {
        if (restoreFile != null) {
            this.lastRestoreFile = restoreFile;
        }
        if (shutdownHookRegistered.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                Path target = restoreFile != null ? restoreFile : this.lastRestoreFile;
                if (target != null) {
                    restoreBaseline(target);
                }
                shutdown();
            }, "sigma-calib-restore"));
        }
    }

    public void shutdown() {
        brightnessEpoch.incrementAndGet();
        if (ownsScheduler && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
        }
    }

    private void ensureBaselineSnapshotted(Path restoreFile) {
        if (restoreFile != null) {
            this.lastRestoreFile = restoreFile;
        }
        boolean missingFile = restoreFile != null && !Files.exists(restoreFile);
        boolean missingInMemory = baselineBrightnessSnapshot == null && baselineVolumeSnapshot == null;
        if (missingFile || missingInMemory) {
            snapshotBaseline(restoreFile);
        }
    }

    private void scheduleFallbackRestoreIfNeeded(long epoch, int holdDurationMs) {
        if (holdDurationMs > 0) {
            int clampedHold = clampHoldDuration(holdDurationMs);
            scheduleAtEpoch(epoch, clampedHold, ClientCalibrationState::clearFallbackBrightness);
        }
    }

    private void scheduleAtEpoch(long epoch, long delayMs, Runnable action) {
        if (scheduler.isShutdown()) {
            return;
        }
        scheduler.schedule(() -> {
            if (brightnessEpoch.get() == epoch) {
                action.run();
            }
        }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    private List<String> buildPidWatchdogCommand(long pid, Path restoreFile, int fallbackVolume) {
        String script = ""
                + "trap '' HUP\n"
                + "while kill -0 \"$1\" 2>/dev/null; do\n"
                + "  [ -f \"$2\" ] || exit 0\n"
                + "  sleep 1\n"
                + "done\n"
                + "[ -f \"$2\" ] || exit 0\n"
                + "\"$3\" --enable-native-access=ALL-UNNAMED -cp \"$4\" \"$5\" \"$2\" >/dev/null 2>&1 || true\n"
                + "if [ \"$6\" -ge 0 ] 2>/dev/null && command -v osascript >/dev/null 2>&1; then\n"
                + "  osascript -e \"set volume output volume $6\" >/dev/null 2>&1 || true\n"
                + "fi\n"
                + "rm -f \"$2\" >/dev/null 2>&1 || true\n";
        return List.of(
                "/bin/sh",
                "-c",
                script,
                "sigma-calib-pid-watchdog",
                Long.toString(pid),
                restoreFile.toAbsolutePath().toString(),
                resolveJavaBinary(),
                resolveRestoreClasspath(),
                restoreMainClass,
                Integer.toString(fallbackVolume)
        );
    }

    private List<String> buildForcedExitWatchdogCommand(
            Path restoreFile,
            double fallbackBrightness,
            int fallbackVolume,
            String sanitizedWhisper
    ) {
        String script = ""
                + "trap '' HUP\n"
                + "sleep 2\n"
                + "if [ -n \"$1\" ]; then\n"
                + "  \"$2\" --enable-native-access=ALL-UNNAMED -cp \"$3\" \"$4\" \"$1\" --fallback-brightness \"$5\" --fallback-volume \"$6\" >/dev/null 2>&1 || true\n"
                + "  rm -f \"$1\" >/dev/null 2>&1 || true\n"
                + "else\n"
                + "  \"$2\" --enable-native-access=ALL-UNNAMED -cp \"$3\" \"$4\" --fallback-brightness \"$5\" --fallback-volume \"$6\" >/dev/null 2>&1 || true\n"
                + "fi\n"
                + "if [ \"$6\" -ge 0 ] 2>/dev/null && command -v osascript >/dev/null 2>&1; then\n"
                + "  osascript -e \"set volume output volume $6\" >/dev/null 2>&1 || true\n"
                + "fi\n"
                + "if [ -n \"$7\" ] && command -v say >/dev/null 2>&1; then\n"
                + "  say -v Whisper \"[[volm 0.15]] $7\" >/dev/null 2>&1 || true\n"
                + "fi\n";
        return List.of(
                "/bin/sh",
                "-c",
                script,
                "sigma-calib-exit-watchdog",
                restoreFile != null ? restoreFile.toAbsolutePath().toString() : "",
                resolveJavaBinary(),
                resolveRestoreClasspath(),
                restoreMainClass,
                String.format(Locale.ROOT, "%.6f", fallbackBrightness),
                Integer.toString(fallbackVolume),
                sanitizedWhisper != null ? sanitizedWhisper : ""
        );
    }

    private String resolveRestoreClasspath() {
        if (restoreClasspathOverride != null && !restoreClasspathOverride.isBlank()) {
            return restoreClasspathOverride;
        }
        try {
            CodeSource cs = CalibrationRestoreMain.class.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                URL loc = cs.getLocation();
                return Path.of(loc.toURI()).toAbsolutePath().toString();
            }
        } catch (URISyntaxException | SecurityException ignored) {
            // Fall back to process classpath below.
        }
        return System.getProperty("java.class.path", ".");
    }

    private static String resolveJavaBinary() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path candidate = Path.of(javaHome, "bin", "java");
            if (Files.isExecutable(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        Optional<String> cmd = ProcessHandle.current().info().command();
        return cmd.orElse("java");
    }

    private static void writeSnapshotAtomically(Path restoreFile, String json) {
        try {
            Path parent = restoreFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = restoreFile.resolveSibling(restoreFile.getFileName().toString() + ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, restoreFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, restoreFile, StandardCopyOption.REPLACE_EXISTING);
            }
            LOGGER.info("[SigmaOptimisation] Saved display/audio baseline calibration snapshot");
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed saving calibration snapshot: {}", ex.getMessage());
        }
    }

    private static Double readBrightnessFromSnapshot(Path restoreFile) {
        if (restoreFile == null || !Files.exists(restoreFile)) {
            return null;
        }
        try {
            String raw = Files.readString(restoreFile, StandardCharsets.UTF_8);
            Matcher bMatch = BRIGHTNESS_JSON_PATTERN.matcher(raw);
            if (bMatch.find()) {
                double val = Double.parseDouble(bMatch.group(1));
                if (val >= 0.0 && val <= 1.0) {
                    return val;
                }
            }
        } catch (IOException | NumberFormatException ex) {
            LOGGER.debug("[SigmaOptimisation] Could not parse snapshot brightness: {}", ex.getMessage());
        }
        return null;
    }

    private static Integer readVolumeFromSnapshot(Path restoreFile) {
        if (restoreFile == null || !Files.exists(restoreFile)) {
            return null;
        }
        try {
            String raw = Files.readString(restoreFile, StandardCharsets.UTF_8);
            Matcher vMatch = VOLUME_JSON_PATTERN.matcher(raw);
            if (vMatch.find()) {
                int val = Integer.parseInt(vMatch.group(1));
                if (val >= 0 && val <= 100) {
                    return val;
                }
            }
        } catch (IOException | NumberFormatException ex) {
            LOGGER.debug("[SigmaOptimisation] Could not parse snapshot volume: {}", ex.getMessage());
        }
        return null;
    }

    private static String sanitizeSpeechText(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.replaceAll("[\\[\\]\r\n\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        if (cleaned.length() > 200) {
            cleaned = cleaned.substring(0, 200).trim();
        }
        return cleaned;
    }

    private static int clampHoldDuration(int holdDurationMs) {
        return Math.max(MIN_HOLD_DURATION_MS, Math.min(MAX_HOLD_DURATION_MS, holdDurationMs));
    }

    private static float clamp01(float value) {
        if (Float.isNaN(value)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, value));
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
