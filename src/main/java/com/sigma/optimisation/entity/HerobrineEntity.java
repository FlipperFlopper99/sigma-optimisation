package com.sigma.optimisation.entity;

import com.sigma.optimisation.director.HorrorSuppressionManager;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * Dual-state Herobrine entity supporting:
 * - STALKING: motionless silhouette staring at target player (optional vanish-on-look)
 * - GLITCHED_CHASE: high-speed, unlimited step-height glitched state with freeze & glitch burst
 */
public class HerobrineEntity extends CalibrationFigureEntity {
    public enum BehaviorState {
        STALKING(MODE_STALKING),
        GLITCHED_CHASE(MODE_GLITCHED);

        private final byte wireMode;

        BehaviorState(byte wireMode) {
            this.wireMode = wireMode;
        }

        public byte getWireMode() {
            return wireMode;
        }

        public static BehaviorState fromWireMode(byte mode) {
            return mode == MODE_GLITCHED ? GLITCHED_CHASE : STALKING;
        }
    }

    private static final double STALKING_SPEED = 0.26;
    private static final double GLITCHED_SPEED = 0.38;
    private static final double STALKING_STEP_HEIGHT = 1.0;
    public static final double GLITCHED_STEP_HEIGHT_ATTR = 10.0;
    public static final float GLITCHED_UNLIMITED_STEP = 32.0f;
    public static final float FREEZE_GLITCH_INTENSITY = 2.4f;
    private static final double VANISH_DOT_THRESHOLD = 0.965;
    private static final double MAX_GAZE_VANISH_RANGE = 96.0;

    private BehaviorState behaviorState = BehaviorState.STALKING;
    private UUID targetPlayerUuid;
    private int maxLifetimeTicks = -1;
    private int ageTicks = 0;
    private boolean vanishOnLook = false;
    private int lookedAtTicks = 0;
    private double proximityVanishDistance = 0.0;
    private boolean managedChase = false;
    private boolean glitchFrozen = false;
    private double chaseSpeedModifier = 1.0;

    public HerobrineEntity(EntityType<? extends HerobrineEntity> entityType, Level level) {
        super(entityType, level);
        this.setPersistenceRequired();
        applyBehaviorState(BehaviorState.STALKING);
    }

    public static AttributeSupplier.Builder createAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 200.0)
                .add(Attributes.MOVEMENT_SPEED, STALKING_SPEED)
                .add(Attributes.FOLLOW_RANGE, 128.0)
                .add(Attributes.KNOCKBACK_RESISTANCE, 1.0)
                .add(Attributes.STEP_HEIGHT, STALKING_STEP_HEIGHT)
                .add(Attributes.ATTACK_DAMAGE, 0.0);
    }

    @Override
    protected void registerGoals() {
        this.goalSelector.addGoal(0, new FloatGoal(this));
    }

    public BehaviorState getBehaviorState() {
        return behaviorState;
    }

    public void setBehaviorState(BehaviorState state) {
        applyBehaviorState(state != null ? state : BehaviorState.STALKING);
    }

    private void applyBehaviorState(BehaviorState state) {
        this.behaviorState = state;
        setVisualMode(state.getWireMode());
        if (!this.glitchFrozen) {
            setGlitchIntensity(state == BehaviorState.GLITCHED_CHASE ? 1.0f : 0.0f);
        }
        setGlowingEyes(true);

        AttributeInstance speedAttr = this.getAttribute(Attributes.MOVEMENT_SPEED);
        if (speedAttr != null) {
            speedAttr.setBaseValue(state == BehaviorState.GLITCHED_CHASE ? GLITCHED_SPEED : STALKING_SPEED);
        }
        AttributeInstance stepAttr = this.getAttribute(Attributes.STEP_HEIGHT);
        if (stepAttr != null) {
            stepAttr.setBaseValue(state == BehaviorState.GLITCHED_CHASE ? GLITCHED_STEP_HEIGHT_ATTR : STALKING_STEP_HEIGHT);
        }

        if (!this.level().isClientSide() && !this.isRemoved() && this.isAlive()) {
            HorrorSuppressionManager.getInstance().trackEntity(this);
        }
    }

    @Override
    public float maxUpStep() {
        if (isGlitchedMode() && !glitchFrozen) {
            return GLITCHED_UNLIMITED_STEP;
        }
        return super.maxUpStep();
    }

    @Override
    public boolean causeFallDamage(double fallDistance, float multiplier, DamageSource source) {
        return false;
    }

    public boolean isManagedChase() {
        return managedChase;
    }

    public void setManagedChase(boolean managedChase) {
        this.managedChase = managedChase;
    }

    public boolean isGlitchFrozen() {
        return glitchFrozen;
    }

    public void setGlitchFrozen(boolean glitchFrozen) {
        this.glitchFrozen = glitchFrozen;
        if (glitchFrozen) {
            setGlitchIntensity(FREEZE_GLITCH_INTENSITY);
            this.getNavigation().stop();
            this.setDeltaMovement(Vec3.ZERO);
        } else {
            setGlitchIntensity(isGlitchedMode() ? 1.0f : 0.0f);
        }
    }

    public double getChaseSpeedModifier() {
        return chaseSpeedModifier;
    }

    public void setChaseSpeedModifier(double chaseSpeedModifier) {
        this.chaseSpeedModifier = Double.isNaN(chaseSpeedModifier) ? 1.0 : Math.max(0.1, chaseSpeedModifier);
    }

    public void vanishWithGlitchBurst(ServerLevel level) {
        if (level != null) {
            level.sendParticles(
                    ParticleTypes.LARGE_SMOKE,
                    this.getX(),
                    this.getY() + 1.0,
                    this.getZ(),
                    18,
                    0.35,
                    0.65,
                    0.35,
                    0.04
            );
            level.sendParticles(
                    ParticleTypes.PORTAL,
                    this.getX(),
                    this.getY() + 1.0,
                    this.getZ(),
                    28,
                    0.40,
                    0.75,
                    0.40,
                    0.18
            );
        }
        this.discard();
    }

    public UUID getTargetPlayerUuid() {
        return targetPlayerUuid;
    }

    public void setTargetPlayerUuid(UUID targetPlayerUuid) {
        this.targetPlayerUuid = targetPlayerUuid;
    }

    public int getMaxLifetimeTicks() {
        return maxLifetimeTicks;
    }

    public void setMaxLifetimeTicks(int maxLifetimeTicks) {
        this.maxLifetimeTicks = maxLifetimeTicks;
    }

    public int getAgeTicks() {
        return ageTicks;
    }

    public boolean isVanishOnLook() {
        return vanishOnLook;
    }

    public void setVanishOnLook(boolean vanishOnLook) {
        this.vanishOnLook = vanishOnLook;
    }

    public double getProximityVanishDistance() {
        return proximityVanishDistance;
    }

    public void setProximityVanishDistance(double proximityVanishDistance) {
        this.proximityVanishDistance = Math.max(0.0, proximityVanishDistance);
    }

    @Override
    protected void customServerAiStep(ServerLevel level) {
        super.customServerAiStep(level);
        HorrorSuppressionManager.getInstance().trackEntity(this);

        ageTicks++;
        if (maxLifetimeTicks > 0 && ageTicks >= maxLifetimeTicks) {
            this.discard();
            return;
        }

        ServerPlayer target = resolveTargetPlayer(level);
        if (glitchFrozen) {
            this.getNavigation().stop();
            this.setDeltaMovement(Vec3.ZERO);
            if (target != null) {
                this.getLookControl().setLookAt(target, 30.0f, 30.0f);
                faceToward(target.getX(), target.getZ());
            }
            level.sendParticles(
                    ParticleTypes.SMOKE,
                    this.getX(),
                    this.getY() + 1.0,
                    this.getZ(),
                    4,
                    0.28,
                    0.55,
                    0.28,
                    0.02
            );
            level.sendParticles(
                    ParticleTypes.PORTAL,
                    this.getX(),
                    this.getY() + 1.0,
                    this.getZ(),
                    6,
                    0.30,
                    0.65,
                    0.30,
                    0.12
            );
            return;
        }

        if (target == null) {
            if (behaviorState == BehaviorState.STALKING) {
                this.getNavigation().stop();
            }
            return;
        }

        this.getLookControl().setLookAt(target, 30.0f, 30.0f);
        faceToward(target.getX(), target.getZ());

        if (behaviorState == BehaviorState.STALKING) {
            this.getNavigation().stop();
            if (proximityVanishDistance > 0.0 && this.distanceToSqr(target) <= proximityVanishDistance * proximityVanishDistance) {
                vanishWithSmoke(level);
                return;
            }
            if (vanishOnLook && isPlayerLookingAtEntity(
                    target.getEyePosition(),
                    target.getLookAngle(),
                    this.getEyePosition(),
                    VANISH_DOT_THRESHOLD,
                    MAX_GAZE_VANISH_RANGE
            )) {
                lookedAtTicks++;
                if (lookedAtTicks >= 4) {
                    vanishWithSmoke(level);
                }
            } else {
                lookedAtTicks = 0;
            }
        } else {
            if (!managedChase) {
                this.getNavigation().moveTo(target, 1.35);
            }
            int trailInterval = managedChase ? 3 : 4;
            if (ageTicks % trailInterval == 0) {
                level.sendParticles(
                        ParticleTypes.SMOKE,
                        this.getX(),
                        this.getY() + 0.9,
                        this.getZ(),
                        3,
                        0.22,
                        0.45,
                        0.22,
                        0.01
                );
            }
        }
    }

    private ServerPlayer resolveTargetPlayer(ServerLevel level) {
        if (targetPlayerUuid != null && level.getServer() != null) {
            ServerPlayer explicit = level.getServer().getPlayerList().getPlayer(targetPlayerUuid);
            if (explicit != null && explicit.level() == level && explicit.isAlive() && !explicit.isSpectator()) {
                return explicit;
            }
        }
        ServerPlayer nearest = null;
        double bestDistSq = 96.0 * 96.0;
        for (ServerPlayer player : level.players()) {
            if (!player.isAlive() || player.isSpectator()) {
                continue;
            }
            double distSq = this.distanceToSqr(player);
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                nearest = player;
            }
        }
        return nearest;
    }

    private void faceToward(double tx, double tz) {
        double dx = tx - this.getX();
        double dz = tz - this.getZ();
        if (dx * dx + dz * dz < 1.0E-6) {
            return;
        }
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        this.setYRot(yaw);
        this.setYHeadRot(yaw);
        this.setYBodyRot(yaw);
    }

    public static boolean isPlayerLookingAtEntity(
            Vec3 playerEyePos,
            Vec3 playerLookDir,
            Vec3 entityEyePos,
            double minDotProduct,
            double maxRange
    ) {
        if (playerEyePos == null || playerLookDir == null || entityEyePos == null) {
            return false;
        }
        Vec3 toEntity = entityEyePos.subtract(playerEyePos);
        double distSq = toEntity.lengthSqr();
        if (distSq < 1.0E-6 || distSq > maxRange * maxRange) {
            return false;
        }
        Vec3 dirToEntity = toEntity.normalize();
        Vec3 normalizedLook = playerLookDir.lengthSqr() > 1.0E-6 ? playerLookDir.normalize() : playerLookDir;
        return normalizedLook.dot(dirToEntity) >= minDotProduct;
    }

    @Override
    public void remove(RemovalReason reason) {
        HorrorSuppressionManager.getInstance().untrackEntity(this);
        super.remove(reason);
    }

    @Override
    public void onRemoval(RemovalReason reason) {
        HorrorSuppressionManager.getInstance().untrackEntity(this);
        super.onRemoval(reason);
    }

    private void vanishWithSmoke(ServerLevel level) {
        level.sendParticles(
                ParticleTypes.LARGE_SMOKE,
                this.getX(),
                this.getY() + 1.0,
                this.getZ(),
                12,
                0.28,
                0.60,
                0.28,
                0.02
        );
        this.discard();
    }

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        super.addAdditionalSaveData(output);
        output.putByte("VisualMode", getVisualMode());
        output.putFloat("GlitchIntensity", getGlitchIntensity());
        output.putBoolean("GlowingEyes", hasGlowingEyes());
        output.putString("TargetPlayerUuid", targetPlayerUuid != null ? targetPlayerUuid.toString() : "");
        output.putInt("MaxLifetimeTicks", maxLifetimeTicks);
        output.putInt("AgeTicks", ageTicks);
        output.putBoolean("VanishOnLook", vanishOnLook);
        output.putDouble("ProximityVanishDistance", proximityVanishDistance);
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        super.readAdditionalSaveData(input);
        byte mode = input.getByteOr("VisualMode", MODE_STALKING);
        BehaviorState loadedState = BehaviorState.fromWireMode(mode);
        applyBehaviorState(loadedState);
        setGlitchIntensity(input.getFloatOr("GlitchIntensity", loadedState == BehaviorState.GLITCHED_CHASE ? 1.0f : 0.0f));
        setGlowingEyes(input.getBooleanOr("GlowingEyes", true));

        String uuidStr = input.getStringOr("TargetPlayerUuid", "");
        if (!uuidStr.isBlank()) {
            try {
                this.targetPlayerUuid = UUID.fromString(uuidStr.trim());
            } catch (IllegalArgumentException ignored) {
                this.targetPlayerUuid = null;
            }
        } else {
            this.targetPlayerUuid = null;
        }
        this.maxLifetimeTicks = input.getIntOr("MaxLifetimeTicks", -1);
        this.ageTicks = Math.max(0, input.getIntOr("AgeTicks", 0));
        this.vanishOnLook = input.getBooleanOr("VanishOnLook", false);
        this.proximityVanishDistance = Math.max(0.0, input.getDoubleOr("ProximityVanishDistance", 0.0));
    }
}
