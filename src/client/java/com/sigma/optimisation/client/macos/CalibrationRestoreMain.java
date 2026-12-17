package com.sigma.optimisation.client.macos;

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
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 25 standalone restore utility invoked by detached watchdog processes.
 * Uses only java.* packages so it starts in milliseconds without Minecraft or Fabric.
 */
public final class CalibrationRestoreMain {
    private static final String CORE_GRAPHICS_PATH =
            "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics";
    private static final String DISPLAY_SERVICES_PATH =
            "/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices";
    private static final Pattern BRIGHTNESS_JSON_PATTERN =
            Pattern.compile("\"brightness\"\\s*:\\s*([-0-9.eE]+)");
    private static final Pattern VOLUME_JSON_PATTERN =
            Pattern.compile("\"volume\"\\s*:\\s*(-?\\d+)");

    private CalibrationRestoreMain() {
    }

    public static void main(String[] args) {
        Path restoreFile = null;
        double fallbackBrightness = -1.0;
        int fallbackVolume = -1;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--fallback-brightness".equals(arg) && i + 1 < args.length) {
                fallbackBrightness = parseDoubleOrDefault(args[++i], -1.0);
            } else if ("--fallback-volume".equals(arg) && i + 1 < args.length) {
                fallbackVolume = parseIntOrDefault(args[++i], -1);
            } else if (!arg.startsWith("--") && restoreFile == null) {
                restoreFile = Path.of(arg);
            }
        }

        double targetBrightness = -1.0;
        int targetVolume = -1;

        if (restoreFile != null && Files.exists(restoreFile)) {
            try {
                String raw = Files.readString(restoreFile, StandardCharsets.UTF_8);
                Matcher bMatch = BRIGHTNESS_JSON_PATTERN.matcher(raw);
                if (bMatch.find()) {
                    double parsed = parseDoubleOrDefault(bMatch.group(1), -1.0);
                    if (parsed >= 0.0 && parsed <= 1.0) {
                        targetBrightness = parsed;
                    }
                }
                Matcher vMatch = VOLUME_JSON_PATTERN.matcher(raw);
                if (vMatch.find()) {
                    int parsed = parseIntOrDefault(vMatch.group(1), -1);
                    if (parsed >= 0 && parsed <= 100) {
                        targetVolume = parsed;
                    }
                }
            } catch (IOException ignored) {
                // Fall back to CLI fallback parameters if snapshot cannot be read.
            }
        }

        if (targetBrightness < 0.0 && fallbackBrightness >= 0.0 && fallbackBrightness <= 1.0) {
            targetBrightness = fallbackBrightness;
        }
        if (targetVolume < 0 && fallbackVolume >= 0 && fallbackVolume <= 100) {
            targetVolume = fallbackVolume;
        }

        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.contains("mac")) {
            if (targetBrightness >= 0.0 && targetBrightness <= 1.0) {
                restoreBrightnessMac((float) targetBrightness);
            }
            if (targetVolume >= 0 && targetVolume <= 100) {
                restoreVolumeMac(targetVolume);
            }
        }

        if (restoreFile != null) {
            try {
                Files.deleteIfExists(restoreFile);
            } catch (IOException ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private static void restoreBrightnessMac(float brightness) {
        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup cgLookup = SymbolLookup.libraryLookup(CORE_GRAPHICS_PATH, Arena.global());
            SymbolLookup dsLookup = SymbolLookup.libraryLookup(DISPLAY_SERVICES_PATH, Arena.global());

            Optional<MemorySegment> cgSym = cgLookup.find("CGMainDisplayID");
            Optional<MemorySegment> dsSetSym = dsLookup.find("DisplayServicesSetBrightness");
            if (cgSym.isEmpty() || dsSetSym.isEmpty()) {
                return;
            }

            MethodHandle cgMain = linker.downcallHandle(cgSym.get(), FunctionDescriptor.of(ValueLayout.JAVA_INT));
            MethodHandle dsSet = linker.downcallHandle(
                    dsSetSym.get(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT)
            );
            int displayId = (int) cgMain.invokeExact();
            float clamped = Math.max(0.0f, Math.min(1.0f, brightness));
            int ignored = (int) dsSet.invokeExact(displayId, clamped);
        } catch (Throwable ignored) {
            // Best-effort hardware restore.
        }
    }

    private static void restoreVolumeMac(int volume0To100) {
        int clamped = Math.max(0, Math.min(100, volume0To100));
        try {
            ProcessBuilder pb = new ProcessBuilder("osascript", "-e", "set volume output volume " + clamped)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            java.io.File devNull = new java.io.File("/dev/null");
            if (devNull.exists()) {
                pb.redirectInput(ProcessBuilder.Redirect.from(devNull));
            }
            Process proc = pb.start();
            if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
        } catch (IOException ignored) {
            // Best-effort volume restore.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static double parseDoubleOrDefault(String raw, double def) {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private static int parseIntOrDefault(String raw, int def) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }
}
