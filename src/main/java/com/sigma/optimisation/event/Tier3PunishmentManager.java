package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Coordinates the 3 trash-talk / dare Punishments for Milestone 5:
 * 1. Punishment Chase Kill (glitched Herobrine chase ending in lethal strike)
 * 2. Sky Strike (high-velocity launch + visual-only lightning bolt + lightning damage + slam)
 * 3. Forced Game Close -> "you failed" + opaque cache flag for distorted C418 Mutation on relaunch
 */
public final class Tier3PunishmentManager {
    private static final Tier3PunishmentManager INSTANCE = new Tier3PunishmentManager();

    public static final String FORCED_EXIT_MESSAGE = "you failed";
    private static final int SKY_STRIKE_CLEANUP_TICKS = 45;

    private final Map<UUID, SkyStrikeSession> activeSkyStrikes = new ConcurrentHashMap<>();

    private Tier3PunishmentManager() {
    }

    public static Tier3PunishmentManager getInstance() {
        return INSTANCE;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PUNISH_CHASE_KILL,
                this::executePunishmentChaseKill);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PUNISH_SKY_STRIKE,
                this::executePunishmentSkyStrike);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PUNISH_FORCED_GAME_CLOSE,
                this::executePunishmentForcedClose);
    }

    public static List<DirectorTriggerRegistry.TriggerId> selectAvailablePunishments(
            SigmaSettings.Tier3ChasePunishSettings t3
    ) {
        if (t3 == null) {
            return List.of();
        }
        List<DirectorTriggerRegistry.TriggerId> enabled = new ArrayList<>(3);
        if (t3.punishmentChaseKillEnabled) {
            enabled.add(DirectorTriggerRegistry.TriggerId.PUNISH_CHASE_KILL);
        }
        if (t3.punishmentSkyStrikeEnabled) {
            enabled.add(DirectorTriggerRegistry.TriggerId.PUNISH_SKY_STRIKE);
        }
        if (t3.punishmentForcedGameCloseEnabled) {
            enabled.add(DirectorTriggerRegistry.TriggerId.PUNISH_FORCED_GAME_CLOSE);
        }
        return List.copyOf(enabled);
    }

    public static SigmaPayloads.ForcedExitPayload buildForcedExitPayload(
            String personalName,
            SigmaSettings settings
    ) {
        String safeName = personalName != null ? personalName.trim() : "";
        boolean allowTts = settings == null
                || (settings.integration.macBridgeEnabled && settings.integration.macWhisperTtsEnabled);
        String whisper = "";
        if (allowTts) {
            whisper = safeName.isEmpty() ? FORCED_EXIT_MESSAGE : FORCED_EXIT_MESSAGE + ", " + safeName;
        }
        return new SigmaPayloads.ForcedExitPayload(FORCED_EXIT_MESSAGE, true, whisper);
    }

    public DirectorTriggerRegistry.TriggerResult executePunishmentChaseKill(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.tier3.punishmentChaseKillEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Chase Kill is disabled in settings.");
        }
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Chase Kill requires an online target player.");
        }
        UUID uuid = target.getUUID();
        PlayerRegistry.getInstance().adjustDareCount(uuid.toString(), 1);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Punishment: Chase Kill triggered");
        return Tier3ChaseManager.getInstance().startChase(
                server, target, state, settings, Tier3ChaseManager.ChaseMode.PUNISHMENT_KILL
        );
    }

    public DirectorTriggerRegistry.TriggerResult executePunishmentSkyStrike(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.tier3.punishmentSkyStrikeEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Sky Strike is disabled in settings.");
        }
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Sky Strike requires an online target player.");
        }
        if (VoidPlaneManager.isInVoidPlane(target)) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Cannot execute Sky Strike while target is in void_plane.");
        }

        UUID uuid = target.getUUID();
        Tier3ChaseManager.getInstance().cancelChase(server, uuid);

        ServerLevel level = target.level();
        int headroom = measureClearHeadroom(level, target.blockPosition(), 24);
        int liftTicks = headroom >= 10 ? 14 : (headroom >= 4 ? 5 : 2);
        int apexTick = liftTicks + 2;

        target.stopRiding();
        Vec3 look = target.getLookAngle();
        double vx = -look.x * 0.28;
        double vz = -look.z * 0.28;
        target.setDeltaMovement(vx, headroom >= 4 ? 2.35 : 0.85, vz);
        target.needsSync = true;
        target.addEffect(new MobEffectInstance(MobEffects.LEVITATION, liftTicks, 8, false, false, false));

        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true, 0.85f, 0.55f, 0.82f, true, 55
        ));
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.LIGHTNING_BOLT_THUNDER),
                SoundSource.WEATHER,
                target.getX(),
                target.getY(),
                target.getZ(),
                1.2f,
                0.70f,
                level.getRandom().nextLong()
        ));

        activeSkyStrikes.put(uuid, new SkyStrikeSession(uuid, apexTick));

        PlayerRegistry.getInstance().adjustDareCount(uuid.toString(), 1);
        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 10);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Punishment: Sky Strike triggered");
        if (state != null) {
            state.addGlobalTension(10.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(uuid, System.currentTimeMillis());

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Triggered Punishment: Sky Strike on {} (headroom={}, apexTick={})",
                target.getName().getString(),
                headroom,
                apexTick
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Launched Sky Strike punishment on " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executePunishmentForcedClose(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.tier3.punishmentForcedGameCloseEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Forced Exit is disabled in settings.");
        }
        if (target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Punishment: Forced Exit requires an online target player.");
        }

        UUID uuid = target.getUUID();
        if (server != null) {
            Tier3ChaseManager.getInstance().cancelChase(server, uuid);
        }
        HorrorSuppressionManager.getInstance().setChaseActive(uuid, false);
        SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, false);
        SigmaVoicechatPlugin.getInstance().restorePlayerGroup(uuid);

        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
        String personalName = AsymmetricParanoiaManager.resolvePersonalName(dossier, target.getName().getString());
        SigmaPayloads.ForcedExitPayload payload = buildForcedExitPayload(personalName, settings);

        PlayerRegistry.getInstance().adjustDareCount(uuid.toString(), 1);
        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 14);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Punishment: Forced Game Close triggered");
        if (state != null) {
            state.addGlobalTension(12.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(uuid, System.currentTimeMillis());

        boolean sent = ServerNetworkHandler.send(target, payload);
        if (!sent) {
            target.connection.disconnect(Component.literal(FORCED_EXIT_MESSAGE));
        }

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Executed Punishment: Forced Exit on {} (payloadSent={})",
                target.getName().getString(),
                sent
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? "Dispatched 'you failed' forced-exit punishment to " + target.getName().getString() + "."
                        : "Disconnected " + target.getName().getString() + " with 'you failed' (client payload channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeRandomEnabledPunishment(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        List<DirectorTriggerRegistry.TriggerId> options =
                selectAvailablePunishments(settings != null ? settings.tier3 : null);
        if (options.isEmpty()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "All Tier 3 punishments are disabled in settings.");
        }
        DirectorTriggerRegistry.TriggerId chosen =
                options.get(ThreadLocalRandom.current().nextInt(options.size()));
        return switch (chosen) {
            case PUNISH_CHASE_KILL -> executePunishmentChaseKill(server, target, state, settings);
            case PUNISH_SKY_STRIKE -> executePunishmentSkyStrike(server, target, state, settings);
            case PUNISH_FORCED_GAME_CLOSE -> executePunishmentForcedClose(server, target, state, settings);
            default -> new DirectorTriggerRegistry.TriggerResult(false, "Unsupported punishment trigger: " + chosen);
        };
    }

    public void tick(MinecraftServer server) {
        if (server == null || activeSkyStrikes.isEmpty()) {
            return;
        }
        SigmaSettings settings = SettingsManager.getInstance().get();

        Iterator<Map.Entry<UUID, SkyStrikeSession>> it = activeSkyStrikes.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, SkyStrikeSession> entry = it.next();
            SkyStrikeSession session = entry.getValue();
            ServerPlayer target = server.getPlayerList().getPlayer(session.targetUuid);
            if (target == null || !target.isAlive() || VoidPlaneManager.isInVoidPlane(target)) {
                it.remove();
                if (target != null) {
                    target.removeEffect(MobEffects.LEVITATION);
                    clearSkyStrikeOverlays(target, settings);
                }
                continue;
            }

            session.elapsedTicks++;
            if (!session.struck && session.elapsedTicks >= session.apexTick) {
                session.struck = true;
                ServerLevel level = target.level();
                target.removeEffect(MobEffects.LEVITATION);

                LightningBolt bolt = EntityTypes.LIGHTNING_BOLT.create(level, EntitySpawnReason.TRIGGERED);
                if (bolt != null) {
                    bolt.snapTo(target.getX(), target.getY(), target.getZ());
                    bolt.setVisualOnly(true);
                    level.addFreshEntity(bolt);
                }

                float gainScale = VoidPlaneManager.computeSawtoothGainScale(settings);
                ServerNetworkHandler.send(target, new SigmaPayloads.SawtoothFlashPayload(
                        250.0f, 350.0f, 550, gainScale, true, (byte) 2
                ));

                target.hurtServer(level, level.damageSources().lightningBolt(), 12.0f);
                target.setDeltaMovement(0.0, -1.35, 0.0);
                target.needsSync = true;
            }

            if (session.elapsedTicks >= SKY_STRIKE_CLEANUP_TICKS) {
                it.remove();
                clearSkyStrikeOverlays(target, settings);
            }
        }
    }

    public void onPlayerDisconnect(UUID playerUuid) {
        if (playerUuid != null) {
            activeSkyStrikes.remove(playerUuid);
        }
    }

    public void clearAll(MinecraftServer server) {
        if (server != null) {
            SigmaSettings settings = SettingsManager.getInstance().get();
            for (UUID uuid : activeSkyStrikes.keySet()) {
                ServerPlayer player = server.getPlayerList().getPlayer(uuid);
                if (player != null) {
                    player.removeEffect(MobEffects.LEVITATION);
                    clearSkyStrikeOverlays(player, settings);
                }
            }
        }
        activeSkyStrikes.clear();
    }

    public void reset() {
        activeSkyStrikes.clear();
    }

    private static void clearSkyStrikeOverlays(ServerPlayer target, SigmaSettings settings) {
        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                false, 0.0f, 0.0f, 1.0f, false, 0
        ));
        if (settings == null || (settings.integration.macBridgeEnabled && settings.integration.macBrightnessControlEnabled)) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.RESTORE_BRIGHTNESS,
                    1.0f,
                    0,
                    ""
            ));
        }
    }

    private static int measureClearHeadroom(ServerLevel level, BlockPos basePos, int maxCheck) {
        int clear = 0;
        for (int dy = 2; dy <= maxCheck + 1; dy++) {
            BlockPos check = basePos.above(dy);
            if (check.getY() >= level.getMaxY() - 1) {
                clear += (maxCheck - clear);
                break;
            }
            if (!level.getBlockState(check).getCollisionShape(level, check).isEmpty()) {
                break;
            }
            clear++;
        }
        return clear;
    }

    private static final class SkyStrikeSession {
        final UUID targetUuid;
        final int apexTick;
        int elapsedTicks = 0;
        boolean struck = false;

        SkyStrikeSession(UUID targetUuid, int apexTick) {
            this.targetUuid = targetUuid;
            this.apexTick = apexTick;
        }
    }
}
