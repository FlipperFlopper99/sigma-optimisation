package com.sigma.optimisation.mixin;

import com.sigma.optimisation.event.BloodMoonSpawnContext;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sets and clears thread-local Blood Moon multiplier around ServerChunkCache#tickChunks.
 */
@Mixin(ServerChunkCache.class)
public abstract class ServerChunkCacheBloodMoonMixin {
    @Shadow
    @Final
    private ServerLevel level;

    @Inject(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
            at = @At("HEAD")
    )
    private void sigma$enterBloodMoonTick(ProfilerFiller profiler, CallbackInfo ci) {
        BloodMoonSpawnContext.enterOverworldTick(this.level);
    }

    @Inject(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;)V",
            at = @At("RETURN")
    )
    private void sigma$exitBloodMoonTick(ProfilerFiller profiler, CallbackInfo ci) {
        BloodMoonSpawnContext.exitOverworldTick();
    }
}
