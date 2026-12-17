package com.sigma.optimisation.network;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.event.Act3CorruptionManager;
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
        if (state == null || settings == null) {
            return new SigmaPayloads.CorruptionStatePayload(1, 0.0f, 0L, 0.0f, 1.0f, (byte) 0);
        }
        HorrorAct act = state.getCurrentAct();
        int actNum = act.getActNumber();
        if (state.isShrineBanished() || act == HorrorAct.EPILOGUE_BANISHED) {
            return new SigmaPayloads.CorruptionStatePayload(actNum, 0.0f, 0L, 0.0f, 1.0f, (byte) 0);
        }

        boolean act3Or4 = (act == HorrorAct.ACT_3_CORRUPTION || act == HorrorAct.ACT_4_BANISHMENT)
                && settings.endgame.act3CorruptionEnabled;
        float roll = act3Or4 && settings.endgame.cameraRollEnabled
                ? (act == HorrorAct.ACT_4_BANISHMENT ? 2.0f : 1.5f)
                : 0.0f;
        long seed = act3Or4 && settings.endgame.itemTextureSwapEnabled ? 0x51A09C4BL : 0L;
        float deepFry = act3Or4 && settings.endgame.deepFryShaderEnabled
                ? (float) Math.min(1.0, settings.endgame.deepFryMaxIntensity
                * (act == HorrorAct.ACT_4_BANISHMENT ? 0.55 : 0.35))
                : 0.0f;
        byte moonCode = state.getActiveMoon().getWireCode();
        float moonScale;
        if (moonCode >= 2) {
            moonScale = act == HorrorAct.ACT_4_BANISHMENT ? 2.0f : 1.65f;
        } else {
            moonScale = act == HorrorAct.ACT_3_CORRUPTION ? 1.45f : 1.0f;
        }
        return new SigmaPayloads.CorruptionStatePayload(
                actNum,
                roll,
                seed,
                deepFry,
                moonScale,
                moonCode
        );
    }

    public static boolean syncCorruptionState(ServerPlayer player, WorldHorrorState state, SigmaSettings settings) {
        return send(player, Act3CorruptionManager.getInstance().buildEffectiveCorruptionPayload(player, state, settings));
    }

    public static int broadcastCorruptionState(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null) {
            return 0;
        }
        int sent = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (syncCorruptionState(player, state, settings)) {
                sent++;
            }
        }
        return sent;
    }
}
