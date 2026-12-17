package com.sigma.optimisation.mixin;

import com.sigma.optimisation.event.BloodMoonSpawnContext;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Runs additional MONSTER natural spawn passes per chunk during Overworld Blood Moon.
 */
@Mixin(NaturalSpawner.class)
public abstract class NaturalSpawnerBloodMoonMixin {
    @Inject(
            method = "spawnForChunk(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/NaturalSpawner$SpawnState;Ljava/util/List;)V",
            at = @At("TAIL")
    )
    private static void sigma$extraBloodMoonSpawnPasses(
            ServerLevel level,
            LevelChunk chunk,
            NaturalSpawner.SpawnState spawnState,
            List<MobCategory> categories,
            CallbackInfo ci
    ) {
        if (level.dimension() != Level.OVERWORLD || !categories.contains(MobCategory.MONSTER)) {
            return;
        }
        double mult = BloodMoonSpawnContext.getActiveMultiplier();
        if (mult <= 1.0) {
            return;
        }
        int extraPasses = BloodMoonSpawnContext.computeExtraSpawnPasses(mult, level.getRandom().nextDouble());
        if (extraPasses <= 0) {
            return;
        }
        BloodMoonSpawnContext.BloodMoonSpawnStateAccess access =
                (BloodMoonSpawnContext.BloodMoonSpawnStateAccess) spawnState;
        for (int i = 0; i < extraPasses; i++) {
            if (access.sigma$canSpawnForCategoryLocal(MobCategory.MONSTER, chunk.getPos())) {
                NaturalSpawner.spawnCategoryForChunk(
                        MobCategory.MONSTER,
                        level,
                        chunk,
                        access::sigma$canSpawn,
                        access::sigma$afterSpawn
                );
            }
        }
    }
}
