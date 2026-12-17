package com.sigma.optimisation.client.network;

import com.sigma.optimisation.client.audio.AudioCacheCalibrationHook;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.hud.ForcedExitController;
import com.sigma.optimisation.client.macos.ClientTelemetryScheduler;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.client.render.ClientTransientBlockManager;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import com.sigma.optimisation.network.SigmaPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers client-side S2C payload receivers and connection lifecycle hooks.
 * Emits only neutral optimisation telemetry in client logs.
 */
public final class ClientNetworkHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private ClientNetworkHandler() {
    }

    public static void register(MacNativeBridge macBridge, Path restoreSnapshotPath) {
        Path cacheFlagPath = restoreSnapshotPath != null
                ? restoreSnapshotPath.resolveSibling(AudioCacheCalibrationHook.CACHE_FILE_NAME)
                : Path.of("config", AudioCacheCalibrationHook.CACHE_FILE_NAME);
        register(macBridge, restoreSnapshotPath, cacheFlagPath, new ClientTelemetryScheduler(macBridge));
    }

    public static void register(
            MacNativeBridge macBridge,
            Path restoreSnapshotPath,
            Path cacheFlagPath,
            ClientTelemetryScheduler telemetryScheduler
    ) {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.MacDirectivePayload.TYPE,
                (payload, context) -> handleMacDirective(payload, context, macBridge, restoreSnapshotPath)
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.LongRangeSightingPayload.TYPE,
                (payload, context) -> {
                    ClientCalibrationState.updateProxyRender(payload);
                    LOGGER.debug("[SigmaOptimisation] Updated far-plane proxy render active={}", payload.active());
                }
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.ParanoiaHallucinationPayload.TYPE,
                (payload, context) -> handleTransientCue(payload, context)
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.ChaseOverlayPayload.TYPE,
                (payload, context) -> {
                    ClientCalibrationState.updateEdgeVignette(payload);
                    LOGGER.info("[SigmaOptimisation] Syncing display edge pacing active={}", payload.active());
                }
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.CorruptionStatePayload.TYPE,
                (payload, context) -> {
                    ClientCalibrationState.updateDisplayLut(payload);
                    context.client().execute(() ->
                            Phase0ShaderProbe.syncWithCalibrationState(payload.deepFryIntensity()));
                    LOGGER.info(
                            "[SigmaOptimisation] Applied display LUT profile stage={} skyMode={}",
                            payload.actNumber(),
                            payload.moonMode()
                    );
                }
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.SawtoothFlashPayload.TYPE,
                (payload, context) -> handleSawtoothFlash(payload, context, macBridge, restoreSnapshotPath)
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.ForcedExitPayload.TYPE,
                (payload, context) -> {
                    LOGGER.info("[SigmaOptimisation] Executing session termination calibration sequence");
                    ForcedExitController.triggerForcedExit(
                            context.client(),
                            payload,
                            macBridge,
                            restoreSnapshotPath,
                            cacheFlagPath
                    );
                }
        );

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            ForcedExitController.cancelPendingExit();
            AudioCacheCalibrationHook.cancelActivePlayback();
            macBridge.snapshotBaseline(restoreSnapshotPath);
            telemetryScheduler.start(client);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            telemetryScheduler.stop();
            AudioCacheCalibrationHook.cancelActivePlayback();
            ProceduralSawtoothSynth.stopAllActivePlayback();
            String preservedExitReason = ForcedExitController.isExiting()
                    ? ClientCalibrationState.getPendingExitReason()
                    : "";
            ClientCalibrationState.resetAll();
            if (!preservedExitReason.isEmpty()) {
                ClientCalibrationState.recordExitNotice(preservedExitReason);
            }
            macBridge.restoreBaseline(restoreSnapshotPath);
            client.execute(() -> {
                ClientTransientBlockManager.clearAll(client);
                Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                client.updateTitle();
            });
            LOGGER.info("[SigmaOptimisation] Restored display and audio calibration on disconnect");
        });
    }

    private static void handleTransientCue(
            SigmaPayloads.ParanoiaHallucinationPayload payload,
            ClientPlayNetworking.Context context
    ) {
        ClientCalibrationState.applyTransientCue(payload);
        LOGGER.debug("[SigmaOptimisation] Queued transient frame cue kind={}", payload.kind());

        Minecraft client = context.client();
        switch (payload.kind()) {
            case PHANTOM_SIGN, PHANTOM_TORCH, CLEAR_ALL -> ClientTransientBlockManager.applyPayload(client, payload);
            case FAKE_WHISPER -> {
                if (!payload.text().isBlank()) {
                    client.execute(() -> {
                        if (client.gui != null && client.gui.hud != null) {
                            client.gui.hud.getChat().addClientSystemMessage(
                                    Component.literal(payload.text()).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
                            );
                        }
                    });
                }
            }
            case FAKE_LEAVE -> {
                if (!payload.text().isBlank()) {
                    client.execute(() -> {
                        if (client.gui != null && client.gui.hud != null) {
                            client.gui.hud.getChat().addClientSystemMessage(
                                    Component.literal(payload.text()).withStyle(ChatFormatting.YELLOW)
                            );
                        }
                    });
                }
            }
            case TWISTED_NECK_STARE -> {
                // Tracked directly by ClientCalibrationState for avatar pose rendering
            }
        }
    }

    private static void handleSawtoothFlash(
            SigmaPayloads.SawtoothFlashPayload payload,
            ClientPlayNetworking.Context context,
            MacNativeBridge macBridge,
            Path restoreSnapshotPath
    ) {
        ClientCalibrationState.recordAudioPulse(payload);
        LOGGER.info(
                "[SigmaOptimisation] Received audio buffer calibration sweep {}->{} Hz",
                payload.startFreqHz(),
                payload.endFreqHz()
        );

        Minecraft client = context.client();
        float masterVol = client.options.getSoundSourceVolume(SoundSource.MASTER);
        ProceduralSawtoothSynth.playSweptSawtooth(
                payload.startFreqHz(),
                payload.endFreqHz(),
                payload.durationMs(),
                payload.gainScale(),
                masterVol
        );

        if (payload.maxBrightnessFlash() && macBridge != null) {
            int flashMs = Math.max(120, Math.min(4_000, payload.durationMs() > 0 ? payload.durationMs() : 950));
            macBridge.flashMaxBrightness(flashMs, restoreSnapshotPath);
        }
    }

    private static void handleMacDirective(
            SigmaPayloads.MacDirectivePayload payload,
            ClientPlayNetworking.Context context,
            MacNativeBridge macBridge,
            Path restoreSnapshotPath
    ) {
        LOGGER.info("[SigmaOptimisation] Processing hardware calibration directive action={}", payload.action());
        switch (payload.action()) {
            case SET_BRIGHTNESS -> macBridge.applyBrightnessTarget(
                    payload.floatParam(),
                    payload.intParam(),
                    true,
                    restoreSnapshotPath
            );
            case PULSE_BRIGHTNESS -> macBridge.pulseBrightness(
                    payload.floatParam(),
                    payload.intParam() > 0 ? payload.intParam() : 1200,
                    restoreSnapshotPath
            );
            case RESTORE_BRIGHTNESS -> macBridge.restoreBrightness(restoreSnapshotPath);
            case DIP_VOLUME -> {
                int targetVol = payload.intParam() >= 0
                        ? payload.intParam()
                        : Math.round(Math.max(0.0f, Math.min(1.0f, payload.floatParam())) * 100.0f);
                macBridge.dipOutputVolume(targetVol, restoreSnapshotPath);
            }
            case RESTORE_VOLUME -> macBridge.restoreVolume(restoreSnapshotPath);
            case SET_WINDOW_TITLE -> context.client().execute(() -> {
                if (!payload.textParam().isBlank()) {
                    context.client().getWindow().setTitle(payload.textParam());
                }
            });
            case RESET_WINDOW_TITLE -> context.client().execute(() -> context.client().updateTitle());
            case WHISPER_TTS -> {
                float vol = payload.floatParam() > 0.0f ? payload.floatParam() : 0.15f;
                macBridge.speakWhisper(payload.textParam(), vol);
            }
            case RESTORE_ALL -> {
                ForcedExitController.cancelPendingExit();
                ProceduralSawtoothSynth.stopAllActivePlayback();
                macBridge.restoreBaseline(restoreSnapshotPath);
                context.client().execute(() -> {
                    ClientCalibrationState.resetAll();
                    ClientTransientBlockManager.clearAll(context.client());
                    Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                    context.client().updateTitle();
                });
            }
        }
    }
}
