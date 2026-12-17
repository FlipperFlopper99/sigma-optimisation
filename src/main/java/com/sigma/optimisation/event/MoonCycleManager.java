package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.network.ServerNetworkHandler;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Coordinates Blood Moon (2x hostile mob spawning) and Dual Moon (1.5x sighting weight +
 * dual lunar sky rendering), automatic nightly rolls, dawn clears, and suppression gates.
 */
public final class MoonCycleManager {
    private static final MoonCycleManager INSTANCE = new MoonCycleManager();

    private static final long TICKS_PER_DAY = 24_000L;
    private static final long NIGHT_START_TICK = 12_500L;
    private static final long NIGHT_END_TICK = 23_500L;

    private long lastRolledNightDay = Long.MIN_VALUE;
    private Boolean wasNight = null;

    private MoonCycleManager() {
    }

    public static MoonCycleManager getInstance() {
        return INSTANCE;
    }

    public static boolean isNightTime(long overworldClockTime) {
        long timeOfDay = Math.floorMod(overworldClockTime, TICKS_PER_DAY);
        return timeOfDay >= NIGHT_START_TICK && timeOfDay < NIGHT_END_TICK;
    }

    public static long getCurrentDay(long overworldClockTime) {
        return Math.floorDiv(overworldClockTime, TICKS_PER_DAY);
    }

    public boolean isBloodMoonActive(WorldHorrorState state) {
        if (state == null) {
            return false;
        }
        MoonMode mode = state.getActiveMoon();
        return mode == MoonMode.BLOOD_MOON || mode == MoonMode.DUAL_BLOOD_MOON;
    }

    public boolean isDualMoonActive(WorldHorrorState state) {
        if (state == null) {
            return false;
        }
        MoonMode mode = state.getActiveMoon();
        return mode == MoonMode.DUAL_MOON || mode == MoonMode.DUAL_BLOOD_MOON;
    }

    public double getEffectiveHostileMobMultiplier(WorldHorrorState state, SigmaSettings settings) {
        if (state == null || settings == null || !settings.core.masterEnabled) {
            return 1.0;
        }
        if (!isBloodMoonActive(state)) {
            return 1.0;
        }
        return Math.max(1.0, settings.tier1.bloodMoonMobMultiplier);
    }

    public double getEffectiveSightingMultiplier(WorldHorrorState state, SigmaSettings settings) {
        if (state == null || settings == null || !settings.core.masterEnabled) {
            return 1.0;
        }
        if (!isDualMoonActive(state)) {
            return 1.0;
        }
        return Math.max(1.0, settings.tier1.dualMoonSightingMultiplier);
    }

    public static MoonMode rollNightlyMoon(SigmaSettings.Tier1AndMoonSettings t1, double roll0To100) {
        if (t1 == null || !t1.enabled) {
            return MoonMode.NONE;
        }
        double bloodWeight = t1.bloodMoonEnabled ? Math.max(0.0, t1.bloodMoonChancePercent) : 0.0;
        double dualWeight = t1.dualMoonEnabled ? Math.max(0.0, t1.dualMoonChancePercent) : 0.0;
        double sum = bloodWeight + dualWeight;
        if (sum <= 0.0) {
            return MoonMode.NONE;
        }
        if (sum > 100.0) {
            double scale = 100.0 / sum;
            bloodWeight *= scale;
            dualWeight *= scale;
        }
        double normalizedRoll = Math.max(0.0, Math.min(99.9999, roll0To100));
        if (normalizedRoll < bloodWeight) {
            return MoonMode.BLOOD_MOON;
        }
        if (normalizedRoll < bloodWeight + dualWeight) {
            return MoonMode.DUAL_MOON;
        }
        return MoonMode.NONE;
    }

    public synchronized void tick(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        ServerLevel overworld = server.overworld();
        long clockTime = overworld.getOverworldClockTime();
        long day = getCurrentDay(clockTime);
        boolean night = isNightTime(clockTime);

        if (wasNight == null) {
            wasNight = night;
            if (night && state.getActiveMoon() != MoonMode.NONE && state.getActiveMoonNightDay() == day) {
                lastRolledNightDay = day;
            }
            return;
        }

        // Clear transient Blood/Dual Moon cleanly at dawn (night -> day transition), except during Act 4 climax.
        if (wasNight && !night) {
            if (state.getActiveMoon() != MoonMode.NONE && state.getCurrentAct() != HorrorAct.ACT_4_BANISHMENT) {
                state.setActiveMoon(MoonMode.NONE, day);
                ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
                SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Dawn cleared custom lunar mode on day {}", day);
            }
        }
        wasNight = night;

        if (!night || day == lastRolledNightDay) {
            return;
        }
        lastRolledNightDay = day;

        if (!settings.core.masterEnabled
                || state.isDirectorPaused()
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return;
        }
        if (state.getActiveMoon() != MoonMode.NONE && state.getActiveMoonNightDay() == day) {
            return;
        }

        MoonMode rolled = rollNightlyMoon(settings.tier1, ThreadLocalRandom.current().nextDouble(100.0));
        if (rolled != MoonMode.NONE) {
            state.setActiveMoon(rolled, day);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
            ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
            playMoonOmenCue(overworld);
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Night {} activated lunar mode {}",
                    day,
                    rolled.getId()
            );
        }
    }

    public synchronized DirectorTriggerRegistry.TriggerResult triggerMoon(
            MoonMode mode,
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        MoonMode effectiveMode = mode != null ? mode : MoonMode.NONE;
        if (effectiveMode == MoonMode.BLOOD_MOON || effectiveMode == MoonMode.DUAL_MOON) {
            if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                String reason = HorrorSuppressionManager.getInstance().getSuppressionReason(state);
                return new DirectorTriggerRegistry.TriggerResult(
                        false,
                        "Suppressed " + effectiveMode.getDisplayName() + ": " + reason + "."
                );
            }
        }

        long day = server != null ? getCurrentDay(server.overworld().getOverworldClockTime()) : 0L;
        if (state != null) {
            state.setActiveMoon(effectiveMode, day);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
            if (server != null) {
                ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
                if (effectiveMode != MoonMode.NONE) {
                    playMoonOmenCue(server.overworld());
                }
            }
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Set active moon to " + effectiveMode.getDisplayName() + "."
        );
    }

    private static void playMoonOmenCue(ServerLevel overworld) {
        if (overworld == null) {
            return;
        }
        long seed = overworld.getRandom().nextLong();
        for (ServerPlayer player : overworld.players()) {
            player.connection.send(new ClientboundSoundPacket(
                    SoundEvents.AMBIENT_CAVE,
                    SoundSource.AMBIENT,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    0.35f,
                    0.62f,
                    seed
            ));
        }
    }

    public synchronized void reset() {
        lastRolledNightDay = Long.MIN_VALUE;
        wasNight = null;
    }
}
