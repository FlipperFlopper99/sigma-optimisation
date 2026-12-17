package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.DankSheepEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.sound.SigmaSounds;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Implements all 7 Tier 1 Tension Breakers, organic Full-Hunger Bed Break sleep hook,
 * post-scare weight boosting, delayed echo scheduler, and chase/finale suppression checks.
 */
public final class Tier1TensionBreakerManager {
    private static final Tier1TensionBreakerManager INSTANCE = new Tier1TensionBreakerManager();

    public static final long POST_SCARE_WINDOW_MS = 180_000L;
    private static final int AUTO_EVAL_INTERVAL_SECONDS = 30;

    private final AtomicBoolean eventsRegistered = new AtomicBoolean(false);
    private final Map<UUID, Long> playerLastScareMs = new ConcurrentHashMap<>();
    private final List<ScheduledTask> scheduledTasks = new ArrayList<>();
    private volatile long globalLastScareMs = 0L;
    private int autoTickSeconds = 0;

    private Tier1TensionBreakerManager() {
    }

    public static Tier1TensionBreakerManager getInstance() {
        return INSTANCE;
    }

    public void register() {
        if (eventsRegistered.compareAndSet(false, true)) {
            EntitySleepEvents.START_SLEEPING.register((entity, bedPos) -> {
                if (!(entity instanceof ServerPlayer player)) {
                    return;
                }
                if (player.level().isClientSide()) {
                    return;
                }
                onPlayerStartSleeping(player, bedPos);
            });
        }
        registerTriggerHandlers(DirectorTriggerRegistry.getInstance());
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_FULL_HUNGER_BED_BREAK,
                (server, target, state, settings) -> withSuppressionGuard("Full-Hunger Bed Break", state,
                        () -> executeFullHungerBedBreak(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP,
                (server, target, state, settings) -> withSuppressionGuard("Dank Sheep", state,
                        () -> executeDankSheep(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_AMBIENT_SOUND_STING,
                (server, target, state, settings) -> withSuppressionGuard("Ambient Sound Sting", state,
                        () -> executeAmbientSoundSting(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_TORCH_EXTINGUISH,
                (server, target, state, settings) -> withSuppressionGuard("Torch Extinguish", state,
                        () -> executeTorchExtinguish(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_DOOR_CREAK,
                (server, target, state, settings) -> withSuppressionGuard("Door Creak", state,
                        () -> executeDoorCreak(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_DISTANT_MINING_ECHO,
                (server, target, state, settings) -> withSuppressionGuard("Distant Mining Echo", state,
                        () -> executeDistantMiningEcho(server, target, state, settings)));
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T1_SHADOW_FLICKER,
                (server, target, state, settings) -> withSuppressionGuard("Shadow Flicker", state,
                        () -> executeShadowFlicker(server, target, state, settings)));
    }

    public void recordHighIntensityScare(UUID playerUuid, long nowEpochMs) {
        long safeNow = Math.max(0L, nowEpochMs);
        globalLastScareMs = Math.max(globalLastScareMs, safeNow);
        if (playerUuid != null) {
            playerLastScareMs.put(playerUuid, safeNow);
        }
    }

    public boolean isPostScareWindowActive(UUID playerUuid, WorldHorrorState state, long nowEpochMs) {
        if (playerUuid != null) {
            Long playerScare = playerLastScareMs.get(playerUuid);
            if (playerScare != null && nowEpochMs >= playerScare && (nowEpochMs - playerScare) <= POST_SCARE_WINDOW_MS) {
                return true;
            }
        }
        if (globalLastScareMs > 0L && nowEpochMs >= globalLastScareMs && (nowEpochMs - globalLastScareMs) <= POST_SCARE_WINDOW_MS) {
            return true;
        }
        if (state != null) {
            long lastMajor = state.getLastMajorEventEpochMs();
            return lastMajor > 0L && nowEpochMs >= lastMajor && (nowEpochMs - lastMajor) <= POST_SCARE_WINDOW_MS;
        }
        return false;
    }

    public static double computeEffectiveTriggerChancePercent(SigmaSettings settings, boolean postScareActive) {
        if (settings == null || !settings.core.masterEnabled || !settings.tier1.enabled) {
            return 0.0;
        }
        double chance = settings.tier1.baseChancePercent * settings.core.intensityScale;
        if (postScareActive) {
            chance *= settings.tier1.postScareWeightMultiplier;
        }
        return Math.max(0.0, Math.min(100.0, chance));
    }

    public static Map<DirectorTriggerRegistry.TriggerId, Double> computeBreakerWeights(
            SigmaSettings.Tier1AndMoonSettings t1,
            boolean postScareActive,
            boolean bedBreakEligible
    ) {
        Map<DirectorTriggerRegistry.TriggerId, Double> weights =
                new EnumMap<>(DirectorTriggerRegistry.TriggerId.class);
        if (t1 == null || !t1.enabled) {
            return weights;
        }
        double scareMult = postScareActive ? Math.max(0.5, t1.postScareWeightMultiplier) : 1.0;

        if (bedBreakEligible) {
            addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_FULL_HUNGER_BED_BREAK,
                    t1.fullHungerBedBreak, scareMult);
        }
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP,
                t1.dankSheep, scareMult);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_AMBIENT_SOUND_STING,
                t1.ambientSoundSting, 1.0);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_TORCH_EXTINGUISH,
                t1.torchExtinguish, 1.0);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_DOOR_CREAK,
                t1.doorCreak, 1.0);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_DISTANT_MINING_ECHO,
                t1.distantMiningEcho, 1.0);
        addWeight(weights, DirectorTriggerRegistry.TriggerId.T1_SHADOW_FLICKER,
                t1.shadowFlicker, 1.0);
        return weights;
    }

    private static void addWeight(
            Map<DirectorTriggerRegistry.TriggerId, Double> weights,
            DirectorTriggerRegistry.TriggerId id,
            SigmaSettings.BreakerSetting setting,
            double multiplier
    ) {
        if (setting != null && setting.enabled && setting.chancePercent > 0) {
            weights.put(id, setting.chancePercent * multiplier);
        }
    }

    public static Optional<DirectorTriggerRegistry.TriggerId> selectWeightedBreaker(
            SigmaSettings.Tier1AndMoonSettings t1,
            boolean postScareActive,
            boolean bedBreakEligible,
            double unitRoll01
    ) {
        Map<DirectorTriggerRegistry.TriggerId, Double> weights =
                computeBreakerWeights(t1, postScareActive, bedBreakEligible);
        if (weights.isEmpty()) {
            return Optional.empty();
        }
        double total = 0.0;
        for (double w : weights.values()) {
            total += w;
        }
        if (total <= 0.0) {
            return Optional.empty();
        }
        double clampedRoll = Math.max(0.0, Math.min(0.9999999, unitRoll01)) * total;
        double acc = 0.0;
        DirectorTriggerRegistry.TriggerId last = null;
        for (Map.Entry<DirectorTriggerRegistry.TriggerId, Double> entry : weights.entrySet()) {
            last = entry.getKey();
            acc += entry.getValue();
            if (clampedRoll < acc) {
                return Optional.of(last);
            }
        }
        return Optional.ofNullable(last);
    }

    private void onPlayerStartSleeping(ServerPlayer player, BlockPos bedPos) {
        MinecraftServer server = player.level().getServer();
        if (server == null) {
            return;
        }
        SigmaSettings settings = SettingsManager.getInstance().get();
        WorldHorrorState state = WorldHorrorState.get(server);
        if (!settings.core.masterEnabled
                || !settings.tier1.enabled
                || !settings.tier1.fullHungerBedBreak.enabled
                || state.isDirectorPaused()
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)
                || isExempt(player)) {
            return;
        }
        if (player.getFoodData().needsFood()) {
            return;
        }

        boolean postScare = isPostScareWindowActive(player.getUUID(), state, System.currentTimeMillis());
        double chance = settings.tier1.fullHungerBedBreak.chancePercent
                * (postScare ? Math.max(0.5, settings.tier1.postScareWeightMultiplier) : 1.0);
        chance = Math.max(0.0, Math.min(100.0, chance));

        if (ThreadLocalRandom.current().nextDouble(100.0) >= chance) {
            return;
        }

        UUID uuid = player.getUUID();
        scheduleTask(1, () -> {
            ServerPlayer current = server.getPlayerList().getPlayer(uuid);
            if (current == null || !current.isAlive()) {
                return;
            }
            WorldHorrorState currentState = WorldHorrorState.get(server);
            if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(currentState)) {
                return;
            }
            executeFullHungerBedBreakAt(current, bedPos);
            currentState.setLastMajorEventEpochMs(System.currentTimeMillis());
        });
    }

    public synchronized void tickScheduledTasks(
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || scheduledTasks.isEmpty()) {
            return;
        }
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            scheduledTasks.clear();
            return;
        }
        List<Runnable> ready = new ArrayList<>();
        Iterator<ScheduledTask> it = scheduledTasks.iterator();
        while (it.hasNext()) {
            ScheduledTask task = it.next();
            task.remainingTicks--;
            if (task.remainingTicks <= 0) {
                ready.add(task.action);
                it.remove();
            }
        }
        for (Runnable action : ready) {
            try {
                action.run();
            } catch (Exception ex) {
                SigmaOptimisationMod.LOGGER.warn("[SigmaOptimisation] Scheduled calibration task error: {}", ex.getMessage());
            }
        }
    }

    public synchronized void tickAutomatedDirector(
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || state == null || settings == null) {
            return;
        }
        autoTickSeconds++;
        if (autoTickSeconds < AUTO_EVAL_INTERVAL_SECONDS) {
            return;
        }
        autoTickSeconds = 0;

        if (!settings.core.masterEnabled
                || !settings.tier1.enabled
                || state.isDirectorPaused()
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return;
        }

        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(0L, settings.core.globalEventCooldownSeconds) * 1000L;
        if (state.getLastMajorEventEpochMs() > 0L && (now - state.getLastMajorEventEpochMs()) < cooldownMs) {
            return;
        }

        List<ServerPlayer> candidates = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isAlive() && !player.isSpectator() && !isExempt(player)) {
                candidates.add(player);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }

        ServerPlayer target = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        boolean postScare = isPostScareWindowActive(target.getUUID(), state, now);
        double triggerChance = computeEffectiveTriggerChancePercent(settings, postScare);
        if (ThreadLocalRandom.current().nextDouble(100.0) >= triggerChance) {
            return;
        }

        Optional<DirectorTriggerRegistry.TriggerId> selected = selectWeightedBreaker(
                settings.tier1,
                postScare,
                false,
                ThreadLocalRandom.current().nextDouble()
        );
        if (selected.isEmpty()) {
            return;
        }
        DirectorTriggerRegistry.TriggerResult res = DirectorTriggerRegistry.getInstance().execute(
                selected.get(),
                server,
                target,
                state,
                SettingsManager.getInstance()
        );
        if (res.executed()) {
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Automated Tier 1 breaker {} for {} (postScare={})",
                    selected.get().getId(),
                    target.getName().getString(),
                    postScare
            );
        }
    }

    public void onPlayerDisconnect(UUID playerUuid) {
        if (playerUuid != null) {
            playerLastScareMs.remove(playerUuid);
        }
    }

    public synchronized void reset() {
        playerLastScareMs.clear();
        scheduledTasks.clear();
        globalLastScareMs = 0L;
        autoTickSeconds = 0;
    }

    private synchronized void scheduleTask(int delayTicks, Runnable action) {
        scheduledTasks.add(new ScheduledTask(Math.max(1, delayTicks), action));
    }

    private static DirectorTriggerRegistry.TriggerResult withSuppressionGuard(
            String label,
            WorldHorrorState state,
            java.util.function.Supplier<DirectorTriggerRegistry.TriggerResult> action
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            String reason = HorrorSuppressionManager.getInstance().getSuppressionReason(state);
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Suppressed " + label + ": " + reason + "."
            );
        }
        return action.get();
    }

    private DirectorTriggerRegistry.TriggerResult executeFullHungerBedBreak(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        BlockPos explicitBed = target.getSleepingPos().orElse(null);
        if (explicitBed == null) {
            explicitBed = findNearestBlock(target.level(), target.blockPosition(), 12,
                    blockState -> blockState.getBlock() instanceof AbstractBedBlock, null);
        }
        if (explicitBed != null) {
            executeFullHungerBedBreakAt(target, explicitBed);
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    "Broke bed cleanly under full stomach for " + target.getName().getString() + "."
            );
        }

        // Simulation fallback when triggered manually without a bed nearby
        ServerLevel level = target.level();
        level.playSound(null, target.getX(), target.getY(), target.getZ(),
                SoundEvents.WOOD_BREAK, SoundSource.BLOCKS, 1.1f, 0.70f);
        level.sendParticles(ParticleTypes.POOF, target.getX(), target.getY() + 0.5, target.getZ(),
                10, 0.35, 0.25, 0.35, 0.04);
        target.push(0.0, 0.22, 0.0);
        target.sendOverlayMessage(Component.literal("The bed snapped under a full stomach."));
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Simulated Full-Hunger Bed Break near " + target.getName().getString() + " (no bed within 12 blocks)."
        );
    }

    private static void executeFullHungerBedBreakAt(ServerPlayer target, BlockPos bedPos) {
        ServerLevel level = target.level();
        if (target.isSleeping()) {
            target.stopSleepInBed(true, true);
        }
        if (level.getBlockState(bedPos).getBlock() instanceof AbstractBedBlock) {
            level.destroyBlock(bedPos, true, target);
        }
        level.playSound(null, bedPos, SoundEvents.WOOD_BREAK, SoundSource.BLOCKS, 1.1f, 0.70f);
        level.sendParticles(ParticleTypes.POOF,
                bedPos.getX() + 0.5, bedPos.getY() + 0.6, bedPos.getZ() + 0.5,
                14, 0.4, 0.25, 0.4, 0.04);
        target.sendOverlayMessage(Component.literal("The bed snapped under a full stomach."));
    }

    private DirectorTriggerRegistry.TriggerResult executeDankSheep(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        ServerLevel level = target.level();
        Vec3 spawnPos = findSafeSpawnPos(level, target, 6.0, 14.0);
        float yaw = (float) (Math.toDegrees(Math.atan2(target.getZ() - spawnPos.z, target.getX() - spawnPos.x)) - 90.0);
        DankSheepEntity sheep = SigmaEntities.spawnDankSheep(level, spawnPos, yaw);
        if (sheep == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Failed to spawn Dank Sheep entity.");
        }
        level.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE,
                spawnPos.x, spawnPos.y + 1.1, spawnPos.z, 6, 0.25, 0.2, 0.25, 0.01);
        level.sendParticles(ParticleTypes.HAPPY_VILLAGER,
                spawnPos.x, spawnPos.y + 1.0, spawnPos.z, 6, 0.4, 0.3, 0.4, 0.01);
        level.playSound(null, spawnPos.x, spawnPos.y, spawnPos.z,
                SigmaSounds.CALIB_CHIME_01, SoundSource.NEUTRAL, 1.0f, 1.0f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Spawned Dank Sheep near %s at (%.1f, %.1f, %.1f).",
                        target.getName().getString(), spawnPos.x, spawnPos.y, spawnPos.z)
        );
    }

    private DirectorTriggerRegistry.TriggerResult executeAmbientSoundSting(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        Vec3 pos = computeOffsetBehind(target, 6.0 + ThreadLocalRandom.current().nextDouble(6.0),
                ThreadLocalRandom.current().nextDouble(-35.0, 35.0));
        List<Holder<SoundEvent>> choices = List.of(
                SoundEvents.AMBIENT_CAVE,
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.CREAKING_AMBIENT),
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.WARDEN_NEARBY_CLOSE),
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.ENDERMAN_STARE),
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.BELL_RESONATE)
        );
        Holder<SoundEvent> picked = choices.get(ThreadLocalRandom.current().nextInt(choices.size()));
        float pitch = 0.65f + ThreadLocalRandom.current().nextFloat() * 0.25f;
        target.connection.send(new ClientboundSoundPacket(
                picked,
                SoundSource.AMBIENT,
                pos.x,
                pos.y + 1.2,
                pos.z,
                0.70f,
                pitch,
                target.level().getRandom().nextLong()
        ));
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played directional ambient sting behind " + target.getName().getString() + "."
        );
    }

    private DirectorTriggerRegistry.TriggerResult executeTorchExtinguish(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        ServerLevel level = target.level();
        BlockPos torchPos = findNearestBlock(level, target.blockPosition(), 10,
                Tier1TensionBreakerManager::isExtinguishableTorch, target);
        if (torchPos != null) {
            level.destroyBlock(torchPos, true, null);
            level.playSound(null, torchPos, SoundEvents.FIRE_EXTINGUISH, SoundSource.BLOCKS, 0.75f, 0.85f);
            level.playSound(null, torchPos, SoundEvents.CANDLE_EXTINGUISH, SoundSource.BLOCKS, 0.90f, 0.80f);
            level.sendParticles(ParticleTypes.SMOKE,
                    torchPos.getX() + 0.5, torchPos.getY() + 0.6, torchPos.getZ() + 0.5,
                    10, 0.15, 0.2, 0.15, 0.02);
            level.sendParticles(ParticleTypes.LARGE_SMOKE,
                    torchPos.getX() + 0.5, torchPos.getY() + 0.6, torchPos.getZ() + 0.5,
                    4, 0.1, 0.15, 0.1, 0.01);
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    "Extinguished torch at (" + torchPos.getX() + ", " + torchPos.getY() + ", " + torchPos.getZ() + ")."
            );
        }

        Vec3 behind = computeOffsetBehind(target, 3.0, 0.0);
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.FIRE_EXTINGUISH),
                SoundSource.BLOCKS,
                behind.x,
                behind.y + 1.0,
                behind.z,
                0.70f,
                0.82f,
                level.getRandom().nextLong()
        ));
        level.sendParticles(target, ParticleTypes.LARGE_SMOKE, false, false,
                behind.x, behind.y + 1.0, behind.z, 8, 0.2, 0.2, 0.2, 0.02);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played directional torch-extinguish hiss behind " + target.getName().getString() + " (no torch within 10 blocks)."
        );
    }

    private DirectorTriggerRegistry.TriggerResult executeDoorCreak(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        ServerLevel level = target.level();
        BlockPos doorPos = findNearestBlock(level, target.blockPosition(), 12,
                bs -> bs.getBlock() instanceof DoorBlock && bs.getBlock() != Blocks.IRON_DOOR,
                target);
        if (doorPos != null) {
            BlockState doorState = level.getBlockState(doorPos);
            if (doorState.getBlock() instanceof DoorBlock door) {
                boolean nextOpen = !door.isOpen(doorState);
                door.setOpen(null, level, doorState, doorPos, nextOpen);
                SoundEvent creak = nextOpen ? SoundEvents.WOODEN_DOOR_OPEN : SoundEvents.WOODEN_DOOR_CLOSE;
                level.playSound(null, doorPos, creak, SoundSource.BLOCKS, 0.85f, 0.60f);
                return new DirectorTriggerRegistry.TriggerResult(
                        true,
                        "Creaked door " + (nextOpen ? "open" : "shut") + " at ("
                                + doorPos.getX() + ", " + doorPos.getY() + ", " + doorPos.getZ() + ")."
                );
            }
        }

        Vec3 behind = computeOffsetBehind(target, 6.0, 20.0);
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.WOODEN_DOOR_OPEN),
                SoundSource.BLOCKS,
                behind.x,
                behind.y + 1.0,
                behind.z,
                0.75f,
                0.58f,
                level.getRandom().nextLong()
        ));
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played directional door creak near " + target.getName().getString() + " (no wooden door within 12 blocks)."
        );
    }

    private DirectorTriggerRegistry.TriggerResult executeDistantMiningEcho(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        UUID targetUuid = target.getUUID();
        Vec3 echoPos = computeOffsetBehind(target, 14.0 + ThreadLocalRandom.current().nextDouble(8.0),
                ThreadLocalRandom.current().nextDouble(-65.0, 65.0));
        boolean deepslate = target.getY() < 0.0;
        SoundEvent breakSound = deepslate ? SoundEvents.DEEPSLATE_BREAK : SoundEvents.STONE_BREAK;
        Holder<SoundEvent> soundHolder = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(breakSound);

        int[] offsets = {0, 11, 23, 36};
        sendEchoBeat(target, soundHolder, echoPos, 0.56f, 0.88f);
        for (int i = 1; i < offsets.length; i++) {
            float vol = 0.50f + i * 0.04f;
            float pitch = 0.82f + (i % 3) * 0.06f;
            scheduleTask(offsets[i], () -> {
                if (server == null) {
                    return;
                }
                ServerPlayer player = server.getPlayerList().getPlayer(targetUuid);
                if (player == null || !player.isAlive()) {
                    return;
                }
                WorldHorrorState curState = WorldHorrorState.get(server);
                if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(curState)) {
                    return;
                }
                sendEchoBeat(player, soundHolder, echoPos, vol, pitch);
            });
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Started 4-beat distant mining echo near " + target.getName().getString() + "."
        );
    }

    private static void sendEchoBeat(
            ServerPlayer player,
            Holder<SoundEvent> soundHolder,
            Vec3 pos,
            float volume,
            float pitch
    ) {
        player.connection.send(new ClientboundSoundPacket(
                soundHolder,
                SoundSource.BLOCKS,
                pos.x,
                pos.y,
                pos.z,
                volume,
                pitch,
                player.level().getRandom().nextLong()
        ));
    }

    private DirectorTriggerRegistry.TriggerResult executeShadowFlicker(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        target.addEffect(new MobEffectInstance(MobEffects.DARKNESS, 36, 0, false, false, false));
        double sideAngle = ThreadLocalRandom.current().nextBoolean() ? 45.0 : -45.0;
        LongRangeProxyManager.DispatchResult dispatch =
                LongRangeProxyManager.getInstance().dispatchProxy(target, 18.0, sideAngle, (byte) 0, 16);

        ServerLevel level = target.level();
        Vec3 pos = dispatch.position();
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.CREAKING_SWAY),
                SoundSource.AMBIENT,
                pos.x,
                pos.y + 1.0,
                pos.z,
                0.30f,
                0.48f,
                level.getRandom().nextLong()
        ));
        level.sendParticles(target, ParticleTypes.LARGE_SMOKE, false, false,
                pos.x, pos.y + 1.0, pos.z, 8, 0.25, 0.5, 0.25, 0.015);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Triggered peripheral shadow flicker for " + target.getName().getString() + "."
        );
    }

    private static boolean isExtinguishableTorch(BlockState state) {
        Block block = state.getBlock();
        return block == Blocks.TORCH
                || block == Blocks.WALL_TORCH
                || block == Blocks.SOUL_TORCH
                || block == Blocks.SOUL_WALL_TORCH
                || block == Blocks.COPPER_TORCH
                || block == Blocks.COPPER_WALL_TORCH;
    }

    private static boolean isExempt(ServerPlayer player) {
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
        return dossier != null && dossier.exempt;
    }

    private static Vec3 computeOffsetBehind(ServerPlayer player, double distance, double angleJitterDeg) {
        Vec3 look = player.getLookAngle();
        double lx = look.x;
        double lz = look.z;
        double len = Math.hypot(lx, lz);
        if (len < 1.0E-4) {
            lx = 0.0;
            lz = 1.0;
        } else {
            lx /= len;
            lz /= len;
        }
        double angleRad = Math.toRadians(180.0 + angleJitterDeg);
        double rx = lx * Math.cos(angleRad) - lz * Math.sin(angleRad);
        double rz = lx * Math.sin(angleRad) + lz * Math.cos(angleRad);
        return new Vec3(player.getX() + rx * distance, player.getY(), player.getZ() + rz * distance);
    }

    private static Vec3 findSafeSpawnPos(ServerLevel level, ServerPlayer target, double minDist, double maxDist) {
        Vec3 look = target.getLookAngle();
        double lx = look.x;
        double lz = look.z;
        double len = Math.hypot(lx, lz);
        if (len < 1.0E-4) {
            lx = 0.0;
            lz = 1.0;
        } else {
            lx /= len;
            lz /= len;
        }

        for (int attempt = 0; attempt < 16; attempt++) {
            double angleDeg = 180.0 + ThreadLocalRandom.current().nextDouble(-110.0, 110.0);
            double rad = Math.toRadians(angleDeg);
            double rx = lx * Math.cos(rad) - lz * Math.sin(rad);
            double rz = lx * Math.sin(rad) + lz * Math.cos(rad);
            double dist = minDist + ThreadLocalRandom.current().nextDouble(Math.max(1.0, maxDist - minDist));
            int bx = (int) Math.floor(target.getX() + rx * dist);
            int bz = (int) Math.floor(target.getZ() + rz * dist);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            int baseY = target.getBlockY();
            for (int dy = 0; dy <= 6; dy++) {
                int[] ys = dy == 0 ? new int[]{baseY} : new int[]{baseY + dy, baseY - dy};
                for (int y : ys) {
                    if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(bx, y, bz);
                    boolean solidFloor = !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty();
                    boolean clear1 = level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
                    boolean clear2 = level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty();
                    if (solidFloor && clear1 && clear2) {
                        return new Vec3(bx + 0.5, y, bz + 0.5);
                    }
                }
            }
        }
        return computeOffsetBehind(target, minDist, 0.0);
    }

    private static BlockPos findNearestBlock(
            ServerLevel level,
            BlockPos origin,
            int radius,
            java.util.function.Predicate<BlockState> predicate,
            ServerPlayer gazePreferencePlayer
    ) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        Vec3 look = gazePreferencePlayer != null ? gazePreferencePlayer.getLookAngle() : null;
        Vec3 eye = gazePreferencePlayer != null ? gazePreferencePlayer.getEyePosition() : null;

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY() + 1, origin.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, origin.getY() + radius);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(origin.getX() + dx, y, origin.getZ() + dz);
                    BlockState state = level.getBlockState(cursor);
                    if (!predicate.test(state)) {
                        continue;
                    }
                    double distSq = cursor.distSqr(origin);
                    double score = distSq;
                    if (look != null && eye != null) {
                        Vec3 dir = Vec3.atCenterOf(cursor).subtract(eye);
                        if (dir.lengthSqr() > 1.0E-4 && look.dot(dir.normalize()) > 0.25) {
                            // Prefer blocks behind the player's gaze when possible.
                            score += 64.0;
                        }
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        best = cursor.immutable();
                    }
                }
            }
        }
        return best;
    }

    private static final class ScheduledTask {
        int remainingTicks;
        final Runnable action;

        ScheduledTask(int remainingTicks, Runnable action) {
            this.remainingTicks = remainingTicks;
            this.action = action;
        }
    }
}
