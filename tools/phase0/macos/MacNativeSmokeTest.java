import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Standalone Java 25 FFM smoke test for Phase 0.2 on Apple Silicon macOS.
 * Run directly on a MacBook via:
 *   java --enable-native-access=ALL-UNNAMED tools/phase0/macos/MacNativeSmokeTest.java [--with-tts]
 */
public final class MacNativeSmokeTest {
    private static final String CORE_GRAPHICS_PATH =
            "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics";
    private static final String DISPLAY_SERVICES_PATH =
            "/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices";

    private MacNativeSmokeTest() {
    }

    public static void main(String[] args) {
        boolean withTts = Arrays.asList(args).contains("--with-tts");
        String osName = System.getProperty("os.name", "");
        String osArch = System.getProperty("os.arch", "");
        System.out.printf("[Phase 0.2] OS=%s Arch=%s Java=%s Time=%s%n",
                osName, osArch, System.getProperty("java.version"), LocalDateTime.now());

        if (!osName.toLowerCase(Locale.ROOT).contains("mac")) {
            System.err.println("[FAIL] MacNativeSmokeTest must be executed on macOS.");
            System.exit(1);
        }

        boolean brightnessPass = false;
        boolean volumePass = false;
        boolean batteryPass = false;
        boolean ttsPass = !withTts;

        Float initialBrightness = null;
        Integer initialVolume = null;
        MethodHandle setBrightnessHandle = null;
        int mainDisplayId = 0;

        try {
            Linker linker = Linker.nativeLinker();
            SymbolLookup cgLookup = SymbolLookup.libraryLookup(CORE_GRAPHICS_PATH, Arena.global());
            SymbolLookup dsLookup = SymbolLookup.libraryLookup(DISPLAY_SERVICES_PATH, Arena.global());

            MethodHandle cgMainDisplayId = linker.downcallHandle(
                    cgLookup.find("CGMainDisplayID").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT)
            );
            MethodHandle dsGetBrightness = linker.downcallHandle(
                    dsLookup.find("DisplayServicesGetBrightness").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
            );
            setBrightnessHandle = linker.downcallHandle(
                    dsLookup.find("DisplayServicesSetBrightness").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT)
            );

            mainDisplayId = (int) cgMainDisplayId.invokeExact();
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment outFloat = arena.allocate(ValueLayout.JAVA_FLOAT);
                int errGet = (int) dsGetBrightness.invokeExact(mainDisplayId, outFloat);
                if (errGet == 0) {
                    initialBrightness = outFloat.get(ValueLayout.JAVA_FLOAT, 0);
                    float target = initialBrightness > 0.25f
                            ? Math.max(0.05f, initialBrightness - 0.15f)
                            : Math.min(0.95f, initialBrightness + 0.15f);
                    int errSet = (int) setBrightnessHandle.invokeExact(mainDisplayId, target);
                    Thread.sleep(1200L);
                    int errReadBack = (int) dsGetBrightness.invokeExact(mainDisplayId, outFloat);
                    float readBack = outFloat.get(ValueLayout.JAVA_FLOAT, 0);
                    System.out.printf(Locale.ROOT,
                            "[Brightness] display=%d initial=%.4f target=%.4f readBack=%.4f errSet=%d errRead=%d%n",
                            mainDisplayId, initialBrightness, target, readBack, errSet, errReadBack);
                    brightnessPass = (errSet == 0 && errReadBack == 0 && Math.abs(readBack - target) < 0.08f);
                } else {
                    System.err.printf("[Brightness] DisplayServicesGetBrightness failed err=%d%n", errGet);
                }
            }

            Optional<String> volOut = runCommand(4, "osascript", "-e", "output volume of (get volume settings)");
            if (volOut.isPresent()) {
                initialVolume = Integer.parseInt(volOut.get().trim());
                int safeDip = Math.max(0, initialVolume - 5);
                Optional<String> dipRes = runCommand(4, "osascript", "-e", "set volume output volume " + safeDip);
                Thread.sleep(350L);
                Optional<String> readBackVol = runCommand(4, "osascript", "-e", "output volume of (get volume settings)");
                System.out.printf("[Volume] initial=%d safeDip=%d readBack=%s%n",
                        initialVolume, safeDip, readBackVol.map(String::trim).orElse("ERR"));
                volumePass = dipRes.isPresent() && readBackVol.isPresent();
            } else {
                System.err.println("[Volume] osascript volume read failed");
            }

            Optional<String> batt = runCommand(4, "pmset", "-g", "batt");
            if (batt.isPresent() && !batt.get().isBlank()) {
                System.out.println("[Battery] " + batt.get().trim().replace('\n', ' '));
                batteryPass = true;
            } else {
                System.err.println("[Battery] pmset -g batt returned no output");
            }

            if (withTts) {
                Optional<String> sayRes = runCommand(8, "say", "-v", "Whisper", "[[volm 0.12]] calibration complete");
                ttsPass = sayRes.isPresent();
                System.out.println("[TTS] say -v Whisper pass=" + ttsPass);
            }
        } catch (Throwable t) {
            System.err.println("[FAIL] Exception during macOS probe: " + t);
            t.printStackTrace(System.err);
        } finally {
            if (initialBrightness != null && setBrightnessHandle != null) {
                try {
                    int errRestore = (int) setBrightnessHandle.invokeExact(mainDisplayId, initialBrightness);
                    System.out.printf(Locale.ROOT, "[Restore] brightness=%.4f err=%d%n", initialBrightness, errRestore);
                } catch (Throwable t) {
                    System.err.println("[Restore] brightness restore error: " + t.getMessage());
                }
            }
            if (initialVolume != null) {
                runCommand(4, "osascript", "-e", "set volume output volume " + initialVolume);
                System.out.printf("[Restore] volume=%d%n", initialVolume);
            }
        }

        boolean allPass = brightnessPass && volumePass && batteryPass && ttsPass;
        System.out.printf("[SUMMARY] brightness=%s volume=%s battery=%s tts=%s overall=%s%n",
                brightnessPass, volumePass, batteryPass, ttsPass, allPass ? "PASS" : "FAIL");
        if (!allPass) {
            System.exit(1);
        }
    }

    private static Optional<String> runCommand(int timeoutSeconds, String... command) {
        try {
            Process proc = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return Optional.empty();
            }
            byte[] data = proc.getInputStream().readAllBytes();
            if (proc.exitValue() != 0) {
                return Optional.empty();
            }
            return Optional.of(new String(data, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            return Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
