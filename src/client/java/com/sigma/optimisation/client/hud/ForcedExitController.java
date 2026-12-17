package com.sigma.optimisation.client.hud;

import com.sigma.optimisation.client.audio.AudioCacheCalibrationHook;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.OptionalInt;

/**
 * Coordinates clean hardware restoration, detached post-exit watchdog arming,
 * opaque audio cache flag creation, and controlled client shutdown on forced exit.
 */
public final class ForcedExitController {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final int EXIT_HOLD_TICKS = 30; // ~1.5s at 20 TPS

    private static volatile boolean exiting = false;
    private static volatile int shutdownDelayTicks = -1;

    private ForcedExitController() {
    }

    public static void triggerForcedExit(
            Minecraft client,
            SigmaPayloads.ForcedExitPayload payload,
            MacNativeBridge macBridge,
            Path restoreFile,
            Path cacheFlagFile
    ) {
        if (payload == null) {
            return;
        }
        String noticeText = payload.disconnectMessage().isBlank() ? "you failed" : payload.disconnectMessage();

        if (payload.writeCacheFlag() && cacheFlagFile != null) {
            AudioCacheCalibrationHook.writeArmedFlag(cacheFlagFile);
        }

        if (macBridge != null) {
            Double baselineBrightnessObj = macBridge.getBaselineBrightnessSnapshot();
            double fallbackBrightness = baselineBrightnessObj != null ? baselineBrightnessObj : -1.0;

            Integer baselineVolObj = macBridge.getBaselineVolumeSnapshot();
            int fallbackVolume = baselineVolObj != null
                    ? baselineVolObj
                    : macBridge.getOutputVolume().orElse(-1);

            macBridge.armForcedExitWatchdog(
                    restoreFile,
                    fallbackBrightness,
                    fallbackVolume,
                    payload.postExitWhisper()
            );
            macBridge.restoreBaseline(restoreFile);
        }

        AudioCacheCalibrationHook.cancelActivePlayback();
        ProceduralSawtoothSynth.stopAllActivePlayback();
        ClientCalibrationState.resetAll();
        ClientCalibrationState.recordExitNotice(noticeText);

        exiting = true;
        shutdownDelayTicks = EXIT_HOLD_TICKS;
        LOGGER.info("[SigmaOptimisation] Initiating calibrated session exit");

        if (client != null) {
            client.execute(() -> {
                Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                client.updateTitle();
                CalibrationNoticeScreen noticeScreen = new CalibrationNoticeScreen(noticeText);
                if (client.level != null) {
                    client.disconnect(noticeScreen, false, true);
                } else {
                    client.gui.setScreen(noticeScreen);
                }
            });
        }
    }

    public static void tick(Minecraft client) {
        if (!exiting || shutdownDelayTicks < 0) {
            return;
        }
        int remaining = --shutdownDelayTicks;
        if (remaining <= 0) {
            exiting = false;
            shutdownDelayTicks = -1;
            if (client != null) {
                client.stop();
            }
        }
    }

    public static void cancelPendingExit() {
        exiting = false;
        shutdownDelayTicks = -1;
    }

    public static boolean isExiting() {
        return exiting;
    }
}
