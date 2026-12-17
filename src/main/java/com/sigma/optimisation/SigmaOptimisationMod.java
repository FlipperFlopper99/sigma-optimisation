package com.sigma.optimisation;

import com.sigma.optimisation.command.SigmaCommands;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.event.Act3CorruptionManager;
import com.sigma.optimisation.event.Act4BanishmentManager;
import com.sigma.optimisation.event.AsymmetricParanoiaManager;
import com.sigma.optimisation.event.LongRangeProxyManager;
import com.sigma.optimisation.event.MoonCycleManager;
import com.sigma.optimisation.event.Tier1TensionBreakerManager;
import com.sigma.optimisation.event.Tier2AtmosphereManager;
import com.sigma.optimisation.event.Tier2DirectorManager;
import com.sigma.optimisation.event.Tier2SightingManager;
import com.sigma.optimisation.event.Tier3ChaseManager;
import com.sigma.optimisation.event.Tier3PunishmentManager;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.sound.SigmaSounds;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import com.sigma.optimisation.voice.VoiceMimicryManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

public class SigmaOptimisationMod implements ModInitializer {
    public static final String MOD_ID = "sigma_optimisation";
    public static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");

    private static int tickCounter = 0;

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        LOGGER.info("[SigmaOptimisation] Initializing common runtime modules (MC 26.3)");

        SigmaEntities.register();
        SigmaSounds.register();
        SigmaPayloads.registerPayloadTypes();
        ServerNetworkHandler.register();
        Tier1TensionBreakerManager.getInstance().register();
        VoidPlaneManager.getInstance().register();
        Act3CorruptionManager.getInstance().register();
        Act4BanishmentManager.getInstance().register();
        SigmaCommands.register();

        SettingsManager.getInstance().addReloadListener(settings ->
                AiDirectorCoordinator.getInstance().onSettingsReloaded(settings));

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            MinecraftServer server = sender != null ? sender.level().getServer() : null;
            if (server != null && message != null) {
                AiDirectorCoordinator.getInstance().onChatMessage(server, sender, message.signedContent());
            }
        });

        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            SettingsManager.getInstance().loadOrCreate();
            PlayerRegistry.getInstance().loadOrCreate();
            HorrorSuppressionManager.getInstance().reset();
            MoonCycleManager.getInstance().reset();
            LongRangeProxyManager.getInstance().reset();
            Tier1TensionBreakerManager.getInstance().reset();
            Tier2SightingManager.getInstance().reset();
            Tier2AtmosphereManager.getInstance().reset();
            AsymmetricParanoiaManager.getInstance().reset();
            Tier2DirectorManager.getInstance().reset();
            Tier3ChaseManager.getInstance().reset();
            VoidPlaneManager.getInstance().reset();
            Tier3PunishmentManager.getInstance().reset();
            Act3CorruptionManager.getInstance().reset();
            Act4BanishmentManager.getInstance().reset();
            VoiceMimicryManager.getInstance().reset();
            AiDirectorCoordinator.getInstance().reset();
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            WorldHorrorState state = WorldHorrorState.get(server);
            boolean voidPlaneReady = server.getLevel(VoidPlaneManager.VOID_PLANE_KEY) != null;
            AiDirectorCoordinator.getInstance().start(server);
            LOGGER.info(
                    "[SigmaOptimisation] World state ready: act={} moon={} dossiers={}",
                    state.getCurrentAct().getId(),
                    state.getActiveMoon().getId(),
                    PlayerRegistry.getInstance().getAllDossiers().size()
            );
            LOGGER.info(
                    "[SigmaOptimisation] Void plane dimension ready={} ({})",
                    voidPlaneReady,
                    VoidPlaneManager.VOID_PLANE_ID
            );
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            AiDirectorCoordinator.getInstance().stop();
            VoiceMimicryManager.getInstance().reset();
            HorrorSuppressionManager.getInstance().reset();
            MoonCycleManager.getInstance().reset();
            LongRangeProxyManager.getInstance().reset();
            Tier1TensionBreakerManager.getInstance().reset();
            Tier2SightingManager.getInstance().reset();
            Tier2AtmosphereManager.getInstance().reset();
            AsymmetricParanoiaManager.getInstance().reset();
            Tier2DirectorManager.getInstance().reset();
            Tier3ChaseManager.getInstance().reset();
            VoidPlaneManager.getInstance().reset();
            Tier3PunishmentManager.getInstance().reset();
            Act3CorruptionManager.getInstance().reset();
            Act4BanishmentManager.getInstance().reset();
            PlayerRegistry.getInstance().saveIfDirty();
            PlayerRegistry.getInstance().save();
            SettingsManager.getInstance().save();
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer player = handler.getPlayer();
            long now = System.currentTimeMillis();
            PlayerRegistry.getInstance().onPlayerJoin(
                    player.getUUID(),
                    player.getName().getString(),
                    now
            );
            WorldHorrorState state = WorldHorrorState.get(server);
            ServerNetworkHandler.syncCorruptionState(player, state, SettingsManager.getInstance().get());
            VoidPlaneManager.getInstance().onPlayerJoin(server, player);
            Tier3ChaseManager.getInstance().onPlayerJoin(server, player);
            Act3CorruptionManager.getInstance().onPlayerJoin(server, player);
            Act4BanishmentManager.getInstance().onPlayerJoin(server, player);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayer player = handler.getPlayer();
            UUID uuid = player.getUUID();
            Act3CorruptionManager.getInstance().onPlayerDisconnect(server, player);
            Act4BanishmentManager.getInstance().onPlayerDisconnect(server, player);
            Tier3ChaseManager.getInstance().onPlayerDisconnect(server, player);
            VoidPlaneManager.getInstance().onPlayerDisconnect(server, player);
            Tier3PunishmentManager.getInstance().onPlayerDisconnect(uuid);
            PlayerRegistry.getInstance().onPlayerDisconnect(uuid, System.currentTimeMillis());
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, false);
            SigmaVoicechatPlugin.getInstance().clearDetachedGroup(uuid);
            HorrorSuppressionManager.getInstance().setChaseActive(uuid, false);
            LongRangeProxyManager.getInstance().onPlayerDisconnect(uuid);
            Tier1TensionBreakerManager.getInstance().onPlayerDisconnect(uuid);
            Tier2SightingManager.getInstance().onPlayerDisconnect(server, uuid);
            Tier2AtmosphereManager.getInstance().onPlayerDisconnect(uuid);
            AsymmetricParanoiaManager.getInstance().onPlayerDisconnect(server, uuid);
            AiDirectorCoordinator.getInstance().onPlayerDisconnect(uuid);
        });

        ServerTickEvents.END_SERVER_TICK.register(SigmaOptimisationMod::onEndServerTick);
    }

    private static void onEndServerTick(MinecraftServer server) {
        tickCounter++;
        SigmaSettings settings = SettingsManager.getInstance().get();
        WorldHorrorState state = WorldHorrorState.get(server);

        Tier1TensionBreakerManager.getInstance().tickScheduledTasks(server, state, settings);
        LongRangeProxyManager.getInstance().tick(server);
        Tier2SightingManager.getInstance().tick(server);
        Tier2AtmosphereManager.getInstance().tick(server, state);
        AsymmetricParanoiaManager.getInstance().tick(server);
        Tier3ChaseManager.getInstance().tick(server);
        VoidPlaneManager.getInstance().tick(server);
        Tier3PunishmentManager.getInstance().tick(server);
        Act3CorruptionManager.getInstance().tick(server);
        Act4BanishmentManager.getInstance().tick(server);

        if (tickCounter % 20 != 0) {
            return;
        }

        long now = System.currentTimeMillis();
        PlayerRegistry registry = PlayerRegistry.getInstance();
        Set<UUID> onlineUuids = new LinkedHashSet<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            onlineUuids.add(player.getUUID());
            registry.addPlaytimeSeconds(player.getUUID(), 1L, now);
        }

        if (tickCounter % 1200 == 0) {
            registry.saveIfDirty();
        }

        MoonCycleManager.getInstance().tick(server, state, settings);
        Tier1TensionBreakerManager.getInstance().tickAutomatedDirector(server, state, settings);
        Tier2DirectorManager.getInstance().tickAutomatedDirector(server, state, settings);
        Tier3ChaseManager.getInstance().tickAutomatedDirector(server, state, settings);
        Act3CorruptionManager.getInstance().tickOneSecond(server, state, settings);
        Act4BanishmentManager.getInstance().tickOneSecond(server, state, settings);
        AiDirectorCoordinator.getInstance().tickOneSecond(server, state, settings);

        if (settings.core.masterEnabled
                && settings.core.autoActProgression
                && !state.isDirectorPaused()
                && state.getCurrentAct() == HorrorAct.ACT_2_ESCALATION) {
            ActivePlayerEvaluator.GateEvaluation eval = ActivePlayerEvaluator.evaluateAct3Gate(
                    registry.getAllDossiers(),
                    onlineUuids,
                    settings.core,
                    state,
                    now
            );
            if (eval.unlocked()) {
                state.setCurrentAct(HorrorAct.ACT_3_CORRUPTION, now);
                ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
                Act3CorruptionManager.getInstance().onEnterAct3(server, state, settings);
                LOGGER.info(
                        "[SigmaOptimisation] Act 2 -> Act 3 transition complete ({}/{} active players ready, forced={})",
                        eval.completedCount(),
                        eval.activeCount(),
                        eval.forcedOverride()
                );
            }
        }
    }
}
