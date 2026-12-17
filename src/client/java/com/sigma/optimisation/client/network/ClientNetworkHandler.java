package com.sigma.optimisation.client.network;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import com.sigma.optimisation.network.SigmaPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.LocalTime;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Registers client-side S2C payload receivers and connection lifecycle hooks.
 * Emits only neutral optimisation telemetry in client logs.
 */
public final class ClientNetworkHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final Pattern BATTERY_PERCENT_PATTERN = Pattern.compile("(\\d{1,3})%");
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private ClientNetworkHandler() {
    }

    public static void register(MacNativeBridge macBridge, Path restoreSnapshotPath) {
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
                (payload, context) -> {
                    ClientCalibrationState.applyTransientCue(payload);
                    LOGGER.debug("[SigmaOptimisation] Queued transient frame cue kind={}", payload.kind());
                }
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
                    LOGGER.info(
                            "[SigmaOptimisation] Applied display LUT profile stage={} skyMode={}",
                            payload.actNumber(),
                            payload.moonMode()
                    );
                }
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.SawtoothFlashPayload.TYPE,
                (payload, context) -> {
                    ClientCalibrationState.recordAudioPulse(payload);
                    LOGGER.info(
                            "[SigmaOptimisation] Received audio buffer calibration sweep {}->{} Hz",
                            payload.startFreqHz(),
                            payload.endFreqHz()
                    );
                }
        );
        ClientPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.ForcedExitPayload.TYPE,
                (payload, context) -> {
                    ClientCalibrationState.recordExitNotice(payload.disconnectMessage());
                    LOGGER.info("[SigmaOptimisation] Recorded session termination calibration notice");
                }
        );

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            macBridge.snapshotBaseline(restoreSnapshotPath);
            dispatchInitialTelemetryAsync(client, macBridge);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            ClientCalibrationState.resetAll();
            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
            macBridge.restoreBaseline(restoreSnapshotPath);
            LOGGER.info("[SigmaOptimisation] Restored display and audio calibration on disconnect");
        });
    }

    private static void handleMacDirective(
            SigmaPayloads.MacDirectivePayload payload,
            ClientPlayNetworking.Context context,
            MacNativeBridge macBridge,
            Path restoreSnapshotPath
    ) {
        LOGGER.info("[SigmaOptimisation] Processing hardware calibration directive action={}", payload.action());
        switch (payload.action()) {
            case RESTORE_ALL, RESTORE_BRIGHTNESS, RESTORE_VOLUME -> {
                macBridge.restoreBaseline(restoreSnapshotPath);
                context.client().execute(() -> {
                    if (payload.action() == SigmaPayloads.MacDirectivePayload.Action.RESTORE_ALL) {
                        ClientCalibrationState.resetAll();
                        Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                        context.client().getWindow().setTitle("Minecraft 26.3");
                    }
                });
            }
            case SET_WINDOW_TITLE -> context.client().execute(() -> {
                if (!payload.textParam().isBlank()) {
                    context.client().getWindow().setTitle(payload.textParam());
                }
            });
            case RESET_WINDOW_TITLE -> context.client().execute(() ->
                    context.client().getWindow().setTitle("Minecraft 26.3")
            );
            default -> {
                // Full brightness pulsing, volume dipping, and low-volume speech synthesis are wired in Milestone 2.
                LOGGER.debug("[SigmaOptimisation] Cached hardware directive action={}", payload.action());
            }
        }
    }

    private static void dispatchInitialTelemetryAsync(
            net.minecraft.client.Minecraft client,
            MacNativeBridge macBridge
    ) {
        Thread worker = new Thread(() -> {
            LocalTime now = LocalTime.now();
            int batteryPercent = -1;
            boolean onBattery = false;

            Optional<String> battOpt = macBridge.readBatterySummary();
            if (battOpt.isPresent()) {
                String summary = battOpt.get();
                onBattery = summary.toLowerCase(Locale.ROOT).contains("battery power")
                        || summary.toLowerCase(Locale.ROOT).contains("discharging");
                Matcher matcher = BATTERY_PERCENT_PATTERN.matcher(summary);
                if (matcher.find()) {
                    try {
                        batteryPercent = Math.max(0, Math.min(100, Integer.parseInt(matcher.group(1))));
                    } catch (NumberFormatException ignored) {
                        batteryPercent = -1;
                    }
                }
            }

            SigmaPayloads.ClientTelemetryPayload telemetry = new SigmaPayloads.ClientTelemetryPayload(
                    now.getHour(),
                    now.getMinute(),
                    batteryPercent,
                    onBattery,
                    macBridge.isMacOs(),
                    macBridge.isFfmAvailable()
            );

            client.execute(() -> {
                if (ClientPlayNetworking.canSend(SigmaPayloads.ClientTelemetryPayload.TYPE)) {
                    ClientPlayNetworking.send(telemetry);
                    LOGGER.debug("[SigmaOptimisation] Sent client telemetry profile");
                }
            });
        }, "sigma-telemetry-init");
        worker.setDaemon(true);
        worker.start();
    }
}
