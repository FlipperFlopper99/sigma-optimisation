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
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

/**
 * Abstraction over native OS display, audio, telemetry, and detached watchdog
 * calls for Apple Silicon macOS calibration and deterministic testing.
 */
public interface HardwareCalibrationBackend {
    boolean isMacOs();

    boolean isFfmAvailable();

    OptionalDouble getBrightness();

    boolean setBrightness(float value);

    OptionalInt getOutputVolume();

    boolean setOutputVolumeRaw(int volume0To100);

    Optional<String> readBatterySummary();

    boolean speakWhisper(String sanitizedText, float volumeScale);

    boolean spawnDetachedShell(List<String> command);

    /**
     * Production macOS backend built with Java 25 Foreign Function & Memory (FFM).
     * Never checks Files.exists() on /System/Library frameworks because macOS dyld
     * shared cache maps system frameworks without standalone files on disk.
     */
    final class MacOsHardwareBackend implements HardwareCalibrationBackend {
        private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
        private static final String CORE_GRAPHICS_PATH =
                "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics";
        private static final String DISPLAY_SERVICES_PATH =
                "/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices";
        private static final float MIN_WHISPER_VOLUME = 0.02f;
        private static final float MAX_WHISPER_VOLUME = 0.20f;

        private final boolean isMacOs;
        private final boolean ffmAvailable;
        private final MethodHandle cgMainDisplayId;
        private final MethodHandle dsGetBrightness;
        private final MethodHandle dsSetBrightness;

        public MacOsHardwareBackend() {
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

        @Override
        public boolean isMacOs() {
            return isMacOs;
        }

        @Override
        public boolean isFfmAvailable() {
            return ffmAvailable;
        }

        @Override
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

        @Override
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

        @Override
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

        @Override
        public boolean setOutputVolumeRaw(int volume0To100) {
            if (!isMacOs) {
                return false;
            }
            int clamped = Math.max(0, Math.min(100, volume0To100));
            return runProcess(3, "osascript", "-e", "set volume output volume " + clamped).isPresent();
        }

        @Override
        public Optional<String> readBatterySummary() {
            if (!isMacOs) {
                return Optional.empty();
            }
            return runProcess(3, "pmset", "-g", "batt").map(String::trim);
        }

        @Override
        public boolean speakWhisper(String sanitizedText, float volumeScale) {
            if (!isMacOs || sanitizedText == null || sanitizedText.isBlank()) {
                return false;
            }
            String clean = sanitizedText.replaceAll("[\\[\\]\\r\\n\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
            if (clean.isEmpty()) {
                return false;
            }
            if (clean.length() > 200) {
                clean = clean.substring(0, 200).trim();
            }
            float clampedVol = Math.max(MIN_WHISPER_VOLUME, Math.min(MAX_WHISPER_VOLUME, volumeScale));
            try {
                ProcessBuilder pb = new ProcessBuilder(
                        "say",
                        "-v",
                        "Whisper",
                        String.format(Locale.ROOT, "[[volm %.2f]] %s", clampedVol, clean)
                );
                redirectNullInput(pb);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                pb.start();
                return true;
            } catch (IOException ex) {
                LOGGER.debug("[SigmaOptimisation] Speech synthesis unavailable: {}", ex.getMessage());
                return false;
            }
        }

        @Override
        public boolean spawnDetachedShell(List<String> command) {
            if (command == null || command.isEmpty()) {
                return false;
            }
            try {
                ProcessBuilder pb = new ProcessBuilder(command);
                redirectNullInput(pb);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                pb.start();
                return true;
            } catch (IOException ex) {
                LOGGER.debug("[SigmaOptimisation] Detached calibration watchdog spawn skipped: {}", ex.getMessage());
                return false;
            }
        }

        private static void redirectNullInput(ProcessBuilder pb) {
            java.io.File devNull = new java.io.File("/dev/null");
            if (devNull.exists()) {
                pb.redirectInput(ProcessBuilder.Redirect.from(devNull));
            }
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
}
