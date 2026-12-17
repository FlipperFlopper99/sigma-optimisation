package com.sigma.optimisation.director;

import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SigmaSettings;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic SMP active-player evaluator for Act 2 -> Act 3 and Act 4 shrine gates
 * (ARCHITECTURE.md Section 7).
 */
public final class ActivePlayerEvaluator {
    private ActivePlayerEvaluator() {
    }

    public static boolean isActiveForAct3Gate(
            PlayerDossier dossier,
            boolean isOnline,
            SigmaSettings.CoreSettings core,
            long nowEpochMs
    ) {
        if (dossier == null || dossier.exempt) {
            return false;
        }
        if (isOnline) {
            return true;
        }
        long minSeconds = Math.max(0L, core.activePlayerMinPlaytimeMinutes) * 60L;
        long recencyMs = Math.max(1L, core.activePlayerRecencyHours) * 3_600_000L;
        return dossier.totalPlaytimeSeconds >= minSeconds
                && dossier.lastSeenEpochMs > 0L
                && (nowEpochMs - dossier.lastSeenEpochMs) <= recencyMs;
    }

    public static GateEvaluation evaluateAct3Gate(
            Collection<PlayerDossier> dossiers,
            Set<UUID> onlineUuids,
            SigmaSettings.CoreSettings core,
            WorldHorrorState state,
            long nowEpochMs
    ) {
        int activeCount = 0;
        int completedCount = 0;
        List<String> pending = new ArrayList<>();

        for (PlayerDossier dossier : dossiers) {
            UUID uuid = PlayerRegistry.tryParseUuid(dossier.uuid);
            boolean isOnline = uuid != null && onlineUuids.contains(uuid);
            if (!isActiveForAct3Gate(dossier, isOnline, core, nowEpochMs)) {
                continue;
            }
            activeCount++;
            if (dossier.jumpscared || dossier.forceCompleteAct2) {
                completedCount++;
            } else {
                pending.add(dossier.getEffectiveDisplayName());
            }
        }

        boolean forced = state != null && state.isAct3GateForceUnlocked();
        boolean unlocked = forced || (activeCount > 0 && pending.isEmpty());
        return new GateEvaluation(unlocked, forced, activeCount, completedCount, List.copyOf(pending));
    }

    public static GateEvaluation evaluateAct4KeepsakeGate(
            Collection<PlayerDossier> dossiers,
            Set<UUID> onlinePresentUuids,
            SigmaSettings.CoreSettings core,
            WorldHorrorState state
    ) {
        int activeCount = 0;
        int completedCount = 0;
        List<String> pending = new ArrayList<>();

        for (PlayerDossier dossier : dossiers) {
            if (dossier.exempt) {
                continue;
            }
            UUID uuid = PlayerRegistry.tryParseUuid(dossier.uuid);
            if (uuid == null || !onlinePresentUuids.contains(uuid)) {
                continue;
            }
            activeCount++;
            if (dossier.keepsakeCollected) {
                completedCount++;
            } else {
                pending.add(dossier.getEffectiveDisplayName());
            }
        }

        boolean forced = state != null && state.isAct4KeepsakeGateForceUnlocked();
        boolean minMet = completedCount >= core.act4MinKeepsakes;
        boolean allPresentMet = !core.act4RequireAllOnlinePresent || (activeCount > 0 && pending.isEmpty());
        boolean unlocked = forced || (minMet && allPresentMet);
        return new GateEvaluation(unlocked, forced, activeCount, completedCount, List.copyOf(pending));
    }

    public record GateEvaluation(
            boolean unlocked,
            boolean forcedOverride,
            int activeCount,
            int completedCount,
            List<String> pendingPlayerNames
    ) {
    }
}
