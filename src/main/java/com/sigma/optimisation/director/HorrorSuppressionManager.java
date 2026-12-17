package com.sigma.optimisation.director;

import com.sigma.optimisation.entity.HerobrineEntity;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Centralized suppression controller ensuring Tier 1 tension breakers and
 * non-finale custom moons (Blood Moon / Dual Moon) do not interrupt active
 * chases, glitched Herobrine encounters, Act 4 finale, or post-banishment peace.
 */
public final class HorrorSuppressionManager {
    private static final HorrorSuppressionManager INSTANCE = new HorrorSuppressionManager();

    private final Set<UUID> activeChaseTargets = ConcurrentHashMap.newKeySet();
    private final Set<HerobrineEntity> activeEntities = new CopyOnWriteArraySet<>();

    private HorrorSuppressionManager() {
    }

    public static HorrorSuppressionManager getInstance() {
        return INSTANCE;
    }

    public void setChaseActive(UUID playerUuid, boolean active) {
        if (playerUuid == null) {
            return;
        }
        if (active) {
            activeChaseTargets.add(playerUuid);
        } else {
            activeChaseTargets.remove(playerUuid);
        }
    }

    public void clearAllChases() {
        activeChaseTargets.clear();
    }

    public boolean isChaseActive() {
        return !activeChaseTargets.isEmpty();
    }

    public boolean isPlayerInChase(UUID playerUuid) {
        return playerUuid != null && activeChaseTargets.contains(playerUuid);
    }

    public Set<UUID> getActiveChaseTargets() {
        return Collections.unmodifiableSet(activeChaseTargets);
    }

    public void trackEntity(HerobrineEntity entity) {
        if (entity != null && !entity.isRemoved() && entity.isAlive()) {
            activeEntities.add(entity);
        }
    }

    public void untrackEntity(HerobrineEntity entity) {
        if (entity != null) {
            activeEntities.remove(entity);
        }
    }

    public List<HerobrineEntity> getActiveHerobrineEntities() {
        pruneDeadEntities();
        return List.copyOf(activeEntities);
    }

    public boolean hasActiveGlitchedHerobrine() {
        pruneDeadEntities();
        for (HerobrineEntity entity : activeEntities) {
            if (entity.isAlive() && !entity.isRemoved() && entity.isGlitchedMode()) {
                return true;
            }
        }
        return false;
    }

    public boolean isFinaleOrBanished(WorldHorrorState state) {
        if (state == null) {
            return false;
        }
        HorrorAct act = state.getCurrentAct();
        return act == HorrorAct.ACT_4_BANISHMENT
                || act == HorrorAct.EPILOGUE_BANISHED
                || state.isShrineBanished();
    }

    public boolean isSuppressedForTier1AndMoons(WorldHorrorState state) {
        return isChaseActive() || hasActiveGlitchedHerobrine() || isFinaleOrBanished(state);
    }

    public String getSuppressionReason(WorldHorrorState state) {
        if (isChaseActive() || hasActiveGlitchedHerobrine()) {
            return "Active chase in progress";
        }
        if (isFinaleOrBanished(state)) {
            return "Act 4 finale or post-banishment state active";
        }
        return "";
    }

    public void reset() {
        activeChaseTargets.clear();
        activeEntities.clear();
    }

    private void pruneDeadEntities() {
        Iterator<HerobrineEntity> it = activeEntities.iterator();
        while (it.hasNext()) {
            HerobrineEntity entity = it.next();
            if (entity == null || entity.isRemoved() || !entity.isAlive()) {
                activeEntities.remove(entity);
            }
        }
    }
}
