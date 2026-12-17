package com.sigma.optimisation.mixin;

import com.sigma.optimisation.event.BloodMoonSpawnContext;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Scales the global MONSTER mob cap during Blood Moon and exposes SpawnState's
 * package-private spawn checks for extra per-chunk Blood Moon passes.
 */
@Mixin(NaturalSpawner.SpawnState.class)
public abstract class SpawnStateBloodMoonMixin implements BloodMoonSpawnContext.BloodMoonSpawnStateAccess {
    private static final int CHUNK_AREA_DIVISOR = 289;

    @Shadow
    @Final
    private int spawnableChunkCount;

    @Shadow
    @Final
    private Object2IntOpenHashMap<MobCategory> mobCategoryCounts;

    @Inject(
            method = "canSpawnForCategoryGlobal(Lnet/minecraft/world/entity/MobCategory;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void sigma$scaleGlobalMonsterCap(MobCategory category, CallbackInfoReturnable<Boolean> cir) {
        double mult = BloodMoonSpawnContext.getActiveMultiplier();
        if (category == MobCategory.MONSTER && mult > 1.0) {
            int scaledPerChunk = BloodMoonSpawnContext.scaleCap(category.getMaxInstancesPerChunk(), category, mult);
            int cap = scaledPerChunk * this.spawnableChunkCount / CHUNK_AREA_DIVISOR;
            cir.setReturnValue(this.mobCategoryCounts.getInt(category) < cap);
        }
    }

    @Invoker("canSpawnForCategoryLocal")
    @Override
    public abstract boolean sigma$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos);

    @Invoker("canSpawn")
    @Override
    public abstract boolean sigma$canSpawn(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk);

    @Invoker("afterSpawn")
    @Override
    public abstract void sigma$afterSpawn(Mob mob, ChunkAccess chunk);
}
