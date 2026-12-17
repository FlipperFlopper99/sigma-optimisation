package com.sigma.optimisation.event;

import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates S2C extended-distance render proxies so sightings and peripheral
 * silhouettes render smoothly beyond vanilla entity tracking range.
 */
public final class LongRangeProxyManager {
    private static final LongRangeProxyManager INSTANCE = new LongRangeProxyManager();
    private static final double PROXY_GAZE_VANISH_DOT = 0.985;
    private static final double PROXY_GAZE_MAX_RANGE = 160.0;
    private static final int PROXY_GAZE_TICKS_REQUIRED = 6;

    private final AtomicInteger sequence = new AtomicInteger(1);
    private final Map<UUID, ActiveProxy> activeProxies = new ConcurrentHashMap<>();

    private LongRangeProxyManager() {
    }

    public static LongRangeProxyManager getInstance() {
        return INSTANCE;
    }

    public int nextSightingId() {
        return sequence.getAndIncrement();
    }

    public DispatchResult dispatchProxy(
            ServerPlayer target,
            double distanceBlocks,
            double angleOffsetDegrees,
            byte variant,
            int durationTicks
    ) {
        return dispatchProxy(target, distanceBlocks, angleOffsetDegrees, variant, durationTicks, false);
    }

    public DispatchResult dispatchProxy(
            ServerPlayer target,
            double distanceBlocks,
            double angleOffsetDegrees,
            byte variant,
            int durationTicks,
            boolean vanishOnGaze
    ) {
        if (target == null) {
            return new DispatchResult(false, 0, Vec3.ZERO);
        }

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

        double rad = Math.toRadians(angleOffsetDegrees);
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        double rx = lx * cos - lz * sin;
        double rz = lx * sin + lz * cos;

        double dist = Math.max(4.0, distanceBlocks);
        double px = target.getX() + rx * dist;
        double pz = target.getZ() + rz * dist;
        ServerLevel level = target.level();
        double py = resolveStandingY(level, px, target.getY(), pz);

        float yaw = (float) (Math.toDegrees(Math.atan2(target.getZ() - pz, target.getX() - px)) - 90.0);
        return dispatchProxyAt(target, nextSightingId(), px, py, pz, yaw, variant, durationTicks, vanishOnGaze);
    }

    public DispatchResult dispatchProxyAt(
            ServerPlayer viewer,
            int sightingId,
            double x,
            double y,
            double z,
            float yaw,
            byte variant,
            int durationTicks,
            boolean vanishOnGaze
    ) {
        if (viewer == null) {
            return new DispatchResult(false, 0, Vec3.ZERO);
        }
        int id = sightingId > 0 ? sightingId : nextSightingId();
        int clampedDuration = Math.max(10, Math.min(2_400, durationTicks));

        boolean sent = ServerNetworkHandler.send(viewer, new SigmaPayloads.LongRangeSightingPayload(
                true,
                id,
                x,
                y,
                z,
                yaw,
                0.0f,
                variant,
                clampedDuration
        ));

        long expiresAtTick = viewer.level().getGameTime() + clampedDuration;
        activeProxies.put(viewer.getUUID(), new ActiveProxy(id, x, y, z, expiresAtTick, vanishOnGaze, 0));
        return new DispatchResult(sent, id, new Vec3(x, y, z));
    }

    public boolean clearProxy(ServerPlayer target) {
        return clearProxy(target, 0);
    }

    public boolean clearProxy(ServerPlayer target, int expectedSightingId) {
        if (target == null) {
            return false;
        }
        if (expectedSightingId > 0) {
            ActiveProxy current = activeProxies.get(target.getUUID());
            if (current != null && current.id() == expectedSightingId) {
                activeProxies.remove(target.getUUID(), current);
            }
        } else {
            activeProxies.remove(target.getUUID());
        }
        return ServerNetworkHandler.send(target, new SigmaPayloads.LongRangeSightingPayload(
                false,
                expectedSightingId,
                0.0,
                0.0,
                0.0,
                0.0f,
                0.0f,
                (byte) 0,
                0
        ));
    }

    public void clearAll(MinecraftServer server) {
        activeProxies.clear();
        if (server != null) {
            ServerNetworkHandler.broadcast(server, new SigmaPayloads.LongRangeSightingPayload(
                    false,
                    0,
                    0.0,
                    0.0,
                    0.0,
                    0.0f,
                    0.0f,
                    (byte) 0,
                    0
            ));
        }
    }

    public void onPlayerDisconnect(UUID playerUuid) {
        if (playerUuid != null) {
            activeProxies.remove(playerUuid);
        }
    }

    public void tick(MinecraftServer server) {
        if (server == null || activeProxies.isEmpty()) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            clearAll(server);
            return;
        }

        long nowTick = server.overworld().getGameTime();
        Iterator<Map.Entry<UUID, ActiveProxy>> it = activeProxies.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, ActiveProxy> entry = it.next();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            ActiveProxy proxy = entry.getValue();
            if (player == null || !player.isAlive() || nowTick >= proxy.expiresAtGameTime()) {
                it.remove();
                continue;
            }
            if (proxy.vanishOnGaze()) {
                Vec3 proxyEye = new Vec3(proxy.x(), proxy.y() + 1.62, proxy.z());
                if (HerobrineEntity.isPlayerLookingAtEntity(
                        player.getEyePosition(),
                        player.getLookAngle(),
                        proxyEye,
                        PROXY_GAZE_VANISH_DOT,
                        PROXY_GAZE_MAX_RANGE
                )) {
                    int nextTicks = proxy.lookedAtTicks() + 1;
                    if (nextTicks >= PROXY_GAZE_TICKS_REQUIRED) {
                        it.remove();
                        ServerNetworkHandler.send(player, new SigmaPayloads.LongRangeSightingPayload(
                                false,
                                proxy.id(),
                                0.0,
                                0.0,
                                0.0,
                                0.0f,
                                0.0f,
                                (byte) 0,
                                0
                        ));
                    } else {
                        entry.setValue(proxy.withLookedAtTicks(nextTicks));
                    }
                } else if (proxy.lookedAtTicks() > 0) {
                    entry.setValue(proxy.withLookedAtTicks(0));
                }
            }
        }
    }

    public void reset() {
        activeProxies.clear();
    }

    public static double resolveStandingY(ServerLevel level, double x, double referenceY, double z) {
        if (level == null) {
            return referenceY;
        }
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        int cx = bx >> 4;
        int cz = bz >> 4;
        if (!level.hasChunk(cx, cz)) {
            return referenceY;
        }
        int baseY = (int) Math.floor(referenceY);
        for (int offset = 0; offset <= 10; offset++) {
            int[] candidates = offset == 0 ? new int[]{baseY} : new int[]{baseY + offset, baseY - offset};
            for (int y : candidates) {
                if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) {
                    continue;
                }
                BlockPos pos = new BlockPos(bx, y, bz);
                boolean floorSolid = !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
                boolean bodyClear = level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
                boolean headClear = level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty();
                if (floorSolid && bodyClear && headClear) {
                    return y;
                }
            }
        }
        return referenceY;
    }

    public record DispatchResult(boolean sent, int sightingId, Vec3 position) {
    }

    private record ActiveProxy(
            int id,
            double x,
            double y,
            double z,
            long expiresAtGameTime,
            boolean vanishOnGaze,
            int lookedAtTicks
    ) {
        ActiveProxy withLookedAtTicks(int nextTicks) {
            return new ActiveProxy(id, x, y, z, expiresAtGameTime, vanishOnGaze, nextTicks);
        }
    }
}
