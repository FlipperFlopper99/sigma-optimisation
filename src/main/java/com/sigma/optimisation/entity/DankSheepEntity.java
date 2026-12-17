package com.sigma.optimisation.entity;

import com.sigma.optimisation.sound.SigmaSounds;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

/**
 * Tier 1 tension-breaker "Dank Sheep": lime-dyed sheep playing custom audio
 * with gentle campfire smoke / happy villager particles.
 */
public class DankSheepEntity extends Sheep {
    public static final int DEFAULT_MAX_LIFETIME_TICKS = 6_000;

    private int maxLifetimeTicks = DEFAULT_MAX_LIFETIME_TICKS;
    private int ageTicks = 0;

    public DankSheepEntity(EntityType<? extends DankSheepEntity> entityType, Level level) {
        super(entityType, level);
        this.setColor(DyeColor.LIME);
        this.setCustomName(Component.literal("Dank Sheep"));
        this.setCustomNameVisible(false);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Sheep.createAttributes().add(Attributes.MAX_HEALTH, 10.0);
    }

    public int getMaxLifetimeTicks() {
        return maxLifetimeTicks;
    }

    public void setMaxLifetimeTicks(int maxLifetimeTicks) {
        this.maxLifetimeTicks = maxLifetimeTicks;
    }

    @Override
    protected SoundEvent getAmbientSound() {
        return SigmaSounds.CALIB_CHIME_01;
    }

    @Override
    public void playAmbientSound() {
        this.playSound(SigmaSounds.CALIB_CHIME_01, 1.0f, 1.0f);
    }

    @Override
    public float getVoicePitch() {
        return super.getVoicePitch();
    }

    @Override
    protected void customServerAiStep(ServerLevel level) {
        super.customServerAiStep(level);

        ageTicks++;
        if (ageTicks % 12 == 0) {
            level.sendParticles(
                    ParticleTypes.CAMPFIRE_COSY_SMOKE,
                    this.getX(),
                    this.getY() + 1.15,
                    this.getZ(),
                    1,
                    0.18,
                    0.08,
                    0.18,
                    0.008
            );
        }
        if (ageTicks % 40 == 0) {
            level.sendParticles(
                    ParticleTypes.HAPPY_VILLAGER,
                    this.getX(),
                    this.getY() + 1.0,
                    this.getZ(),
                    1,
                    0.35,
                    0.25,
                    0.35,
                    0.01
            );
        }

        if (maxLifetimeTicks > 0 && ageTicks >= maxLifetimeTicks && !this.isPersistenceRequired()) {
            this.discard();
        }
    }

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        super.addAdditionalSaveData(output);
        output.putInt("MaxLifetimeTicks", maxLifetimeTicks);
        output.putInt("AgeTicks", ageTicks);
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        super.readAdditionalSaveData(input);
        this.maxLifetimeTicks = input.getIntOr("MaxLifetimeTicks", DEFAULT_MAX_LIFETIME_TICKS);
        this.ageTicks = Math.max(0, input.getIntOr("AgeTicks", 0));
        this.setColor(DyeColor.LIME);
    }
}
