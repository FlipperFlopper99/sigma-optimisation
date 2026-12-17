package com.sigma.optimisation;

import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.config.gui.AdminGuiClick;
import com.sigma.optimisation.config.gui.AdminGuiPage;
import com.sigma.optimisation.config.gui.AdminGuiSession;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.CalibrationFigureEntity;
import com.sigma.optimisation.entity.DankSheepEntity;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.event.BloodMoonSpawnContext;
import com.sigma.optimisation.event.LongRangeProxyManager;
import com.sigma.optimisation.event.MoonCycleManager;
import com.sigma.optimisation.event.Tier1TensionBreakerManager;
import com.sigma.optimisation.sound.SigmaSounds;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone3Test {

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
        Tier1TensionBreakerManager.getInstance().reset();
        MoonCycleManager.getInstance().reset();
        LongRangeProxyManager.getInstance().reset();
    }

    @Test
    void entityRegistryIdsAttributesBehaviorStatesAndGazeDetectionAreValid() {
        assertEquals("sigma_optimisation:calibration_figure", SigmaEntities.CALIBRATION_FIGURE_ID.toString());
        assertEquals("sigma_optimisation:dank_sheep", SigmaEntities.DANK_SHEEP_ID.toString());
        assertEquals(SigmaEntities.CALIBRATION_FIGURE_ID, SigmaEntities.CALIBRATION_FIGURE_KEY.identifier());
        assertEquals(SigmaEntities.DANK_SHEEP_ID, SigmaEntities.DANK_SHEEP_KEY.identifier());
        assertEquals("sigma_optimisation:calib_chime_01", SigmaSounds.CALIB_CHIME_01_ID.toString());
        assertEquals(SigmaSounds.CALIB_CHIME_01_ID, SigmaSounds.CALIB_CHIME_01.location());

        AttributeSupplier hbAttrs = HerobrineEntity.createAttributes().build();
        assertEquals(200.0, hbAttrs.getBaseValue(Attributes.MAX_HEALTH), 1e-4);
        assertEquals(0.26, hbAttrs.getBaseValue(Attributes.MOVEMENT_SPEED), 1e-4);
        assertEquals(128.0, hbAttrs.getBaseValue(Attributes.FOLLOW_RANGE), 1e-4);
        assertEquals(1.0, hbAttrs.getBaseValue(Attributes.KNOCKBACK_RESISTANCE), 1e-4);

        AttributeSupplier sheepAttrs = DankSheepEntity.createAttributes().build();
        assertEquals(10.0, sheepAttrs.getBaseValue(Attributes.MAX_HEALTH), 1e-4);

        assertEquals(HerobrineEntity.BehaviorState.STALKING,
                HerobrineEntity.BehaviorState.fromWireMode(CalibrationFigureEntity.MODE_STALKING));
        assertEquals(HerobrineEntity.BehaviorState.GLITCHED_CHASE,
                HerobrineEntity.BehaviorState.fromWireMode(CalibrationFigureEntity.MODE_GLITCHED));
        assertFalse(CalibrationFigureEntity.isIgnoredByMobs(null));

        Vec3 eye = new Vec3(0.0, 65.0, 0.0);
        Vec3 target = new Vec3(0.0, 65.0, 20.0);
        assertTrue(HerobrineEntity.isPlayerLookingAtEntity(eye, new Vec3(0.0, 0.0, 1.0), target, 0.965, 96.0));
        assertFalse(HerobrineEntity.isPlayerLookingAtEntity(eye, new Vec3(0.0, 0.0, -1.0), target, 0.965, 96.0));
        assertFalse(HerobrineEntity.isPlayerLookingAtEntity(eye, new Vec3(0.0, 0.0, 1.0), new Vec3(0.0, 65.0, 150.0), 0.965, 96.0));
    }

    @Test
    void customMoonMultipliersRollsAndBloodMoonSpawnerScalingWork() {
        assertFalse(MoonCycleManager.isNightTime(1_000L));
        assertFalse(MoonCycleManager.isNightTime(12_499L));
        assertTrue(MoonCycleManager.isNightTime(12_500L));
        assertTrue(MoonCycleManager.isNightTime(18_000L));
        assertTrue(MoonCycleManager.isNightTime(23_499L));
        assertFalse(MoonCycleManager.isNightTime(23_500L));

        SigmaSettings settings = new SigmaSettings();
        settings.tier1.bloodMoonChancePercent = 12;
        settings.tier1.dualMoonChancePercent = 10;
        assertEquals(MoonMode.BLOOD_MOON, MoonCycleManager.rollNightlyMoon(settings.tier1, 5.0));
        assertEquals(MoonMode.DUAL_MOON, MoonCycleManager.rollNightlyMoon(settings.tier1, 15.0));
        assertEquals(MoonMode.NONE, MoonCycleManager.rollNightlyMoon(settings.tier1, 25.0));

        // Normalization when sum > 100
        SigmaSettings.Tier1AndMoonSettings heavy = new SigmaSettings.Tier1AndMoonSettings();
        heavy.bloodMoonChancePercent = 80;
        heavy.dualMoonChancePercent = 80;
        assertEquals(MoonMode.BLOOD_MOON, MoonCycleManager.rollNightlyMoon(heavy, 49.0));
        assertEquals(MoonMode.DUAL_MOON, MoonCycleManager.rollNightlyMoon(heavy, 51.0));

        MoonCycleManager moons = MoonCycleManager.getInstance();
        WorldHorrorState state = new WorldHorrorState();
        assertEquals(1.0, moons.getEffectiveHostileMobMultiplier(state, settings), 1e-6);
        assertEquals(1.0, moons.getEffectiveSightingMultiplier(state, settings), 1e-6);

        state.setActiveMoon(MoonMode.BLOOD_MOON, 1L);
        assertEquals(2.0, moons.getEffectiveHostileMobMultiplier(state, settings), 1e-6);
        assertEquals(1.0, moons.getEffectiveSightingMultiplier(state, settings), 1e-6);

        state.setActiveMoon(MoonMode.DUAL_MOON, 1L);
        assertEquals(1.0, moons.getEffectiveHostileMobMultiplier(state, settings), 1e-6);
        assertEquals(1.5, moons.getEffectiveSightingMultiplier(state, settings), 1e-6);

        state.setActiveMoon(MoonMode.DUAL_BLOOD_MOON, 1L);
        assertEquals(2.0, moons.getEffectiveHostileMobMultiplier(state, settings), 1e-6);
        assertEquals(1.5, moons.getEffectiveSightingMultiplier(state, settings), 1e-6);

        settings.core.masterEnabled = false;
        assertEquals(1.0, moons.getEffectiveHostileMobMultiplier(state, settings), 1e-6);
        assertEquals(1.0, moons.getEffectiveSightingMultiplier(state, settings), 1e-6);

        assertEquals(140, BloodMoonSpawnContext.scaleCap(70, MobCategory.MONSTER, 2.0));
        assertEquals(10, BloodMoonSpawnContext.scaleCap(10, MobCategory.CREATURE, 2.0));
        assertEquals(1, BloodMoonSpawnContext.computeExtraSpawnPasses(2.0, 0.99));
        assertEquals(1, BloodMoonSpawnContext.computeExtraSpawnPasses(1.5, 0.20));
        assertEquals(0, BloodMoonSpawnContext.computeExtraSpawnPasses(1.5, 0.70));
    }

    @Test
    void postScareWeightingBoostsChanceAndTensionReleaseBreakers() {
        SigmaSettings settings = new SigmaSettings();
        settings.tier1.baseChancePercent = 25;
        settings.tier1.postScareWeightMultiplier = 1.5;

        assertEquals(25.0, Tier1TensionBreakerManager.computeEffectiveTriggerChancePercent(settings, false), 1e-4);
        assertEquals(37.5, Tier1TensionBreakerManager.computeEffectiveTriggerChancePercent(settings, true), 1e-4);

        UUID playerUuid = UUID.randomUUID();
        long scareTime = 1_760_000_000_000L;
        WorldHorrorState state = new WorldHorrorState();
        Tier1TensionBreakerManager manager = Tier1TensionBreakerManager.getInstance();
        assertFalse(manager.isPostScareWindowActive(playerUuid, state, scareTime));

        manager.recordHighIntensityScare(playerUuid, scareTime);
        assertTrue(manager.isPostScareWindowActive(playerUuid, state, scareTime + 60_000L));
        assertFalse(manager.isPostScareWindowActive(playerUuid, state, scareTime + 240_000L));

        Map<DirectorTriggerRegistry.TriggerId, Double> idleWeights =
                Tier1TensionBreakerManager.computeBreakerWeights(settings.tier1, false, false);
        assertFalse(idleWeights.containsKey(DirectorTriggerRegistry.TriggerId.T1_FULL_HUNGER_BED_BREAK));
        assertEquals(15.0, idleWeights.get(DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP), 1e-4);

        Map<DirectorTriggerRegistry.TriggerId, Double> postScareWeights =
                Tier1TensionBreakerManager.computeBreakerWeights(settings.tier1, true, true);
        assertEquals(30.0, postScareWeights.get(DirectorTriggerRegistry.TriggerId.T1_FULL_HUNGER_BED_BREAK), 1e-4);
        assertEquals(22.5, postScareWeights.get(DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP), 1e-4);

        settings.tier1.dankSheep.enabled = false;
        Map<DirectorTriggerRegistry.TriggerId, Double> disabledWeights =
                Tier1TensionBreakerManager.computeBreakerWeights(settings.tier1, true, true);
        assertFalse(disabledWeights.containsKey(DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP));

        Optional<DirectorTriggerRegistry.TriggerId> picked =
                Tier1TensionBreakerManager.selectWeightedBreaker(settings.tier1, true, false, 0.5);
        assertTrue(picked.isPresent());
        assertFalse(picked.get() == DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP);
        assertFalse(picked.get() == DirectorTriggerRegistry.TriggerId.T1_FULL_HUNGER_BED_BREAK);
    }

    @Test
    void allTier1AndMoonTriggersRespectChaseAndFinaleSuppressionIncludingChestGui(@TempDir Path tempDir) {
        SettingsManager settingsManager = new SettingsManager(tempDir.resolve("settings.json"));
        settingsManager.loadOrCreate();
        PlayerRegistry playerRegistry = new PlayerRegistry(tempDir.resolve("players.json"));
        playerRegistry.loadOrCreate();
        WorldHorrorState state = new WorldHorrorState();
        DirectorTriggerRegistry registry = DirectorTriggerRegistry.getInstance();

        // Unsuppressed moons succeed
        DirectorTriggerRegistry.TriggerResult bloodOk = registry.execute(
                DirectorTriggerRegistry.TriggerId.BLOOD_MOON, null, null, state, settingsManager);
        assertTrue(bloodOk.executed());
        assertEquals(MoonMode.BLOOD_MOON, state.getActiveMoon());

        DirectorTriggerRegistry.TriggerResult dualOk = registry.execute(
                DirectorTriggerRegistry.TriggerId.DUAL_MOON, null, null, state, settingsManager);
        assertTrue(dualOk.executed());
        assertEquals(MoonMode.DUAL_MOON, state.getActiveMoon());

        // Clear back to normal
        assertTrue(registry.execute(DirectorTriggerRegistry.TriggerId.CLEAR_MOON, null, null, state, settingsManager).executed());
        assertEquals(MoonMode.NONE, state.getActiveMoon());

        // All 7 Tier 1 triggers are wired (never pending Milestone 3 stub)
        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            if (id.getCategory() == DirectorTriggerRegistry.Category.TIER_1) {
                DirectorTriggerRegistry.TriggerResult noPlayer = registry.execute(id, null, null, state, settingsManager);
                assertFalse(noPlayer.executed());
                assertTrue(noPlayer.message().contains("requires an online target player"),
                        "Unexpected message for " + id + ": " + noPlayer.message());
            }
        }

        // 1. Active Chase suppression blocks all 7 Tier 1 triggers + Blood Moon + Dual Moon
        HorrorSuppressionManager.getInstance().setChaseActive(UUID.randomUUID(), true);
        assertTrue(HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state));

        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.BLOOD_MOON, null, null, state, settingsManager).executed());
        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.DUAL_MOON, null, null, state, settingsManager).executed());
        assertEquals(MoonMode.NONE, state.getActiveMoon());

        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            if (id.getCategory() == DirectorTriggerRegistry.Category.TIER_1) {
                DirectorTriggerRegistry.TriggerResult suppressed = registry.execute(id, null, null, state, settingsManager);
                assertFalse(suppressed.executed());
                assertTrue(suppressed.message().contains("Suppressed"), "Expected suppression for " + id);
            }
        }

        // Dual Blood Moon & Clear Moon still operate during suppression
        assertTrue(registry.execute(DirectorTriggerRegistry.TriggerId.DUAL_BLOOD_MOON, null, null, state, settingsManager).executed());
        assertEquals(MoonMode.DUAL_BLOOD_MOON, state.getActiveMoon());
        assertTrue(registry.execute(DirectorTriggerRegistry.TriggerId.CLEAR_MOON, null, null, state, settingsManager).executed());

        // 2. Clear chase, enter Act 4 Banishment -> Chest GUI Blood Moon trigger is cleanly suppressed
        HorrorSuppressionManager.getInstance().clearAllChases();
        state.setCurrentAct(HorrorAct.ACT_4_BANISHMENT, System.currentTimeMillis());
        assertTrue(HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state));

        AdminGuiSession session = new AdminGuiSession(
                settingsManager, playerRegistry, state, registry, null, AdminGuiPage.CAT7_LIVE_TRIGGERS, null);
        SimpleContainer container = new SimpleContainer(54);
        session.renderInto(container);
        int bloodSlot = findSlotByName(container, "Trigger Blood Moon");
        assertTrue(bloodSlot >= 10);
        AdminGuiSession.ClickOutcome outcome = session.handleClick(bloodSlot, AdminGuiClick.LEFT);
        assertNotNull(outcome.chatMessage());
        assertTrue(outcome.chatMessage().getString().contains("Suppressed"));
        assertEquals(MoonMode.NONE, state.getActiveMoon());

        // 3. Epilogue / shrine banished also suppresses
        state.setCurrentAct(HorrorAct.EPILOGUE_BANISHED, System.currentTimeMillis());
        state.setShrineBanished(true);
        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP, null, null, state, settingsManager).executed());
        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.DUAL_MOON, null, null, state, settingsManager).executed());
    }

    private static int findSlotByName(SimpleContainer container, String needle) {
        for (int s = 0; s < container.getContainerSize(); s++) {
            ItemStack item = container.getItem(s);
            Component name = item.get(DataComponents.CUSTOM_NAME);
            if (name != null && name.getString().contains(needle)) {
                return s;
            }
        }
        return -1;
    }
}
