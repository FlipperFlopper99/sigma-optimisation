package com.sigma.optimisation.network;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.WorldHorrorState;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Server-side S2C dispatch helpers and C2S receiver registration.
 */
public final class ServerNetworkHandler {
    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private ServerNetworkHandler() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        ServerPlayNetworking.registerGlobalReceiver(
                SigmaPayloads.ClientTelemetryPayload.TYPE,
                (payload, context) -> {
                    ServerPlayer sender = context.player();
                    context.server().execute(() -> {
                        PlayerRegistry.getInstance().updateTelemetry(
                                sender.getUUID(),
                                payload,
                                System.currentTimeMillis()
                        );
                        SigmaOptimisationMod.LOGGER.debug(
                                "[SigmaOptimisation] Updated client telemetry for {} ({}:{}, batt={}%, ffm={})",
                                sender.getName().getString(),
                                payload.localHour(),
                                payload.localMinute(),
                                payload.batteryPercent(),
                                payload.ffmAvailable()
                        );
                    });
                }
        );
    }

    public static boolean send(ServerPlayer player, CustomPacketPayload payload) {
        if (player == null || payload == null) {
            return false;
        }
        if (!ServerPlayNetworking.canSend(player, payload.type())) {
            return false;
        }
        ServerPlayNetworking.send(player, payload);
        return true;
    }

    public static int broadcast(MinecraftServer server, CustomPacketPayload payload) {
        if (server == null || payload == null) {
            return 0;
        }
        int sent = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (send(player, payload)) {
                sent++;
            }
        }
        return sent;
    }

    public static SigmaPayloads.CorruptionStatePayload buildCorruptionPayload(
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        int actNum = state.getCurrentAct().getActNumber();
        boolean act3Plus = actNum >= 3 && settings.endgame.act3CorruptionEnabled;
        float roll = act3Plus && settings.endgame.cameraRollEnabled ? 1.5f : 0.0f;
        long seed = act3Plus && settings.endgame.itemTextureSwapEnabled ? 0x51A09C4BL : 0L;
        float deepFry = act3Plus && settings.endgame.deepFryShaderEnabled
                ? (float) Math.min(1.0, settings.endgame.deepFryMaxIntensity * 0.35)
                : 0.0f;
        float moonScale = state.getActiveMoon().getWireCode() >= 2 ? 1.5f : 1.0f;
        return new SigmaPayloads.CorruptionStatePayload(
                actNum,
                roll,
                seed,
                deepFry,
                moonScale,
                state.getActiveMoon().getWireCode()
        );
    }

    public static boolean syncCorruptionState(ServerPlayer player, WorldHorrorState state, SigmaSettings settings) {
        return send(player, buildCorruptionPayload(state, settings));
    }

    public static int broadcastCorruptionState(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        return broadcast(server, buildCorruptionPayload(state, settings));
    }
}
