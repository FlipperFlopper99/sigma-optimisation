package com.sigma.optimisation;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DeterministicDirectorEngine;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.SidecarProtocol;
import com.sigma.optimisation.director.SidecarWebSocketClient;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.event.Act3CorruptionManager;
import com.sigma.optimisation.event.Act4BanishmentManager;
import com.sigma.optimisation.event.Tier3ChaseManager;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.VoiceMimicryManager;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone7Test {

    private static HolderLookup.Provider worldLookup;

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        worldLookup = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(worldLookup)
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @AfterEach
    void resetManagers() {
        HorrorSuppressionManager.getInstance().reset();
        Act3CorruptionManager.getInstance().reset();
        Act4BanishmentManager.getInstance().reset();
        AiDirectorCoordinator.getInstance().reset();
        VoiceMimicryManager.getInstance().reset();
        Tier3ChaseManager.getInstance().reset();
    }

    @Test
    void act3TransitionLateJoinerSyncAndPostBanishmentSuppressionHold(@TempDir Path tempDir) throws Exception {
        long now = 1_760_100_000_000L;
        PlayerRegistry registry = new PlayerRegistry(tempDir.resolve("players.json"));
        registry.loadOrCreate();

        UUID activeDoneUuid = UUID.randomUUID();
        PlayerDossier activeDone = registry.onPlayerJoin(activeDoneUuid, "ActiveDone", now - 3_600_000L);
        activeDone.realName = "Alex";
        activeDone.totalPlaytimeSeconds = 7_200L;
        activeDone.jumpscared = true;

        UUID offlineStaleUuid = UUID.randomUUID();
        PlayerDossier offlineStale = registry.onPlayerJoin(offlineStaleUuid, "OfflineStale", now - (80L * 3_600_000L));
        offlineStale.realName = "Jordan";
        offlineStale.totalPlaytimeSeconds = 10_800L;
        offlineStale.lastSeenEpochMs = now - (80L * 3_600_000L);
        offlineStale.jumpscared = false;

        WorldHorrorState state = new WorldHorrorState();
        state.setCurrentAct(HorrorAct.ACT_2_ESCALATION, now - 10_000L);
        SigmaSettings settings = new SigmaSettings();

        // 72h active-player gate ignores OfflineStale (>72h offline) and unlocks Act 3
        ActivePlayerEvaluator.GateEvaluation gate = ActivePlayerEvaluator.evaluateAct3Gate(
                registry.getAllDossiers(),
                Set.of(activeDoneUuid),
                settings.core,
                state,
                now
        );
        assertTrue(gate.unlocked(), "72h stale offline player must not block Act 2 -> Act 3");
        assertEquals(1, gate.activeCount());
        assertEquals(1, gate.completedCount());

        SidecarProtocol.DirectorDecision actTransition = new SidecarProtocol.DirectorDecision(
                "act_transition",
                "ActiveDone",
                null,
                null,
                0.20,
                120,
                List.of(),
                "Advance act"
        );
        assertTrue(AiDirectorCoordinator.applyDecisionMetadataAndActGate(
                actTransition, state, registry, settings, Set.of(activeDoneUuid), now
        ));
        assertEquals(HorrorAct.ACT_3_CORRUPTION, state.getCurrentAct());

        // Act 3 corruption payload must be non-zero and include looming sky warp
        SigmaPayloads.CorruptionStatePayload act3Payload = ServerNetworkHandler.buildCorruptionPayload(state, settings);
        assertEquals(3, act3Payload.actNumber());
        assertNotEquals(0.0f, act3Payload.cameraRollDegrees());
        assertNotEquals(0L, act3Payload.itemTextureSwapSeed());
        assertTrue(act3Payload.deepFryIntensity() > 0.0f);
        assertTrue(act3Payload.moonScale() >= 1.45f);

        // Late joiner joining during Act 3 remains eligible for their personal Signature Chase
        UUID lateUuid = UUID.randomUUID();
        PlayerDossier lateDossier = registry.onPlayerJoin(lateUuid, "LateJoiner", now + 5_000L);
        lateDossier.realName = "Taylor";
        lateDossier.paranoiaScore = 35;
        assertFalse(lateDossier.jumpscared);
        assertTrue(Tier3ChaseManager.isActEligibleForAutomatedChase(state.getCurrentAct()));
        assertTrue(Tier3ChaseManager.isPlayerEligibleForAutomatedChase(lateDossier));
        SidecarProtocol.DirectorDecision fallbackInAct3 = DeterministicDirectorEngine.buildTierCFallbackDecision(
                state,
                registry.getAllDossiers(),
                Set.of(lateUuid),
                Map.of(lateUuid, true),
                Map.of(lateUuid, true),
                settings
        );
        assertEquals("LateJoiner", fallbackInAct3.targetPlayer());
        assertNotEquals("none", fallbackInAct3.action());

        // Act 3 -> Act 4 gate respects act4ShrineEnabled flag
        settings.endgame.act4ShrineEnabled = false;
        assertFalse(AiDirectorCoordinator.applyDecisionMetadataAndActGate(
                actTransition, state, registry, settings, Set.of(activeDoneUuid, lateUuid), now + 6_000L
        ));
        assertEquals(HorrorAct.ACT_3_CORRUPTION, state.getCurrentAct());

        settings.endgame.act4ShrineEnabled = true;
        assertTrue(AiDirectorCoordinator.applyDecisionMetadataAndActGate(
                actTransition, state, registry, settings, Set.of(activeDoneUuid, lateUuid), now + 7_000L
        ));
        assertEquals(HorrorAct.ACT_4_BANISHMENT, state.getCurrentAct());

        SigmaPayloads.CorruptionStatePayload act4Payload = ServerNetworkHandler.buildCorruptionPayload(state, settings);
        assertEquals(4, act4Payload.actNumber());
        assertTrue(act4Payload.deepFryIntensity() > act3Payload.deepFryIntensity());

        // Post-banishment suppression must strictly zero out ALL corruption payloads and custom moon modes
        state.setActiveMoon(MoonMode.DUAL_BLOOD_MOON, 20L);
        state.setShrineBanished(true);
        state.setCurrentAct(HorrorAct.EPILOGUE_BANISHED, now + 8_000L);
        SigmaPayloads.CorruptionStatePayload postBanishPayload = ServerNetworkHandler.buildCorruptionPayload(state, settings);
        assertEquals(5, postBanishPayload.actNumber());
        assertEquals(0.0f, postBanishPayload.cameraRollDegrees(), 1e-6f);
        assertEquals(0L, postBanishPayload.itemTextureSwapSeed());
        assertEquals(0.0f, postBanishPayload.deepFryIntensity(), 1e-6f);
        assertEquals(1.0f, postBanishPayload.moonScale(), 1e-6f);
        assertEquals((byte) 0, postBanishPayload.moonMode());

        // Even if someone inspects EPILOGUE_BANISHED before shrineBanished flag flips, payload still zeroes
        WorldHorrorState epilogueOnly = new WorldHorrorState();
        epilogueOnly.setCurrentAct(HorrorAct.EPILOGUE_BANISHED, now);
        epilogueOnly.setActiveMoon(MoonMode.BLOOD_MOON, 21L);
        SigmaPayloads.CorruptionStatePayload epiloguePayload = ServerNetworkHandler.buildCorruptionPayload(epilogueOnly, settings);
        assertEquals(0.0f, epiloguePayload.cameraRollDegrees(), 1e-6f);
        assertEquals(0L, epiloguePayload.itemTextureSwapSeed());
        assertEquals(0.0f, epiloguePayload.deepFryIntensity(), 1e-6f);
        assertEquals(1.0f, epiloguePayload.moonScale(), 1e-6f);
        assertEquals((byte) 0, epiloguePayload.moonMode());
    }

    @Test
    void act3NoclipVoidFallSafetyContractAndAllTriggersLiveWired(@TempDir Path tempDir) throws Exception {
        // Section 7.3 Noclip Void-Fall strict preconditions
        assertTrue(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, false, 6.0f, 2.0
        ).allowed());

        // Reject every unsafe flag or health boundary individually
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, true, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, true, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, true, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, true, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                false, true, true, false, false, false, false, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, false, true, false, false, false, false, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, false, false, false, false, false, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, true, false, false, false, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, true, false, false, false, false, false, 10.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, true, false, false, false, false, 10.0f, 2.0
        ).allowed());

        // >= 2.0 hearts (> 4.0 HP) floor must hold even if caller passes 0.5 hearts
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, false, 4.0f, 2.0
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, false, 3.5f, 0.5
        ).allowed());
        assertFalse(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, false, 5.5f, 3.0
        ).allowed());
        assertTrue(Act3CorruptionManager.evaluateNoclipPreconditions(
                true, true, true, false, false, false, false, false, false, false, 6.5f, 3.0
        ).allowed());

        // Protected damage sources during noclip + 1.5s post-return grace
        HolderLookup.RegistryLookup<DamageType> damageTypes = worldLookup.lookupOrThrow(Registries.DAMAGE_TYPE);
        assertTrue(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.FELL_OUT_OF_WORLD))));
        assertTrue(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.FALL))));
        assertTrue(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.IN_WALL))));
        assertTrue(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.CRAMMING))));
        assertTrue(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.FLY_INTO_WALL))));
        assertFalse(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.MOB_ATTACK))));
        assertFalse(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.ON_FIRE))));
        assertFalse(Act3CorruptionManager.isNoclipProtectedDamage(new DamageSource(damageTypes.getOrThrow(DamageTypes.LIGHTNING_BOLT))));
        assertFalse(Act3CorruptionManager.isNoclipProtectedDamage(null));

        assertEquals(50, Act3CorruptionManager.NOCLIP_MIN_DURATION_TICKS);
        assertEquals(70, Act3CorruptionManager.NOCLIP_MAX_DURATION_TICKS);
        assertEquals(30, Act3CorruptionManager.NOCLIP_POST_RETURN_GRACE_TICKS);
        assertEquals(10, Act3CorruptionManager.CorruptionEffect.values().length);
        assertEquals(40, Act3CorruptionManager.computeAct3RollDurationTicks(5));
        assertEquals(400, Act3CorruptionManager.computeAct3RollDurationTicks(1200));

        // Every single trigger across all milestones must be live-wired (zero unregistered/stub handlers)
        SettingsManager settingsManager = new SettingsManager(tempDir.resolve("settings.json"));
        settingsManager.loadOrCreate();
        WorldHorrorState state = new WorldHorrorState();
        for (DirectorTriggerRegistry.TriggerId trigger : DirectorTriggerRegistry.TriggerId.values()) {
            DirectorTriggerRegistry.TriggerResult res = DirectorTriggerRegistry.getInstance().execute(
                    trigger, null, null, state, settingsManager
            );
            assertNotNull(res, "Null TriggerResult for " + trigger);
            assertNotNull(res.message(), "Null TriggerResult message for " + trigger);
            assertFalse(res.message().contains("No handler registered"),
                    "Trigger missing handler: " + trigger + " -> " + res.message());
            assertFalse(res.message().contains("Milestone "),
                    "Trigger still points to stub message: " + trigger + " -> " + res.message());
        }
    }

    @Test
    void act4CluesKeepsakesShrineValidationRewardsAndCodecBackwardsCompat(@TempDir Path tempDir) throws Exception {
        // Clues 1-3 written books
        ItemStack clue1 = Act4BanishmentManager.createClueBook(1, "Alex");
        ItemStack clue2 = Act4BanishmentManager.createClueBook(2, "Alex");
        ItemStack clue3 = Act4BanishmentManager.createClueBook(3, "Alex");
        assertTrue(Act4BanishmentManager.isClueBook(clue1));
        assertTrue(Act4BanishmentManager.isClueBook(clue2));
        assertTrue(Act4BanishmentManager.isClueBook(clue3));
        assertFalse(Act4BanishmentManager.isClueBook(new ItemStack(Items.BOOK)));

        WrittenBookContent clue1Content = clue1.get(DataComponents.WRITTEN_BOOK_CONTENT);
        assertNotNull(clue1Content);
        String clue1Page = clue1Content.pages().get(0).raw().getString();
        assertTrue(clue1Page.contains("Alex"));
        assertTrue(clue1Page.contains("Gold"));
        assertTrue(clue1Page.contains("Netherrack"));

        // Personal Cursed Keepsakes bound to UUID
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        ItemStack k1 = Act4BanishmentManager.createCursedKeepsake(p1, "Alex");
        assertEquals(Items.ECHO_SHARD, k1.getItem());
        assertTrue(Act4BanishmentManager.isCursedKeepsake(k1));
        assertTrue(Act4BanishmentManager.isCursedKeepsakeOwnedBy(k1, p1));
        assertFalse(Act4BanishmentManager.isCursedKeepsakeOwnedBy(k1, p2));

        // Herobrine Shrine structure checks
        assertTrue(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.NETHERRACK,
                Blocks.GOLD_BLOCK,
                List.of(
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK
                ),
                List.of(
                        Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH
                )
        ));
        assertTrue(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.NETHERRACK,
                Blocks.MOSSY_COBBLESTONE,
                List.of(
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK
                ),
                List.of(
                        Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH
                )
        ));
        // Wrong center / wrong base / missing torch -> rejected
        assertFalse(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.STONE, Blocks.GOLD_BLOCK,
                List.of(Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK),
                List.of(Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH)
        ));
        assertFalse(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.NETHERRACK, Blocks.DIRT,
                List.of(Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK),
                List.of(Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH)
        ));
        assertFalse(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.NETHERRACK, Blocks.GOLD_BLOCK,
                List.of(Blocks.GOLD_BLOCK, Blocks.IRON_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK),
                List.of(Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH)
        ));
        assertFalse(Act4BanishmentManager.isValidShrineBlocks(
                Blocks.NETHERRACK, Blocks.GOLD_BLOCK,
                List.of(Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK,
                        Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK, Blocks.GOLD_BLOCK),
                List.of(Blocks.REDSTONE_TORCH, Blocks.TORCH, Blocks.REDSTONE_TORCH, Blocks.REDSTONE_TORCH)
        ));

        // Section 7.1 Keepsake Gate enforcement
        PlayerRegistry registry = new PlayerRegistry(tempDir.resolve("gate_players.json"));
        registry.loadOrCreate();
        long now = 1_760_100_000_000L;
        PlayerDossier d1 = registry.onPlayerJoin(p1, "AlexPlayer", now);
        d1.keepsakeCollected = true;
        PlayerDossier d2 = registry.onPlayerJoin(p2, "SamPlayer", now);
        d2.keepsakeCollected = false;
        UUID p3Offline = UUID.randomUUID();
        PlayerDossier d3Offline = registry.onPlayerJoin(p3Offline, "OfflinePlayer", now);
        d3Offline.keepsakeCollected = false;

        SigmaSettings settings = new SigmaSettings();
        settings.core.act4RequireAllOnlinePresent = true;
        settings.core.act4MinKeepsakes = 2;
        WorldHorrorState state = new WorldHorrorState();

        var blocked = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                registry.getAllDossiers(), Set.of(p1, p2), settings.core, state
        );
        assertFalse(blocked.unlocked());
        assertEquals(List.of("SamPlayer"), blocked.pendingPlayerNames());

        d2.keepsakeCollected = true;
        var unlocked = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                registry.getAllDossiers(), Set.of(p1, p2), settings.core, state
        );
        assertTrue(unlocked.unlocked());
        assertEquals(2, unlocked.completedCount());

        // OP Force override works even with 0 collected
        d1.keepsakeCollected = false;
        d2.keepsakeCollected = false;
        state.setAct4KeepsakeGateForceUnlocked(true);
        assertTrue(ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                registry.getAllDossiers(), Set.of(p1, p2), settings.core, state
        ).unlocked());

        // Banishment rewards & Epilogue Whisper
        ItemStack trophy = Act4BanishmentManager.createBanishmentTrophy(List.of("Alex", "Sam"));
        assertEquals(Items.NETHER_STAR, trophy.getItem());
        assertTrue(trophy.get(DataComponents.CUSTOM_NAME).getString().contains("Trophy of the Banished"));
        assertNotNull(trophy.get(DataComponents.LORE));
        assertTrue(trophy.get(DataComponents.LORE).lines().stream()
                .anyMatch(c -> c.getString().contains("Alex, Sam")));

        ItemStack disc = Act4BanishmentManager.createBanishmentMusicDisc();
        assertEquals(Items.MUSIC_DISC_OTHERSIDE, disc.getItem());
        assertNotNull(disc.get(DataComponents.JUKEBOX_PLAYABLE),
                "Custom Banishment Music Disc must retain vanilla JukeboxPlayable component");

        assertEquals("Herobrine whispers to you: You really think I'm gone, Alex?",
                Act4BanishmentManager.buildEpilogueWhisperText("Alex"));

        // WorldHorrorState ShrineSection Codec round-trip & legacy compatibility
        state.setShrineLocation("minecraft:overworld", 120, 64, -88);
        state.incrementAct4CluesDeliveredCount();
        state.incrementAct4CluesDeliveredCount();
        JsonElement encoded = WorldHorrorState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow();
        WorldHorrorState decoded = WorldHorrorState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
        assertTrue(decoded.isShrineActive());
        assertEquals("minecraft:overworld", decoded.getShrineDimension());
        assertEquals(120, decoded.getShrineX());
        assertEquals(64, decoded.getShrineY());
        assertEquals(-88, decoded.getShrineZ());
        assertEquals(2, decoded.getAct4CluesDeliveredCount());

        JsonObject legacyJson = encoded.getAsJsonObject().deepCopy();
        legacyJson.remove("shrine");
        WorldHorrorState legacyDecoded = WorldHorrorState.CODEC.parse(JsonOps.INSTANCE, legacyJson).getOrThrow();
        assertFalse(legacyDecoded.isShrineActive());
        assertEquals(0, legacyDecoded.getAct4CluesDeliveredCount());
    }

    @Test
    void fullFourActSmpSoakAndQuotaFailoverStability(@TempDir Path tempDir) throws Exception {
        // 1. Rapid multi-player 4-Act & Act 3 corruption payload soak
        long now = 1_760_200_000_000L;
        SigmaSettings settings = new SigmaSettings();
        WorldHorrorState state = new WorldHorrorState();
        PlayerRegistry registry = new PlayerRegistry(tempDir.resolve("soak_players.json"));
        registry.loadOrCreate();

        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        PlayerDossier d1 = registry.onPlayerJoin(u1, "SoakOne", now);
        PlayerDossier d2 = registry.onPlayerJoin(u2, "SoakTwo", now);
        d1.totalPlaytimeSeconds = 7_200L;
        d2.totalPlaytimeSeconds = 7_200L;
        d1.jumpscared = true;
        d2.jumpscared = true;

        state.setCurrentAct(HorrorAct.ACT_2_ESCALATION, now);
        assertTrue(ActivePlayerEvaluator.evaluateAct3Gate(
                registry.getAllDossiers(), Set.of(u1, u2), settings.core, state, now
        ).unlocked());

        state.setCurrentAct(HorrorAct.ACT_3_CORRUPTION, now + 1_000L);
        for (int i = 0; i < 100; i++) {
            float hp = (i % 2 == 0) ? 20.0f : 4.0f;
            boolean ok = Act3CorruptionManager.evaluateNoclipPreconditions(
                    true, true, true, false, false, false, false, false, false, false, hp, 2.0
            ).allowed();
            assertEquals(hp > 4.0f, ok);
            SigmaPayloads.CorruptionStatePayload payload = ServerNetworkHandler.buildCorruptionPayload(state, settings);
            assertEquals(3, payload.actNumber());
        }

        state.setCurrentAct(HorrorAct.ACT_4_BANISHMENT, now + 2_000L);
        d1.keepsakeCollected = true;
        d2.keepsakeCollected = true;
        assertTrue(ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                registry.getAllDossiers(), Set.of(u1, u2), settings.core, state
        ).unlocked());

        state.setShrineBanished(true);
        state.setCurrentAct(HorrorAct.EPILOGUE_BANISHED, now + 3_000L);
        state.setActiveMoon(MoonMode.NONE, 30L);
        SigmaPayloads.CorruptionStatePayload cleanEnd = ServerNetworkHandler.buildCorruptionPayload(state, settings);
        assertEquals(0.0f, cleanEnd.cameraRollDegrees(), 1e-6f);
        assertEquals(0L, cleanEnd.itemTextureSwapSeed());
        assertEquals(0.0f, cleanEnd.deepFryIntensity(), 1e-6f);

        // 2. Live Java <-> Python WebSocket 4-Act + Quota Failover soak
        int port = findFreePort();
        Process proc = startPythonSidecar(port, "all");
        try {
            CountDownLatch statusLatch = new CountDownLatch(1);
            CountDownLatch decisionsLatch = new CountDownLatch(5);
            List<SidecarProtocol.FallbackNotice> notices = new CopyOnWriteArrayList<>();
            List<SidecarProtocol.DecisionEnvelope> decisions = new CopyOnWriteArrayList<>();

            SidecarWebSocketClient client = new SidecarWebSocketClient(
                    new SidecarWebSocketClient.SidecarEventListener() {
                        @Override
                        public void onSidecarStatus(SidecarProtocol.SidecarStatusSnapshot status) {
                            statusLatch.countDown();
                        }

                        @Override
                        public void onFallbackNotice(SidecarProtocol.FallbackNotice notice) {
                            notices.add(notice);
                        }

                        @Override
                        public void onDirectorDecision(SidecarProtocol.DecisionEnvelope envelope) {
                            decisions.add(envelope);
                            decisionsLatch.countDown();
                        }
                    },
                    SigmaSettings::new,
                    uuid -> "SoakPlayer"
            );

            client.start("ws://127.0.0.1:" + port);
            try {
                assertTrue(statusLatch.await(8, TimeUnit.SECONDS), "Timed out waiting for sidecar_status");
                List<String> acts = List.of("act1", "act2", "act3", "act4", "epilogue");
                for (int i = 0; i < acts.size(); i++) {
                    String actId = acts.get(i);
                    assertTrue(client.sendJson(SidecarProtocol.buildDirectorWakeJson(
                            "soak-wake-" + i,
                            "routine_cadence",
                            "soak_pass=" + actId,
                            false,
                            new SidecarProtocol.WakeWorldState(actId, "none", i * 20.0, true, false, false),
                            List.of(new SidecarProtocol.WakePlayerState(
                                    u1.toString(),
                                    "SoakOne",
                                    "Alex",
                                    List.of(),
                                    10 + i * 10, 0, i >= 2, false, false, true, 64, "23:45", 80, List.of()
                            ))
                    )));
                }

                assertTrue(decisionsLatch.await(10, TimeUnit.SECONDS), "Timed out waiting for 5 soak decisions");
                assertEquals(5, decisions.size());
                for (SidecarProtocol.DecisionEnvelope env : decisions) {
                    assertTrue(env.fallbackToJava(), "Expected Tier C Java fallback under all-bucket exhaustion");
                    assertEquals(SidecarProtocol.DirectorTier.TIER_C, env.tier());
                }
                assertTrue(notices.size() >= 2, "Expected Tier A -> B -> C fallback notices");
            } finally {
                client.stop();
            }
        } finally {
            proc.destroyForcibly();
            proc.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static Process startPythonSidecar(int port, String simQuota) throws Exception {
        Path sidecarSrc = Path.of("director-sidecar/src").toAbsolutePath();
        ProcessBuilder pb = new ProcessBuilder(
                "python3",
                "-m",
                "sigma_director.main",
                "--host", "127.0.0.1",
                "--port", String.valueOf(port),
                "--stt-backend", "stub",
                "--agy-mode", "mock",
                "--simulate-quota-exhaustion", simQuota
        );
        pb.environment().put("PYTHONPATH", sidecarSrc.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 8_000L;
        StringBuilder bootLog = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            if (reader.ready()) {
                String line = reader.readLine();
                if (line != null) {
                    bootLog.append(line).append('\n');
                    if (line.contains("Listening on ws://")) {
                        Thread drain = new Thread(() -> {
                            try {
                                while (reader.readLine() != null) {
                                    // drain
                                }
                            } catch (Exception ignored) {
                            }
                        }, "sigma-m7-python-drain");
                        drain.setDaemon(true);
                        drain.start();
                        return proc;
                    }
                }
            } else if (!proc.isAlive()) {
                throw new IllegalStateException("Python sidecar exited prematurely:\n" + bootLog);
            } else {
                Thread.sleep(30);
            }
        }
        proc.destroyForcibly();
        throw new IllegalStateException("Timed out waiting for Python sidecar boot:\n" + bootLog);
    }
}
