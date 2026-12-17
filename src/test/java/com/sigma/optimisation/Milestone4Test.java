package com.sigma.optimisation;

import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.event.AsymmetricParanoiaManager;
import com.sigma.optimisation.event.LongRangeProxyManager;
import com.sigma.optimisation.event.Tier2AtmosphereManager;
import com.sigma.optimisation.event.Tier2DirectorManager;
import com.sigma.optimisation.event.Tier2SightingManager;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.decoration.painting.PaintingVariant;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone4Test {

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
        LongRangeProxyManager.getInstance().reset();
        Tier2SightingManager.getInstance().reset();
        Tier2AtmosphereManager.getInstance().reset();
        AsymmetricParanoiaManager.getInstance().reset();
        Tier2DirectorManager.getInstance().reset();
    }

    @Test
    void groupStalkerStrictlyExcludesTargetAndDespawnsOnTurnAround() {
        UUID target = UUID.randomUUID();
        UUID witnessNear = UUID.randomUUID();
        UUID witnessMid = UUID.randomUUID();
        UUID witnessFar = UUID.randomUUID();

        Vec3 stalkerPos = new Vec3(0.0, 64.0, -3.5);
        Map<UUID, Vec3> positions = new LinkedHashMap<>();
        positions.put(target, new Vec3(0.0, 64.0, 0.0));
        positions.put(witnessNear, new Vec3(8.0, 64.0, 4.0));
        positions.put(witnessMid, new Vec3(-40.0, 64.0, 12.0));
        positions.put(witnessFar, new Vec3(200.0, 64.0, 0.0));

        List<UUID> witnesses = Tier2SightingManager.selectWitnessUuids(
                target, positions, stalkerPos, Tier2SightingManager.GROUP_STALKER_WITNESS_RANGE
        );
        assertFalse(witnesses.contains(target), "Target player must NEVER receive Group Stalker render packet");
        assertTrue(witnesses.contains(witnessNear));
        assertTrue(witnesses.contains(witnessMid));
        assertFalse(witnesses.contains(witnessFar));

        // Target at (0, 65.62, 0) looking +Z while stalker stands directly behind at (0, 64, -3.5)
        Vec3 eye = new Vec3(0.0, 65.62, 0.0);
        assertFalse(Tier2SightingManager.hasTargetTurnedAround(
                eye, new Vec3(0.0, 0.0, 1.0), stalkerPos, Tier2SightingManager.GROUP_STALKER_TURN_DOT_THRESHOLD));
        // Looking down while still facing +Z should NOT trigger false despawn
        assertFalse(Tier2SightingManager.hasTargetTurnedAround(
                eye, new Vec3(0.0, -0.8, 0.6), stalkerPos, Tier2SightingManager.GROUP_STALKER_TURN_DOT_THRESHOLD));
        // Turning sideways (90 deg) still < 0.35 dot
        assertFalse(Tier2SightingManager.hasTargetTurnedAround(
                eye, new Vec3(1.0, 0.0, 0.0), stalkerPos, Tier2SightingManager.GROUP_STALKER_TURN_DOT_THRESHOLD));
        // Turning back toward stalker (~60 deg from stalker, dot = 0.5) triggers immediate despawn
        assertTrue(Tier2SightingManager.hasTargetTurnedAround(
                eye, new Vec3(0.866, 0.0, -0.5), stalkerPos, Tier2SightingManager.GROUP_STALKER_TURN_DOT_THRESHOLD));
        // Looking straight behind (-Z, dot = 1.0) triggers despawn
        assertTrue(Tier2SightingManager.hasTargetTurnedAround(
                eye, new Vec3(0.0, 0.0, -1.0), stalkerPos, Tier2SightingManager.GROUP_STALKER_TURN_DOT_THRESHOLD));
    }

    @Test
    void atmosphericBlockSafetyStrippedLogMapAndPaintingSelectionContractsHold() {
        // 2x2 tunnel safety: natural terrain allowed; player blocks, ores, chests, liquids, bedrock forbidden
        assertTrue(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.STONE.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.DEEPSLATE.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.DIRT.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.ANDESITE.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.OAK_PLANKS.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.CHEST.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.DIAMOND_ORE.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.BEDROCK.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.WATER.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isNaturalTunnelCarvable(Blocks.AIR.defaultBlockState()));

        // Stripped log equivalents (including MC 26.3 Pale Oak & Poplar logs)
        assertEquals(Optional.of(Blocks.STRIPPED_OAK_LOG), Tier2AtmosphereManager.getStrippedLogEquivalent(Blocks.OAK_LOG));
        assertEquals(Optional.of(Blocks.STRIPPED_PALE_OAK_LOG), Tier2AtmosphereManager.getStrippedLogEquivalent(Blocks.PALE_OAK_LOG));
        assertEquals(Optional.of(Blocks.STRIPPED_POPLAR_LOG), Tier2AtmosphereManager.getStrippedLogEquivalent(Blocks.POPLAR_LOG));
        assertTrue(Tier2AtmosphereManager.getStrippedLogEquivalent(Blocks.OAK_PLANKS).isEmpty());

        // Flickerable torches
        assertTrue(Tier2AtmosphereManager.isFlickerableTorch(Blocks.TORCH.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isFlickerableTorch(Blocks.WALL_TORCH.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isFlickerableTorch(Blocks.SOUL_TORCH.defaultBlockState()));
        assertTrue(Tier2AtmosphereManager.isFlickerableTorch(Blocks.REDSTONE_TORCH.defaultBlockState()));
        assertFalse(Tier2AtmosphereManager.isFlickerableTorch(Blocks.LANTERN.defaultBlockState()));

        // Painting variant swap preserves exact dimensions and prefers eerie variants
        Holder<PaintingVariant> current2x2 = Holder.direct(new PaintingVariant(
                2, 2, Identifier.withDefaultNamespace("bust"), Optional.empty(), Optional.empty()));
        Holder<PaintingVariant> eerie2x2 = Holder.direct(new PaintingVariant(
                2, 2, Identifier.withDefaultNamespace("skull_and_roses"), Optional.empty(), Optional.empty()));
        Holder<PaintingVariant> plain2x2 = Holder.direct(new PaintingVariant(
                2, 2, Identifier.withDefaultNamespace("match_other"), Optional.empty(), Optional.empty()));
        Holder<PaintingVariant> eerie4x4 = Holder.direct(new PaintingVariant(
                4, 4, Identifier.withDefaultNamespace("burning_skull"), Optional.empty(), Optional.empty()));

        Optional<Holder<PaintingVariant>> swapped = Tier2AtmosphereManager.pickReplacementPaintingVariant(
                current2x2, List.of(current2x2, plain2x2, eerie2x2, eerie4x4));
        assertTrue(swapped.isPresent());
        assertEquals("skull_and_roses", swapped.get().value().assetId().getPath());
        assertEquals(2, swapped.get().value().width());
        assertEquals(2, swapped.get().value().height());
    }

    @Test
    void asymmetricParanoiaPersonalizationAndAuthenticTimedOutKickContractWork() {
        PlayerDossier dossier = new PlayerDossier(UUID.randomUUID().toString(), "MinecraftSteve");
        dossier.realName = "Alex Mercer";
        dossier.addNickname("Al");
        assertEquals("Alex Mercer", AsymmetricParanoiaManager.resolvePersonalName(dossier, "MinecraftSteve"));

        dossier.realName = "";
        assertEquals("Al", AsymmetricParanoiaManager.resolvePersonalName(dossier, "MinecraftSteve"));

        dossier.nicknames.clear();
        assertEquals("MinecraftSteve", AsymmetricParanoiaManager.resolvePersonalName(dossier, "MinecraftSteve"));

        for (int v = 0; v < 4; v++) {
            String signText = AsymmetricParanoiaManager.buildRealNameSignText("Alex", v);
            assertTrue(signText.contains("Alex"), "Variant " + v + " should contain resolved real name");
            String whisper = AsymmetricParanoiaManager.buildFakeWhisperMessage("Bob", "Alex", v);
            assertTrue(whisper.startsWith("Bob whispers to you:"), "Unexpected whisper format: " + whisper);
        }
        assertEquals("Charlie left the game", AsymmetricParanoiaManager.buildFakeLeaveMessage("Charlie"));

        // Authentic vanilla Timed Out disconnect key ("disconnect.timeout")
        TranslatableContents contents = assertInstanceOf(
                TranslatableContents.class,
                AsymmetricParanoiaManager.TIMEOUT_DISCONNECT_COMPONENT.getContents()
        );
        assertEquals("disconnect.timeout", contents.getKey());

        assertFalse(AsymmetricParanoiaManager.shouldTriggerTimeoutDisconnect(0));
        assertFalse(AsymmetricParanoiaManager.shouldTriggerTimeoutDisconnect(
                AsymmetricParanoiaManager.STARE_DISCONNECT_GAZE_TICKS_REQUIRED - 1));
        assertTrue(AsymmetricParanoiaManager.shouldTriggerTimeoutDisconnect(
                AsymmetricParanoiaManager.STARE_DISCONNECT_GAZE_TICKS_REQUIRED));
    }

    @Test
    void tier2DirectorAppliesDualMoonSightingMultiplierAndAllMilestone4TriggersObeySuppression(@TempDir Path tempDir) {
        SigmaSettings settings = new SigmaSettings();
        Map<DirectorTriggerRegistry.TriggerId, Double> normalSolo =
                Tier2DirectorManager.computeTier2Weights(settings.tier2, 1.0, false);
        assertFalse(normalSolo.containsKey(DirectorTriggerRegistry.TriggerId.T2_GROUP_STALKER));
        assertFalse(normalSolo.containsKey(DirectorTriggerRegistry.TriggerId.PARANOIA_TWISTED_NECK_STARE));
        assertTrue(normalSolo.containsKey(DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_SIGN));
        assertTrue(normalSolo.containsKey(DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_TORCH));
        assertTrue(normalSolo.containsKey(DirectorTriggerRegistry.TriggerId.PARANOIA_STARE_DISCONNECT));

        Map<DirectorTriggerRegistry.TriggerId, Double> dualMoonGroup =
                Tier2DirectorManager.computeTier2Weights(settings.tier2, 1.5, true);
        assertEquals(settings.tier2.stalkSightingChancePercent * 1.5,
                dualMoonGroup.get(DirectorTriggerRegistry.TriggerId.T2_STALK_SIGHTING), 1e-4);
        assertEquals(settings.tier2.longRangeSightingChancePercent * 1.5,
                dualMoonGroup.get(DirectorTriggerRegistry.TriggerId.T2_LONG_RANGE_SIGHTING), 1e-4);
        assertEquals(settings.tier2.groupStalkerChancePercent * 1.5,
                dualMoonGroup.get(DirectorTriggerRegistry.TriggerId.T2_GROUP_STALKER), 1e-4);
        // Atmospheric non-sighting weights stay unscaled
        assertEquals(settings.tier2.redstoneTorchChancePercent,
                dualMoonGroup.get(DirectorTriggerRegistry.TriggerId.T2_REDSTONE_TORCH), 1e-4);

        settings.tier2.stareIntoRealDisconnectEnabled = false;
        Map<DirectorTriggerRegistry.TriggerId, Double> noDisconnect =
                Tier2DirectorManager.computeTier2Weights(settings.tier2, 1.0, true);
        assertFalse(noDisconnect.containsKey(DirectorTriggerRegistry.TriggerId.PARANOIA_STARE_DISCONNECT));

        // Verify ALL Tier 2 & Paranoia triggers are wired (require online target, never Milestone 4 stub)
        // and obey chase + Act 4 suppression cleanly
        SettingsManager settingsManager = new SettingsManager(tempDir.resolve("settings.json"));
        settingsManager.loadOrCreate();
        PlayerRegistry playerRegistry = new PlayerRegistry(tempDir.resolve("players.json"));
        playerRegistry.loadOrCreate();
        WorldHorrorState state = new WorldHorrorState();
        DirectorTriggerRegistry registry = DirectorTriggerRegistry.getInstance();

        int tier2AndParanoiaCount = 0;
        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            if (id.getCategory() == DirectorTriggerRegistry.Category.TIER_2
                    || id.getCategory() == DirectorTriggerRegistry.Category.PARANOIA) {
                tier2AndParanoiaCount++;
                DirectorTriggerRegistry.TriggerResult res = registry.execute(id, null, null, state, settingsManager);
                assertFalse(res.executed());
                assertTrue(res.message().contains("requires an online target player"),
                        "Unexpected result for " + id + ": " + res.message());
            }
        }
        assertEquals(16, tier2AndParanoiaCount, "Expected 10 Tier 2 + 6 Paranoia triggers");

        // Chase active suppresses all Tier 2 & Paranoia triggers
        HorrorSuppressionManager.getInstance().setChaseActive(UUID.randomUUID(), true);
        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            if (id.getCategory() == DirectorTriggerRegistry.Category.TIER_2
                    || id.getCategory() == DirectorTriggerRegistry.Category.PARANOIA) {
                DirectorTriggerRegistry.TriggerResult suppressed = registry.execute(id, null, null, state, settingsManager);
                assertFalse(suppressed.executed());
                assertTrue(suppressed.message().contains("Suppressed"), "Expected suppression for " + id);
            }
        }

        // Act 4 finale also suppresses
        HorrorSuppressionManager.getInstance().clearAllChases();
        state.setCurrentAct(HorrorAct.ACT_4_BANISHMENT, System.currentTimeMillis());
        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.T2_GROUP_STALKER, null, null, state, settingsManager).executed());
        assertFalse(registry.execute(DirectorTriggerRegistry.TriggerId.PARANOIA_STARE_DISCONNECT, null, null, state, settingsManager).executed());
    }
}
