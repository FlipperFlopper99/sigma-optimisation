package com.sigma.optimisation.config.gui;

import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Stateful controller for the 7-category OP-only 54-slot Chest Admin GUI.
 * Operates cleanly against SimpleContainer(54) so it can run both inside Minecraft
 * and inside JUnit 5 tests without requiring a live client connection.
 */
public final class AdminGuiSession {
    private static final int[] CONTENT_SLOTS = {
            10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25,
            28, 29, 30, 31, 32, 33, 34,
            37, 38, 39, 40, 41, 42, 43
    };
    private static final int[] BORDER_SLOTS = {9, 17, 18, 26, 27, 35, 36, 44};

    private final SettingsManager settingsManager;
    private final PlayerRegistry playerRegistry;
    private final WorldHorrorState worldState;
    private final DirectorTriggerRegistry triggerRegistry;
    private final MinecraftServer server;

    private AdminGuiPage currentPage;
    private int pageIndex;
    private int maxPageIndex;
    private String selectedPlayerKey;
    private UUID liveTriggerTargetUuid;
    private final Map<Integer, SlotHandler> slotHandlers = new HashMap<>();

    public AdminGuiSession(
            SettingsManager settingsManager,
            PlayerRegistry playerRegistry,
            WorldHorrorState worldState,
            DirectorTriggerRegistry triggerRegistry,
            MinecraftServer server,
            AdminGuiPage initialPage,
            UUID initialTargetUuid
    ) {
        this.settingsManager = settingsManager;
        this.playerRegistry = playerRegistry;
        this.worldState = worldState;
        this.triggerRegistry = triggerRegistry;
        this.server = server;
        this.currentPage = initialPage != null ? initialPage : AdminGuiPage.HUB;
        this.pageIndex = 0;
        this.maxPageIndex = 0;
        this.liveTriggerTargetUuid = initialTargetUuid;
    }

    public AdminGuiPage getCurrentPage() {
        return currentPage;
    }

    public int getPageIndex() {
        return pageIndex;
    }

    public String getSelectedPlayerKey() {
        return selectedPlayerKey;
    }

    public UUID getLiveTriggerTargetUuid() {
        return liveTriggerTargetUuid;
    }

    public void setPage(AdminGuiPage page) {
        this.currentPage = page != null ? page : AdminGuiPage.HUB;
        this.pageIndex = 0;
    }

    public void renderInto(SimpleContainer container) {
        slotHandlers.clear();
        maxPageIndex = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            container.setItem(i, ItemStack.EMPTY);
        }

        renderTopHeader(container);
        renderSideBorders(container);

        switch (currentPage) {
            case HUB -> renderHub(container);
            case CAT1_CORE_ACTS -> renderCat1Core(container);
            case CAT2_TIER1_MOONS -> renderCat2Tier1Moons(container);
            case CAT3_TIER2_PARANOIA -> renderCat3Tier2Paranoia(container);
            case CAT4_TIER3_CHASES -> renderCat4Tier3Chases(container);
            case CAT5_ACT3_ACT4 -> renderCat5Act3Act4(container);
            case CAT6_VOICE_AI_MAC -> renderCat6VoiceAiMac(container);
            case CAT7_PLAYER_DOSSIERS -> renderCat7Dossiers(container);
            case CAT7_DOSSIER_DETAIL -> renderCat7DossierDetail(container);
            case CAT7_LIVE_TRIGGERS -> renderCat7LiveTriggers(container);
        }

        renderBottomNavBar(container);
    }

    public ClickOutcome handleClick(int slot, AdminGuiClick click) {
        SlotHandler handler = slotHandlers.get(slot);
        if (handler == null) {
            return ClickOutcome.noop();
        }
        return handler.onClick(click);
    }

    private void renderTopHeader(SimpleContainer container) {
        for (int i = 0; i <= 8; i++) {
            container.setItem(i, AdminGuiItemBuilder.filler(Items.STAINED_GLASS_PANE.black()));
        }
        SigmaSettings s = settingsManager.get();
        ActivePlayerEvaluator.GateEvaluation act3Gate = evaluateAct3Gate();
        ItemStack status = AdminGuiItemBuilder.of(Items.NETHER_STAR)
                .name("Sigma Optimisation — " + currentPage.getTitle(), ChatFormatting.GOLD, true)
                .line("Master Enabled: " + yesNo(s.core.masterEnabled), s.core.masterEnabled ? ChatFormatting.GREEN : ChatFormatting.RED)
                .line("Act: " + worldState.getCurrentAct().getDisplayName(), ChatFormatting.AQUA)
                .line("Director: " + (worldState.isDirectorPaused() ? "PAUSED" : "RUNNING")
                        + " | Tension: " + String.format(Locale.ROOT, "%.1f", worldState.getGlobalTension()), ChatFormatting.YELLOW)
                .line("Active Moon: " + worldState.getActiveMoon().getDisplayName(), ChatFormatting.LIGHT_PURPLE)
                .line("Act 2->3 Gate: " + act3Gate.completedCount() + "/" + act3Gate.activeCount()
                        + (act3Gate.unlocked() ? " (READY)" : " (LOCKED)"), ChatFormatting.GRAY)
                .line("Stats: Sightings=" + worldState.getTotalSightingsTriggered()
                        + " Chases=" + worldState.getTotalChasesTriggered()
                        + " Jumpscares=" + worldState.getTotalJumpscaresCompleted(), ChatFormatting.DARK_GRAY)
                .build();
        container.setItem(4, status);
    }

    private void renderSideBorders(SimpleContainer container) {
        for (int slot : BORDER_SLOTS) {
            container.setItem(slot, AdminGuiItemBuilder.filler(Items.STAINED_GLASS_PANE.gray()));
        }
    }

    private void renderBottomNavBar(SimpleContainer container) {
        for (int i = 45; i <= 53; i++) {
            container.setItem(i, AdminGuiItemBuilder.filler(Items.STAINED_GLASS_PANE.black()));
        }

        if (currentPage != AdminGuiPage.HUB) {
            AdminGuiPage backTarget = currentPage == AdminGuiPage.CAT7_DOSSIER_DETAIL
                    ? AdminGuiPage.CAT7_PLAYER_DOSSIERS
                    : AdminGuiPage.HUB;
            bind(container, 45, AdminGuiItemBuilder.of(Items.ARROW)
                            .name("Back to " + backTarget.getTitle(), ChatFormatting.YELLOW, true)
                            .line("Click to return", ChatFormatting.GRAY)
                            .build(),
                    click -> {
                        setPage(backTarget);
                        return ClickOutcome.refresh();
                    });
        }

        if (pageIndex > 0) {
            bind(container, 46, AdminGuiItemBuilder.of(Items.SPECTRAL_ARROW)
                            .name("Previous Page (" + pageIndex + "/" + (maxPageIndex + 1) + ")", ChatFormatting.AQUA, true)
                            .build(),
                    click -> {
                        pageIndex = Math.max(0, pageIndex - 1);
                        return ClickOutcome.refresh();
                    });
        }

        bind(container, 47, AdminGuiItemBuilder.of(Items.WRITABLE_BOOK)
                        .name("Hot-Reload From Disk", ChatFormatting.GREEN, true)
                        .line("Reloads settings.json and players.json", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    settingsManager.reload();
                    playerRegistry.reload();
                    syncClientsIfServerPresent();
                    return ClickOutcome.refreshWithMessage(msg("Reloaded settings.json and players.json from disk.", ChatFormatting.GREEN));
                });

        bind(container, 48, AdminGuiItemBuilder.of(Items.EMERALD_BLOCK)
                        .name("Save All Configs", ChatFormatting.GREEN, true)
                        .line("Flushes settings.json and players.json", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    settingsManager.save();
                    playerRegistry.save();
                    return ClickOutcome.refreshWithMessage(msg("Saved settings.json and players.json.", ChatFormatting.GREEN));
                });

        boolean paused = worldState.isDirectorPaused();
        bind(container, 49, AdminGuiItemBuilder.of(paused ? Items.REDSTONE_TORCH : Items.LEVER)
                        .name("Director State: " + (paused ? "PAUSED" : "RUNNING"), paused ? ChatFormatting.RED : ChatFormatting.GREEN, true)
                        .line("Click to toggle global pause", ChatFormatting.GRAY)
                        .glint(!paused)
                        .build(),
                click -> {
                    worldState.setDirectorPaused(!paused);
                    return ClickOutcome.refreshWithMessage(msg("Director paused=" + !paused, ChatFormatting.YELLOW));
                });

        bind(container, 50, AdminGuiItemBuilder.of(Items.MILK_BUCKET)
                        .name("Clear Active Moon / Sync", ChatFormatting.AQUA, true)
                        .line("Resets Active Moon to Normal and syncs clients", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    DirectorTriggerRegistry.TriggerResult res = triggerRegistry.execute(
                            DirectorTriggerRegistry.TriggerId.CLEAR_MOON,
                            server,
                            null,
                            worldState,
                            settingsManager
                    );
                    return ClickOutcome.refreshWithMessage(msg(res.message(), ChatFormatting.AQUA));
                });

        if (pageIndex < maxPageIndex) {
            bind(container, 51, AdminGuiItemBuilder.of(Items.SPECTRAL_ARROW)
                            .name("Next Page (" + (pageIndex + 2) + "/" + (maxPageIndex + 1) + ")", ChatFormatting.AQUA, true)
                            .build(),
                    click -> {
                        pageIndex = Math.min(maxPageIndex, pageIndex + 1);
                        return ClickOutcome.refresh();
                    });
        }

        bind(container, 52, AdminGuiItemBuilder.of(Items.BLAZE_POWDER)
                        .name("Live Trigger Menu", ChatFormatting.GOLD, true)
                        .line("Open Category 7C Live Triggers", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    setPage(AdminGuiPage.CAT7_LIVE_TRIGGERS);
                    return ClickOutcome.refresh();
                });

        bind(container, 53, AdminGuiItemBuilder.of(Items.BARRIER)
                        .name("Close Menu", ChatFormatting.RED, true)
                        .build(),
                click -> ClickOutcome.close());
    }

    private void renderHub(SimpleContainer container) {
        bindPageButton(container, 10, Items.COMMAND_BLOCK, AdminGuiPage.CAT1_CORE_ACTS,
                "Core toggles, Act progression & SMP gates");
        bindPageButton(container, 11, Items.CLOCK, AdminGuiPage.CAT2_TIER1_MOONS,
                "7 Tier 1 tension breakers, Blood Moon & Dual Moon");
        bindPageButton(container, 12, Items.ENDER_EYE, AdminGuiPage.CAT3_TIER2_PARANOIA,
                "Sightings, world atmospherics & asymmetric paranoia");
        bindPageButton(container, 13, Items.IRON_SWORD, AdminGuiPage.CAT4_TIER3_CHASES,
                "Glitched chases, SVC mute, Oak Door & punishments");
        bindPageButton(container, 14, Items.NETHER_STAR, AdminGuiPage.CAT5_ACT3_ACT4,
                "Noclip safety contract, shaders, shrine & epilogue");
        bindPageButton(container, 15, Items.SCULK_SENSOR, AdminGuiPage.CAT6_VOICE_AI_MAC,
                "Voice pipeline, STT thresholds, agy & macOS bridge");
        bindPageButton(container, 16, Items.PLAYER_HEAD, AdminGuiPage.CAT7_PLAYER_DOSSIERS,
                "Pre-seeded names, player flags & Live Trigger Menu");

        bind(container, 28, AdminGuiItemBuilder.of(Items.END_CRYSTAL)
                        .name("Cycle Current Act", ChatFormatting.LIGHT_PURPLE, true)
                        .line("Current: " + worldState.getCurrentAct().getDisplayName(), ChatFormatting.WHITE)
                        .line("Click to advance to next Act", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    HorrorAct next = worldState.getCurrentAct().next();
                    worldState.setCurrentAct(next, System.currentTimeMillis());
                    syncClientsIfServerPresent();
                    return ClickOutcome.refreshWithMessage(msg("Set Act -> " + next.getDisplayName(), ChatFormatting.LIGHT_PURPLE));
                });

        bind(container, 30, AdminGuiItemBuilder.of(Items.REDSTONE)
                        .name("Cycle Active Moon", ChatFormatting.RED, true)
                        .line("Current: " + worldState.getActiveMoon().getDisplayName(), ChatFormatting.WHITE)
                        .line("Click to cycle Blood / Dual / Dual Blood Moon", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    MoonMode next = worldState.getActiveMoon().next();
                    long day = server != null ? server.overworld().getOverworldClockTime() / 24_000L : 0L;
                    worldState.setActiveMoon(next, day);
                    syncClientsIfServerPresent();
                    return ClickOutcome.refreshWithMessage(msg("Set Active Moon -> " + next.getDisplayName(), ChatFormatting.RED));
                });

        bind(container, 32, AdminGuiItemBuilder.of(Items.BLAZE_POWDER)
                        .name("7C. Live Trigger Menu", ChatFormatting.GOLD, true)
                        .line("Fire any Tier 1-3, Moon, Paranoia, or Mac trigger live", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    setPage(AdminGuiPage.CAT7_LIVE_TRIGGERS);
                    return ClickOutcome.refresh();
                });

        bind(container, 34, AdminGuiItemBuilder.of(Items.TNT)
                        .name("Reset World State", ChatFormatting.DARK_RED, true)
                        .line("Resets Act to Act 1, clears Moon, tension, and gates", ChatFormatting.GRAY)
                        .line("Shift-Click to confirm reset", ChatFormatting.RED)
                        .build(),
                click -> {
                    if (!click.isShift()) {
                        return ClickOutcome.refreshWithMessage(msg("Shift-Click to confirm resetting WorldHorrorState.", ChatFormatting.RED));
                    }
                    worldState.resetToDefaults(System.currentTimeMillis());
                    syncClientsIfServerPresent();
                    return ClickOutcome.refreshWithMessage(msg("Reset WorldHorrorState to Act 1 defaults.", ChatFormatting.YELLOW));
                });
    }

    private void renderCat1Core(SimpleContainer container) {
        SigmaSettings s = settingsManager.get();
        ActivePlayerEvaluator.GateEvaluation act3Gate = evaluateAct3Gate();
        ActivePlayerEvaluator.GateEvaluation act4Gate = evaluateAct4Gate();
        int idx = 0;

        idx = addBool(container, idx, Items.LEVER, "Master Mod Enabled", s.core.masterEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.core.masterEnabled = !cfg.core.masterEnabled),
                "Global enable/disable for automated events");
        idx = addBool(container, idx, Items.COMPARATOR, "Auto Act Progression", s.core.autoActProgression,
                () -> settingsManager.mutateAndSave(cfg -> cfg.core.autoActProgression = !cfg.core.autoActProgression),
                "Automatically advances Act 2 -> Act 3 when gate clears");
        idx = addIntStep(container, idx, Items.CLOCK, "Active Min Playtime (min)", s.core.activePlayerMinPlaytimeMinutes, 15, 0, 1440,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.core.activePlayerMinPlaytimeMinutes += delta),
                "Minimum playtime required to count toward Act 3 gate");
        idx = addIntStep(container, idx, Items.ENDER_PEARL, "Active Recency Window (hrs)", s.core.activePlayerRecencyHours, 12, 1, 720,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.core.activePlayerRecencyHours += delta),
                "Hours since last login for offline players");
        idx = addIntStep(container, idx, Items.SOUL_LANTERN, "Act 4 Min Keepsakes", s.core.act4MinKeepsakes, 1, 0, 64,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.core.act4MinKeepsakes += delta),
                "Minimum keepsakes required at Shrine");
        idx = addBool(container, idx, Items.SKELETON_SKULL, "Act 4 Require All Online Present", s.core.act4RequireAllOnlinePresent,
                () -> settingsManager.mutateAndSave(cfg -> cfg.core.act4RequireAllOnlinePresent = !cfg.core.act4RequireAllOnlinePresent),
                "Every non-exempt online player must hold a keepsake");
        idx = addIntStep(container, idx, Items.REPEATER, "Global Cooldown (sec)", s.core.globalEventCooldownSeconds, 15, 0, 3600,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.core.globalEventCooldownSeconds += delta),
                "Cooldown between major scheduled events");
        idx = addDoubleStep(container, idx, Items.BLAZE_ROD, "Global Intensity Scale", s.core.intensityScale, 0.1, 0.0, 5.0,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.core.intensityScale += delta),
                "Scales event frequency & intensity weights");

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.END_CRYSTAL)
                        .name("Current Act: " + worldState.getCurrentAct().getDisplayName(), ChatFormatting.LIGHT_PURPLE, true)
                        .line("Click to advance to next Act", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    HorrorAct next = worldState.getCurrentAct().next();
                    worldState.setCurrentAct(next, System.currentTimeMillis());
                    syncClientsIfServerPresent();
                    return ClickOutcome.refreshWithMessage(msg("Set Act -> " + next.getDisplayName(), ChatFormatting.LIGHT_PURPLE));
                });

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.TRIPWIRE_HOOK)
                        .name("Act 3 Gate Force-Unlock: " + yesNo(worldState.isAct3GateForceUnlocked()),
                                worldState.isAct3GateForceUnlocked() ? ChatFormatting.GREEN : ChatFormatting.YELLOW, true)
                        .line("Active Ready: " + act3Gate.completedCount() + "/" + act3Gate.activeCount(), ChatFormatting.AQUA)
                        .line("Pending: " + (act3Gate.pendingPlayerNames().isEmpty() ? "None" : String.join(", ", act3Gate.pendingPlayerNames())), ChatFormatting.GRAY)
                        .line("Click to toggle force-unlock override", ChatFormatting.DARK_GRAY)
                        .glint(worldState.isAct3GateForceUnlocked())
                        .build(),
                click -> {
                    worldState.setAct3GateForceUnlocked(!worldState.isAct3GateForceUnlocked());
                    return ClickOutcome.refresh();
                });

        bind(container, CONTENT_SLOTS[idx], AdminGuiItemBuilder.of(Items.LODESTONE)
                        .name("Act 4 Shrine Gate Force-Unlock: " + yesNo(worldState.isAct4KeepsakeGateForceUnlocked()),
                                worldState.isAct4KeepsakeGateForceUnlocked() ? ChatFormatting.GREEN : ChatFormatting.YELLOW, true)
                        .line("Online Ready: " + act4Gate.completedCount() + "/" + act4Gate.activeCount(), ChatFormatting.AQUA)
                        .line("Click to toggle force-unlock override", ChatFormatting.DARK_GRAY)
                        .glint(worldState.isAct4KeepsakeGateForceUnlocked())
                        .build(),
                click -> {
                    worldState.setAct4KeepsakeGateForceUnlocked(!worldState.isAct4KeepsakeGateForceUnlocked());
                    return ClickOutcome.refresh();
                });
    }

    private void renderCat2Tier1Moons(SimpleContainer container) {
        SigmaSettings.Tier1AndMoonSettings t1 = settingsManager.get().tier1;
        int idx = 0;

        idx = addBool(container, idx, Items.LEVER, "Tier 1 Enabled", t1.enabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier1.enabled = !cfg.tier1.enabled),
                "Master switch for Tier 1 tension breakers");
        idx = addPercent(container, idx, Items.EXPERIENCE_BOTTLE, "Tier 1 Base Chance", t1.baseChancePercent,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.baseChancePercent += delta),
                "Base roll probability per director tick");
        idx = addDoubleStep(container, idx, Items.ANVIL, "Post-Scare Weight Mult", t1.postScareWeightMultiplier, 0.25, 0.5, 5.0,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.postScareWeightMultiplier += delta),
                "Weight boost following high-intensity events");

        idx = addBreaker(container, idx, Items.BED.red(), "Breaker 1: Full-Hunger Bed Break", t1.fullHungerBedBreak,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.fullHungerBedBreak.enabled = !cfg.tier1.fullHungerBedBreak.enabled;
                    cfg.tier1.fullHungerBedBreak.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.WOOL.white(), "Breaker 2: Dank Sheep", t1.dankSheep,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.dankSheep.enabled = !cfg.tier1.dankSheep.enabled;
                    cfg.tier1.dankSheep.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.NOTE_BLOCK, "Breaker 3: Ambient Sound Sting", t1.ambientSoundSting,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.ambientSoundSting.enabled = !cfg.tier1.ambientSoundSting.enabled;
                    cfg.tier1.ambientSoundSting.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.TORCH, "Breaker 4: Torch Extinguish", t1.torchExtinguish,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.torchExtinguish.enabled = !cfg.tier1.torchExtinguish.enabled;
                    cfg.tier1.torchExtinguish.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.OAK_DOOR, "Breaker 5: Door Creak", t1.doorCreak,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.doorCreak.enabled = !cfg.tier1.doorCreak.enabled;
                    cfg.tier1.doorCreak.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.IRON_PICKAXE, "Breaker 6: Distant Mining Echo", t1.distantMiningEcho,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.distantMiningEcho.enabled = !cfg.tier1.distantMiningEcho.enabled;
                    cfg.tier1.distantMiningEcho.chancePercent += delta;
                }));
        idx = addBreaker(container, idx, Items.COAL, "Breaker 7: Shadow Flicker", t1.shadowFlicker,
                (toggle, delta) -> settingsManager.mutateAndSave(cfg -> {
                    if (toggle) cfg.tier1.shadowFlicker.enabled = !cfg.tier1.shadowFlicker.enabled;
                    cfg.tier1.shadowFlicker.chancePercent += delta;
                }));

        idx = addBool(container, idx, Items.REDSTONE_BLOCK, "Blood Moon Enabled", t1.bloodMoonEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier1.bloodMoonEnabled = !cfg.tier1.bloodMoonEnabled),
                "Enables 2x hostile mob Blood Moon nights");
        idx = addPercent(container, idx, Items.DYE.red(), "Blood Moon Chance", t1.bloodMoonChancePercent,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.bloodMoonChancePercent += delta),
                "Nightly Blood Moon chance");
        idx = addDoubleStep(container, idx, Items.ZOMBIE_HEAD, "Blood Moon Mob Multiplier", t1.bloodMoonMobMultiplier, 0.25, 1.0, 5.0,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.bloodMoonMobMultiplier += delta),
                "Hostile mob spawn multiplier on Blood Moon");

        idx = addBool(container, idx, Items.ENDER_EYE, "Dual Moon Enabled", t1.dualMoonEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier1.dualMoonEnabled = !cfg.tier1.dualMoonEnabled),
                "Enables Dual Moon sky event");
        idx = addPercent(container, idx, Items.AMETHYST_SHARD, "Dual Moon Chance", t1.dualMoonChancePercent,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.dualMoonChancePercent += delta),
                "Nightly Dual Moon chance");
        idx = addDoubleStep(container, idx, Items.SPYGLASS, "Dual Moon Sighting Mult", t1.dualMoonSightingMultiplier, 0.25, 1.0, 5.0,
                delta -> settingsManager.mutateAndSave(cfg -> cfg.tier1.dualMoonSightingMultiplier += delta),
                "Sighting rate multiplier during Dual Moon");

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.FIRE_CHARGE)
                        .name("Trigger Blood Moon Now", ChatFormatting.RED, true)
                        .line("Active Moon: " + worldState.getActiveMoon().getDisplayName(), ChatFormatting.GRAY)
                        .build(),
                click -> {
                    DirectorTriggerRegistry.TriggerResult res = triggerRegistry.execute(
                            DirectorTriggerRegistry.TriggerId.BLOOD_MOON, server, null, worldState, settingsManager);
                    return ClickOutcome.refreshWithMessage(msg(res.message(), ChatFormatting.RED));
                });

        bind(container, CONTENT_SLOTS[idx], AdminGuiItemBuilder.of(Items.MAGMA_CREAM)
                        .name("Trigger Dual Moon Now", ChatFormatting.LIGHT_PURPLE, true)
                        .line("Active Moon: " + worldState.getActiveMoon().getDisplayName(), ChatFormatting.GRAY)
                        .build(),
                click -> {
                    DirectorTriggerRegistry.TriggerResult res = triggerRegistry.execute(
                            DirectorTriggerRegistry.TriggerId.DUAL_MOON, server, null, worldState, settingsManager);
                    return ClickOutcome.refreshWithMessage(msg(res.message(), ChatFormatting.LIGHT_PURPLE));
                });
    }

    private void renderCat3Tier2Paranoia(SimpleContainer container) {
        SigmaSettings.Tier2ParanoiaSettings t2 = settingsManager.get().tier2;
        int idx = 0;

        idx = addBool(container, idx, Items.LEVER, "Tier 2 Enabled", t2.enabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier2.enabled = !cfg.tier2.enabled),
                "Master switch for Tier 2 sightings & paranoia");
        idx = addPercent(container, idx, Items.WITHER_SKELETON_SKULL, "Stalking Sighting Chance", t2.stalkSightingChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.stalkSightingChancePercent += d), "Classic From-The-Fog sighting");
        idx = addPercent(container, idx, Items.SPYGLASS, "Long-Range Proxy Chance", t2.longRangeSightingChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.longRangeSightingChancePercent += d), "Extended-distance client proxy");
        idx = addPercent(container, idx, Items.CARVED_PUMPKIN, "Group Stalker Chance", t2.groupStalkerChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.groupStalkerChancePercent += d), "Visible to friends behind target");
        idx = addPercent(container, idx, Items.STONE_PICKAXE, "2x2 Tunnel Chance", t2.twoByTwoTunnelChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.twoByTwoTunnelChancePercent += d), "Server-side 2x2 mine tunnel");
        idx = addPercent(container, idx, Items.REDSTONE_TORCH, "Redstone Torch Chance", t2.redstoneTorchChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.redstoneTorchChancePercent += d), "Ominous redstone torch placement");
        idx = addPercent(container, idx, Items.STRIPPED_OAK_LOG, "Stripped Tree Chance", t2.strippedTreeChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.strippedTreeChancePercent += d), "Leafless stripped tree anomaly");
        idx = addPercent(container, idx, Items.PAINTING, "Painting Swap Chance", t2.paintingSwapChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.paintingSwapChancePercent += d), "Swaps nearby paintings");
        idx = addPercent(container, idx, Items.CHEST, "Door/Chest Tamper Chance", t2.doorChestTamperChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.doorChestTamperChancePercent += d), "Opens/closes doors & chests");
        idx = addPercent(container, idx, Items.SOUL_TORCH, "Flickering Torch Chance", t2.flickeringTorchChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.flickeringTorchChancePercent += d), "Toggles nearby torches");
        idx = addPercent(container, idx, Items.LEATHER_BOOTS, "Phantom Footsteps Chance", t2.phantomFootstepsChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.phantomFootstepsChancePercent += d), "Approaching footstep cue");
        idx = addPercent(container, idx, Items.OAK_SIGN, "Phantom Sign/Torch Chance", t2.phantomSignTorchChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.phantomSignTorchChancePercent += d), "Client-only real-name signs");
        idx = addPercent(container, idx, Items.PAPER, "Fake Whisper/Leave Chance", t2.fakeWhisperLeaveChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.fakeWhisperLeaveChancePercent += d), "Asymmetric fake chat cues");
        idx = addPercent(container, idx, Items.PLAYER_HEAD, "Twisted-Neck Stare Chance", t2.twistedNeckStareChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.twistedNeckStareChancePercent += d), "Client-only twisted head stare");
        idx = addBool(container, idx, Items.BARRIER, "Stare-Into-Disconnect Enabled", t2.stareIntoRealDisconnectEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier2.stareIntoRealDisconnectEnabled = !cfg.tier2.stareIntoRealDisconnectEnabled),
                "Enables real Timed Out server kick");
        addPercent(container, idx, Items.ENDER_CHEST, "Stare-Into-Disconnect Chance", t2.stareIntoRealDisconnectChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier2.stareIntoRealDisconnectChancePercent += d), "Probability of real Timed Out kick");
    }

    private void renderCat4Tier3Chases(SimpleContainer container) {
        SigmaSettings.Tier3ChasePunishSettings t3 = settingsManager.get().tier3;
        int idx = 0;

        idx = addBool(container, idx, Items.LEVER, "Tier 3 Chases Enabled", t3.enabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.enabled = !cfg.tier3.enabled),
                "Master switch for Tier 3 chases & punishments");
        idx = addPercent(container, idx, Items.DIAMOND_SWORD, "Signature Chase Chance", t3.signatureChaseChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier3.signatureChaseChancePercent += d),
                "Chance of glitched Herobrine chase");
        idx = addDoubleStep(container, idx, Items.SUGAR, "Gaze-Only Speed Mult", t3.chaseGazeSpeedMultiplier, 0.1, 1.0, 4.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier3.chaseGazeSpeedMultiplier += d),
                "Speed multiplier while victim looks at entity");
        idx = addBool(container, idx, Items.DYE.gray(), "Silent SVC Chase Mute", t3.chaseSilentSvcMuteEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.chaseSilentSvcMuteEnabled = !cfg.tier3.chaseSilentSvcMuteEnabled),
                "Cancels victim SVC packets silently during chase");
        idx = addBool(container, idx, Items.JUKEBOX, "Dissolve SVC Groups On Chase", t3.chaseDissolveSvcGroups,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.chaseDissolveSvcGroups = !cfg.tier3.chaseDissolveSvcGroups),
                "Optional SVC group lock during chase/finale");
        idx = addBool(container, idx, Items.GLASS, "0.4s Witness Vanish Rule", t3.chaseWitnessVanishEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.chaseWitnessVanishEnabled = !cfg.tier3.chaseWitnessVanishEnabled),
                "Glitch-freeze & vanish when witnessed by another player");
        idx = addIntStep(container, idx, Items.IRON_BARS, "Anti-Cheese Timeout (sec)", t3.chaseAntiCheeseSeconds, 2, 2, 120,
                d -> settingsManager.mutateAndSave(cfg -> cfg.tier3.chaseAntiCheeseSeconds += d),
                "Triggers 'Thought you could get away?' on box-in/relog");
        idx = addBool(container, idx, Items.DARK_OAK_DOOR, "Oak Door Dimension Enabled", t3.oakDoorDimensionEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.oakDoorDimensionEnabled = !cfg.tier3.oakDoorDimensionEnabled),
                "Enables sigma_optimisation:void_plane sequence");
        idx = addBool(container, idx, Items.NETHERITE_SWORD, "Punishment: Chase Kill", t3.punishmentChaseKillEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.punishmentChaseKillEnabled = !cfg.tier3.punishmentChaseKillEnabled),
                "Allows instant dare-punishment chase");
        idx = addBool(container, idx, Items.LIGHTNING_ROD.weathering().unaffected(), "Punishment: Sky Strike", t3.punishmentSkyStrikeEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.punishmentSkyStrikeEnabled = !cfg.tier3.punishmentSkyStrikeEnabled),
                "Allows sky-fling & lightning punishment");
        addBool(container, idx, Items.OAK_DOOR, "Punishment: Forced Game Exit", t3.punishmentForcedGameCloseEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.tier3.punishmentForcedGameCloseEnabled = !cfg.tier3.punishmentForcedGameCloseEnabled),
                "Allows 'you failed' exit -> distorted Mutation");
    }

    private void renderCat5Act3Act4(SimpleContainer container) {
        SigmaSettings.EndgameSettings e = settingsManager.get().endgame;
        int idx = 0;

        idx = addBool(container, idx, Items.CRYING_OBSIDIAN, "Act 3 Corruption Enabled", e.act3CorruptionEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.act3CorruptionEnabled = !cfg.endgame.act3CorruptionEnabled),
                "Enables Act 3 corruption effects");
        idx = addBool(container, idx, Items.BEDROCK, "Noclip Void-Fall Enabled", e.noclipVoidFallEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.noclipVoidFallEnabled = !cfg.endgame.noclipVoidFallEnabled),
                "Safe anti-fly-kick void-fall horror");
        idx = addPercent(container, idx, Items.CHORUS_FRUIT, "Noclip Void-Fall Chance", e.noclipVoidFallChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.endgame.noclipVoidFallChancePercent += d),
                "Probability of safe noclip fall in Act 3");
        idx = addDoubleStep(container, idx, Items.GOLDEN_APPLE, "Noclip Min Health (Hearts)", e.noclipMinHealthHearts, 0.5, 2.0, 20.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.endgame.noclipMinHealthHearts += d),
                "Hard floor >= 2.0 hearts (4.0 HP)");
        idx = addBool(container, idx, Items.COMPASS, "Camera Roll Enabled", e.cameraRollEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.cameraRollEnabled = !cfg.endgame.cameraRollEnabled),
                "Subtle tilted horizon in Act 3");
        idx = addBool(container, idx, Items.ITEM_FRAME, "Item Texture Swap Enabled", e.itemTextureSwapEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.itemTextureSwapEnabled = !cfg.endgame.itemTextureSwapEnabled),
                "Client-side atlas glitch seed");
        idx = addBool(container, idx, Items.MAGMA_BLOCK, "Deep-Fry Shader Enabled", e.deepFryShaderEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.deepFryShaderEnabled = !cfg.endgame.deepFryShaderEnabled),
                "Iris-compatible Metal #version 150 post pass");
        idx = addDoubleStep(container, idx, Items.GLOWSTONE_DUST, "Deep-Fry Max Intensity", e.deepFryMaxIntensity, 0.05, 0.0, 1.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.endgame.deepFryMaxIntensity += d),
                "Maximum shader intensity [0.0..1.0]");
        idx = addBool(container, idx, Items.BEACON, "Act 4 Shrine Finale Enabled", e.act4ShrineEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.act4ShrineEnabled = !cfg.endgame.act4ShrineEnabled),
                "Enables keepsake shrine Dual Blood Moon");
        idx = addBool(container, idx, Items.ECHO_SHARD, "Epilogue Whisper Enabled", e.act4EpilogueWhisperEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.endgame.act4EpilogueWhisperEnabled = !cfg.endgame.act4EpilogueWhisperEnabled),
                "Post-banishment final whisper");
        addIntStep(container, idx, Items.CLOCK, "Epilogue Delay (sec)", e.act4EpilogueDelaySeconds, 30, 10, 3600,
                d -> settingsManager.mutateAndSave(cfg -> cfg.endgame.act4EpilogueDelaySeconds += d),
                "Seconds after banishment (~180s = 3 min)");
    }

    private void renderCat6VoiceAiMac(SimpleContainer container) {
        SigmaSettings.VoiceAiMacSettings m = settingsManager.get().integration;
        int idx = 0;

        idx = addBool(container, idx, Items.SCULK_SHRIEKER, "SVC Voice Pipeline Enabled", m.voicePipelineEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.voicePipelineEnabled = !cfg.integration.voicePipelineEnabled),
                "Enables SVC packet capture queue -> sidecar");
        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.LIGHTNING_ROD.weathering().unaffected())
                        .name("Sidecar WebSocket URL", ChatFormatting.AQUA, true)
                        .line(m.sidecarWebsocketUrl, ChatFormatting.WHITE)
                        .line("Edit sidecarWebsocketUrl in settings.json & reload", ChatFormatting.GRAY)
                        .build(),
                click -> ClickOutcome.refreshWithMessage(msg("Sidecar URL: " + m.sidecarWebsocketUrl, ChatFormatting.AQUA)));
        idx = addBool(container, idx, Items.OBSERVER, "AI Director (agy) Enabled", m.aiDirectorEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.aiDirectorEnabled = !cfg.integration.aiDirectorEnabled),
                "Uses Proxmox agy orchestrator with deterministic fallback");
        idx = addIntStep(container, idx, Items.CLOCK, "AI Wake Interval (sec)", m.aiWakeIntervalSeconds, 30, 15, 1800,
                d -> settingsManager.mutateAndSave(cfg -> cfg.integration.aiWakeIntervalSeconds += d),
                "Routine Director wake cadence");
        idx = addDoubleStep(container, idx, Items.BOOK, "STT Confidence Min LogProb", m.sttConfidenceThreshold, 0.05, -5.0, 0.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.integration.sttConfidenceThreshold += d),
                "Minimum Whisper avg_logprob for triggers");
        idx = addDoubleStep(container, idx, Items.FEATHER, "STT Max No-Speech Prob", m.sttNoSpeechThreshold, 0.05, 0.0, 1.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.integration.sttNoSpeechThreshold += d),
                "Maximum allowed no_speech_prob");
        idx = addBool(container, idx, Items.PARROT_SPAWN_EGG, "Voice Mimicry Enabled", m.voiceMimicryEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.voiceMimicryEnabled = !cfg.integration.voiceMimicryEnabled),
                "Spatial LocationalAudioChannel clip replay");
        idx = addPercent(container, idx, Items.NOTE_BLOCK, "Voice Mimicry Chance", m.voiceMimicryChancePercent,
                d -> settingsManager.mutateAndSave(cfg -> cfg.integration.voiceMimicryChancePercent += d),
                "Mimicry injection probability");
        idx = addBool(container, idx, Items.LANTERN, "macOS Native Bridge Enabled", m.macBridgeEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.macBridgeEnabled = !cfg.integration.macBridgeEnabled),
                "Java 25 FFM DisplayServices & CoreAudio");
        idx = addBool(container, idx, Items.GLOWSTONE, "macOS Brightness Control", m.macBrightnessControlEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.macBrightnessControlEnabled = !cfg.integration.macBrightnessControlEnabled),
                "Allow brightness pulses & darkening");
        idx = addBool(container, idx, Items.BELL, "macOS Safe Volume Dip", m.macVolumeDipEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.macVolumeDipEnabled = !cfg.integration.macVolumeDipEnabled),
                "Downward-only output volume dipping");
        idx = addBool(container, idx, Items.NAME_TAG, "macOS Window Title", m.macWindowTitleEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.macWindowTitleEnabled = !cfg.integration.macWindowTitleEnabled),
                "Allow client window title updates");
        idx = addBool(container, idx, Items.GOAT_HORN, "macOS Whisper TTS", m.macWhisperTtsEnabled,
                () -> settingsManager.mutateAndSave(cfg -> cfg.integration.macWhisperTtsEnabled = !cfg.integration.macWhisperTtsEnabled),
                "Allow post-exit 'say -v Whisper'");
        idx = addDoubleStep(container, idx, Items.JUKEBOX, "Sawtooth Ceiling (dBFS <= -6)", m.sawtoothMaxDbfs, 1.0, -60.0, -6.0,
                d -> settingsManager.mutateAndSave(cfg -> cfg.integration.sawtoothMaxDbfs += d),
                "Hard safety cap: never exceeds -6.0 dBFS");

        SigmaVoicechatPlugin.Stats svcStats = SigmaVoicechatPlugin.getInstance().getStats();
        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.SCULK_SENSOR)
                        .name("SVC Pipeline Live Status", svcStats.apiReady() ? ChatFormatting.GREEN : ChatFormatting.YELLOW, true)
                        .line("API Ready: " + yesNo(svcStats.apiReady()), ChatFormatting.AQUA)
                        .line("Queue: " + svcStats.queueDepth() + "/" + SigmaVoicechatPlugin.CAPTURE_QUEUE_CAPACITY, ChatFormatting.GRAY)
                        .line("Captured: " + svcStats.capturedPackets() + " | Dropped: " + svcStats.droppedPackets(), ChatFormatting.GRAY)
                        .line("Muted Speakers: " + svcStats.mutedCount() + " | Cancelled: " + svcStats.cancelledPackets(), ChatFormatting.GRAY)
                        .build(),
                click -> ClickOutcome.refresh());

        AiDirectorCoordinator.StatusSnapshot aiStatus = AiDirectorCoordinator.getInstance().getStatusSnapshot();
        bind(container, CONTENT_SLOTS[idx], AdminGuiItemBuilder.of(Items.OBSERVER)
                        .name("AI Director Sidecar Status", aiStatus.connected() ? ChatFormatting.GREEN : ChatFormatting.YELLOW, true)
                        .line("Connected: " + yesNo(aiStatus.connected()) + " | Running: " + yesNo(aiStatus.clientRunning()), ChatFormatting.AQUA)
                        .line("Tier: " + aiStatus.activeTier().getDisplayName(), ChatFormatting.LIGHT_PURPLE)
                        .line("Model: " + (aiStatus.activeModel().isBlank() ? "deterministic-java" : aiStatus.activeModel()), ChatFormatting.GRAY)
                        .line("STT: " + aiStatus.sttBackend() + " (ready=" + yesNo(aiStatus.sttReady())
                                + String.format(Locale.ROOT, ", %.1fms", aiStatus.lastSttMs()) + ")", ChatFormatting.GRAY)
                        .line("Mimicry Clips: " + aiStatus.mimicryTotalClips()
                                + " across " + aiStatus.mimicryBufferedSpeakers() + " speaker(s)", ChatFormatting.GRAY)
                        .line(server != null ? "Click to wake Director now" : "Click to refresh", ChatFormatting.YELLOW)
                        .glint(aiStatus.connected())
                        .build(),
                click -> {
                    if (server != null) {
                        String outcome = AiDirectorCoordinator.getInstance().triggerDirectorWake(server, "manual_gui", "", false);
                        return ClickOutcome.refreshWithMessage(msg(outcome, ChatFormatting.AQUA));
                    }
                    return ClickOutcome.refresh();
                });
    }

    private void renderCat7Dossiers(SimpleContainer container) {
        bind(container, CONTENT_SLOTS[0], AdminGuiItemBuilder.of(Items.WRITABLE_BOOK)
                        .name("+ Pre-Seed Day-1 Player", ChatFormatting.GREEN, true)
                        .line("Adds a player real name before they join", ChatFormatting.GRAY)
                        .line("Click to suggest /sigma dossier preseed in chat", ChatFormatting.AQUA)
                        .build(),
                click -> {
                    Component prompt = Component.literal("[SigmaOptimisation] Click to pre-seed a player: ")
                            .withStyle(ChatFormatting.YELLOW)
                            .append(Component.literal("/sigma dossier preseed <username> <realName>")
                                    .withStyle(s -> s.withColor(ChatFormatting.AQUA)
                                            .withUnderlined(true)
                                            .withClickEvent(new ClickEvent.SuggestCommand("/sigma dossier preseed "))));
                    return new ClickOutcome(true, false, prompt);
                });

        List<PlayerDossier> all = playerRegistry.getAllDossiers();
        int perPage = CONTENT_SLOTS.length - 1; // 27 player slots
        maxPageIndex = all.isEmpty() ? 0 : (all.size() - 1) / perPage;
        if (pageIndex > maxPageIndex) {
            pageIndex = maxPageIndex;
        }

        int start = pageIndex * perPage;
        int end = Math.min(all.size(), start + perPage);
        Set<UUID> online = getOnlineUuids();

        for (int i = start; i < end; i++) {
            PlayerDossier dossier = all.get(i);
            int slot = CONTENT_SLOTS[1 + (i - start)];
            UUID uuid = PlayerRegistry.tryParseUuid(dossier.uuid);
            boolean isOnline = uuid != null && online.contains(uuid);
            String title = (dossier.username != null && !dossier.username.isBlank()
                    ? dossier.username
                    : dossier.getPrimaryKey())
                    + (dossier.realName != null && !dossier.realName.isBlank() ? " (" + dossier.realName + ")" : "");

            AdminGuiItemBuilder builder = AdminGuiItemBuilder.ofHead(uuid, dossier.username)
                    .name(title, isOnline ? ChatFormatting.GREEN : ChatFormatting.WHITE, true)
                    .line("Status: " + (isOnline ? "ONLINE" : "OFFLINE")
                            + (uuid == null ? " [Pre-Seeded]" : ""), isOnline ? ChatFormatting.GREEN : ChatFormatting.GRAY)
                    .line("Nicknames: " + (dossier.nicknames.isEmpty() ? "None" : String.join(", ", dossier.nicknames)), ChatFormatting.AQUA)
                    .line("Exempt: " + yesNo(dossier.exempt) + " | Jumpscared: " + yesNo(dossier.jumpscared), ChatFormatting.YELLOW)
                    .line("ForceAct2: " + yesNo(dossier.forceCompleteAct2) + " | Keepsake: " + yesNo(dossier.keepsakeCollected), ChatFormatting.LIGHT_PURPLE)
                    .line("Playtime: " + (dossier.totalPlaytimeSeconds / 60L) + "m | Paranoia: " + dossier.paranoiaScore
                            + " | Dares: " + dossier.dareCount, ChatFormatting.GRAY)
                    .line("Click to edit Dossier", ChatFormatting.GOLD)
                    .glint(dossier.jumpscared || dossier.keepsakeCollected);

            String primaryKey = dossier.getPrimaryKey();
            bind(container, slot, builder.build(), click -> {
                selectedPlayerKey = primaryKey;
                setPage(AdminGuiPage.CAT7_DOSSIER_DETAIL);
                return ClickOutcome.refresh();
            });
        }
    }

    private void renderCat7DossierDetail(SimpleContainer container) {
        Optional<PlayerDossier> opt = playerRegistry.findByKeyOrName(selectedPlayerKey);
        if (opt.isEmpty()) {
            bind(container, CONTENT_SLOTS[0], AdminGuiItemBuilder.of(Items.BARRIER)
                            .name("No Player Selected", ChatFormatting.RED, true)
                            .line("Click to return to Player Dossiers", ChatFormatting.GRAY)
                            .build(),
                    click -> {
                        setPage(AdminGuiPage.CAT7_PLAYER_DOSSIERS);
                        return ClickOutcome.refresh();
                    });
            return;
        }

        PlayerDossier d = opt.get();
        String key = d.getPrimaryKey();
        UUID uuid = PlayerRegistry.tryParseUuid(d.uuid);
        boolean muted = uuid != null && SigmaVoicechatPlugin.getInstance().isSpeakerMuted(uuid);
        int idx = 0;

        String telemetrySummary = d.lastTelemetry == null
                ? "None received"
                : String.format(Locale.ROOT, "%02d:%02d | batt=%d%% | mac=%s ffm=%s",
                d.lastTelemetry.localHour, d.lastTelemetry.localMinute,
                d.lastTelemetry.batteryPercent, d.lastTelemetry.macOs, d.lastTelemetry.ffmAvailable);

        container.setItem(CONTENT_SLOTS[idx++], AdminGuiItemBuilder.ofHead(uuid, d.username)
                .name(d.getEffectiveDisplayName(), ChatFormatting.GOLD, true)
                .line("Username: " + (d.username.isBlank() ? "<pending join>" : d.username), ChatFormatting.GRAY)
                .line("Real Name: " + (d.realName.isBlank() ? "<unset>" : d.realName), ChatFormatting.AQUA)
                .line("Nicknames: " + (d.nicknames.isEmpty() ? "None" : String.join(", ", d.nicknames)), ChatFormatting.AQUA)
                .line("Telemetry: " + telemetrySummary, ChatFormatting.DARK_GRAY)
                .line("Notes (" + d.notes.size() + "): " + (d.notes.isEmpty() ? "None" : d.notes.get(d.notes.size() - 1)), ChatFormatting.GRAY)
                .build());

        idx = addBool(container, idx, Items.SHIELD, "Exempt From Horror", d.exempt,
                () -> playerRegistry.setExempt(key, !d.exempt),
                "Excludes player from chases, gates, and punishments");
        idx = addBool(container, idx, Items.SKELETON_SKULL, "Jumpscared (Act 2 Gate)", d.jumpscared,
                () -> playerRegistry.setJumpscared(key, !d.jumpscared),
                "Marks player as having completed their Signature Chase");
        idx = addBool(container, idx, Items.TRIPWIRE_HOOK, "Force Complete Act 2", d.forceCompleteAct2,
                () -> playerRegistry.setForceCompleteAct2(key, !d.forceCompleteAct2),
                "OP override counting player as complete for Act 2 -> 3");
        idx = addBool(container, idx, Items.SOUL_LANTERN, "Keepsake Collected (Act 4)", d.keepsakeCollected,
                () -> playerRegistry.setKeepsakeCollected(key, !d.keepsakeCollected),
                "Marks personal Cursed Keepsake as gathered");

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(muted ? Items.REDSTONE_BLOCK : Items.NOTE_BLOCK)
                        .name("SVC Silent Voice Mute: " + yesNo(muted), muted ? ChatFormatting.RED : ChatFormatting.GREEN, true)
                        .line(uuid == null ? "Player must join once for UUID mute" : "Click to toggle server-side SVC mute", ChatFormatting.GRAY)
                        .glint(muted)
                        .build(),
                click -> {
                    if (uuid == null) {
                        return ClickOutcome.refreshWithMessage(msg("Cannot SVC-mute pre-seeded player without UUID.", ChatFormatting.RED));
                    }
                    SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, !muted);
                    return ClickOutcome.refreshWithMessage(msg("SVC mute for " + d.getEffectiveDisplayName() + " = " + !muted, ChatFormatting.YELLOW));
                });

        idx = addIntStep(container, idx, Items.FERMENTED_SPIDER_EYE, "Paranoia Score", d.paranoiaScore, 10, 0, 100,
                delta -> playerRegistry.adjustParanoia(key, delta),
                "Internal paranoia weight [0..100]");
        idx = addIntStep(container, idx, Items.IRON_SWORD, "Dare / Provocation Count", d.dareCount, 1, 0, 999,
                delta -> playerRegistry.adjustDareCount(key, delta),
                "Number of dares / trash-talk provocations");

        String cmdTarget = (d.username != null && !d.username.isBlank()) ? d.username : key;
        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.NAME_TAG)
                        .name("Set Real Name", ChatFormatting.AQUA, true)
                        .line("Current: " + (d.realName.isBlank() ? "<unset>" : d.realName), ChatFormatting.WHITE)
                        .line("Click to suggest /sigma dossier setname", ChatFormatting.GRAY)
                        .build(),
                click -> new ClickOutcome(true, false,
                        suggestMessage("Set real name: ", "/sigma dossier setname " + cmdTarget + " ")));

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.BOOK)
                        .name("Add Nickname", ChatFormatting.AQUA, true)
                        .line("Click to suggest /sigma dossier addnick", ChatFormatting.GRAY)
                        .build(),
                click -> new ClickOutcome(true, false,
                        suggestMessage("Add nickname: ", "/sigma dossier addnick " + cmdTarget + " ")));

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.PAPER)
                        .name("Append Dossier Note", ChatFormatting.YELLOW, true)
                        .line("Click to suggest /sigma dossier note", ChatFormatting.GRAY)
                        .build(),
                click -> new ClickOutcome(true, false,
                        suggestMessage("Add note: ", "/sigma dossier note " + cmdTarget + " ")));

        bind(container, CONTENT_SLOTS[idx++], AdminGuiItemBuilder.of(Items.FLINT_AND_STEEL)
                        .name("Clear Dossier Notes", ChatFormatting.RED, true)
                        .line("Shift-Click to clear all " + d.notes.size() + " note(s)", ChatFormatting.GRAY)
                        .build(),
                click -> {
                    if (!click.isShift()) {
                        return ClickOutcome.refreshWithMessage(msg("Shift-Click to confirm clearing dossier notes.", ChatFormatting.RED));
                    }
                    playerRegistry.clearNotes(key);
                    return ClickOutcome.refreshWithMessage(msg("Cleared notes for " + d.getEffectiveDisplayName(), ChatFormatting.YELLOW));
                });

        bind(container, CONTENT_SLOTS[idx], AdminGuiItemBuilder.of(Items.BLAZE_POWDER)
                        .name("Live Triggers For This Player", ChatFormatting.GOLD, true)
                        .line("Opens Category 7C targeting " + d.getEffectiveDisplayName(), ChatFormatting.GRAY)
                        .build(),
                click -> {
                    if (uuid != null) {
                        liveTriggerTargetUuid = uuid;
                    }
                    setPage(AdminGuiPage.CAT7_LIVE_TRIGGERS);
                    return ClickOutcome.refresh();
                });
    }

    private void renderCat7LiveTriggers(SimpleContainer container) {
        List<ServerPlayer> onlinePlayers = server != null ? server.getPlayerList().getPlayers() : List.of();
        ServerPlayer resolvedTarget = resolveLiveTriggerTarget(onlinePlayers);

        String targetLabel = resolvedTarget != null
                ? resolvedTarget.getName().getString()
                : (onlinePlayers.isEmpty() ? "<No Online Players>" : onlinePlayers.get(0).getName().getString());

        bind(container, CONTENT_SLOTS[0], AdminGuiItemBuilder.ofHead(
                        resolvedTarget != null ? resolvedTarget.getUUID() : null,
                        resolvedTarget != null ? resolvedTarget.getName().getString() : null)
                        .name("Target Player: " + targetLabel, ChatFormatting.GREEN, true)
                        .line("Online players: " + onlinePlayers.size(), ChatFormatting.GRAY)
                        .line("Click to cycle target player", ChatFormatting.AQUA)
                        .build(),
                click -> {
                    if (onlinePlayers.isEmpty()) {
                        liveTriggerTargetUuid = null;
                        return ClickOutcome.refreshWithMessage(msg("No online players to target.", ChatFormatting.YELLOW));
                    }
                    int curr = -1;
                    for (int i = 0; i < onlinePlayers.size(); i++) {
                        if (onlinePlayers.get(i).getUUID().equals(liveTriggerTargetUuid)) {
                            curr = i;
                            break;
                        }
                    }
                    int next = click.isRight()
                            ? (curr <= 0 ? onlinePlayers.size() - 1 : curr - 1)
                            : (curr + 1) % onlinePlayers.size();
                    liveTriggerTargetUuid = onlinePlayers.get(next).getUUID();
                    return ClickOutcome.refresh();
                });

        DirectorTriggerRegistry.TriggerId[] triggers = DirectorTriggerRegistry.TriggerId.values();
        int perPage = CONTENT_SLOTS.length - 1; // 27 triggers per page
        maxPageIndex = Math.max(0, (triggers.length - 1) / perPage);
        if (pageIndex > maxPageIndex) {
            pageIndex = maxPageIndex;
        }

        int start = pageIndex * perPage;
        int end = Math.min(triggers.length, start + perPage);
        for (int i = start; i < end; i++) {
            DirectorTriggerRegistry.TriggerId trigger = triggers[i];
            int slot = CONTENT_SLOTS[1 + (i - start)];
            Item icon = iconForTriggerCategory(trigger.getCategory());
            bind(container, slot, AdminGuiItemBuilder.of(icon)
                            .name(trigger.getDisplayName(), ChatFormatting.GOLD, true)
                            .line("Category: " + trigger.getCategory().getLabel(), ChatFormatting.AQUA)
                            .line("ID: " + trigger.getId(), ChatFormatting.DARK_GRAY)
                            .line("Target: " + (trigger.requiresTargetPlayer() ? targetLabel : "Global"), ChatFormatting.GRAY)
                            .line("Click to trigger now!", ChatFormatting.YELLOW)
                            .build(),
                    click -> {
                        ServerPlayer target = resolveLiveTriggerTarget(
                                server != null ? server.getPlayerList().getPlayers() : List.of()
                        );
                        DirectorTriggerRegistry.TriggerResult result = triggerRegistry.execute(
                                trigger, server, target, worldState, settingsManager
                        );
                        ChatFormatting color = result.executed() ? ChatFormatting.GREEN : ChatFormatting.RED;
                        return ClickOutcome.refreshWithMessage(msg(result.message(), color));
                    });
        }
    }

    private ServerPlayer resolveLiveTriggerTarget(List<ServerPlayer> onlinePlayers) {
        if (onlinePlayers == null || onlinePlayers.isEmpty()) {
            return null;
        }
        if (liveTriggerTargetUuid != null) {
            for (ServerPlayer player : onlinePlayers) {
                if (player.getUUID().equals(liveTriggerTargetUuid)) {
                    return player;
                }
            }
        }
        liveTriggerTargetUuid = onlinePlayers.get(0).getUUID();
        return onlinePlayers.get(0);
    }

    private void bindPageButton(SimpleContainer container, int slot, Item icon, AdminGuiPage page, String summary) {
        bind(container, slot, AdminGuiItemBuilder.of(icon)
                        .name(page.getTitle(), ChatFormatting.GOLD, true)
                        .line(summary, ChatFormatting.GRAY)
                        .line("Click to open", ChatFormatting.YELLOW)
                        .build(),
                click -> {
                    setPage(page);
                    return ClickOutcome.refresh();
                });
    }

    private int addBool(
            SimpleContainer container,
            int contentIndex,
            Item icon,
            String label,
            boolean enabled,
            Runnable toggleAction,
            String description
    ) {
        bind(container, CONTENT_SLOTS[contentIndex], AdminGuiItemBuilder.of(icon)
                        .name(label + ": " + yesNo(enabled), enabled ? ChatFormatting.GREEN : ChatFormatting.RED, true)
                        .line(description, ChatFormatting.GRAY)
                        .line("Click to toggle ON/OFF", ChatFormatting.YELLOW)
                        .glint(enabled)
                        .build(),
                click -> {
                    toggleAction.run();
                    syncClientsIfServerPresent();
                    return ClickOutcome.refresh();
                });
        return contentIndex + 1;
    }

    private int addPercent(
            SimpleContainer container,
            int contentIndex,
            Item icon,
            String label,
            int percent,
            java.util.function.IntConsumer deltaAction,
            String description
    ) {
        bind(container, CONTENT_SLOTS[contentIndex], AdminGuiItemBuilder.of(icon)
                        .name(label + ": " + percent + "%", ChatFormatting.AQUA, true)
                        .line(description, ChatFormatting.GRAY)
                        .line("[Left] +5% | [Right] -5% | [Shift] +/-25%", ChatFormatting.YELLOW)
                        .build(),
                click -> {
                    int step = click.isShift() ? 25 : 5;
                    int delta = click.isRight() ? -step : step;
                    deltaAction.accept(delta);
                    return ClickOutcome.refresh();
                });
        return contentIndex + 1;
    }

    private int addIntStep(
            SimpleContainer container,
            int contentIndex,
            Item icon,
            String label,
            int value,
            int step,
            int min,
            int max,
            java.util.function.IntConsumer deltaAction,
            String description
    ) {
        bind(container, CONTENT_SLOTS[contentIndex], AdminGuiItemBuilder.of(icon)
                        .name(label + ": " + value, ChatFormatting.AQUA, true)
                        .line(description, ChatFormatting.GRAY)
                        .line("[Left] +" + step + " | [Right] -" + step + " | [Shift] x5 (bounds " + min + ".." + max + ")", ChatFormatting.YELLOW)
                        .build(),
                click -> {
                    int mult = click.isShift() ? 5 : 1;
                    int delta = (click.isRight() ? -step : step) * mult;
                    deltaAction.accept(delta);
                    return ClickOutcome.refresh();
                });
        return contentIndex + 1;
    }

    private int addDoubleStep(
            SimpleContainer container,
            int contentIndex,
            Item icon,
            String label,
            double value,
            double step,
            double min,
            double max,
            java.util.function.DoubleConsumer deltaAction,
            String description
    ) {
        bind(container, CONTENT_SLOTS[contentIndex], AdminGuiItemBuilder.of(icon)
                        .name(label + ": " + String.format(Locale.ROOT, "%.2f", value), ChatFormatting.AQUA, true)
                        .line(description, ChatFormatting.GRAY)
                        .line("[Left] +" + step + " | [Right] -" + step + " | [Shift] x2 (bounds "
                                + String.format(Locale.ROOT, "%.1f..%.1f", min, max) + ")", ChatFormatting.YELLOW)
                        .build(),
                click -> {
                    double mult = click.isShift() ? 2.0 : 1.0;
                    double delta = (click.isRight() ? -step : step) * mult;
                    deltaAction.accept(delta);
                    syncClientsIfServerPresent();
                    return ClickOutcome.refresh();
                });
        return contentIndex + 1;
    }

    private int addBreaker(
            SimpleContainer container,
            int contentIndex,
            Item icon,
            String label,
            SigmaSettings.BreakerSetting setting,
            BreakerEditAction editAction
    ) {
        bind(container, CONTENT_SLOTS[contentIndex], AdminGuiItemBuilder.of(icon)
                        .name(label + ": " + yesNo(setting.enabled) + " (" + setting.chancePercent + "%)",
                                setting.enabled ? ChatFormatting.GREEN : ChatFormatting.RED, true)
                        .line("[Left] +5% | [Right] -5% | [Shift-Click] Toggle ON/OFF", ChatFormatting.YELLOW)
                        .glint(setting.enabled)
                        .build(),
                click -> {
                    if (click.isShift()) {
                        editAction.apply(true, 0);
                    } else {
                        editAction.apply(false, click.isRight() ? -5 : 5);
                    }
                    return ClickOutcome.refresh();
                });
        return contentIndex + 1;
    }

    private void bind(SimpleContainer container, int slot, ItemStack stack, SlotHandler handler) {
        container.setItem(slot, stack);
        slotHandlers.put(slot, handler);
    }

    private void syncClientsIfServerPresent() {
        if (server != null) {
            ServerNetworkHandler.broadcastCorruptionState(server, worldState, settingsManager.get());
        }
    }

    private Set<UUID> getOnlineUuids() {
        Set<UUID> set = new HashSet<>();
        if (server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                set.add(player.getUUID());
            }
        }
        return set;
    }

    private ActivePlayerEvaluator.GateEvaluation evaluateAct3Gate() {
        return ActivePlayerEvaluator.evaluateAct3Gate(
                playerRegistry.getAllDossiers(),
                getOnlineUuids(),
                settingsManager.get().core,
                worldState,
                System.currentTimeMillis()
        );
    }

    private ActivePlayerEvaluator.GateEvaluation evaluateAct4Gate() {
        return ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                playerRegistry.getAllDossiers(),
                getOnlineUuids(),
                settingsManager.get().core,
                worldState
        );
    }

    private static Item iconForTriggerCategory(DirectorTriggerRegistry.Category category) {
        return switch (category) {
            case TIER_1 -> Items.TORCH;
            case MOONS -> Items.END_CRYSTAL;
            case TIER_2 -> Items.ENDER_EYE;
            case PARANOIA -> Items.OAK_SIGN;
            case TIER_3 -> Items.NETHERITE_SWORD;
            case ENDGAME_VOICE_MAC -> Items.SCULK_SENSOR;
        };
    }

    private static String yesNo(boolean value) {
        return value ? "ON" : "OFF";
    }

    private static Component msg(String text, ChatFormatting color) {
        return Component.literal("[SigmaOptimisation] " + text).withStyle(color);
    }

    private static Component suggestMessage(String prefix, String command) {
        return Component.literal("[SigmaOptimisation] " + prefix)
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.literal(command).withStyle(s ->
                        s.withColor(ChatFormatting.AQUA)
                                .withUnderlined(true)
                                .withClickEvent(new ClickEvent.SuggestCommand(command))));
    }

    @FunctionalInterface
    private interface SlotHandler {
        ClickOutcome onClick(AdminGuiClick click);
    }

    @FunctionalInterface
    private interface BreakerEditAction {
        void apply(boolean toggleEnabled, int chanceDelta);
    }

    public record ClickOutcome(boolean closeMenu, boolean refreshMenu, Component chatMessage) {
        public static ClickOutcome noop() {
            return new ClickOutcome(false, false, null);
        }

        public static ClickOutcome refresh() {
            return new ClickOutcome(false, true, null);
        }

        public static ClickOutcome close() {
            return new ClickOutcome(true, false, null);
        }

        public static ClickOutcome refreshWithMessage(Component message) {
            return new ClickOutcome(false, true, message);
        }
    }
}
