package com.sigma.optimisation.client.mixin;

import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.ItemAtlasCalibrationHelper;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.util.Util;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Applies client-only visual item atlas permutation during active LUT calibration
 * without touching server inventory state or custom-named items.
 */
@Mixin(ItemModelResolver.class)
public abstract class ItemAtlasCalibrationMixin {
    @Unique
    private static final ThreadLocal<Boolean> SIGMA_SWAPPING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    @ModifyVariable(
            method = "appendItemLayers(Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/entity/ItemOwner;I)V",
            at = @At("HEAD"),
            argsOnly = true,
            ordinal = 0
    )
    private ItemStack sigma$resolveVisualAtlasStack(ItemStack original) {
        if (Boolean.TRUE.equals(SIGMA_SWAPPING.get()) || !ClientCalibrationState.isItemAtlasGlitchActive()) {
            return original;
        }
        SIGMA_SWAPPING.set(Boolean.TRUE);
        try {
            return ItemAtlasCalibrationHelper.resolveVisualStack(
                    original,
                    ClientCalibrationState.getAtlasSeed(),
                    Util.getMillis()
            );
        } finally {
            SIGMA_SWAPPING.set(Boolean.FALSE);
        }
    }
}
