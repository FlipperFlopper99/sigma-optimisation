package com.sigma.optimisation;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceTest {

    @Test
    void settingsManagerCreatesMutatesHotReloadsClampsAndBacksUpCorruptJson(@TempDir Path tempDir) throws IOException {
        Path settingsPath = tempDir.resolve("settings.json");
        SettingsManager manager = new SettingsManager(settingsPath);
        AtomicInteger notifications = new AtomicInteger();
        manager.addReloadListener(cfg -> notifications.incrementAndGet());

        SigmaSettings initial = manager.loadOrCreate();
        assertTrue(Files.exists(settingsPath));
        assertEquals(25, initial.tier1.baseChancePercent);
        assertEquals(-6.0, initial.integration.sawtoothMaxDbfs);
        assertEquals(2.0, initial.endgame.noclipMinHealthHearts);

        manager.mutateAndSave(cfg -> {
            cfg.tier1.baseChancePercent = 65;
            cfg.integration.sawtoothMaxDbfs = 0.0; // must clamp to <= -6.0
            cfg.endgame.noclipMinHealthHearts = 0.5; // must clamp to >= 2.0
            cfg.tier2.stalkSightingChancePercent = 250; // must clamp to <= 100
            cfg.tier2.redstoneTorchChancePercent = -15; // must clamp to >= 0
        });
        assertEquals(-6.0, manager.get().integration.sawtoothMaxDbfs);
        assertEquals(2.0, manager.get().endgame.noclipMinHealthHearts);
        assertEquals(100, manager.get().tier2.stalkSightingChancePercent);
        assertEquals(0, manager.get().tier2.redstoneTorchChancePercent);

        // External edit on disk -> hot reload picks it up cleanly
        String raw = Files.readString(settingsPath, StandardCharsets.UTF_8);
        String edited = raw.replace("\"baseChancePercent\": 65", "\"baseChancePercent\": 42");
        Files.writeString(settingsPath, edited, StandardCharsets.UTF_8);
        SigmaSettings reloaded = manager.reload();
        assertEquals(42, reloaded.tier1.baseChancePercent);
        assertTrue(notifications.get() >= 2);

        // Corrupt JSON triggers backup and restores safe defaults
        Files.writeString(settingsPath, "{not-valid-json", StandardCharsets.UTF_8);
        SigmaSettings recovered = manager.reload();
        assertEquals(25, recovered.tier1.baseChancePercent);
        try (Stream<Path> files = Files.list(tempDir)) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith("settings.json.bak.")));
        }
    }

    @Test
    void playerRegistryPreseedsMigratesUuidSupportsFlatMapAndPersists(@TempDir Path tempDir) throws IOException {
        Path playersPath = tempDir.resolve("players.json");
        PlayerRegistry registry = new PlayerRegistry(playersPath);
        registry.loadOrCreate();

        // Day-1 pre-seed by username
        PlayerDossier preseeded = registry.preseed("Steve", "Steven");
        assertEquals("Steve", preseeded.username);
        assertEquals("Steven", preseeded.realName);
        registry.addNickname("Steve", "Stevie");
        registry.setExempt("Steve", true);

        // Player joins with real UUID -> migrates key and keeps pre-seeded metadata
        UUID steveUuid = UUID.randomUUID();
        long now = 1_760_000_000_000L;
        PlayerDossier joined = registry.onPlayerJoin(steveUuid, "steve", now);
        assertEquals(steveUuid.toString(), joined.uuid);
        assertEquals("Steven", joined.realName);
        assertEquals(List.of("Stevie"), joined.nicknames);
        assertTrue(joined.exempt);
        assertEquals(1, registry.getAllDossiers().size());

        registry.addPlaytimeSeconds(steveUuid, 3600L, now + 5000L);
        registry.updateTelemetry(steveUuid, new SigmaPayloads.ClientTelemetryPayload(23, 59, 44, true, true, true), now + 6000L);
        registry.saveIfDirty();

        // Reload from disk verifies full persistence
        PlayerRegistry reloadedRegistry = new PlayerRegistry(playersPath);
        reloadedRegistry.loadOrCreate();
        PlayerDossier persisted = reloadedRegistry.findByUuid(steveUuid).orElseThrow();
        assertEquals("Steven", persisted.realName);
        assertEquals(3600L, persisted.totalPlaytimeSeconds);
        assertNotNull(persisted.lastTelemetry);
        assertEquals(44, persisted.lastTelemetry.batteryPercent);

        // Flat Day-1 JSON map format also supported cleanly
        Path flatPath = tempDir.resolve("flat_players.json");
        Files.writeString(flatPath, """
                {
                  "Alex": {
                    "realName": "Alexandra",
                    "nicknames": ["Lex"],
                    "exempt": false
                  }
                }
                """, StandardCharsets.UTF_8);
        PlayerRegistry flatReg = new PlayerRegistry(flatPath);
        flatReg.loadOrCreate();
        PlayerDossier alex = flatReg.findByUsername("alex").orElseThrow();
        assertEquals("Alexandra", alex.realName);
        assertEquals(List.of("Lex"), alex.nicknames);
    }

    @Test
    void worldHorrorStateRoundTripsJsonAndNbtCodecs() {
        WorldHorrorState original = new WorldHorrorState();
        long now = 1_760_000_000_000L;
        original.setCurrentAct(HorrorAct.ACT_3_CORRUPTION, now);
        original.setLastMajorEventEpochMs(now + 1000L);
        original.setLastDirectorWakeEpochMs(now + 2000L);
        original.setGlobalTension(72.5f);
        original.setDirectorPaused(true);
        original.setActiveMoon(MoonMode.DUAL_BLOOD_MOON, 19L);
        original.incrementSightingsTriggered();
        original.incrementChasesTriggered();
        original.incrementJumpscaresCompleted();
        original.setShrineBanished(true);
        original.setEpilogueWhisperPending(true, now + 180_000L);
        original.setAct3GateForceUnlocked(true);
        original.setAct4KeepsakeGateForceUnlocked(true);

        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        original.putVoidPlaneReturnPosition(p1, new WorldHorrorState.SavedReturnPos("minecraft:overworld", 12.5, 64.0, -30.25, 90.0f, 15.0f));
        original.putNoclipReturnPosition(p2, new WorldHorrorState.SavedReturnPos("minecraft:overworld", -5.0, 71.0, 100.0, 180.0f, -5.0f));

        // JsonOps round-trip
        JsonElement json = WorldHorrorState.CODEC.encodeStart(JsonOps.INSTANCE, original).getOrThrow();
        WorldHorrorState fromJson = WorldHorrorState.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
        assertEquals(HorrorAct.ACT_3_CORRUPTION, fromJson.getCurrentAct());
        assertEquals(72.5f, fromJson.getGlobalTension(), 1e-4f);
        assertTrue(fromJson.isDirectorPaused());
        assertEquals(MoonMode.DUAL_BLOOD_MOON, fromJson.getActiveMoon());
        assertEquals(19L, fromJson.getActiveMoonNightDay());
        assertEquals(1, fromJson.getTotalSightingsTriggered());
        assertEquals(1, fromJson.getTotalChasesTriggered());
        assertEquals(1, fromJson.getTotalJumpscaresCompleted());
        assertTrue(fromJson.isAct3GateForceUnlocked());
        assertEquals(12.5, fromJson.getVoidPlaneReturnPositions().get(p1).x(), 1e-6);
        assertEquals(-5.0, fromJson.getNoclipReturnPositions().get(p2).x(), 1e-6);

        // NbtOps round-trip
        Tag nbt = WorldHorrorState.CODEC.encodeStart(NbtOps.INSTANCE, original).getOrThrow();
        WorldHorrorState fromNbt = WorldHorrorState.CODEC.parse(NbtOps.INSTANCE, nbt).getOrThrow();
        assertEquals(HorrorAct.ACT_3_CORRUPTION, fromNbt.getCurrentAct());
        assertEquals(MoonMode.DUAL_BLOOD_MOON, fromNbt.getActiveMoon());
        assertTrue(fromNbt.isEpilogueWhisperPending());
        assertEquals(100.0, fromNbt.getNoclipReturnPositions().get(p2).z(), 1e-6);
    }

    @Test
    void activePlayerEvaluatorEnforcesAct3AndAct4Gates() {
        SigmaSettings.CoreSettings core = new SigmaSettings.CoreSettings();
        core.activePlayerMinPlaytimeMinutes = 60;
        core.activePlayerRecencyHours = 72;
        core.act4MinKeepsakes = 2;
        core.act4RequireAllOnlinePresent = true;

        long now = 1_760_000_000_000L;
        UUID onlineId = UUID.randomUUID();
        UUID recentActiveId = UUID.randomUUID();
        UUID staleId = UUID.randomUUID();
        UUID shortPlayId = UUID.randomUUID();
        UUID exemptId = UUID.randomUUID();

        PlayerDossier online = new PlayerDossier(onlineId.toString(), "OnlinePlayer");
        online.jumpscared = true;

        PlayerDossier recentActive = new PlayerDossier(recentActiveId.toString(), "RecentPlayer");
        recentActive.totalPlaytimeSeconds = 3600L; // 1.0h
        recentActive.lastSeenEpochMs = now - (12L * 3_600_000L); // 12h ago
        recentActive.jumpscared = false; // blocks Act 3 gate!

        PlayerDossier stale = new PlayerDossier(staleId.toString(), "StalePlayer");
        stale.totalPlaytimeSeconds = 7200L;
        stale.lastSeenEpochMs = now - (96L * 3_600_000L); // 96h ago (>72h)
        stale.jumpscared = false;

        PlayerDossier shortPlay = new PlayerDossier(shortPlayId.toString(), "ShortPlayer");
        shortPlay.totalPlaytimeSeconds = 900L; // 15m (< 60m)
        shortPlay.lastSeenEpochMs = now - (2L * 3_600_000L);
        shortPlay.jumpscared = false;

        PlayerDossier exempt = new PlayerDossier(exemptId.toString(), "ExemptOp");
        exempt.exempt = true;
        exempt.jumpscared = false;

        List<PlayerDossier> dossiers = List.of(online, recentActive, stale, shortPlay, exempt);
        WorldHorrorState state = new WorldHorrorState();

        // Recent active player hasn't been jumpscared yet -> locked (2 active: online + recentActive)
        ActivePlayerEvaluator.GateEvaluation evalLocked = ActivePlayerEvaluator.evaluateAct3Gate(
                dossiers, Set.of(onlineId), core, state, now
        );
        assertFalse(evalLocked.unlocked());
        assertEquals(2, evalLocked.activeCount());
        assertEquals(1, evalLocked.completedCount());
        assertEquals(List.of("RecentPlayer"), evalLocked.pendingPlayerNames());

        // OP forceCompleteAct2 on RecentPlayer unlocks Act 3 gate!
        recentActive.forceCompleteAct2 = true;
        ActivePlayerEvaluator.GateEvaluation evalUnlocked = ActivePlayerEvaluator.evaluateAct3Gate(
                dossiers, Set.of(onlineId), core, state, now
        );
        assertTrue(evalUnlocked.unlocked());
        assertEquals(2, evalUnlocked.completedCount());

        // Test Act 4 Keepsake gate
        online.keepsakeCollected = true;
        recentActive.keepsakeCollected = false;
        ActivePlayerEvaluator.GateEvaluation act4Blocked = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                dossiers, Set.of(onlineId, recentActiveId, exemptId), core, state
        );
        assertFalse(act4Blocked.unlocked());
        assertEquals(2, act4Blocked.activeCount());
        assertEquals(1, act4Blocked.completedCount());

        recentActive.keepsakeCollected = true;
        ActivePlayerEvaluator.GateEvaluation act4Open = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                dossiers, Set.of(onlineId, recentActiveId, exemptId), core, state
        );
        assertTrue(act4Open.unlocked());
    }
}
