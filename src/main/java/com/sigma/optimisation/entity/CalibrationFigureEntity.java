package com.sigma.optimisation.entity;

import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.level.Level;

/**
 * Neutral shared base class for Sigma Optimisation's humanoid calibration entity
 * so client rendering code stays decoupled from internal narrative identifiers.
 * Enforces universal mob-ignore and environmental immunity contracts.
 */
public abstract class CalibrationFigureEntity extends PathfinderMob {
    public static final byte MODE_STALKING = 0;
    public static final byte MODE_GLITCHED = 1;

    private static final EntityDataAccessor<Byte> DATA_VISUAL_MODE =
            SynchedEntityData.defineId(CalibrationFigureEntity.class, EntityDataSerializers.BYTE);
    private static final EntityDataAccessor<Float> DATA_GLITCH_INTENSITY =
            SynchedEntityData.defineId(CalibrationFigureEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Boolean> DATA_GLOWING_EYES =
            SynchedEntityData.defineId(CalibrationFigureEntity.class, EntityDataSerializers.BOOLEAN);

    protected CalibrationFigureEntity(EntityType<? extends CalibrationFigureEntity> entityType, Level level) {
        super(entityType, level);
    }

    public static boolean isIgnoredByMobs(Entity entity) {
        return entity instanceof CalibrationFigureEntity;
    }

    @Override
    protected void defineSynchedData(SynchedEntityData.Builder builder) {
        super.defineSynchedData(builder);
        builder.define(DATA_VISUAL_MODE, MODE_STALKING);
        builder.define(DATA_GLITCH_INTENSITY, 0.0f);
        builder.define(DATA_GLOWING_EYES, true);
    }

    public byte getVisualMode() {
        return this.entityData.get(DATA_VISUAL_MODE);
    }

    public void setVisualMode(byte mode) {
        byte normalized = mode == MODE_GLITCHED ? MODE_GLITCHED : MODE_STALKING;
        this.entityData.set(DATA_VISUAL_MODE, normalized);
    }

    public boolean isGlitchedMode() {
        return getVisualMode() == MODE_GLITCHED;
    }

    public float getGlitchIntensity() {
        return this.entityData.get(DATA_GLITCH_INTENSITY);
    }

    public void setGlitchIntensity(float intensity) {
        float clamped = Float.isNaN(intensity) ? 0.0f : Math.max(0.0f, Math.min(2.5f, intensity));
        this.entityData.set(DATA_GLITCH_INTENSITY, clamped);
    }

    public boolean hasGlowingEyes() {
        return this.entityData.get(DATA_GLOWING_EYES);
    }

    public void setGlowingEyes(boolean glowing) {
        this.entityData.set(DATA_GLOWING_EYES, glowing);
    }

    @Override
    public boolean canBeSeenAsEnemy() {
        return false;
    }

    @Override
    public boolean canBeSeenByAnyone() {
        return false;
    }

    @Override
    public boolean isAttackable() {
        return false;
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    @Override
    protected void doPush(Entity other) {
        // Never collide-push players or mobs.
    }

    @Override
    protected void pushEntities() {
        // Never shove or collide with nearby entities.
    }

    @Override
    public boolean isAffectedByPotions() {
        return false;
    }

    @Override
    public boolean fireImmune() {
        return true;
    }

    @Override
    public boolean canBreatheUnderwater() {
        return true;
    }

    @Override
    public boolean removeWhenFarAway(double distanceToClosestPlayer) {
        return false;
    }

    @Override
    public boolean isInvulnerableTo(ServerLevel level, DamageSource source) {
        return !source.is(DamageTypeTags.BYPASSES_INVULNERABILITY);
    }

    @Override
    public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
        if (!source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
            return false;
        }
        return super.hurtServer(level, source, amount);
    }
}
