package com.sigma.optimisation;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.sigma.optimisation.command.SigmaCommands;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.gui.AdminGuiClick;
import com.sigma.optimisation.config.gui.AdminGuiPage;
import com.sigma.optimisation.config.gui.AdminGuiSession;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminGuiAndCommandsTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(VanillaRegistries.createWorldLookup())
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @Test
    void rootCommandsStrictlyHiddenFromNonOperatorsAndVisibleToModerators() throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(SigmaCommands.buildRootCommand("sigma"));
        dispatcher.register(SigmaCommands.buildRootCommand("so"));

        CommandSourceStack nonOp = new CommandSourceStack(
                CommandSource.NULL,
                Vec3.ZERO,
                Vec2.ZERO,
                null,
                PermissionSet.NO_PERMISSIONS,
                Component.literal("player"),
                null
        );
        CommandSourceStack regularAllPerm = new CommandSourceStack(
                CommandSource.NULL,
                Vec3.ZERO,
                Vec2.ZERO,
                null,
                LevelBasedPermissionSet.ALL,
                Component.literal("player_all"),
                null
        );
        CommandSourceStack moderatorOp = new CommandSourceStack(
                CommandSource.NULL,
                Vec3.ZERO,
                Vec2.ZERO,
                null,
                LevelBasedPermissionSet.MODERATOR,
                Component.literal("op"),
                null
        );

        assertFalse(dispatcher.getRoot().getChild("sigma").canUse(nonOp));
        assertFalse(dispatcher.getRoot().getChild("so").canUse(nonOp));
        assertFalse(dispatcher.getRoot().getChild("sigma").canUse(regularAllPerm));
        assertFalse(dispatcher.getRoot().getChild("so").canUse(regularAllPerm));

        assertTrue(dispatcher.getRoot().getChild("sigma").canUse(moderatorOp));
        assertTrue(dispatcher.getRoot().getChild("so").canUse(moderatorOp));

        // Non-ops cannot execute /sigma or /so and get zero subcommand completions
        assertThrows(CommandSyntaxException.class, () -> dispatcher.execute("sigma", nonOp));
        assertThrows(CommandSyntaxException.class, () -> dispatcher.execute("so state", nonOp));
        Suggestions nonOpSub = dispatcher.getCompletionSuggestions(dispatcher.parse("sigma ", nonOp)).get();
        assertTrue(nonOpSub.isEmpty());
        Suggestions opSub = dispatcher.getCompletionSuggestions(dispatcher.parse("sigma ", moderatorOp)).get();
        assertFalse(opSub.isEmpty());
    }

    @Test
    void chestGuiRendersAllTenPagesMutatesSettingsHotReloadsEditsDossiersAndRunsTriggers(@TempDir Path tempDir) throws IOException {
        Path settingsFile = tempDir.resolve("settings.json");
        Path playersFile = tempDir.resolve("players.json");

        SettingsManager settingsManager = new SettingsManager(settingsFile);
        settingsManager.loadOrCreate();
        PlayerRegistry playerRegistry = new PlayerRegistry(playersFile);
        playerRegistry.loadOrCreate();
        playerRegistry.preseed("FriendA", "Alice");
        UUID joinedId = UUID.randomUUID();
        playerRegistry.onPlayerJoin(joinedId, "FriendB", 1_760_000_000_000L);

        WorldHorrorState worldState = new WorldHorrorState();
        AdminGuiSession session = new AdminGuiSession(
                settingsManager,
                playerRegistry,
                worldState,
                DirectorTriggerRegistry.getInstance(),
                null,
                AdminGuiPage.HUB,
                null
        );
        SimpleContainer container = new SimpleContainer(54);

        // Every single page renders cleanly without throwing and populates header + nav bar
        for (AdminGuiPage page : AdminGuiPage.values()) {
            if (page == AdminGuiPage.CAT7_DOSSIER_DETAIL) {
                // Select FriendA first via page 7A click at slot 11
                session.setPage(AdminGuiPage.CAT7_PLAYER_DOSSIERS);
                session.renderInto(container);
                session.handleClick(11, AdminGuiClick.LEFT);
                assertEquals(AdminGuiPage.CAT7_DOSSIER_DETAIL, session.getCurrentPage());
            } else {
                session.setPage(page);
            }
            session.renderInto(container);
            ItemStack status = container.getItem(4);
            assertFalse(status.isEmpty(), "Header summary missing on " + page);
            assertFalse(container.getItem(53).isEmpty(), "Close button missing on " + page);
        }

        // Category 2 edit: Tier 1 Base Chance is slot 11 (index 1 in CONTENT_SLOTS) -> Left click +5%
        session.setPage(AdminGuiPage.CAT2_TIER1_MOONS);
        session.renderInto(container);
        assertEquals(25, settingsManager.get().tier1.baseChancePercent);
        session.handleClick(11, AdminGuiClick.LEFT);
        assertEquals(30, settingsManager.get().tier1.baseChancePercent);
        assertTrue(Files.readString(settingsFile, StandardCharsets.UTF_8).contains("\"baseChancePercent\": 30"));

        // External edit on disk + clicking slot 47 (Hot-Reload) picks up disk value
        String raw = Files.readString(settingsFile, StandardCharsets.UTF_8);
        Files.writeString(settingsFile, raw.replace("\"baseChancePercent\": 30", "\"baseChancePercent\": 55"), StandardCharsets.UTF_8);
        AdminGuiSession.ClickOutcome reloadOutcome = session.handleClick(47, AdminGuiClick.LEFT);
        assertTrue(reloadOutcome.refreshMenu());
        assertEquals(55, settingsManager.get().tier1.baseChancePercent);

        // Category 7 Dossier Detail: toggle Exempt (slot 11) and Jumpscared (slot 12) for FriendA
        session.setPage(AdminGuiPage.CAT7_PLAYER_DOSSIERS);
        session.renderInto(container);
        session.handleClick(11, AdminGuiClick.LEFT); // selects FriendA (sorted before FriendB)
        assertEquals(AdminGuiPage.CAT7_DOSSIER_DETAIL, session.getCurrentPage());
        session.renderInto(container);
        session.handleClick(11, AdminGuiClick.LEFT); // Exempt ON
        session.handleClick(12, AdminGuiClick.LEFT); // Jumpscared ON
        PlayerDossier friendA = playerRegistry.findByUsername("FriendA").orElseThrow();
        assertTrue(friendA.exempt);
        assertTrue(friendA.jumpscared);

        // Category 7C Live Trigger Menu: locate Blood Moon button & click it
        session.setPage(AdminGuiPage.CAT7_LIVE_TRIGGERS);
        session.renderInto(container);
        int bloodMoonSlot = -1;
        for (int s = 0; s < 54; s++) {
            ItemStack item = container.getItem(s);
            Component name = item.get(DataComponents.CUSTOM_NAME);
            if (name != null && name.getString().contains("Trigger Blood Moon")) {
                bloodMoonSlot = s;
                break;
            }
        }
        assertTrue(bloodMoonSlot >= 10, "Blood Moon live trigger button not found");
        AdminGuiSession.ClickOutcome trigOutcome = session.handleClick(bloodMoonSlot, AdminGuiClick.LEFT);
        assertNotNull(trigOutcome.chatMessage());
        assertEquals(MoonMode.BLOOD_MOON, worldState.getActiveMoon());

        // Pagination to Page 2 in Live Trigger Menu reveals remaining triggers
        assertFalse(container.getItem(51).isEmpty());
        session.handleClick(51, AdminGuiClick.LEFT);
        assertEquals(1, session.getPageIndex());
        session.renderInto(container);
        assertFalse(container.getItem(11).isEmpty());
    }
}
