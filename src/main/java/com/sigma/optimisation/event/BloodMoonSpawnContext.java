package com.sigma.optimisation.event;

import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.director.WorldHorrorState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Thread-scoped natural spawner context during ServerChunkCache#tickChunks so
 * Overworld hostile mob caps and per-chunk spawn passes scale cleanly under Blood Moon.
 */
public final class BloodMoonSpawnContext {
    private static final ThreadLocal<Double> ACTIVE_MONSTER_MULTIPLIER =
            ThreadLocal.withInitial(() -> 1.0);

    private BloodMoonSpawnContext() {
    }

    public static void enterOverworldTick(ServerLevel level) {
        if (level != null && level.dimension() == Level.OVERWORLD && level.getServer() != null) {
            WorldHorrorState state = WorldHorrorState.get(level.getServer());
            double mult = MoonCycleManager.getInstance()
                    .getEffectiveHostileMobMultiplier(state, SettingsManager.getInstance().get());
            ACTIVE_MONSTER_MULTIPLIER.set(mult);
        } else {
            ACTIVE_MONSTER_MULTIPLIER.set(1.0);
        }
    }

    public static void exitOverworldTick() {
        ACTIVE_MONSTER_MULTIPLIER.set(1.0);
    }

    public static double getActiveMultiplier() {
        return ACTIVE_MONSTER_MULTIPLIER.get();
    }

    public static int scaleCap(int baseCap, MobCategory category, double multiplier) {
        if (baseCap <= 0 || category != MobCategory.MONSTER || multiplier <= 1.0) {
            return baseCap;
        }
        return Math.max(baseCap, (int) Math.round(baseCap * multiplier));
    }

    public static int computeExtraSpawnPasses(double multiplier, double random01) {
        if (multiplier <= 1.0) {
            return 0;
        }
        double extra = Math.min(4.0, multiplier - 1.0);
        int whole = (int) Math.floor(extra);
        double frac = extra - whole;
        if (frac > 1.0E-6 && random01 < frac) {
            whole++;
        }
        return whole;
    }

    public interface BloodMoonSpawnStateAccess {
        boolean sigma$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos);

        boolean sigma$canSpawn(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk);

        void sigma$afterSpawn(Mob mob, ChunkAccess chunk);
    }
}
