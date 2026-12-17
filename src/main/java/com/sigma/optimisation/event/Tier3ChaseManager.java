package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Coordinates Tier 3 Glitched Herobrine Chases:
 * - Unlimited step-height glitched entity pursuit with gaze-only super speed boost
 * - Target-only loud cave sounds, red/static chase overlay, FOV zoom & HUD suppression
 * - Silent SVC proximity/group mic mute + optional SVC group detach
 * - ~0.4s glitch-freeze Witness Vanish rule pausing the chase cleanly for both players
 * - Box-in & disconnect/dimension-escape anti-cheese ("Thought you could get away?")
 * - Handoff on catch into sigma_optimisation:void_plane Oak Door sequence (or Punishment kill)
 */
public final class Tier3ChaseManager {
    private static final Tier3ChaseManager INSTANCE = new Tier3ChaseManager();

    public enum ChaseMode {
        SIGNATURE,
        PUNISHMENT_KILL
    }

    public static final int WITNESS_GLITCH_FREEZE_TICKS = 8; // ~0.4s @ 20 TPS
    public static final double WITNESS_MAX_RANGE = 40.0;
    public static final double WITNESS_LOOK_DOT = 0.72;
    public static final double CHASE_GAZE_DOT_THRESHOLD = 0.70;
    public static final double CATCH_RADIUS = 2.35;
    public static final double BASE_SIGNATURE_SPEED = 1.08;
    public static final double BASE_PUNISHMENT_SPEED = 1.24;
    public static final int MAX_CHASE_TICKS = 900;
    public static final String ANTI_CHEESE_WHISPER_TEXT = "Herobrine whispers to you: Thought you could get away?";
    public static final String ANTI_CHEESE_TTS_TEXT = "Thought you could get away?";

    private static final int AUTO_EVAL_INTERVAL_SECONDS = 90;

    private final Map<UUID, ChaseSession> activeChases = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> pendingRejoinWhispers = new ConcurrentHashMap<>();
    private int autoTickSeconds = 0;

    private Tier3ChaseManager() {
    }

    public static Tier3ChaseManager getInstance() {
        return INSTANCE;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T3_SIGNATURE_CHASE,
                (server, target, state, settings) -> {
                    if (settings != null && !settings.tier3.enabled) {
                        return new DirectorTriggerRegistry.TriggerResult(
                                false,
                                "Tier 3 chases are disabled in settings."
                        );
                    }
                    return startChase(server, target, state, settings, ChaseMode.SIGNATURE);
                });
    }

    public static double computeEffectiveChaseSpeed(double baseSpeed, double gazeMultiplier, boolean victimLooking) {
        double safeBase = Double.isNaN(baseSpeed) ? BASE_SIGNATURE_SPEED : Math.max(0.2, baseSpeed);
        if (!victimLooking) {
            return safeBase;
        }
        double clampedMult = Double.isNaN(gazeMultiplier) ? 1.65 : Math.max(1.0, Math.min(4.0, gazeMultiplier));
        return safeBase * clampedMult;
    }

    public static boolean isWitnessGazeMatch(
            UUID targetUuid,
            UUID candidateUuid,
            Vec3 candidateEye,
            Vec3 candidateLook,
            Vec3 entityEye
    ) {
        if (targetUuid == null || candidateUuid == null || targetUuid.equals(candidateUuid)) {
            return false;
        }
        return HerobrineEntity.isPlayerLookingAtEntity(
                candidateEye,
                candidateLook,
                entityEye,
                WITNESS_LOOK_DOT,
                WITNESS_MAX_RANGE
        );
    }

    public static boolean shouldTriggerAntiCheese(int unreachableTicks, int antiCheeseSeconds) {
        int thresholdTicks = Math.max(2, antiCheeseSeconds) * 20;
        return unreachableTicks >= thresholdTicks;
    }

    public static boolean isActEligibleForAutomatedChase(HorrorAct act) {
        return act == HorrorAct.ACT_2_ESCALATION || act == HorrorAct.ACT_3_CORRUPTION;
    }

    public static boolean isPlayerEligibleForAutomatedChase(PlayerDossier dossier) {
        return dossier != null
                && !dossier.exempt
                && !dossier.jumpscared
                && !dossier.forceCompleteAct2;
    }

    public DirectorTriggerRegistry.TriggerResult startChase(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings,
            ChaseMode mode
    ) {
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Cannot start chase without server and target.");
        }
        if (!target.isAlive() || target.isSpectator()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Target player is not alive/active.");
        }
        UUID uuid = target.getUUID();
        if (activeChases.containsKey(uuid)) {
            return new DirectorTriggerRegistry.TriggerResult(false, target.getName().getString() + " is already in an active chase.");
        }
        if (VoidPlaneManager.isInVoidPlane(target)) {
            return new DirectorTriggerRegistry.TriggerResult(false, target.getName().getString() + " is currently in void_plane.");
        }
        if (mode == ChaseMode.SIGNATURE && HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Suppressed Signature Chase: " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
            );
        }

        // Clear conflicting Tier 2 hallucinations or proxies for this target
        Tier2SightingManager.getInstance().despawnGroupStalker(server, uuid, false);
        AsymmetricParanoiaManager.getInstance().onPlayerDisconnect(server, uuid);
        LongRangeProxyManager.getInstance().clearProxy(target);

        ServerLevel level = target.level();
        Vec3 spawnPos = findBehindChaseSpawn(level, target, 11.0, 18.0);
        float yaw = Tier2SightingManager.computeYawFacing(spawnPos.x, spawnPos.z, target.getX(), target.getZ());

        HerobrineEntity entity = SigmaEntities.spawnHerobrine(
                level,
                spawnPos,
                yaw,
                HerobrineEntity.BehaviorState.GLITCHED_CHASE,
                uuid,
                MAX_CHASE_TICKS + 40
        );
        if (entity == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Failed to spawn glitched chase entity.");
        }
        entity.setManagedChase(true);
        entity.setVanishOnLook(false);
        entity.setProximityVanishDistance(0.0);

        HorrorSuppressionManager.getInstance().setChaseActive(uuid, true);
        if (settings == null || settings.tier3.chaseSilentSvcMuteEnabled) {
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, true);
        }
        if (settings != null && settings.tier3.chaseDissolveSvcGroups) {
            SigmaVoicechatPlugin.getInstance().detachPlayerFromGroup(uuid);
        }

        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true,
                0.72f,
                0.42f,
                0.88f,
                true,
                60
        ));
        sendTargetOnlyChaseSound(target, SoundEvents.AMBIENT_CAVE, 1.8f, 0.62f);

        ChaseSession session = new ChaseSession(
                uuid,
                entity.getUUID(),
                level.dimension().identifier().toString(),
                mode,
                entity.distanceTo(target)
        );
        activeChases.put(uuid, session);

        if (state != null) {
            state.incrementChasesTriggered();
            state.addGlobalTension(12.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(uuid, System.currentTimeMillis());
        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 6);

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Started Tier 3 {} chase on {} (entity={}, dist={})",
                mode,
                target.getName().getString(),
                entity.getUUID(),
                String.format("%.1f", session.bestDistSinceProgress)
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Started " + (mode == ChaseMode.PUNISHMENT_KILL ? "Punishment Kill" : "Signature")
                        + " chase on " + target.getName().getString() + "."
        );
    }

    public void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();

        tickPendingRejoinWhispers(server, settings);

        if (activeChases.isEmpty()) {
            return;
        }

        Iterator<Map.Entry<UUID, ChaseSession>> it = activeChases.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, ChaseSession> entry = it.next();
            ChaseSession session = entry.getValue();
            ServerPlayer target = server.getPlayerList().getPlayer(session.targetUuid);
            if (target == null || !target.isAlive() || target.isSpectator()) {
                it.remove();
                discardEntity(server, session.dimensionId, session.entityUuid);
                cleanupChaseControls(target, session.targetUuid);
                continue;
            }
            if (!target.level().dimension().identifier().toString().equals(session.dimensionId)) {
                it.remove();
                discardEntity(server, session.dimensionId, session.entityUuid);
                cleanupChaseControls(target, session.targetUuid);
                if (!VoidPlaneManager.isInVoidPlane(target)) {
                    deliverAntiCheeseWhisper(target, settings);
                    PlayerRegistry.getInstance().addNote(session.targetUuid.toString(), "Dimension escape mid-chase (anti-cheese)");
                }
                continue;
            }

            ServerLevel level = target.level();
            Entity raw = level.getEntity(session.entityUuid);
            if (!(raw instanceof HerobrineEntity herobrine) || herobrine.isRemoved() || !herobrine.isAlive()) {
                it.remove();
                cleanupChaseControls(target, session.targetUuid);
                continue;
            }

            if (session.mode == ChaseMode.SIGNATURE && HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
                it.remove();
                herobrine.discard();
                cleanupChaseControls(target, session.targetUuid);
                continue;
            }

            session.elapsedTicks++;

            // 1. Active ~0.4s witness glitch-freeze sequence
            if (session.witnessFreezeTicksRemaining > 0) {
                session.witnessFreezeTicksRemaining--;
                herobrine.setGlitchFrozen(true);
                if (session.witnessFreezeTicksRemaining <= 0) {
                    it.remove();
                    herobrine.vanishWithGlitchBurst(level);
                    playVanishGlitchSound(target);
                    if (session.lastWitnessUuid != null) {
                        ServerPlayer witness = server.getPlayerList().getPlayer(session.lastWitnessUuid);
                        if (witness != null) {
                            playVanishGlitchSound(witness);
                        }
                    }
                    cleanupChaseControls(target, session.targetUuid);
                    PlayerRegistry.getInstance().addNote(session.targetUuid.toString(), "Chase paused by witness vanish");
                    AiDirectorCoordinator.getInstance().onChaseEnded(server, session.targetUuid, "witness_vanish");
                    SigmaOptimisationMod.LOGGER.info(
                            "[SigmaOptimisation] Chase on {} vanished after witness glitch-freeze",
                            target.getName().getString()
                    );
                }
                continue;
            }

            // 2. Witness detection (Signature chase only)
            if (session.mode == ChaseMode.SIGNATURE && (settings == null || settings.tier3.chaseWitnessVanishEnabled)) {
                ServerPlayer witness = findLookingWitness(level, target, herobrine);
                if (witness != null) {
                    session.witnessSightTicks++;
                    session.lastWitnessUuid = witness.getUUID();
                    if (session.witnessSightTicks >= 2) {
                        session.witnessFreezeTicksRemaining = WITNESS_GLITCH_FREEZE_TICKS;
                        herobrine.setGlitchFrozen(true);
                        ServerNetworkHandler.send(witness, new SigmaPayloads.ChaseOverlayPayload(
                                true, 0.10f, 0.55f, 0.94f, false, 12
                        ));
                        playFreezeTriggerSound(target);
                        playFreezeTriggerSound(witness);
                        continue;
                    }
                } else {
                    session.witnessSightTicks = 0;
                }
            }

            // 3. Gaze-only super speed & unlimited step pursuit
            boolean victimLooking = HerobrineEntity.isPlayerLookingAtEntity(
                    target.getEyePosition(),
                    target.getLookAngle(),
                    herobrine.getEyePosition(),
                    CHASE_GAZE_DOT_THRESHOLD,
                    64.0
            ) && target.hasLineOfSight(herobrine);

            double baseSpeed = session.mode == ChaseMode.PUNISHMENT_KILL ? BASE_PUNISHMENT_SPEED : BASE_SIGNATURE_SPEED;
            double gazeMult = settings != null ? settings.tier3.chaseGazeSpeedMultiplier : 1.65;
            double effectiveSpeed = computeEffectiveChaseSpeed(baseSpeed, gazeMult, victimLooking);
            herobrine.setChaseSpeedModifier(effectiveSpeed);

            if (session.elapsedTicks % 5 == 1) {
                Path path = herobrine.getNavigation().createPath(target, 0);
                session.lastPathUnreachable = path == null || !path.canReach();
            }

            herobrine.getNavigation().moveTo(target, effectiveSpeed);

            double dist = herobrine.distanceTo(target);
            if (!session.lastPathUnreachable && victimLooking && herobrine.onGround() && dist > 1.2) {
                double dx = target.getX() - herobrine.getX();
                double dz = target.getZ() - herobrine.getZ();
                double hLen = Math.hypot(dx, dz);
                if (hLen > 1.0E-4) {
                    double boost = Math.min(0.42, 0.14 * gazeMult);
                    Vec3 cur = herobrine.getDeltaMovement();
                    herobrine.setDeltaMovement((dx / hLen) * boost, cur.y, (dz / hLen) * boost);
                }
            }

            double dy = target.getY() - herobrine.getY();
            if (!session.lastPathUnreachable && dy > 1.0 && dy <= 16.0 && dist <= 18.0) {
                herobrine.getMoveControl().setWantedPosition(target.getX(), target.getY(), target.getZ(), effectiveSpeed);
            }

            // 4. Anti-cheese box-in detection
            if (dist > CATCH_RADIUS && session.lastPathUnreachable && dist >= session.bestDistSinceProgress - 0.5) {
                session.unreachableTicks++;
            } else if (!session.lastPathUnreachable || dist < session.bestDistSinceProgress - 0.75) {
                session.unreachableTicks = 0;
                session.bestDistSinceProgress = Math.min(session.bestDistSinceProgress, dist);
            }
            int antiCheeseSec = settings != null ? settings.tier3.chaseAntiCheeseSeconds : 8;
            if (shouldTriggerAntiCheese(session.unreachableTicks, antiCheeseSec)) {
                it.remove();
                herobrine.vanishWithGlitchBurst(level);
                cleanupChaseControls(target, session.targetUuid);
                deliverAntiCheeseWhisper(target, settings);
                PlayerRegistry.getInstance().addNote(session.targetUuid.toString(), "Anti-cheese triggered (box-in)");
                AiDirectorCoordinator.getInstance().onChaseEnded(server, session.targetUuid, "anti_cheese_box_in");
                SigmaOptimisationMod.LOGGER.info(
                        "[SigmaOptimisation] Anti-cheese ended unreachable chase for {}",
                        target.getName().getString()
                );
                continue;
            }

            // 5. Target-only loud cave sounds & proximity-scaled vignette
            if (session.elapsedTicks % 32 == 1) {
                SoundEvent sound = switch ((session.elapsedTicks / 32) % 3) {
                    case 0 -> SoundEvents.AMBIENT_CAVE.value();
                    case 1 -> SoundEvents.WARDEN_HEARTBEAT;
                    default -> SoundEvents.ENDERMAN_STARE;
                };
                sendTargetOnlyChaseSound(target, sound, 1.8f, 0.60f + ThreadLocalRandom.current().nextFloat() * 0.15f);
            }
            if (session.elapsedTicks % 10 == 0) {
                float prox = (float) Math.max(0.0, Math.min(1.0, 1.0 - (dist / 24.0)));
                float red = 0.55f + prox * 0.40f;
                float noise = 0.30f + prox * 0.42f;
                float fov = 0.90f - prox * 0.12f;
                ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                        true, red, noise, fov, true, 30
                ));
            }

            // 6. Catch check -> Oak Door dimension handoff or Punishment kill
            if (dist <= CATCH_RADIUS && (herobrine.hasLineOfSight(target) || dist <= 1.6)) {
                it.remove();
                herobrine.discard();
                if (session.mode == ChaseMode.SIGNATURE) {
                    if (settings == null || settings.tier3.oakDoorDimensionEnabled) {
                        VoidPlaneManager.getInstance().beginOakDoorSequence(server, target, state, settings);
                    } else {
                        VoidPlaneManager.getInstance().executeDirectSignatureJumpscare(target, state, settings);
                        cleanupChaseControls(target, session.targetUuid);
                        AiDirectorCoordinator.getInstance().onChaseEnded(server, session.targetUuid, "signature_jumpscare");
                    }
                } else {
                    float gainScale = VoidPlaneManager.computeSawtoothGainScale(settings);
                    ServerNetworkHandler.send(target, new SigmaPayloads.SawtoothFlashPayload(
                            250.0f, 350.0f, 650, gainScale, true, (byte) 1
                    ));
                    cleanupChaseControls(target, session.targetUuid);
                    target.kill(level);
                    PlayerRegistry.getInstance().adjustParanoia(session.targetUuid.toString(), 12);
                    PlayerRegistry.getInstance().addNote(session.targetUuid.toString(), "Punishment Chase Kill completed");
                    AiDirectorCoordinator.getInstance().onChaseEnded(server, session.targetUuid, "punishment_kill");
                }
                continue;
            }

            // 7. Max duration safety exit
            if (session.elapsedTicks >= MAX_CHASE_TICKS) {
                it.remove();
                herobrine.vanishWithGlitchBurst(level);
                cleanupChaseControls(target, session.targetUuid);
                if (dist > 48.0 && session.mode == ChaseMode.SIGNATURE) {
                    deliverAntiCheeseWhisper(target, settings);
                }
                AiDirectorCoordinator.getInstance().onChaseEnded(server, session.targetUuid, "max_duration");
            }
        }
    }

    public synchronized void tickAutomatedDirector(
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || state == null || settings == null) {
            return;
        }
        autoTickSeconds++;
        if (autoTickSeconds < AUTO_EVAL_INTERVAL_SECONDS) {
            return;
        }
        autoTickSeconds = 0;

        if (!settings.core.masterEnabled
                || !settings.tier3.enabled
                || state.isDirectorPaused()
                || !isActEligibleForAutomatedChase(state.getCurrentAct())
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return;
        }

        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(0L, settings.core.globalEventCooldownSeconds) * 1000L;
        if (state.getLastMajorEventEpochMs() > 0L && (now - state.getLastMajorEventEpochMs()) < cooldownMs) {
            return;
        }

        List<ServerPlayer> loneCandidates = new ArrayList<>();
        List<ServerPlayer> allCandidates = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!player.isAlive() || player.isSpectator() || VoidPlaneManager.isInVoidPlane(player)) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (!isPlayerEligibleForAutomatedChase(dossier)) {
                continue;
            }
            allCandidates.add(player);
            if (!hasNearbyPeer(player, 24.0)) {
                loneCandidates.add(player);
            }
        }
        List<ServerPlayer> pool = !loneCandidates.isEmpty() ? loneCandidates : allCandidates;
        if (pool.isEmpty()) {
            return;
        }

        double effectiveChance = Math.min(100.0, settings.tier3.signatureChaseChancePercent * settings.core.intensityScale);
        if (ThreadLocalRandom.current().nextDouble(100.0) >= effectiveChance) {
            return;
        }

        ServerPlayer target = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        startChase(server, target, state, settings, ChaseMode.SIGNATURE);
    }

    public boolean cancelChase(MinecraftServer server, UUID targetUuid) {
        if (targetUuid == null) {
            return false;
        }
        ChaseSession removed = activeChases.remove(targetUuid);
        if (removed == null) {
            return false;
        }
        discardEntity(server, removed.dimensionId, removed.entityUuid);
        ServerPlayer target = server != null ? server.getPlayerList().getPlayer(targetUuid) : null;
        cleanupChaseControls(target, targetUuid);
        return true;
    }

    public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        pendingRejoinWhispers.remove(uuid);
        ChaseSession session = activeChases.remove(uuid);
        if (session == null) {
            return;
        }
        discardEntity(server, session.dimensionId, session.entityUuid);
        cleanupChaseControls(null, uuid);
        PlayerRegistry.getInstance().setPendingAntiCheeseWhisper(uuid.toString(), true);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Disconnected mid-chase (anti-cheese armed)");
    }

    public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
        if (dossier != null && dossier.pendingAntiCheeseWhisper) {
            pendingRejoinWhispers.put(uuid, 35);
        }
    }

    public void clearAll(MinecraftServer server) {
        List<ChaseSession> snapshot = new ArrayList<>(activeChases.values());
        activeChases.clear();
        for (ChaseSession session : snapshot) {
            discardEntity(server, session.dimensionId, session.entityUuid);
            ServerPlayer target = server != null ? server.getPlayerList().getPlayer(session.targetUuid) : null;
            cleanupChaseControls(target, session.targetUuid);
        }
        pendingRejoinWhispers.clear();
    }

    public synchronized void reset() {
        activeChases.clear();
        pendingRejoinWhispers.clear();
        autoTickSeconds = 0;
    }

    public boolean hasActiveChase(UUID targetUuid) {
        return targetUuid != null && activeChases.containsKey(targetUuid);
    }

    private void tickPendingRejoinWhispers(MinecraftServer server, SigmaSettings settings) {
        if (pendingRejoinWhispers.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<UUID, Integer>> it = pendingRejoinWhispers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Integer> entry = it.next();
            int remaining = entry.getValue() - 1;
            if (remaining > 0) {
                entry.setValue(remaining);
                continue;
            }
            UUID uuid = entry.getKey();
            it.remove();
            ServerPlayer online = server.getPlayerList().getPlayer(uuid);
            if (online != null && online.isAlive() && !VoidPlaneManager.isInVoidPlane(online)) {
                deliverAntiCheeseWhisper(online, settings);
                PlayerRegistry.getInstance().setPendingAntiCheeseWhisper(uuid.toString(), false);
            }
        }
    }

    public static void deliverAntiCheeseWhisper(ServerPlayer target, SigmaSettings settings) {
        if (target == null) {
            return;
        }
        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                target.getUUID(),
                ANTI_CHEESE_WHISPER_TEXT,
                140
        ));
        if (!sent) {
            target.sendSystemMessage(
                    Component.literal(ANTI_CHEESE_WHISPER_TEXT).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)
            );
        }
        sendTargetOnlyChaseSound(target, SoundEvents.AMBIENT_CAVE.value(), 0.95f, 0.60f);
        if (settings != null && settings.integration.macBridgeEnabled && settings.integration.macWhisperTtsEnabled) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.WHISPER_TTS,
                    0.14f,
                    0,
                    ANTI_CHEESE_TTS_TEXT
            ));
        }
    }

    private static ServerPlayer findLookingWitness(ServerLevel level, ServerPlayer target, HerobrineEntity entity) {
        Vec3 entityEye = entity.getEyePosition();
        UUID targetUuid = target.getUUID();
        for (ServerPlayer candidate : level.players()) {
            if (!candidate.isAlive() || candidate.isSpectator()) {
                continue;
            }
            if (isWitnessGazeMatch(
                    targetUuid,
                    candidate.getUUID(),
                    candidate.getEyePosition(),
                    candidate.getLookAngle(),
                    entityEye
            ) && candidate.hasLineOfSight(entity)) {
                return candidate;
            }
        }
        return null;
    }

    private static void cleanupChaseControls(ServerPlayer target, UUID targetUuid) {
        if (targetUuid != null) {
            HorrorSuppressionManager.getInstance().setChaseActive(targetUuid, false);
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(targetUuid, false);
            SigmaVoicechatPlugin.getInstance().restorePlayerGroup(targetUuid);
        }
        if (target != null) {
            ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                    false, 0.0f, 0.0f, 1.0f, false, 0
            ));
        }
    }

    private static void sendTargetOnlyChaseSound(ServerPlayer target, Holder<SoundEvent> holder, float volume, float pitch) {
        if (target == null || holder == null) {
            return;
        }
        target.connection.send(new ClientboundSoundPacket(
                holder,
                SoundSource.AMBIENT,
                target.getX(),
                target.getY() + 1.2,
                target.getZ(),
                volume,
                pitch,
                target.level().getRandom().nextLong()
        ));
    }

    private static void sendTargetOnlyChaseSound(ServerPlayer target, SoundEvent sound, float volume, float pitch) {
        sendTargetOnlyChaseSound(target, BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound), volume, pitch);
    }

    private static void playFreezeTriggerSound(ServerPlayer player) {
        sendTargetOnlyChaseSound(player, SoundEvents.CREAKING_AMBIENT, 1.05f, 0.55f);
    }

    private static void playVanishGlitchSound(ServerPlayer player) {
        sendTargetOnlyChaseSound(player, SoundEvents.ENDERMAN_TELEPORT, 0.85f, 0.50f);
    }

    private static void discardEntity(MinecraftServer server, String dimensionId, UUID entityUuid) {
        if (server == null || dimensionId == null || entityUuid == null) {
            return;
        }
        for (ServerLevel level : server.getAllLevels()) {
            if (level.dimension().identifier().toString().equals(dimensionId)) {
                Entity entity = level.getEntity(entityUuid);
                if (entity != null && !entity.isRemoved()) {
                    entity.discard();
                }
                return;
            }
        }
    }

    private static Vec3 findBehindChaseSpawn(ServerLevel level, ServerPlayer target, double minDist, double maxDist) {
        Vec3 look = target.getLookAngle();
        double lx = look.x;
        double lz = look.z;
        double len = Math.hypot(lx, lz);
        if (len < 1.0E-4) {
            lx = 0.0;
            lz = 1.0;
        } else {
            lx /= len;
            lz /= len;
        }
        for (int attempt = 0; attempt < 20; attempt++) {
            double angleDeg = 180.0 + ThreadLocalRandom.current().nextDouble(-65.0, 65.0);
            double rad = Math.toRadians(angleDeg);
            double rx = lx * Math.cos(rad) - lz * Math.sin(rad);
            double rz = lx * Math.sin(rad) + lz * Math.cos(rad);
            double dist = minDist + ThreadLocalRandom.current().nextDouble(Math.max(1.0, maxDist - minDist));
            double px = target.getX() + rx * dist;
            double pz = target.getZ() + rz * dist;
            int bx = (int) Math.floor(px);
            int bz = (int) Math.floor(pz);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            double py = LongRangeProxyManager.resolveStandingY(level, px, target.getY(), pz);
            BlockPos pos = BlockPos.containing(px, py, pz);
            if (!level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty()
                    && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                    && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()) {
                return new Vec3(bx + 0.5, py, bz + 0.5);
            }
        }
        double fx = target.getX() - lx * minDist;
        double fz = target.getZ() - lz * minDist;
        double fy = LongRangeProxyManager.resolveStandingY(level, fx, target.getY(), fz);
        return new Vec3(fx, fy, fz);
    }

    private static boolean hasNearbyPeer(ServerPlayer target, double radius) {
        double maxDistSq = radius * radius;
        for (ServerPlayer other : target.level().players()) {
            if (!other.getUUID().equals(target.getUUID())
                    && other.isAlive()
                    && !other.isSpectator()
                    && other.distanceToSqr(target) <= maxDistSq) {
                return true;
            }
        }
        return false;
    }

    private static final class ChaseSession {
        final UUID targetUuid;
        final UUID entityUuid;
        final String dimensionId;
        final ChaseMode mode;
        double bestDistSinceProgress;
        int elapsedTicks = 0;
        int unreachableTicks = 0;
        boolean lastPathUnreachable = false;
        int witnessSightTicks = 0;
        int witnessFreezeTicksRemaining = 0;
        UUID lastWitnessUuid;

        ChaseSession(UUID targetUuid, UUID entityUuid, String dimensionId, ChaseMode mode, double initialDistance) {
            this.targetUuid = targetUuid;
            this.entityUuid = entityUuid;
            this.dimensionId = dimensionId;
            this.mode = mode;
            this.bestDistSinceProgress = initialDistance;
        }
    }
}
