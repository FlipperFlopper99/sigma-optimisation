package com.sigma.optimisation.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.client.audio.ProceduralSawtoothSynth;
import com.sigma.optimisation.client.audio.VanillaMutationProbe;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.macos.MacNativeBridge;
import com.sigma.optimisation.client.network.ClientNetworkHandler;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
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
    private static Path restoreSnapshotPath;

    @Override
    public void onInitializeClient() {
        LOGGER.info("[SigmaOptimisation] Initializing client frame-pacing & audio calibration");

        resetCalibrationKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.sigma_optimisation.reset_calibration",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_F9,
                CALIBRATION_CATEGORY
        ));

        restoreSnapshotPath = FabricLoader.getInstance()
                .getConfigDir()
                .resolve("sigma_optimisation_restore.json");

        macBridge = new MacNativeBridge();
        macBridge.restoreBaseline(restoreSnapshotPath);
        macBridge.snapshotBaseline(restoreSnapshotPath);
        macBridge.registerShutdownHook(restoreSnapshotPath);

        Phase0ShaderProbe.register();
        ClientNetworkHandler.register(macBridge, restoreSnapshotPath);

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (resetCalibrationKey.consumeClick()) {
                executeRestoreCalibration(client);
            }
        });

        if (Boolean.getBoolean("sigma.phase0")) {
            ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                    dispatcher.register(buildPhase0Command()));
        }
    }

    private static void executeRestoreCalibration(Minecraft client) {
        ClientCalibrationState.resetAll();
        Phase0ShaderProbe.setMode(Phase0ShaderProbe.Mode.OFF);
        macBridge.restoreBaseline(restoreSnapshotPath);
        if (client.player != null) {
            client.player.sendSystemMessage(
                    Component.literal("[SigmaOptimisation] Display and audio calibration restored.")
            );
        }
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> buildPhase0Command() {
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
                .then(ClientCommands.literal("restore").executes(context -> {
                    executeRestoreCalibration(Minecraft.getInstance());
                    return Command.SINGLE_SUCCESS;
                }));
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
            brightnessDipOk = macBridge.setBrightness(dipped);
        }

        boolean volumeDipOk = false;
        if (initialVolume.isPresent()) {
            int v0 = initialVolume.getAsInt();
            volumeDipOk = macBridge.dipOutputVolume(Math.max(0, v0 - 5));
        }

        Minecraft mc = Minecraft.getInstance();
        mc.getWindow().setTitle("Minecraft 26.3 [Calibrating]");

        Thread restoreWorker = new Thread(() -> {
            try {
                Thread.sleep(1200L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                macBridge.restoreBaseline(restoreSnapshotPath);
                mc.execute(() -> mc.getWindow().setTitle("Minecraft 26.3"));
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
