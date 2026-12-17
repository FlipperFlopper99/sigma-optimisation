package com.sigma.optimisation.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.client.audio.AudioCacheCalibrationHook;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.audio.VanillaMutationProbe;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.hud.ForcedExitController;
import com.sigma.optimisation.client.macos.ClientTelemetryScheduler;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.client.network.ClientNetworkHandler;
import com.sigma.optimisation.client.render.CalibrationFigureRenderer;
import com.sigma.optimisation.client.render.ClientTransientBlockManager;
import com.sigma.optimisation.client.render.FarProxyRenderer;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import com.sigma.optimisation.client.render.SkyLunarCalibration;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.network.SigmaPayloads;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.SheepRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

public class SigmaOptimisationClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final KeyMapping.Category CALIBRATION_CATEGORY =
            KeyMapping.Category.register(SigmaOptimisationMod.id("calibration"));

    private static KeyMapping resetCalibrationKey;
    private static MacNativeBridge macBridge;
    private static ClientTelemetryScheduler telemetryScheduler;
    private static Path restoreSnapshotPath;
    private static Path cacheFlagPath;

    @Override
    public void onInitializeClient() {
        LOGGER.info("[SigmaOptimisation] Initializing client frame-pacing & audio calibration");

        resetCalibrationKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.sigma_optimisation.reset_calibration",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F9,
                CALIBRATION_CATEGORY
        ));

        EntityRendererRegistry.register(SigmaEntities.getFigureEntityType(), CalibrationFigureRenderer::new);
        EntityRendererRegistry.register(SigmaEntities.getDankSheepEntityType(), SheepRenderer::new);
        FarProxyRenderer.register();

        Path configDir = FabricLoader.getInstance().getConfigDir();
        restoreSnapshotPath = configDir.resolve("sigma_optimisation_restore.json");
        cacheFlagPath = configDir.resolve(AudioCacheCalibrationHook.CACHE_FILE_NAME);

        // Next-launch crash recovery MUST run before capturing the new baseline snapshot.
        macBridge = new MacNativeBridge();
        macBridge.restoreBaseline(restoreSnapshotPath);
        macBridge.snapshotBaseline(restoreSnapshotPath);
        macBridge.registerShutdownHook(restoreSnapshotPath);

        telemetryScheduler = new ClientTelemetryScheduler(macBridge);
        AudioCacheCalibrationHook.onClientInit(cacheFlagPath);

        Phase0ShaderProbe.register();
        ClientNetworkHandler.register(macBridge, restoreSnapshotPath, cacheFlagPath, telemetryScheduler);

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            telemetryScheduler.shutdown();
            AudioCacheCalibrationHook.cancelActivePlayback();
            ProceduralSawtoothSynth.stopAllActivePlayback();
            ClientCalibrationState.resetAll();
            ClientTransientBlockManager.clearAll(client);
            macBridge.restoreBaseline(restoreSnapshotPath);
            macBridge.shutdown();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (resetCalibrationKey.consumeClick()) {
                executeRestoreCalibration(client);
            }
            ClientCalibrationState.tick();
            ClientTransientBlockManager.tick(client);
            AudioCacheCalibrationHook.onClientTick(client, cacheFlagPath);
            ForcedExitController.tick(client);
        });

        if (Boolean.getBoolean("sigma.phase0")) {
            ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                    dispatcher.register(buildDevDiagnosticCommand()));
        }
    }

    private static void executeRestoreCalibration(Minecraft client) {
        ForcedExitController.cancelPendingExit();
        AudioCacheCalibrationHook.cancelActivePlayback();
        ProceduralSawtoothSynth.stopAllActivePlayback();
        ClientCalibrationState.resetAll();
        ClientTransientBlockManager.clearAll(client);
        Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
        macBridge.restoreBaseline(restoreSnapshotPath);
        if (client != null) {
            client.updateTitle();
            if (client.player != null) {
                client.player.sendSystemMessage(
                        Component.literal("[SigmaOptimisation] Display and audio calibration restored.")
                );
            }
        }
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> buildDevDiagnosticCommand() {
        return ClientCommands.literal("so_smoke")
                .then(ClientCommands.literal("mac").executes(context -> {
                    runMacSmoke(context.getSource());
                    return Command.SINGLE_SUCCESS;
                }))
                .then(ClientCommands.literal("shader")
                        .then(ClientCommands.literal("post").executes(context -> {
                            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.POST_EFFECT);
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Display LUT post-effect enabled."));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("hud").executes(context -> {
                            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.HUD_FALLBACK);
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Display LUT HUD fallback enabled."));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("off").executes(context -> {
                            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Display LUT disabled."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("overlay")
                        .then(ClientCommands.literal("chase").executes(context -> {
                            ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                                    true, 0.78f, 0.48f, 0.86f, true, 120
                            ));
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Edge pacing overlay enabled (120 ticks)."));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("off").executes(context -> {
                            ClientCalibrationState.updateEdgeVignette(new SigmaPayloads.ChaseOverlayPayload(
                                    false, 0.0f, 0.0f, 1.0f, false, 0
                            ));
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Edge pacing overlay cleared."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("audio")
                        .then(ClientCommands.literal("sawtooth").executes(context -> {
                            short[] pcm = ProceduralSawtoothSynth.generateSweptSawtooth(250.0, 350.0, 1.2, 1.0f);
                            double peakDbfs = ProceduralSawtoothSynth.measurePeakDbfs(pcm);
                            ProceduralSawtoothSynth.playPcmAsync(pcm, ProceduralSawtoothSynth.SAMPLE_RATE, 1, "sigma-sawtooth-probe");
                            context.getSource().sendFeedback(Component.literal(String.format(
                                    "[SigmaOptimisation] Audio buffer test: samples=%d peak=%.2f dBFS",
                                    pcm.length,
                                    peakDbfs
                            )));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("flash").executes(context -> {
                            SigmaPayloads.SawtoothFlashPayload flashPayload = new SigmaPayloads.SawtoothFlashPayload(
                                    250.0f, 350.0f, 950, 1.0f, true, (byte) 0
                            );
                            ClientCalibrationState.recordAudioPulse(flashPayload);
                            Minecraft mc = Minecraft.getInstance();
                            float masterVol = mc.options.getSoundSourceVolume(SoundSource.MASTER);
                            ProceduralSawtoothSynth.playSweptSawtooth(250.0f, 350.0f, 950, 1.0f, masterVol);
                            macBridge.flashMaxBrightness(950, restoreSnapshotPath);
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Triggered -6 dBFS audio + luminance pulse."));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("mutation").executes(context -> {
                            VanillaMutationProbe.ProbeResult res = VanillaMutationProbe.probeAndPlay(true);
                            context.getSource().sendFeedback(Component.literal(String.format(
                                    "[SigmaOptimisation] Stream probe: found=%s rate=%.0fHz ch=%d bytes=%d start=%.1fs peak=%.2f dBFS rms=%.1f dBFS (%s)",
                                    res.found(),
                                    res.sampleRate(),
                                    res.channels(),
                                    res.decodedBytes(),
                                    res.startSeconds(),
                                    res.peakDbfs(),
                                    res.rmsDbfs(),
                                    res.detail()
                            )));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("cache")
                        .then(ClientCommands.literal("arm").executes(context -> {
                            boolean ok = AudioCacheCalibrationHook.writeArmedFlag(cacheFlagPath);
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Cache calibration flag armed=" + ok));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("status").executes(context -> {
                            context.getSource().sendFeedback(Component.literal(String.format(
                                    "[SigmaOptimisation] Cache flag valid=%s pending=%s active=%s",
                                    AudioCacheCalibrationHook.isArmedFlagValid(cacheFlagPath),
                                    AudioCacheCalibrationHook.isPendingRelaunchPlayback(),
                                    AudioCacheCalibrationHook.isPlaybackActive()
                            )));
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(ClientCommands.literal("trigger").executes(context -> {
                            AudioCacheCalibrationHook.writeArmedFlag(cacheFlagPath);
                            AudioCacheCalibrationHook.onClientInit(cacheFlagPath);
                            if (AudioCacheCalibrationHook.consumeArmedFlag(cacheFlagPath)) {
                                VanillaMutationProbe.playRelaunchCalibrationAsync(Minecraft.getInstance(), null, null);
                            }
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Triggered startup audio stream calibration."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("telemetry").executes(context -> {
                    SigmaPayloads.ClientTelemetryPayload snap = telemetryScheduler.collectTelemetrySnapshot();
                    context.getSource().sendFeedback(Component.literal(String.format(
                            "[SigmaOptimisation] Telemetry: time=%02d:%02d battery=%d%% onBattery=%s mac=%s ffm=%s",
                            snap.localHour(),
                            snap.localMinute(),
                            snap.batteryPercent(),
                            snap.onBatteryPower(),
                            snap.macOs(),
                            snap.ffmAvailable()
                    )));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(ClientCommands.literal("sky")
                        .then(ClientCommands.literal("normal").executes(context -> applyDevSkyMode(context.getSource(), SkyLunarCalibration.SKY_NORMAL, "normal")))
                        .then(ClientCommands.literal("crimson").executes(context -> applyDevSkyMode(context.getSource(), SkyLunarCalibration.SKY_CRIMSON, "crimson")))
                        .then(ClientCommands.literal("dual").executes(context -> applyDevSkyMode(context.getSource(), SkyLunarCalibration.SKY_DUAL, "dual")))
                        .then(ClientCommands.literal("dual_crimson").executes(context -> applyDevSkyMode(context.getSource(), SkyLunarCalibration.SKY_DUAL_CRIMSON, "dual_crimson"))))
                .then(ClientCommands.literal("proxy")
                        .then(ClientCommands.literal("normal").executes(context -> applyDevProxy(context.getSource(), (byte) 0)))
                        .then(ClientCommands.literal("variant").executes(context -> applyDevProxy(context.getSource(), (byte) 1)))
                        .then(ClientCommands.literal("off").executes(context -> {
                            ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                                    false, 0, 0.0, 0.0, 0.0, 0.0f, 0.0f, (byte) 0, 0));
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Far-plane proxy render cleared."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("cue")
                        .then(ClientCommands.literal("sign").executes(context -> applyDevBlockCue(
                                context.getSource(),
                                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN,
                                "Calibration\nMarker\nActive\n")))
                        .then(ClientCommands.literal("torch").executes(context -> applyDevBlockCue(
                                context.getSource(),
                                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_TORCH,
                                "")))
                        .then(ClientCommands.literal("clear").executes(context -> {
                            ClientTransientBlockManager.clearAll(Minecraft.getInstance());
                            ClientCalibrationState.applyTransientCue(new SigmaPayloads.ParanoiaHallucinationPayload(
                                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.CLEAR_ALL, 0, 0, 0, null, "", 0));
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Cleared transient client markers."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("lut")
                        .then(ClientCommands.literal("roll")
                                .then(ClientCommands.argument("degrees", FloatArgumentType.floatArg(-12.0f, 12.0f))
                                        .executes(context -> applyDevLut(
                                                context.getSource(),
                                                FloatArgumentType.getFloat(context, "degrees"),
                                                null,
                                                null,
                                                "roll=" + FloatArgumentType.getFloat(context, "degrees")))))
                        .then(ClientCommands.literal("swap")
                                .then(ClientCommands.literal("on").executes(context -> applyDevLut(context.getSource(), null, 0x51A09C4BL, null, "swap=on")))
                                .then(ClientCommands.literal("off").executes(context -> applyDevLut(context.getSource(), null, 0L, null, "swap=off"))))
                        .then(ClientCommands.literal("fry")
                                .then(ClientCommands.literal("off").executes(context -> applyDevLut(context.getSource(), null, null, 0.0f, "fry=off")))
                                .then(ClientCommands.literal("low").executes(context -> applyDevLut(context.getSource(), null, null, 0.25f, "fry=low")))
                                .then(ClientCommands.literal("med").executes(context -> applyDevLut(context.getSource(), null, null, 0.55f, "fry=med")))
                                .then(ClientCommands.literal("high").executes(context -> applyDevLut(context.getSource(), null, null, 0.85f, "fry=high"))))
                        .then(ClientCommands.literal("off").executes(context -> {
                            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
                            ClientCalibrationState.updateDisplayLut(
                                    new SigmaPayloads.CorruptionStatePayload(1, 0.0f, 0L, 0.0f, 1.0f, (byte) 0));
                            context.getSource().sendFeedback(Component.literal("[SigmaOptimisation] Reset display LUT calibration."));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(ClientCommands.literal("restore").executes(context -> {
                    executeRestoreCalibration(Minecraft.getInstance());
                    return Command.SINGLE_SUCCESS;
                }));
    }

    private static int applyDevLut(
            FabricClientCommandSource source,
            Float rollOverride,
            Long seedOverride,
            Float contrastOverride,
            String label
    ) {
        ClientCalibrationState.DisplayLutState cur = ClientCalibrationState.getDisplayLutState();
        float roll = rollOverride != null ? rollOverride : cur.rollDegrees();
        long seed = seedOverride != null ? seedOverride : cur.atlasSeed();
        float contrast = contrastOverride != null ? contrastOverride : cur.contrastIntensity();
        ClientCalibrationState.updateDisplayLut(new SigmaPayloads.CorruptionStatePayload(
                Math.max(3, cur.stageIndex()),
                roll,
                seed,
                contrast,
                cur.skyScale(),
                cur.skyMode()
        ));
        if (contrastOverride != null) {
            Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
            Phase0ShaderProbe.syncWithCalibrationState(contrast);
        }
        source.sendFeedback(Component.literal("[SigmaOptimisation] LUT calibration updated: " + label));
        return Command.SINGLE_SUCCESS;
    }

    private static int applyDevBlockCue(
            FabricClientCommandSource source,
            SigmaPayloads.ParanoiaHallucinationPayload.Kind kind,
            String text
    ) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return 0;
        }
        Vec3 look = mc.player.getLookAngle();
        double len = Math.hypot(look.x, look.z);
        double fx = len < 1.0E-4 ? 0.0 : look.x / len;
        double fz = len < 1.0E-4 ? 1.0 : look.z / len;
        int bx = (int) Math.floor(mc.player.getX() + fx * 4.0);
        int by = mc.player.getBlockY();
        int bz = (int) Math.floor(mc.player.getZ() + fz * 4.0);
        SigmaPayloads.ParanoiaHallucinationPayload payload = new SigmaPayloads.ParanoiaHallucinationPayload(
                kind, bx, by, bz, mc.player.getUUID(), text, 160);
        ClientCalibrationState.applyTransientCue(payload);
        ClientTransientBlockManager.applyPayload(mc, payload);
        source.sendFeedback(Component.literal("[SigmaOptimisation] Placed transient client marker at (" + bx + ", " + by + ", " + bz + ")."));
        return Command.SINGLE_SUCCESS;
    }

    private static int applyDevSkyMode(FabricClientCommandSource source, byte skyMode, String label) {
        ClientCalibrationState.DisplayLutState cur = ClientCalibrationState.getDisplayLutState();
        float skyScale = skyMode >= SkyLunarCalibration.SKY_DUAL ? 1.5f : 1.0f;
        ClientCalibrationState.updateDisplayLut(new SigmaPayloads.CorruptionStatePayload(
                cur.stageIndex(),
                cur.rollDegrees(),
                cur.atlasSeed(),
                cur.contrastIntensity(),
                skyScale,
                skyMode
        ));
        source.sendFeedback(Component.literal("[SigmaOptimisation] Sky calibration mode=" + label));
        return Command.SINGLE_SUCCESS;
    }

    private static int applyDevProxy(FabricClientCommandSource source, byte variant) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return 0;
        }
        Vec3 look = mc.player.getLookAngle();
        double len = Math.hypot(look.x, look.z);
        double fx = len < 1.0E-4 ? 0.0 : look.x / len;
        double fz = len < 1.0E-4 ? 1.0 : look.z / len;
        double px = mc.player.getX() + fx * 28.0;
        double py = mc.player.getY();
        double pz = mc.player.getZ() + fz * 28.0;
        float yaw = (float) (Math.toDegrees(Math.atan2(mc.player.getZ() - pz, mc.player.getX() - px)) - 90.0);
        ClientCalibrationState.updateProxyRender(new SigmaPayloads.LongRangeSightingPayload(
                true, 999, px, py, pz, yaw, 0.0f, variant, 160));
        source.sendFeedback(Component.literal("[SigmaOptimisation] Enabled far-plane proxy variant=" + variant));
        return Command.SINGLE_SUCCESS;
    }

    private static void runMacSmoke(FabricClientCommandSource source) {
        macBridge.snapshotBaseline(restoreSnapshotPath);
        OptionalDouble initialBrightness = macBridge.getBrightness();
        OptionalInt initialVolume = macBridge.getOutputVolume();
        Optional<String> battery = macBridge.readBatterySummary();

        boolean brightnessDipOk = false;
        if (initialBrightness.isPresent()) {
            float b0 = (float) initialBrightness.getAsDouble();
            float dipped = Math.max(0.10f, b0 - 0.15f);
            brightnessDipOk = macBridge.pulseBrightness(dipped, 1200, restoreSnapshotPath);
        }

        boolean volumeDipOk = false;
        if (initialVolume.isPresent()) {
            int v0 = initialVolume.getAsInt();
            volumeDipOk = macBridge.dipOutputVolume(Math.max(0, v0 - 5), restoreSnapshotPath);
        }

        Minecraft mc = Minecraft.getInstance();
        mc.getWindow().setTitle("Minecraft 26.3 [Calibrating]");

        Thread restoreWorker = new Thread(() -> {
            try {
                Thread.sleep(1300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                macBridge.restoreBaseline(restoreSnapshotPath);
                mc.execute(mc::updateTitle);
            }
        }, "sigma-mac-smoke-restore");
        restoreWorker.setDaemon(true);
        restoreWorker.start();

        source.sendFeedback(Component.literal(String.format(
                "[SigmaOptimisation] Hardware probe: ffm=%s bright=%s(dip=%s) vol=%s(dip=%s) batt=%s",
                macBridge.isFfmAvailable(),
                initialBrightness.isPresent() ? String.format("%.2f", initialBrightness.getAsDouble()) : "N/A",
                brightnessDipOk,
                initialVolume.isPresent() ? String.valueOf(initialVolume.getAsInt()) : "N/A",
                volumeDipOk,
                battery.orElse("N/A")
        )));
    }
}
