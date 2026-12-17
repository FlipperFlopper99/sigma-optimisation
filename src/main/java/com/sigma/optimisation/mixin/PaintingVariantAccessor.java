package com.sigma.optimisation.mixin;

import net.minecraft.core.Holder;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.decoration.painting.PaintingVariant;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes Painting#setVariant for clean in-place server-side painting variant swaps.
 */
@Mixin(Painting.class)
public interface PaintingVariantAccessor {
    @Invoker("setVariant")
    void sigma$setVariant(Holder<PaintingVariant> variant);
}
