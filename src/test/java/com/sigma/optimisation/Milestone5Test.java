package com.sigma.optimisation;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.event.Tier3ChaseManager;
import com.sigma.optimisation.event.Tier3PunishmentManager;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone5Test {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(VanillaRegistries.createWorldLookup())
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @AfterEach
    void resetManagers() {
        HorrorSuppressionManager.getInstance().reset();
        Tier3ChaseManager.getInstance().reset();
        VoidPlaneManager.getInstance().reset();
        Tier3PunishmentManager.getInstance().reset();
    }

    @Test
    void voidPlaneDatapackJsonFilesMatchMc263SchemaAndDimensionKey() throws Exception {
        assertEquals("sigma_optimisation:void_plane", VoidPlaneManager.VOID_PLANE_ID.toString());
        assertEquals(VoidPlaneManager.VOID_PLANE_ID, VoidPlaneManager.VOID_PLANE_KEY.identifier());

        Path dataRoot = Path.of("src/main/resources/data/sigma_optimisation");
        JsonObject dimType = JsonParser.parseString(
                Files.readString(dataRoot.resolve("dimension_type/void_plane.json"), StandardCharsets.UTF_8)
        ).getAsJsonObject();
        assertEquals("none", dimType.get("skybox").getAsString());
        assertTrue(dimType.get("has_fixed_time").getAsBoolean());
        assertFalse(dimType.get("has_skylight").getAsBoolean());
        assertFalse(dimType.get("has_ceiling").getAsBoolean());
        assertFalse(dimType.get("has_ender_dragon_fight").getAsBoolean());
        assertEquals(0, dimType.get("min_y").getAsInt());
        assertEquals(256, dimType.get("height").getAsInt());
        assertEquals(256, dimType.get("logical_height").getAsInt());
        assertEquals(0, dimType.get("monster_spawn_block_light_limit").getAsInt());
        assertEquals(0, dimType.get("monster_spawn_light_level").getAsInt());

        JsonObject dimAttrs = dimType.getAsJsonObject("attributes");
        assertEquals("#000000", dimAttrs.get("minecraft:visual/fog_color").getAsString());
        assertEquals("#000000", dimAttrs.get("minecraft:visual/sky_color").getAsString());
        assertFalse(dimAttrs.get("minecraft:gameplay/respawn_anchor_works").getAsBoolean());
        assertFalse(dimAttrs.get("minecraft:gameplay/can_start_raid").getAsBoolean());
        assertTrue(dimAttrs.has("minecraft:gameplay/bed_rule"));

        JsonObject dim = JsonParser.parseString(
                Files.readString(dataRoot.resolve("dimension/void_plane.json"), StandardCharsets.UTF_8)
        ).getAsJsonObject();
        assertEquals("sigma_optimisation:void_plane", dim.get("type").getAsString());
        JsonObject gen = dim.getAsJsonObject("generator");
        assertEquals("minecraft:flat", gen.get("type").getAsString());
        JsonObject flatSettings = gen.getAsJsonObject("settings");
        assertEquals("sigma_optimisation:void_plane", flatSettings.get("biome").getAsString());
        assertFalse(flatSettings.get("features").getAsBoolean());
        assertFalse(flatSettings.get("lakes").getAsBoolean());
        JsonArray layers = flatSettings.getAsJsonArray("layers");
        assertEquals(2, layers.size());
        assertEquals("minecraft:bedrock", layers.get(0).getAsJsonObject().get("block").getAsString());
        assertEquals(1, layers.get(0).getAsJsonObject().get("height").getAsInt());
        assertEquals("minecraft:black_concrete", layers.get(1).getAsJsonObject().get("block").getAsString());
        assertEquals(63, layers.get(1).getAsJsonObject().get("height").getAsInt());

        JsonObject biome = JsonParser.parseString(
                Files.readString(dataRoot.resolve("worldgen/biome/void_plane.json"), StandardCharsets.UTF_8)
        ).getAsJsonObject();
        assertFalse(biome.get("has_precipitation").getAsBoolean());
        JsonObject biomeAttrs = biome.getAsJsonObject("attributes");
        assertEquals("#000000", biomeAttrs.get("minecraft:visual/sky_color").getAsString());
        assertEquals("#000000", biomeAttrs.get("minecraft:visual/fog_color").getAsString());
        JsonArray monsterSpawns = biomeAttrs.getAsJsonObject("minecraft:gameplay/natural_mob_spawns")
                .getAsJsonObject("argument")
                .getAsJsonObject("spawns_by_category")
                .getAsJsonArray("monster");
        assertEquals(0, monsterSpawns.size());
    }

    @Test
    void glitchedChaseUnlimitedStepGazeSpeedWitnessVanishAndAntiCheeseContractsHold(@TempDir Path tempDir) {
        assertEquals(10.0, HerobrineEntity.GLITCHED_STEP_HEIGHT_ATTR, 1e-6);
        assertEquals(32.0f, HerobrineEntity.GLITCHED_UNLIMITED_STEP, 1e-6f);
        assertEquals(2.4f, HerobrineEntity.FREEZE_GLITCH_INTENSITY, 1e-6f);
        assertEquals(8, Tier3ChaseManager.WITNESS_GLITCH_FREEZE_TICKS);

        // Gaze-only super speed multiplier applies strictly when target is looking at chaser
        assertEquals(1.08, Tier3ChaseManager.computeEffectiveChaseSpeed(1.08, 1.65, false), 1e-6);
        assertEquals(1.08 * 1.65, Tier3ChaseManager.computeEffectiveChaseSpeed(1.08, 1.65, true), 1e-6);
        assertEquals(1.08 * 4.0, Tier3ChaseManager.computeEffectiveChaseSpeed(1.08, 12.0, true), 1e-6);

        // Witness vanish rule strictly excludes chase target and enforces FOV + max range
        UUID target = UUID.randomUUID();
        UUID witness = UUID.randomUUID();
        Vec3 entityEye = new Vec3(0.0, 65.62, 12.0);
        assertFalse(Tier3ChaseManager.isWitnessGazeMatch(
                target, target, new Vec3(0.0, 65.62, 0.0), new Vec3(0.0, 0.0, 1.0), entityEye
        ), "Chase target looking must NEVER trigger witness vanish");
        assertTrue(Tier3ChaseManager.isWitnessGazeMatch(
                target, witness, new Vec3(0.0, 65.62, 0.0), new Vec3(0.0, 0.0, 1.0), entityEye
        ));
        assertFalse(Tier3ChaseManager.isWitnessGazeMatch(
                target, witness, new Vec3(0.0, 65.62, 0.0), new Vec3(0.0, 0.0, -1.0), entityEye
        ));
        assertFalse(Tier3ChaseManager.isWitnessGazeMatch(
                target, witness, new Vec3(0.0, 65.62, -45.0), new Vec3(0.0, 0.0, 1.0), entityEye
        ));

        // Anti-cheese threshold & message
        assertFalse(Tier3ChaseManager.shouldTriggerAntiCheese(159, 8));
        assertTrue(Tier3ChaseManager.shouldTriggerAntiCheese(160, 8));
        assertTrue(Tier3ChaseManager.ANTI_CHEESE_WHISPER_TEXT.contains("Thought you could get away?"));

        // Reconnect anti-cheese whisper persists in players.json
        Path playersPath = tempDir.resolve("players.json");
        PlayerRegistry registry = new PlayerRegistry(playersPath);
        registry.loadOrCreate();
        UUID playerUuid = UUID.randomUUID();
        registry.onPlayerJoin(playerUuid, "Runner", 1_760_000_000_000L);
        registry.setPendingAntiCheeseWhisper(playerUuid.toString(), true);

        PlayerRegistry reloaded = new PlayerRegistry(playersPath);
        reloaded.loadOrCreate();
        assertTrue(reloaded.findByUuid(playerUuid).orElseThrow().pendingAntiCheeseWhisper);

        // SVC mute & null-safe group detach/restore
        SigmaVoicechatPlugin svc = SigmaVoicechatPlugin.getInstance();
        svc.setSpeakerMuted(playerUuid, true);
        assertTrue(svc.isSpeakerMuted(playerUuid));
        assertFalse(svc.detachPlayerFromGroup(playerUuid));
        assertFalse(svc.restorePlayerGroup(playerUuid));
        svc.clearDetachedGroup(playerUuid);
        svc.setSpeakerMuted(playerUuid, false);
        assertFalse(svc.isSpeakerMuted(playerUuid));
    }

    @Test
    void oakDoorDimensionAdventureLocksArenaSpacingAndSawtoothCapHold() {
        // Blocked escape/grief items inside void_plane
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.ENDER_PEARL)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.CHORUS_FRUIT)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.WIND_CHARGE)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.WATER_BUCKET)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.LAVA_BUCKET)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.FLINT_AND_STEEL)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.OAK_PLANKS)));
        assertTrue(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.OAK_BOAT)));

        // Non-griefing gear/food remains allowed
        assertFalse(VoidPlaneManager.isBlockedVoidPlaneItem(ItemStack.EMPTY));
        assertFalse(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.BREAD)));
        assertFalse(VoidPlaneManager.isBlockedVoidPlaneItem(new ItemStack(Items.IRON_SWORD)));

        // Arena isolation & Oak Door trigger proximity
        BlockPos origin0 = VoidPlaneManager.computeArenaOrigin(0);
        BlockPos origin1 = VoidPlaneManager.computeArenaOrigin(1);
        assertTrue(Math.abs(origin1.getX() - origin0.getX()) >= 256);
        BlockPos door0 = VoidPlaneManager.computeDoorPosition(origin0);
        assertEquals(origin0.getZ() + VoidPlaneManager.DOOR_OFFSET_Z, door0.getZ());

        assertTrue(VoidPlaneManager.isWithinDoorTriggerRange(
                new Vec3(door0.getX() + 0.5, VoidPlaneManager.STAND_Y, door0.getZ() + 2.0), door0));
        assertFalse(VoidPlaneManager.isWithinDoorTriggerRange(
                new Vec3(door0.getX() + 0.5, VoidPlaneManager.STAND_Y, door0.getZ() + 5.0), door0));

        // -6.0 dBFS safety cap
        SigmaSettings settings = new SigmaSettings();
        assertEquals(1.0f, VoidPlaneManager.computeSawtoothGainScale(settings), 1e-4f);
        settings.integration.sawtoothMaxDbfs = 0.0;
        settings.normalizeAndValidate();
        assertEquals(1.0f, VoidPlaneManager.computeSawtoothGainScale(settings), 1e-4f);
        settings.integration.sawtoothMaxDbfs = -12.0;
        settings.normalizeAndValidate();
        assertEquals(0.501187f, VoidPlaneManager.computeSawtoothGainScale(settings), 1e-3f);

        // WorldHorrorState persists and clears void_plane return coordinates across restarts
        WorldHorrorState state = new WorldHorrorState();
        UUID id = UUID.randomUUID();
        state.putVoidPlaneReturnPosition(id, new WorldHorrorState.SavedReturnPos(
                "minecraft:overworld", 42.5, 68.0, -19.25, 45.0f, 10.0f
        ));
        var encoded = WorldHorrorState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow();
        WorldHorrorState decoded = WorldHorrorState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
        assertEquals(42.5, decoded.getVoidPlaneReturnPositions().get(id).x(), 1e-6);
        assertTrue(decoded.removeVoidPlaneReturnPosition(id).isPresent());
        assertTrue(decoded.getVoidPlaneReturnPositions().isEmpty());
    }

    @Test
    void allTier3AndPunishmentTriggersAreWiredAndRespectSettingsGates(@TempDir Path tempDir) {
        SettingsManager settingsManager = new SettingsManager(tempDir.resolve("settings.json"));
        settingsManager.loadOrCreate();
        PlayerRegistry playerRegistry = new PlayerRegistry(tempDir.resolve("players.json"));
        playerRegistry.loadOrCreate();
        WorldHorrorState state = new WorldHorrorState();
        DirectorTriggerRegistry registry = DirectorTriggerRegistry.getInstance();

        int tier3Count = 0;
        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            if (id.getCategory() == DirectorTriggerRegistry.Category.TIER_3) {
                tier3Count++;
                DirectorTriggerRegistry.TriggerResult res = registry.execute(id, null, null, state, settingsManager);
                assertFalse(res.executed());
                assertTrue(res.message().contains("requires an online target player"),
                        "Unexpected stub/result for " + id + ": " + res.message());
            }
        }
        assertEquals(7, tier3Count, "Expected all 7 Tier 3 / Punishment triggers live-wired");

        // Punishment availability toggles
        SigmaSettings settings = settingsManager.get();
        assertEquals(3, Tier3PunishmentManager.selectAvailablePunishments(settings.tier3).size());
        settings.tier3.punishmentSkyStrikeEnabled = false;
        assertEquals(List.of(
                DirectorTriggerRegistry.TriggerId.PUNISH_CHASE_KILL,
                DirectorTriggerRegistry.TriggerId.PUNISH_FORCED_GAME_CLOSE
        ), Tier3PunishmentManager.selectAvailablePunishments(settings.tier3));
        settings.tier3.punishmentChaseKillEnabled = false;
        settings.tier3.punishmentForcedGameCloseEnabled = false;
        assertTrue(Tier3PunishmentManager.selectAvailablePunishments(settings.tier3).isEmpty());

        // Forced-exit payload builder honors mac whisper TTS gating
        SigmaPayloads.ForcedExitPayload withTts = Tier3PunishmentManager.buildForcedExitPayload("Alex", settings);
        assertEquals("you failed", withTts.disconnectMessage());
        assertTrue(withTts.writeCacheFlag());
        assertEquals("you failed, Alex", withTts.postExitWhisper());

        settings.integration.macWhisperTtsEnabled = false;
        SigmaPayloads.ForcedExitPayload withoutTts = Tier3PunishmentManager.buildForcedExitPayload("Alex", settings);
        assertEquals("you failed", withoutTts.disconnectMessage());
        assertTrue(withoutTts.writeCacheFlag());
        assertEquals("", withoutTts.postExitWhisper());

        // Automated Tier 3 director eligibility rules
        assertFalse(Tier3ChaseManager.isActEligibleForAutomatedChase(HorrorAct.ACT_1_UNSETTLING));
        assertTrue(Tier3ChaseManager.isActEligibleForAutomatedChase(HorrorAct.ACT_2_ESCALATION));
        assertTrue(Tier3ChaseManager.isActEligibleForAutomatedChase(HorrorAct.ACT_3_CORRUPTION));
        assertFalse(Tier3ChaseManager.isActEligibleForAutomatedChase(HorrorAct.ACT_4_BANISHMENT));
        assertFalse(Tier3ChaseManager.isActEligibleForAutomatedChase(HorrorAct.EPILOGUE_BANISHED));

        PlayerDossier fresh = new PlayerDossier(UUID.randomUUID().toString(), "FreshVictim");
        assertTrue(Tier3ChaseManager.isPlayerEligibleForAutomatedChase(fresh));
        fresh.jumpscared = true;
        assertFalse(Tier3ChaseManager.isPlayerEligibleForAutomatedChase(fresh));
        fresh.jumpscared = false;
        fresh.exempt = true;
        assertFalse(Tier3ChaseManager.isPlayerEligibleForAutomatedChase(fresh));
    }
}
