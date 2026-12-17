package com.sigma.optimisation.config.gui;

import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.WorldHorrorState;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.SimpleMenuProvider;

/**
 * Opens the OP-only 54-slot Chest Admin GUI for a moderator/operator player.
 */
public final class SigmaConfigGui {
    private SigmaConfigGui() {
    }

    public static boolean openFor(ServerPlayer player, AdminGuiPage initialPage) {
        if (player == null || !player.permissions().hasPermission(Permissions.COMMANDS_MODERATOR)) {
            return false;
        }
        var server = player.level().getServer();
        WorldHorrorState state = WorldHorrorState.get(server);
        AdminGuiSession session = new AdminGuiSession(
                SettingsManager.getInstance(),
                PlayerRegistry.getInstance(),
                state,
                DirectorTriggerRegistry.getInstance(),
                server,
                initialPage != null ? initialPage : AdminGuiPage.HUB,
                player.getUUID()
        );
        player.openMenu(new SimpleMenuProvider(
                (containerId, inv, p) -> new SigmaAdminChestMenu(containerId, inv, session),
                Component.literal("Sigma Admin Console")
        ));
        return true;
    }
}
