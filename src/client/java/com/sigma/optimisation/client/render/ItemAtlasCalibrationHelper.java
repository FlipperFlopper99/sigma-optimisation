package com.sigma.optimisation.client.render;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.List;

/**
 * Pure client visual helper for deterministic atlas index permutation when
 * synchronized atlas glitch calibration is active. Never mutates gameplay ItemStacks
 * and strictly preserves custom-named or glint-overridden special items.
 */
public final class ItemAtlasCalibrationHelper {
    private static volatile List<ItemStack> decoyPool;

    private ItemAtlasCalibrationHelper() {
    }

    private static List<ItemStack> getDecoyPool() {
        List<ItemStack> existing = decoyPool;
        if (existing == null) {
            existing = List.of(
                    new ItemStack(Items.BONE),
                    new ItemStack(Items.ROTTEN_FLESH),
                    new ItemStack(Items.SPIDER_EYE),
                    new ItemStack(Items.CHARCOAL),
                    new ItemStack(Items.FERMENTED_SPIDER_EYE),
                    new ItemStack(Items.REDSTONE_TORCH),
                    new ItemStack(Items.SOUL_TORCH),
                    new ItemStack(Items.ENDER_EYE),
                    new ItemStack(Items.CRIMSON_FUNGUS),
                    new ItemStack(Items.FLINT)
            );
            decoyPool = existing;
        }
        return existing;
    }

    public static ItemStack resolveVisualStack(ItemStack original, long atlasSeed, long nowMillis) {
        if (atlasSeed == 0L || original == null || original.isEmpty()) {
            return original;
        }
        // Preserve custom-named rewards, unique items, and GUI buttons verbatim
        if (original.has(DataComponents.CUSTOM_NAME) || original.has(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)) {
            return original;
        }
        Identifier key = BuiltInRegistries.ITEM.getKey(original.getItem());
        long bucket = nowMillis / 4000L;
        long h = splitMix64(atlasSeed ^ (key.toString().hashCode() * 0x9E3779B97F4A7C15L) ^ bucket);
        // Deterministic ~25% item visual swap slice
        if ((Math.floorMod(h, 4L)) != 0L) {
            return original;
        }
        List<ItemStack> pool = getDecoyPool();
        int idx = (int) Math.floorMod(h >>> 8, pool.size());
        ItemStack decoy = pool.get(idx);
        if (decoy.getItem() == original.getItem()) {
            decoy = pool.get((idx + 1) % pool.size());
        }
        return decoy;
    }

    private static long splitMix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
