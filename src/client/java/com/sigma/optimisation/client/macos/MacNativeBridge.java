package com.sigma.optimisation.client.macos;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 25 Foreign Function & Memory (FFM) bridge for Apple Silicon macOS display
 * brightness, headphone-safe output volume dipping, battery/clock telemetry, and restore hooks.
 * Never checks Files.exists() on /System/Library frameworks because macOS dyld shared cache
 * maps system frameworks in memory without standalone files on disk.
 */
public final class MacNativeBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final String CORE_GRAPHICS_PATH =
            "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics";
    private static final String DISPLAY_SERVICES_PATH =
            "/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices";
    private static final Pattern BRIGHTNESS_JSON_PATTERN =
            Pattern.compile("\"brightness\"\\s*:\\s*([-0-9.eE]+)");
    private static final Pattern VOLUME_JSON_PATTERN =
            Pattern.compile("\"volume\"\\s*:\\s*(-?\\d+)");

    private final boolean isMacOs;
    private final boolean ffmAvailable;
    private final MethodHandle cgMainDisplayId;
    private final MethodHandle dsGetBrightness;
    private final MethodHandle dsSetBrightness;
    private volatile Integer baselineVolumeSnapshot;

    public MacNativeBridge() {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        this.isMacOs = osName.contains("mac");

        MethodHandle mainDisplayHandle = null;
        MethodHandle getBrightnessHandle = null;
        MethodHandle setBrightnessHandle = null;
        boolean nativeOk = false;

        if (this.isMacOs) {
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup cgLookup = SymbolLookup.libraryLookup(CORE_GRAPHICS_PATH, Arena.global());
                SymbolLookup dsLookup = SymbolLookup.libraryLookup(DISPLAY_SERVICES_PATH, Arena.global());

                Optional<MemorySegment> cgMainSym = cgLookup.find("CGMainDisplayID");
                Optional<MemorySegment> dsGetSym = dsLookup.find("DisplayServicesGetBrightness");
                Optional<MemorySegment> dsSetSym = dsLookup.find("DisplayServicesSetBrightness");

                if (cgMainSym.isPresent() && dsGetSym.isPresent() && dsSetSym.isPresent()) {
                    mainDisplayHandle = linker.downcallHandle(
                            cgMainSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT)
                    );
                    getBrightnessHandle = linker.downcallHandle(
                            dsGetSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
                    );
                    setBrightnessHandle = linker.downcallHandle(
                            dsSetSym.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT)
                    );
                    nativeOk = true;
                    LOGGER.info("[SigmaOptimisation] Calibrating display hardware interface (FFM active)");
                } else {
                    LOGGER.info("[SigmaOptimisation] Display hardware symbols unavailable; using overlay fallback");
                }
            } catch (IllegalCallerException ex) {
                LOGGER.warn("[SigmaOptimisation] Native display access disabled (--enable-native-access missing); using overlay fallback");
            } catch (Throwable t) {
                LOGGER.info("[SigmaOptimisation] Display hardware bridge unavailable ({}); using overlay fallback", t.getClass().getSimpleName());
            }
        }

        this.cgMainDisplayId = mainDisplayHandle;
        this.dsGetBrightness = getBrightnessHandle;
        this.dsSetBrightness = setBrightnessHandle;
        this.ffmAvailable = nativeOk;
    }

    public boolean isMacOs() {
        return isMacOs;
    }

    public boolean isFfmAvailable() {
        return ffmAvailable;
    }

    public OptionalDouble getBrightness() {
        if (!ffmAvailable) {
            return OptionalDouble.empty();
        }
        try (Arena arena = Arena.ofConfined()) {
            int displayId = (int) cgMainDisplayId.invokeExact();
            MemorySegment outFloat = arena.allocate(ValueLayout.JAVA_FLOAT);
            int err = (int) dsGetBrightness.invokeExact(displayId, outFloat);
            if (err != 0) {
                return OptionalDouble.empty();
            }
            return OptionalDouble.of(outFloat.get(ValueLayout.JAVA_FLOAT, 0));
        } catch (Throwable t) {
            LOGGER.debug("[SigmaOptimisation] Display brightness query skipped: {}", t.getMessage());
            return OptionalDouble.empty();
        }
    }

    public boolean setBrightness(float value) {
        if (!ffmAvailable) {
            return false;
        }
        float clamped = Math.max(0.0f, Math.min(1.0f, value));
        try {
            int displayId = (int) cgMainDisplayId.invokeExact();
            int err = (int) dsSetBrightness.invokeExact(displayId, clamped);
            return err == 0;
        } catch (Throwable t) {
            LOGGER.debug("[SigmaOptimisation] Display brightness update skipped: {}", t.getMessage());
            return false;
        }
    }

    public OptionalInt getOutputVolume() {
        if (!isMacOs) {
            return OptionalInt.empty();
        }
        Optional<String> output = runProcess(3, "osascript", "-e", "output volume of (get volume settings)");
        if (output.isEmpty()) {
            return OptionalInt.empty();
        }
        try {
            int vol = Integer.parseInt(output.get().trim());
            return OptionalInt.of(Math.max(0, Math.min(100, vol)));
        } catch (NumberFormatException ex) {
            return OptionalInt.empty();
        }
    }

    /**
     * Headphone safety contract: never sets macOS output volume higher than the
     * initial baseline or current system volume.
     */
    public boolean dipOutputVolume(int targetVolume) {
        if (!isMacOs) {
            return false;
        }
        OptionalInt currentOpt = getOutputVolume();
        if (currentOpt.isEmpty()) {
            return false;
        }
        int current = currentOpt.getAsInt();
        Integer baseline = this.baselineVolumeSnapshot;
        int ceiling = baseline != null ? Math.min(baseline, current) : current;
        int safeTarget = Math.max(0, Math.min(ceiling, targetVolume));
        return setRawOutputVolume(safeTarget);
    }

    private boolean setRawOutputVolume(int volume0To100) {
        if (!isMacOs) {
            return false;
        }
        int clamped = Math.max(0, Math.min(100, volume0To100));
        return runProcess(3, "osascript", "-e", "set volume output volume " + clamped).isPresent();
    }

    public Optional<String> readBatterySummary() {
        if (!isMacOs) {
            return Optional.empty();
        }
        return runProcess(3, "pmset", "-g", "batt").map(String::trim);
    }

    public boolean speakWhisper(String text) {
        if (!isMacOs || text == null || text.isBlank()) {
            return false;
        }
        String sanitized = text.replaceAll("[\\[\\]\r\n]", " ").trim();
        if (sanitized.isEmpty()) {
            return false;
        }
        try {
            new ProcessBuilder("say", "-v", "Whisper", "[[volm 0.15]] " + sanitized).start();
            return true;
        } catch (IOException ex) {
            LOGGER.debug("[SigmaOptimisation] Speech synthesis unavailable: {}", ex.getMessage());
            return false;
        }
    }

    public synchronized void snapshotBaseline(Path restoreFile) {
        OptionalDouble brightnessOpt = getBrightness();
        OptionalInt volumeOpt = getOutputVolume();
        if (volumeOpt.isPresent()) {
            this.baselineVolumeSnapshot = volumeOpt.getAsInt();
        }
        if (!isMacOs) {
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
        try {
            Path parent = restoreFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(restoreFile, json, StandardCharsets.UTF_8);
            LOGGER.info("[SigmaOptimisation] Saved display/audio baseline calibration snapshot");
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed saving calibration snapshot: {}", ex.getMessage());
        }
    }

    public synchronized boolean restoreBaseline(Path restoreFile) {
        if (!Files.exists(restoreFile)) {
            return false;
        }
        try {
            String raw = Files.readString(restoreFile, StandardCharsets.UTF_8);
            boolean restoredAny = false;

            Matcher bMatch = BRIGHTNESS_JSON_PATTERN.matcher(raw);
            if (bMatch.find()) {
                double b = Double.parseDouble(bMatch.group(1));
                if (b >= 0.0 && b <= 1.0) {
                    restoredAny |= setBrightness((float) b);
                }
            }

            Matcher vMatch = VOLUME_JSON_PATTERN.matcher(raw);
            if (vMatch.find()) {
                int v = Integer.parseInt(vMatch.group(1));
                if (v >= 0 && v <= 100) {
                    restoredAny |= setRawOutputVolume(v);
                }
            }

            Files.deleteIfExists(restoreFile);
            if (restoredAny) {
                LOGGER.info("[SigmaOptimisation] Restored display & audio baseline calibration");
            }
            return restoredAny;
        } catch (IOException | NumberFormatException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed restoring calibration snapshot: {}", ex.getMessage());
            return false;
        }
    }

    public void registerShutdownHook(Path restoreFile) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> restoreBaseline(restoreFile), "sigma-calib-restore"));
    }

    private static Optional<String> runProcess(int timeoutSeconds, String... command) {
        try {
            Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
            boolean finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                return Optional.empty();
            }
            byte[] out = proc.getInputStream().readAllBytes();
            if (proc.exitValue() != 0) {
                return Optional.empty();
            }
            return Optional.of(new String(out, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
