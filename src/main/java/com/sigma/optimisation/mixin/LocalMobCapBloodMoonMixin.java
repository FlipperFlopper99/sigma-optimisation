package com.sigma.optimisation.mixin;

import com.sigma.optimisation.event.BloodMoonSpawnContext;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.world.entity.MobCategory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Scales per-player local mob cap checks for MobCategory.MONSTER during Blood Moon.
 */
@Mixin(targets = "net.minecraft.world.level.LocalMobCapCalculator$MobCounts")
public abstract class LocalMobCapBloodMoonMixin {
    @Shadow
    @Final
    private Object2IntMap<MobCategory> counts;

    @Inject(
            method = "canSpawn(Lnet/minecraft/world/entity/MobCategory;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$scaleLocalMonsterCap(MobCategory category, CallbackInfoReturnable<Boolean> cir) {
        double mult = BloodMoonSpawnContext.getActiveMultiplier();
        if (category == MobCategory.MONSTER && mult > 1.0) {
            int cap = BloodMoonSpawnContext.scaleCap(category.getMaxInstancesPerChunk(), category, mult);
            cir.setReturnValue(this.counts.getOrDefault(category, 0) < cap);
        }
    }
}
