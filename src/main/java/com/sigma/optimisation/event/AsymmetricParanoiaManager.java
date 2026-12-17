package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Implements Milestone 4 Asymmetric Paranoia mechanics:
 * - Client-only real-name phantom signs (zero server block mutation; invisible to all other players)
 * - Client-only phantom redstone torches (invisible to all other players)
 * - Asymmetric fake whispers & fake vanilla leave messages
 * - Twisted-neck player stares (client-only head rotation override on another player)
 * - Stare-Into-Real-Disconnect (spawns staring Herobrine; authentic vanilla "Timed out" kick on sustained gaze)
 */
public final class AsymmetricParanoiaManager {
    private static final AsymmetricParanoiaManager INSTANCE = new AsymmetricParanoiaManager();

    public static final Component TIMEOUT_DISCONNECT_COMPONENT = Component.translatable("disconnect.timeout");
    public static final int STARE_DISCONNECT_GAZE_TICKS_REQUIRED = 24; // ~1.2s of unbroken eye contact
    public static final int STARE_DISCONNECT_MAX_SESSION_TICKS = 240;  // 12s window before aborting cleanly
    private static final double STARE_DISCONNECT_DOT_THRESHOLD = 0.88;
    private static final double STARE_DISCONNECT_MAX_RANGE = 48.0;

    private final Map<UUID, StareDisconnectSession> activeStareSessions = new ConcurrentHashMap<>();

    private AsymmetricParanoiaManager() {
    }

    public static AsymmetricParanoiaManager getInstance() {
        return INSTANCE;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_SIGN,
                this::executePhantomSign);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_TORCH,
                this::executePhantomTorch);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_WHISPER,
                this::executeFakeWhisper);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_LEAVE,
                this::executeFakeLeave);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_TWISTED_NECK_STARE,
                this::executeTwistedNeckStare);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.PARANOIA_STARE_DISCONNECT,
                this::executeStareIntoRealDisconnect);
    }

    public DirectorTriggerRegistry.TriggerResult executePhantomSign(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Phantom Sign", state);
        }
        ServerLevel level = target.level();
        BlockPos pos = findClientOnlyBlockPos(level, target, 4, 9);
        if (pos == null) {
            pos = target.blockPosition();
        }
        String realName = resolvePersonalName(target);
        String signText = buildRealNameSignText(realName, ThreadLocalRandom.current().nextInt(4));

        // Sent strictly ONLY to target so no other player sees the sign or any block change
        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN,
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                target.getUUID(),
                signText,
                260
        ));
        recordParanoiaMetrics(target.getUUID(), state, 3, 2.5f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? String.format("Sent client-only real-name phantom sign ('%s') to %s at (%d, %d, %d).",
                        realName, target.getName().getString(), pos.getX(), pos.getY(), pos.getZ())
                        : "Phantom sign hallucination recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executePhantomTorch(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Phantom Redstone Torch", state);
        }
        ServerLevel level = target.level();
        BlockPos pos = findClientOnlyBlockPos(level, target, 4, 11);
        if (pos == null) {
            pos = target.blockPosition();
        }
        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_TORCH,
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                target.getUUID(),
                "",
                220
        ));
        recordParanoiaMetrics(target.getUUID(), state, 2, 1.8f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? String.format("Sent client-only phantom redstone torch to %s at (%d, %d, %d).",
                        target.getName().getString(), pos.getX(), pos.getY(), pos.getZ())
                        : "Phantom redstone torch recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeFakeWhisper(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Fake Whisper", state);
        }
        ServerPlayer friend = pickOtherOnlinePlayer(server, target);
        String senderName = friend != null ? friend.getName().getString() : "Herobrine";
        UUID subjectUuid = friend != null ? friend.getUUID() : target.getUUID();
        String realName = resolvePersonalName(target);
        String text = buildFakeWhisperMessage(senderName, realName, ThreadLocalRandom.current().nextInt(4));

        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                subjectUuid,
                text,
                120
        ));
        recordParanoiaMetrics(target.getUUID(), state, 3, 2.0f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? "Sent asymmetric fake whisper ('" + senderName + "') to " + target.getName().getString() + "."
                        : "Fake whisper hallucination recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeFakeLeave(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Fake Leave", state);
        }
        ServerPlayer friend = pickOtherOnlinePlayer(server, target);
        String leaverName = friend != null ? friend.getName().getString() : pickFallbackFriendName(target);
        UUID leaverUuid = friend != null ? friend.getUUID() : new UUID(0L, 0L);
        String text = buildFakeLeaveMessage(leaverName);

        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_LEAVE,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                leaverUuid,
                text,
                120
        ));
        recordParanoiaMetrics(target.getUUID(), state, 2, 1.5f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? "Sent asymmetric fake leave ('" + text + "') to " + target.getName().getString() + "."
                        : "Fake leave hallucination recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeTwistedNeckStare(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Twisted-Neck Player Stare", state);
        }
        ServerPlayer subject = pickNearbyPeerInSameDimension(target, 48.0);
        UUID subjectUuid = subject != null ? subject.getUUID() : target.getUUID();
        String subjectLabel = subject != null ? subject.getName().getString() : target.getName().getString() + " (solo fallback)";

        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.TWISTED_NECK_STARE,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                subjectUuid,
                "",
                110
        ));
        recordParanoiaMetrics(target.getUUID(), state, 4, 3.0f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                sent
                        ? "Sent client-only twisted-neck stare (subject=" + subjectLabel + ") to " + target.getName().getString() + "."
                        : "Twisted-neck stare cue recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeStareIntoRealDisconnect(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Stare-Into-Real-Disconnect", state);
        }
        if (settings != null && !settings.tier2.stareIntoRealDisconnectEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Stare-Into-Real-Disconnect is disabled in settings."
            );
        }

        // Cancel any previous stare session for this target cleanly
        cancelStareSession(server, target.getUUID());

        ServerLevel level = target.level();
        Vec3 spawnPos = findStareFrontPosition(level, target, 8.0, 14.0);
        float yaw = Tier2SightingManager.computeYawFacing(spawnPos.x, spawnPos.z, target.getX(), target.getZ());

        HerobrineEntity figure = SigmaEntities.spawnHerobrine(
                level,
                spawnPos,
                yaw,
                HerobrineEntity.BehaviorState.STALKING,
                target.getUUID(),
                STARE_DISCONNECT_MAX_SESSION_TICKS + 20
        );
        if (figure == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Failed to spawn staring entity for disconnect sequence.");
        }
        // Must NOT vanish on look; holds eye contact until authentic Timed Out disconnect fires
        figure.setVanishOnLook(false);
        figure.setProximityVanishDistance(0.0);

        StareDisconnectSession session = new StareDisconnectSession(
                target.getUUID(),
                figure.getUUID(),
                level.dimension().identifier().toString(),
                0,
                0
        );
        activeStareSessions.put(target.getUUID(), session);

        // Subtle creeping vignette + heartbeat cue to draw gaze
        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true, 0.18f, 0.30f, 0.90f, false, 100
        ));
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.WARDEN_HEARTBEAT),
                SoundSource.AMBIENT,
                spawnPos.x,
                spawnPos.y + 1.4,
                spawnPos.z,
                0.85f,
                0.72f,
                level.getRandom().nextLong()
        ));

        if (state != null) {
            state.incrementSightingsTriggered();
            state.addGlobalTension(6.0f);
        }
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(target.getUUID(), System.currentTimeMillis());

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Armed Stare-Into-Real-Disconnect for {} (entity={})",
                target.getName().getString(),
                figure.getUUID()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Armed Stare-Into-Real-Disconnect in front of " + target.getName().getString()
                        + " (authentic Timed Out kick fires on sustained gaze)."
        );
    }

    public void tick(MinecraftServer server) {
        if (server == null || activeStareSessions.isEmpty()) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            clearAll(server);
            return;
        }

        Iterator<Map.Entry<UUID, StareDisconnectSession>> it = activeStareSessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, StareDisconnectSession> entry = it.next();
            StareDisconnectSession session = entry.getValue();
            ServerPlayer target = server.getPlayerList().getPlayer(session.targetUuid);
            if (target == null || !target.isAlive()) {
                discardEntity(server, session.dimensionId, session.entityUuid);
                it.remove();
                continue;
            }
            if (!target.level().dimension().identifier().toString().equals(session.dimensionId)) {
                discardEntity(server, session.dimensionId, session.entityUuid);
                it.remove();
                continue;
            }
            Entity rawEntity = target.level().getEntity(session.entityUuid);
            if (!(rawEntity instanceof HerobrineEntity figure) || figure.isRemoved() || !figure.isAlive()) {
                it.remove();
                continue;
            }

            session.totalTicks++;
            boolean looking = HerobrineEntity.isPlayerLookingAtEntity(
                    target.getEyePosition(),
                    target.getLookAngle(),
                    figure.getEyePosition(),
                    STARE_DISCONNECT_DOT_THRESHOLD,
                    STARE_DISCONNECT_MAX_RANGE
            );
            if (looking) {
                session.gazeTicks++;
            } else {
                session.gazeTicks = Math.max(0, session.gazeTicks - 1);
            }

            if (shouldTriggerTimeoutDisconnect(session.gazeTicks)) {
                it.remove();
                figure.discard();
                ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                        false, 0.0f, 0.0f, 1.0f, false, 0
                ));
                PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 10);
                PlayerRegistry.getInstance().addNote(target.getUUID().toString(), "Stare-into-real-disconnect triggered");
                SigmaOptimisationMod.LOGGER.info(
                        "[SigmaOptimisation] Executing authentic Timed Out kick for {} after {} gaze ticks",
                        target.getName().getString(),
                        session.gazeTicks
                );
                // Authentic vanilla disconnect.timeout ("Timed out")
                target.connection.disconnect(TIMEOUT_DISCONNECT_COMPONENT);
                continue;
            }

            if (session.totalTicks >= STARE_DISCONNECT_MAX_SESSION_TICKS) {
                it.remove();
                figure.discard();
                ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                        false, 0.0f, 0.0f, 1.0f, false, 0
                ));
            }
        }
    }

    public void onPlayerDisconnect(MinecraftServer server, UUID playerUuid) {
        cancelStareSession(server, playerUuid);
    }

    public void clearAll(MinecraftServer server) {
        List<StareDisconnectSession> snapshot = new ArrayList<>(activeStareSessions.values());
        activeStareSessions.clear();
        for (StareDisconnectSession session : snapshot) {
            discardEntity(server, session.dimensionId, session.entityUuid);
        }
    }

    public void reset() {
        activeStareSessions.clear();
    }

    public boolean hasActiveStareSession(UUID targetUuid) {
        return targetUuid != null && activeStareSessions.containsKey(targetUuid);
    }

    public static boolean shouldTriggerTimeoutDisconnect(int heldGazeTicks) {
        return heldGazeTicks >= STARE_DISCONNECT_GAZE_TICKS_REQUIRED;
    }

    public static String resolvePersonalName(PlayerDossier dossier, String fallbackUsername) {
        if (dossier != null) {
            if (dossier.realName != null && !dossier.realName.isBlank()) {
                return dossier.realName.trim();
            }
            if (dossier.nicknames != null && !dossier.nicknames.isEmpty()) {
                String nick = dossier.nicknames.get(0);
                if (nick != null && !nick.isBlank()) {
                    return nick.trim();
                }
            }
        }
        return fallbackUsername != null && !fallbackUsername.isBlank() ? fallbackUsername.trim() : "player";
    }

    public static String buildRealNameSignText(String resolvedName, int variantIndex) {
        String safe = sanitizeShortName(resolvedName);
        int idx = Math.floorMod(variantIndex, 4);
        return switch (idx) {
            case 0 -> "I see you,\n" + safe + "\nTurn around.\n";
            case 1 -> safe + "\nwhy are you\nstill here?\n";
            case 2 -> "Don't look\nbehind you,\n" + safe + "\n";
            default -> "Are you alone,\n" + safe + "?\nI am here.\n";
        };
    }

    public static String buildFakeWhisperMessage(String senderName, String targetRealName, int variantIndex) {
        String sender = senderName != null && !senderName.isBlank() ? senderName.trim() : "Herobrine";
        String safeName = sanitizeShortName(targetRealName);
        int idx = Math.floorMod(variantIndex, 4);
        return switch (idx) {
            case 0 -> sender + " whispers to you: did you just see that?";
            case 1 -> sender + " whispers to you: don't turn around, " + safeName + ".";
            case 2 -> sender + " whispers to you: stop looking at me";
            default -> sender + " whispers to you: behind you, " + safeName + ".";
        };
    }

    public static String buildFakeLeaveMessage(String leaverName) {
        String safe = leaverName != null && !leaverName.isBlank() ? leaverName.trim() : "Player";
        return safe + " left the game";
    }

    private static String sanitizeShortName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "friend";
        }
        String clean = raw.replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() <= 14 ? clean : clean.substring(0, 14);
    }

    private static String resolvePersonalName(ServerPlayer target) {
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(target.getUUID()).orElse(null);
        return resolvePersonalName(dossier, target.getName().getString());
    }

    private static String pickFallbackFriendName(ServerPlayer target) {
        for (PlayerDossier dossier : PlayerRegistry.getInstance().getAllDossiers()) {
            if (dossier.username != null
                    && !dossier.username.isBlank()
                    && !dossier.username.equalsIgnoreCase(target.getName().getString())) {
                return dossier.username;
            }
        }
        return target.getName().getString();
    }

    private static ServerPlayer pickOtherOnlinePlayer(MinecraftServer server, ServerPlayer target) {
        if (server == null || target == null) {
            return null;
        }
        List<ServerPlayer> others = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (!p.getUUID().equals(target.getUUID()) && p.isAlive() && !p.isSpectator()) {
                others.add(p);
            }
        }
        if (others.isEmpty()) {
            return null;
        }
        return others.get(ThreadLocalRandom.current().nextInt(others.size()));
    }

    private static ServerPlayer pickNearbyPeerInSameDimension(ServerPlayer target, double maxRange) {
        if (target == null) {
            return null;
        }
        double maxDistSq = maxRange * maxRange;
        ServerPlayer best = null;
        double bestDistSq = maxDistSq;
        for (ServerPlayer candidate : target.level().players()) {
            if (candidate.getUUID().equals(target.getUUID()) || !candidate.isAlive() || candidate.isSpectator()) {
                continue;
            }
            double dSq = candidate.distanceToSqr(target);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = candidate;
            }
        }
        return best;
    }

    private void cancelStareSession(MinecraftServer server, UUID targetUuid) {
        if (targetUuid == null) {
            return;
        }
        StareDisconnectSession removed = activeStareSessions.remove(targetUuid);
        if (removed != null) {
            discardEntity(server, removed.dimensionId, removed.entityUuid);
        }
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

    private static BlockPos findClientOnlyBlockPos(ServerLevel level, ServerPlayer target, int minDist, int maxDist) {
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

        for (int attempt = 0; attempt < 24; attempt++) {
            double angleDeg = attempt < 16
                    ? ThreadLocalRandom.current().nextDouble(-65.0, 65.0)
                    : 180.0 + ThreadLocalRandom.current().nextDouble(-75.0, 75.0);
            double rad = Math.toRadians(angleDeg);
            double rx = lx * Math.cos(rad) - lz * Math.sin(rad);
            double rz = lx * Math.sin(rad) + lz * Math.cos(rad);
            double dist = minDist + ThreadLocalRandom.current().nextDouble(Math.max(1.0, maxDist - minDist));
            int bx = (int) Math.floor(target.getX() + rx * dist);
            int bz = (int) Math.floor(target.getZ() + rz * dist);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            int baseY = target.getBlockY();
            for (int dy = 0; dy <= 4; dy++) {
                int[] ys = dy == 0 ? new int[]{baseY} : new int[]{baseY + dy, baseY - dy};
                for (int y : ys) {
                    if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(bx, y, bz);
                    if (level.getBlockState(pos).isAir()
                            && level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)) {
                        return pos;
                    }
                }
            }
        }
        return null;
    }

    private static Vec3 findStareFrontPosition(ServerLevel level, ServerPlayer target, double minDist, double maxDist) {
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

        for (int attempt = 0; attempt < 18; attempt++) {
            double angleDeg = attempt < 10
                    ? ThreadLocalRandom.current().nextDouble(-18.0, 18.0)
                    : ThreadLocalRandom.current().nextDouble(-55.0, 55.0);
            double rad = Math.toRadians(angleDeg);
            double rx = lx * Math.cos(rad) - lz * Math.sin(rad);
            double rz = lx * Math.sin(rad) + lz * Math.cos(rad);
            double dist = minDist + ThreadLocalRandom.current().nextDouble(Math.max(1.0, maxDist - minDist));
            int bx = (int) Math.floor(target.getX() + rx * dist);
            int bz = (int) Math.floor(target.getZ() + rz * dist);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            double py = LongRangeProxyManager.resolveStandingY(level, bx + 0.5, target.getY(), bz + 0.5);
            BlockPos pos = BlockPos.containing(bx + 0.5, py, bz + 0.5);
            if (!level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty()
                    && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
                    && level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()) {
                return new Vec3(bx + 0.5, py, bz + 0.5);
            }
        }
        double fallbackDist = minDist;
        double fx = target.getX() + lx * fallbackDist;
        double fz = target.getZ() + lz * fallbackDist;
        double fy = LongRangeProxyManager.resolveStandingY(level, fx, target.getY(), fz);
        return new Vec3(fx, fy, fz);
    }

    private static void recordParanoiaMetrics(UUID targetUuid, WorldHorrorState state, int paranoiaDelta, float tensionDelta) {
        if (state != null) {
            state.addGlobalTension(tensionDelta);
        }
        if (targetUuid != null) {
            PlayerRegistry.getInstance().adjustParanoia(targetUuid.toString(), paranoiaDelta);
        }
    }

    private static DirectorTriggerRegistry.TriggerResult suppressed(String label, WorldHorrorState state) {
        return new DirectorTriggerRegistry.TriggerResult(
                false,
                "Suppressed " + label + ": " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
        );
    }

    private static final class StareDisconnectSession {
        final UUID targetUuid;
        final UUID entityUuid;
        final String dimensionId;
        int gazeTicks;
        int totalTicks;

        StareDisconnectSession(UUID targetUuid, UUID entityUuid, String dimensionId, int gazeTicks, int totalTicks) {
            this.targetUuid = targetUuid;
            this.entityUuid = entityUuid;
            this.dimensionId = dimensionId;
            this.gazeTicks = gazeTicks;
            this.totalTicks = totalTicks;
        }
    }
}
