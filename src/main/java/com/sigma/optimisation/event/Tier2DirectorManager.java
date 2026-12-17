package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Automated deterministic Tier 2 & Asymmetric Paranoia director.
 * Applies the Dual Moon sighting weight multiplier and respects master/tier toggles,
 * global cooldown, per-player exemptions, and chase/finale suppression.
 */
public final class Tier2DirectorManager {
    private static final Tier2DirectorManager INSTANCE = new Tier2DirectorManager();

    private static final int AUTO_EVAL_INTERVAL_SECONDS = 45;
    private static final double BASE_ROLL_CHANCE_PERCENT = 28.0;

    private int autoTickSeconds = 0;

    private Tier2DirectorManager() {
    }

    public static Tier2DirectorManager getInstance() {
        return INSTANCE;
    }

    public static Map<DirectorTriggerRegistry.TriggerId, Double> computeTier2Weights(
            SigmaSettings.Tier2ParanoiaSettings t2,
            double sightingMultiplier,
            boolean hasNearbyPeer
    ) {
        Map<DirectorTriggerRegistry.TriggerId, Double> weights =
                new EnumMap<>(DirectorTriggerRegistry.TriggerId.class);
        if (t2 == null || !t2.enabled) {
            return weights;
        }
        double sightMult = Math.max(1.0, sightingMultiplier);

        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_STALK_SIGHTING,
                t2.stalkSightingChancePercent * sightMult);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_LONG_RANGE_SIGHTING,
                t2.longRangeSightingChancePercent * sightMult);
        if (hasNearbyPeer) {
            addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_GROUP_STALKER,
                    t2.groupStalkerChancePercent * sightMult);
        }

        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_TWO_BY_TWO_TUNNEL,
                t2.twoByTwoTunnelChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_REDSTONE_TORCH,
                t2.redstoneTorchChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_STRIPPED_TREE,
                t2.strippedTreeChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_PAINTING_SWAP,
                t2.paintingSwapChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_DOOR_CHEST_TAMPER,
                t2.doorChestTamperChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_FLICKERING_TORCH,
                t2.flickeringTorchChancePercent);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T2_PHANTOM_FOOTSTEPS,
                t2.phantomFootstepsChancePercent);

        // Split phantomSignTorchChancePercent evenly across Phantom Sign & Phantom Torch
        if (t2.phantomSignTorchChancePercent > 0) {
            double half = t2.phantomSignTorchChancePercent * 0.5;
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_SIGN, half);
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_TORCH, half);
        }
        // Split fakeWhisperLeaveChancePercent evenly across Fake Whisper & Fake Leave
        if (t2.fakeWhisperLeaveChancePercent > 0) {
            double half = t2.fakeWhisperLeaveChancePercent * 0.5;
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_WHISPER, half);
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_LEAVE, half);
        }
        if (hasNearbyPeer) {
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_TWISTED_NECK_STARE,
                    t2.twistedNeckStareChancePercent);
        }
        if (t2.stareIntoRealDisconnectEnabled) {
            addWeight(weights, DirectorTriggerRegistry.TriggerId.PARANOIA_STARE_DISCONNECT,
                    t2.stareIntoRealDisconnectChancePercent);
        }
        return weights;
    }

    public static Optional<DirectorTriggerRegistry.TriggerId> selectWeightedTrigger(
            SigmaSettings.Tier2ParanoiaSettings t2,
            double sightingMultiplier,
            boolean hasNearbyPeer,
            double unitRoll01
    ) {
        Map<DirectorTriggerRegistry.TriggerId, Double> weights =
                computeTier2Weights(t2, sightingMultiplier, hasNearbyPeer);
        if (weights.isEmpty()) {
            return Optional.empty();
        }
        double total = 0.0;
        for (double w : weights.values()) {
            total += w;
        }
        if (total <= 0.0) {
            return Optional.empty();
        }
        double target = Math.max(0.0, Math.min(0.9999999, unitRoll01)) * total;
        double acc = 0.0;
        DirectorTriggerRegistry.TriggerId last = null;
        for (Map.Entry<DirectorTriggerRegistry.TriggerId, Double> entry : weights.entrySet()) {
            last = entry.getKey();
            acc += entry.getValue();
            if (target < acc) {
                return Optional.of(last);
            }
        }
        return Optional.ofNullable(last);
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
                || !settings.tier2.enabled
                || state.isDirectorPaused()
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return;
        }

        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(0L, settings.core.globalEventCooldownSeconds) * 1000L;
        if (state.getLastMajorEventEpochMs() > 0L && (now - state.getLastMajorEventEpochMs()) < cooldownMs) {
            return;
        }

        List<ServerPlayer> candidates = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isAlive() && !player.isSpectator() && !isExempt(player)) {
                candidates.add(player);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }

        double sightingMult = MoonCycleManager.getInstance().getEffectiveSightingMultiplier(state, settings);
        double effectiveChance = Math.min(100.0, BASE_ROLL_CHANCE_PERCENT * settings.core.intensityScale * sightingMult);
        if (ThreadLocalRandom.current().nextDouble(100.0) >= effectiveChance) {
            return;
        }

        ServerPlayer target = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        boolean hasNearbyPeer = hasNearbyPeer(target, 64.0);

        Optional<DirectorTriggerRegistry.TriggerId> selected = selectWeightedTrigger(
                settings.tier2,
                sightingMult,
                hasNearbyPeer,
                ThreadLocalRandom.current().nextDouble()
        );
        if (selected.isEmpty()) {
            return;
        }

        DirectorTriggerRegistry.TriggerResult res = DirectorTriggerRegistry.getInstance().execute(
                selected.get(),
                server,
                target,
                state,
                SettingsManager.getInstance()
        );
        if (res.executed()) {
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Automated Tier 2 trigger {} for {} (sightMult={})",
                    selected.get().getId(),
                    target.getName().getString(),
                    sightingMult
            );
        }
    }

    public synchronized void reset() {
        autoTickSeconds = 0;
    }

    private static void addWeight(
            Map<DirectorTriggerRegistry.TriggerId, Double> map,
            DirectorTriggerRegistry.TriggerId id,
            double weight
    ) {
        if (weight > 0.0) {
            map.put(id, weight);
        }
    }

    private static boolean isExempt(ServerPlayer player) {
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
        return dossier != null && dossier.exempt;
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
}
