package com.sigma.optimisation.mixin;

import com.sigma.optimisation.entity.CalibrationFigureEntity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents vanilla and modded mobs from acquiring or attacking CalibrationFigureEntity instances.
 */
@Mixin(Mob.class)
public abstract class MobIgnoreFigureMixin {
    @Inject(
            method = "asValidTarget(Lnet/minecraft/world/entity/LivingEntity;)Lnet/minecraft/world/entity/LivingEntity;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$ignoreFigureTarget(LivingEntity target, CallbackInfoReturnable<LivingEntity> cir) {
        if (CalibrationFigureEntity.isIgnoredByMobs(target)) {
            cir.setReturnValue(null);
        }
    }

    @Inject(
            method = "canAttack(Lnet/minecraft/world/entity/LivingEntity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$preventAttackFigure(LivingEntity target, CallbackInfoReturnable<Boolean> cir) {
        if (CalibrationFigureEntity.isIgnoredByMobs(target)) {
            cir.setReturnValue(false);
        }
    }
}
