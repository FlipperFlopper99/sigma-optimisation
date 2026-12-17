package com.sigma.optimisation.config.gui;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * OP-only 54-slot ChestMenu wrapper preventing item extraction or inventory transfer.
 */
public final class SigmaAdminChestMenu extends ChestMenu {
    private static final int CHEST_SLOTS = 54;
    private final AdminGuiSession session;

    public SigmaAdminChestMenu(int containerId, Inventory playerInventory, AdminGuiSession session) {
        super(MenuType.GENERIC_9x6, containerId, playerInventory, new SimpleContainer(CHEST_SLOTS), 6);
        this.session = session;
        if (this.getContainer() instanceof SimpleContainer simple) {
            this.session.renderInto(simple);
        }
    }

    public AdminGuiSession getSession() {
        return session;
    }

    @Override
    public boolean stillValid(Player player) {
        if (player instanceof ServerPlayer serverPlayer) {
            return serverPlayer.permissions().hasPermission(Permissions.COMMANDS_MODERATOR);
        }
        return false;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
        return false;
    }

    @Override
    public void clicked(int slotId, int button, ContainerInput containerInput, Player player) {
        setCarried(ItemStack.EMPTY);
        if (!(player instanceof ServerPlayer serverPlayer)
                || !serverPlayer.permissions().hasPermission(Permissions.COMMANDS_MODERATOR)) {
            if (player instanceof ServerPlayer sp) {
                sp.closeContainer();
            }
            return;
        }

        if (slotId >= 0 && slotId < CHEST_SLOTS) {
            AdminGuiClick click = AdminGuiClick.fromContainerInput(button, containerInput);
            AdminGuiSession.ClickOutcome outcome = session.handleClick(slotId, click);
            if (outcome.refreshMenu() && this.getContainer() instanceof SimpleContainer simple) {
                session.renderInto(simple);
            }
            if (outcome.chatMessage() != null) {
                serverPlayer.sendSystemMessage(outcome.chatMessage());
            }
            setCarried(ItemStack.EMPTY);
            broadcastChanges();
            sendAllDataToRemote();
            if (outcome.closeMenu()) {
                serverPlayer.closeContainer();
            }
            return;
        }

        broadcastChanges();
        sendAllDataToRemote();
    }
}
