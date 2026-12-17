package com.sigma.optimisation.mixin;

import com.sigma.optimisation.entity.CalibrationFigureEntity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents LivingEntities (including golems/wardens/neutral mobs) from retaliating against
 * or accepting CalibrationFigureEntity as a valid attack target.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityIgnoreFigureMixin {
    @Inject(
            method = "setLastHurtByMob(Lnet/minecraft/world/entity/LivingEntity;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$ignoreRetaliationFromFigure(LivingEntity attacker, CallbackInfo ci) {
        if (CalibrationFigureEntity.isIgnoredByMobs(attacker)) {
            ci.cancel();
        }
    }

    @Inject(
            method = "canAttack(Lnet/minecraft/world/entity/LivingEntity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$preventLivingAttackFigure(LivingEntity target, CallbackInfoReturnable<Boolean> cir) {
        if (CalibrationFigureEntity.isIgnoredByMobs(target)) {
            cir.setReturnValue(false);
        }
    }
}
