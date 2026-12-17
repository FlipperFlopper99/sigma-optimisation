package com.sigma.optimisation.entity;

import com.sigma.optimisation.SigmaOptimisationMod;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registry and spawn helpers for Sigma Optimisation entities.
 * Deferred EntityType construction ensures unit tests referencing IDs do not touch
 * frozen vanilla registries outside Fabric Loader runtime.
 */
public final class SigmaEntities {
    public static final Identifier CALIBRATION_FIGURE_ID = SigmaOptimisationMod.id("calibration_figure");
    public static final Identifier DANK_SHEEP_ID = SigmaOptimisationMod.id("dank_sheep");

    public static final ResourceKey<EntityType<?>> CALIBRATION_FIGURE_KEY =
            ResourceKey.create(Registries.ENTITY_TYPE, CALIBRATION_FIGURE_ID);
    public static final ResourceKey<EntityType<?>> DANK_SHEEP_KEY =
            ResourceKey.create(Registries.ENTITY_TYPE, DANK_SHEEP_ID);

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile EntityType<HerobrineEntity> herobrineEntityType;
    private static volatile EntityType<DankSheepEntity> dankSheepEntityType;

    private SigmaEntities() {
    }

    public static EntityType<? extends CalibrationFigureEntity> getFigureEntityType() {
        register();
        return herobrineEntityType;
    }

    public static EntityType<HerobrineEntity> getHerobrineEntityType() {
        register();
        return herobrineEntityType;
    }

    public static EntityType<DankSheepEntity> getDankSheepEntityType() {
        register();
        return dankSheepEntityType;
    }

    public static synchronized void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }

        EntityType<HerobrineEntity> hbType = EntityType.Builder
                .of(HerobrineEntity::new, MobCategory.MISC)
                .sized(0.6f, 1.8f)
                .eyeHeight(1.62f)
                .fireImmune()
                .clientTrackingRange(10)
                .updateInterval(2)
                .build(CALIBRATION_FIGURE_KEY);

        EntityType<DankSheepEntity> sheepType = EntityType.Builder
                .of(DankSheepEntity::new, MobCategory.CREATURE)
                .sized(0.9f, 1.3f)
                .eyeHeight(1.235f)
                .clientTrackingRange(10)
                .build(DANK_SHEEP_KEY);

        if (!BuiltInRegistries.ENTITY_TYPE.containsKey(CALIBRATION_FIGURE_ID)) {
            Registry.register(BuiltInRegistries.ENTITY_TYPE, CALIBRATION_FIGURE_KEY, hbType);
        }
        if (!BuiltInRegistries.ENTITY_TYPE.containsKey(DANK_SHEEP_ID)) {
            Registry.register(BuiltInRegistries.ENTITY_TYPE, DANK_SHEEP_KEY, sheepType);
        }

        FabricDefaultAttributeRegistry.register(hbType, HerobrineEntity.createAttributes());
        FabricDefaultAttributeRegistry.register(sheepType, DankSheepEntity.createAttributes());

        herobrineEntityType = hbType;
        dankSheepEntityType = sheepType;
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Registered entities {} and {}",
                CALIBRATION_FIGURE_ID,
                DANK_SHEEP_ID
        );
    }

    public static HerobrineEntity spawnHerobrine(
            ServerLevel level,
            Vec3 pos,
            float yaw,
            HerobrineEntity.BehaviorState state,
            UUID targetPlayerUuid,
            int maxLifetimeTicks
    ) {
        if (level == null || pos == null) {
            return null;
        }
        EntityType<HerobrineEntity> type = getHerobrineEntityType();
        HerobrineEntity entity = type.create(level, EntitySpawnReason.TRIGGERED);
        if (entity == null) {
            return null;
        }
        entity.snapTo(pos.x, pos.y, pos.z, yaw, 0.0f);
        entity.setYHeadRot(yaw);
        entity.setYBodyRot(yaw);
        entity.setTargetPlayerUuid(targetPlayerUuid);
        entity.setMaxLifetimeTicks(maxLifetimeTicks);
        entity.setBehaviorState(state);
        level.addFreshEntity(entity);
        return entity;
    }

    public static DankSheepEntity spawnDankSheep(ServerLevel level, Vec3 pos, float yaw) {
        if (level == null || pos == null) {
            return null;
        }
        EntityType<DankSheepEntity> type = getDankSheepEntityType();
        DankSheepEntity sheep = type.create(level, EntitySpawnReason.TRIGGERED);
        if (sheep == null) {
            return null;
        }
        sheep.snapTo(pos.x, pos.y, pos.z, yaw, 0.0f);
        sheep.setYHeadRot(yaw);
        sheep.setYBodyRot(yaw);
        level.addFreshEntity(sheep);
        return sheep;
    }
}
