package com.sigma.optimisation.config.gui;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.ResolvableProfile;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Utility builder for non-italicized 54-slot Chest GUI ItemStacks.
 */
public final class AdminGuiItemBuilder {
    private final ItemStack stack;
    private final List<Component> lore = new ArrayList<>();

    private AdminGuiItemBuilder(Item item) {
        this.stack = new ItemStack(item);
    }

    public static AdminGuiItemBuilder of(Item item) {
        return new AdminGuiItemBuilder(item);
    }

    public static ItemStack filler(Item item) {
        ItemStack pane = new ItemStack(item);
        pane.set(DataComponents.CUSTOM_NAME, Component.literal(" ").withStyle(s -> s.withItalic(false)));
        return pane;
    }

    public static ItemStack playerHead(UUID uuid, String username) {
        ItemStack head = new ItemStack(Items.PLAYER_HEAD);
        if (uuid != null) {
            head.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(uuid));
        } else if (username != null && !username.isBlank()) {
            head.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(username));
        }
        return head;
    }

    public static AdminGuiItemBuilder ofHead(UUID uuid, String username) {
        AdminGuiItemBuilder builder = new AdminGuiItemBuilder(Items.PLAYER_HEAD);
        if (uuid != null) {
            builder.stack.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(uuid));
        } else if (username != null && !username.isBlank()) {
            builder.stack.set(DataComponents.PROFILE, ResolvableProfile.createUnresolved(username));
        }
        return builder;
    }

    public AdminGuiItemBuilder name(String text, ChatFormatting color, boolean bold) {
        MutableComponent comp = Component.literal(text).withStyle(style ->
                style.withItalic(false).withColor(color).withBold(bold)
        );
        stack.set(DataComponents.CUSTOM_NAME, comp);
        return this;
    }

    public AdminGuiItemBuilder line(String text, ChatFormatting color) {
        lore.add(Component.literal(text).withStyle(style ->
                style.withItalic(false).withColor(color)
        ));
        return this;
    }

    public AdminGuiItemBuilder glint(boolean enabled) {
        if (enabled) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        return this;
    }

    public ItemStack build() {
        if (!lore.isEmpty()) {
            stack.set(DataComponents.LORE, new ItemLore(lore));
        }
        return stack;
    }
}
