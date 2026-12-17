package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.CalibrationFigureEntity;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Coordinates Milestone 4 Tier 2 Sightings:
 * - From-The-Fog-style stalking Herobrine sightings (vanish on direct gaze or close approach)
 * - Extended-distance render proxy sightings (beyond vanilla entity tracking range)
 * - Group Stalker sightings (rendered strictly to witnesses behind target, despawning the instant target turns around)
 */
public final class Tier2SightingManager {
    private static final Tier2SightingManager INSTANCE = new Tier2SightingManager();

    public static final double GROUP_STALKER_TURN_DOT_THRESHOLD = 0.35;
    public static final double GROUP_STALKER_WITNESS_RANGE = 96.0;
    public static final int GROUP_STALKER_DEFAULT_DURATION_TICKS = 260;

    private final Map<UUID, GroupStalkerSession> activeGroupStalkers = new ConcurrentHashMap<>();

    private Tier2SightingManager() {
    }

    public static Tier2SightingManager getInstance() {
        return INSTANCE;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_STALK_SIGHTING,
                this::executeStalkSighting);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_LONG_RANGE_SIGHTING,
                this::executeLongRangeSighting);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_GROUP_STALKER,
                this::executeGroupStalker);
    }

    public DirectorTriggerRegistry.TriggerResult executeStalkSighting(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Suppressed Stalking Sighting: " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
            );
        }

        ServerLevel level = target.level();
        Vec3 spawnPos = findStalkingVantage(level, target, 18.0, 34.0);
        float yaw = computeYawFacing(spawnPos.x, spawnPos.z, target.getX(), target.getZ());
        int lifetimeTicks = 220 + ThreadLocalRandom.current().nextInt(140);

        HerobrineEntity figure = SigmaEntities.spawnHerobrine(
                level,
                spawnPos,
                yaw,
                HerobrineEntity.BehaviorState.STALKING,
                target.getUUID(),
                lifetimeTicks
        );
        if (figure == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Failed to spawn stalking Herobrine sighting.");
        }
        figure.setVanishOnLook(true);
        figure.setProximityVanishDistance(5.5);

        recordSightingMetrics(target.getUUID(), state, 3, 4.0f);
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Spawned Tier 2 stalking sighting for {} at ({}, {}, {})",
                target.getName().getString(),
                (int) Math.floor(spawnPos.x),
                (int) Math.floor(spawnPos.y),
                (int) Math.floor(spawnPos.z)
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Spawned From-The-Fog stalking sighting near %s at (%.1f, %.1f, %.1f).",
                        target.getName().getString(), spawnPos.x, spawnPos.y, spawnPos.z)
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeLongRangeSighting(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Suppressed Long-Range Sighting: " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
            );
        }

        double distance = 44.0 + ThreadLocalRandom.current().nextDouble(34.0);
        // Place ahead-peripheral (20-55 degrees off forward gaze) or behind if player turns
        double sideSign = ThreadLocalRandom.current().nextBoolean() ? 1.0 : -1.0;
        double angleOffset = ThreadLocalRandom.current().nextDouble() < 0.70
                ? sideSign * (18.0 + ThreadLocalRandom.current().nextDouble(36.0))
                : 180.0 + ThreadLocalRandom.current().nextDouble(-30.0, 30.0);
        int durationTicks = 180 + ThreadLocalRandom.current().nextInt(100);

        LongRangeProxyManager.DispatchResult dispatch = LongRangeProxyManager.getInstance().dispatchProxy(
                target,
                distance,
                angleOffset,
                CalibrationFigureEntity.MODE_STALKING,
                durationTicks,
                true
        );
        recordSightingMetrics(target.getUUID(), state, 2, 3.0f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                dispatch.sent()
                        ? String.format("Dispatched long-range sighting proxy for %s at (%.1f, %.1f, %.1f).",
                        target.getName().getString(), dispatch.position().x, dispatch.position().y, dispatch.position().z)
                        : "Long-range sighting recorded (client channel inactive)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeGroupStalker(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Suppressed Group Stalker: " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
            );
        }

        // Clean any prior group stalker attached to the same target
        despawnGroupStalker(server, target.getUUID(), false);

        ServerLevel level = target.level();
        Vec3 stalkerPos = computeBehindPosition(level, target, 2.8 + ThreadLocalRandom.current().nextDouble(1.0));
        float yaw = computeYawFacing(stalkerPos.x, stalkerPos.z, target.getX(), target.getZ());
        int sightingId = LongRangeProxyManager.getInstance().nextSightingId();
        long expiresAt = level.getGameTime() + GROUP_STALKER_DEFAULT_DURATION_TICKS;

        Set<UUID> witnessUuids = new LinkedHashSet<>();
        int deliveredCount = 0;
        for (ServerPlayer candidate : level.players()) {
            if (isEligibleWitness(target, candidate, stalkerPos)) {
                witnessUuids.add(candidate.getUUID());
                LongRangeProxyManager.DispatchResult res = LongRangeProxyManager.getInstance().dispatchProxyAt(
                        candidate,
                        sightingId,
                        stalkerPos.x,
                        stalkerPos.y,
                        stalkerPos.z,
                        yaw,
                        CalibrationFigureEntity.MODE_STALKING,
                        GROUP_STALKER_DEFAULT_DURATION_TICKS,
                        false
                );
                if (res.sent()) {
                    deliveredCount++;
                }
            }
        }

        GroupStalkerSession session = new GroupStalkerSession(
                target.getUUID(),
                sightingId,
                level.dimension().identifier().toString(),
                stalkerPos,
                yaw,
                expiresAt,
                witnessUuids
        );
        activeGroupStalkers.put(target.getUUID(), session);
        recordSightingMetrics(target.getUUID(), state, 4, 5.0f);

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Started Group Stalker behind {} (sightingId={}, witnesses={}, delivered={})",
                target.getName().getString(),
                sightingId,
                witnessUuids.size(),
                deliveredCount
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Spawned Group Stalker behind %s visible to %d witness(es) (hidden from target until turn-around).",
                        target.getName().getString(), witnessUuids.size())
        );
    }

    public void tick(MinecraftServer server) {
        if (server == null || activeGroupStalkers.isEmpty()) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            clearAll(server);
            return;
        }

        Iterator<Map.Entry<UUID, GroupStalkerSession>> it = activeGroupStalkers.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, GroupStalkerSession> entry = it.next();
            GroupStalkerSession session = entry.getValue();
            ServerPlayer target = server.getPlayerList().getPlayer(session.targetUuid());
            if (target == null || !target.isAlive() || target.isSpectator()) {
                clearWitnessProxies(server, session, false);
                it.remove();
                continue;
            }
            ServerLevel level = target.level();
            if (!level.dimension().identifier().toString().equals(session.dimensionId())
                    || level.getGameTime() >= session.expiresAtGameTime()) {
                clearWitnessProxies(server, session, false);
                it.remove();
                continue;
            }

            // Despawn immediately for all witnesses the instant the target turns toward the stalker
            if (hasTargetTurnedAround(
                    target.getEyePosition(),
                    target.getLookAngle(),
                    session.position(),
                    GROUP_STALKER_TURN_DOT_THRESHOLD
            )) {
                clearWitnessProxies(server, session, true);
                it.remove();
                SigmaOptimisationMod.LOGGER.info(
                        "[SigmaOptimisation] Group Stalker behind {} despawned on turn-around (witnesses={})",
                        target.getName().getString(),
                        session.witnessUuids().size()
                );
                continue;
            }

            // If target walked far away (>28 blocks), clear cleanly
            if (target.position().distanceToSqr(session.position()) > 28.0 * 28.0) {
                clearWitnessProxies(server, session, false);
                it.remove();
                continue;
            }

            // Dynamically include any newly arriving nearby witnesses (still NEVER the target!)
            int remainingTicks = (int) Math.max(10L, session.expiresAtGameTime() - level.getGameTime());
            for (ServerPlayer candidate : level.players()) {
                if (!session.witnessUuids().contains(candidate.getUUID())
                        && isEligibleWitness(target, candidate, session.position())) {
                    session.witnessUuids().add(candidate.getUUID());
                    LongRangeProxyManager.getInstance().dispatchProxyAt(
                            candidate,
                            session.sightingId(),
                            session.position().x,
                            session.position().y,
                            session.position().z,
                            session.yaw(),
                            CalibrationFigureEntity.MODE_STALKING,
                            remainingTicks,
                            false
                    );
                }
            }
        }
    }

    public boolean despawnGroupStalker(MinecraftServer server, UUID targetUuid, boolean withSmoke) {
        if (targetUuid == null) {
            return false;
        }
        GroupStalkerSession removed = activeGroupStalkers.remove(targetUuid);
        if (removed == null) {
            return false;
        }
        clearWitnessProxies(server, removed, withSmoke);
        return true;
    }

    public void onPlayerDisconnect(MinecraftServer server, UUID playerUuid) {
        if (playerUuid == null) {
            return;
        }
        despawnGroupStalker(server, playerUuid, false);
        for (GroupStalkerSession session : activeGroupStalkers.values()) {
            session.witnessUuids().remove(playerUuid);
        }
    }

    public void clearAll(MinecraftServer server) {
        List<GroupStalkerSession> snapshot = new ArrayList<>(activeGroupStalkers.values());
        activeGroupStalkers.clear();
        for (GroupStalkerSession session : snapshot) {
            clearWitnessProxies(server, session, false);
        }
    }

    public void reset() {
        activeGroupStalkers.clear();
    }

    public boolean hasActiveGroupStalker(UUID targetUuid) {
        return targetUuid != null && activeGroupStalkers.containsKey(targetUuid);
    }

    public Set<UUID> getWitnessesForTarget(UUID targetUuid) {
        GroupStalkerSession session = targetUuid != null ? activeGroupStalkers.get(targetUuid) : null;
        return session != null ? Collections.unmodifiableSet(session.witnessUuids()) : Set.of();
    }

    /**
     * Pure geometric check for Group Stalker turn-around despawn.
     * Uses horizontal gaze vector vs horizontal vector from target to stalker so vertical
     * pitch changes (looking down at a block) do not falsely cancel, while turning around
     * horizontally toward the stalker triggers immediate despawn before entering target FOV.
     */
    public static boolean hasTargetTurnedAround(
            Vec3 targetEyePos,
            Vec3 targetLookDir,
            Vec3 stalkerPos,
            double dotThreshold
    ) {
        if (targetEyePos == null || targetLookDir == null || stalkerPos == null) {
            return false;
        }
        double dx = stalkerPos.x - targetEyePos.x;
        double dz = stalkerPos.z - targetEyePos.z;
        double toLen = Math.hypot(dx, dz);
        if (toLen < 1.0E-4) {
            return true;
        }
        double lx = targetLookDir.x;
        double lz = targetLookDir.z;
        double lookLen = Math.hypot(lx, lz);
        if (lookLen < 1.0E-4) {
            return false;
        }
        double dot = (dx / toLen) * (lx / lookLen) + (dz / toLen) * (lz / lookLen);
        return dot >= dotThreshold;
    }

    /**
     * Computes which witnesses from a candidate set should receive a Group Stalker packet.
     * Strictly excludes the target player so visibility is always asymmetric.
     */
    public static List<UUID> selectWitnessUuids(
            UUID targetUuid,
            Map<UUID, Vec3> playerPositions,
            Vec3 stalkerPos,
            double maxRange
    ) {
        if (targetUuid == null || playerPositions == null || stalkerPos == null) {
            return List.of();
        }
        double maxDistSq = maxRange * maxRange;
        List<UUID> result = new ArrayList<>();
        for (Map.Entry<UUID, Vec3> entry : playerPositions.entrySet()) {
            UUID uuid = entry.getKey();
            Vec3 pos = entry.getValue();
            if (uuid == null || pos == null || uuid.equals(targetUuid)) {
                continue;
            }
            if (pos.distanceToSqr(stalkerPos) <= maxDistSq) {
                result.add(uuid);
            }
        }
        return result;
    }

    private static boolean isEligibleWitness(ServerPlayer target, ServerPlayer candidate, Vec3 stalkerPos) {
        if (candidate == null || target == null) {
            return false;
        }
        if (candidate.getUUID().equals(target.getUUID())) {
            return false;
        }
        if (!candidate.isAlive() || candidate.isSpectator()) {
            return false;
        }
        return candidate.position().distanceToSqr(stalkerPos) <= GROUP_STALKER_WITNESS_RANGE * GROUP_STALKER_WITNESS_RANGE;
    }

    private static void clearWitnessProxies(MinecraftServer server, GroupStalkerSession session, boolean withSmoke) {
        if (server == null || session == null) {
            return;
        }
        for (UUID witnessUuid : session.witnessUuids()) {
            ServerPlayer witness = server.getPlayerList().getPlayer(witnessUuid);
            if (witness == null) {
                continue;
            }
            LongRangeProxyManager.getInstance().clearProxy(witness, session.sightingId());
            if (withSmoke && witness.level().dimension().identifier().toString().equals(session.dimensionId())) {
                witness.level().sendParticles(
                        witness,
                        ParticleTypes.LARGE_SMOKE,
                        false,
                        false,
                        session.position().x,
                        session.position().y + 1.0,
                        session.position().z,
                        10,
                        0.25,
                        0.55,
                        0.25,
                        0.02
                );
            }
        }
    }

    private static void recordSightingMetrics(UUID targetUuid, WorldHorrorState state, int paranoiaDelta, float tensionDelta) {
        if (state != null) {
            state.incrementSightingsTriggered();
            state.addGlobalTension(tensionDelta);
        }
        if (targetUuid != null) {
            PlayerRegistry.getInstance().adjustParanoia(targetUuid.toString(), paranoiaDelta);
            Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(targetUuid, System.currentTimeMillis());
        }
    }

    private static Vec3 computeBehindPosition(ServerLevel level, ServerPlayer target, double distance) {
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
        double px = target.getX() - lx * distance;
        double pz = target.getZ() - lz * distance;
        double py = LongRangeProxyManager.resolveStandingY(level, px, target.getY(), pz);
        return new Vec3(px, py, pz);
    }

    private static Vec3 findStalkingVantage(ServerLevel level, ServerPlayer target, double minDist, double maxDist) {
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

        // Prefer peripheral-ahead angles (25..75 deg off forward) so target catches Herobrine out of the corner of their eye
        for (int attempt = 0; attempt < 24; attempt++) {
            double angleDeg;
            if (attempt < 16) {
                double side = ThreadLocalRandom.current().nextBoolean() ? 1.0 : -1.0;
                angleDeg = side * (22.0 + ThreadLocalRandom.current().nextDouble(58.0));
            } else {
                angleDeg = ThreadLocalRandom.current().nextDouble(-180.0, 180.0);
            }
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
            for (int dy = 0; dy <= 10; dy++) {
                int[] ys = dy == 0 ? new int[]{baseY} : new int[]{baseY + dy, baseY - dy};
                for (int y : ys) {
                    if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(bx, y, bz);
                    boolean solidFloor = !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
                    boolean clear1 = level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
                    boolean clear2 = level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty();
                    boolean noFluid = level.getFluidState(pos).isEmpty() && level.getFluidState(pos.above()).isEmpty();
                    if (solidFloor && clear1 && clear2 && noFluid) {
                        return new Vec3(bx + 0.5, y, bz + 0.5);
                    }
                }
            }
        }
        return computeBehindPosition(level, target, minDist);
    }

    public static float computeYawFacing(double fromX, double fromZ, double toX, double toZ) {
        return (float) (Math.toDegrees(Math.atan2(toZ - fromZ, toX - fromX)) - 90.0);
    }

    private record GroupStalkerSession(
            UUID targetUuid,
            int sightingId,
            String dimensionId,
            Vec3 position,
            float yaw,
            long expiresAtGameTime,
            Set<UUID> witnessUuids
    ) {
    }
}
