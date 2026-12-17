package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.mixin.ServerGamePacketListenerAccessor;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates Act 3 World Corruption (all 10 distinct corruption effects) and enforces the
 * Section 7.3 Safe Random Noclip Void-Fall Contract (solid non-tile-entity preconditions,
 * >= 2.0 hearts minimum HP, anti-fly-kick floating-counter reset, 2.5-3.5s noclip duration,
 * void/fall/suffocation invulnerability, verified coordinate restoration, and 1.5s grace).
 */
public final class Act3CorruptionManager {
    private static final Act3CorruptionManager INSTANCE = new Act3CorruptionManager();

    public static final int NOCLIP_MIN_DURATION_TICKS = 50; // 2.5s @ 20 TPS
    public static final int NOCLIP_MAX_DURATION_TICKS = 70; // 3.5s @ 20 TPS
    public static final int NOCLIP_POST_RETURN_GRACE_TICKS = 30; // 1.5s @ 20 TPS
    public static final int AUTO_CORRUPTION_INTERVAL_SECONDS = 45;

    private static final Set<Block> TERRAIN_FLICKER_SOURCES = Set.of(
            Blocks.STONE,
            Blocks.DEEPSLATE,
            Blocks.GRASS_BLOCK,
            Blocks.DIRT,
            Blocks.COARSE_DIRT,
            Blocks.SAND,
            Blocks.GRAVEL,
            Blocks.COBBLESTONE,
            Blocks.ANDESITE,
            Blocks.DIORITE,
            Blocks.GRANITE,
            Blocks.TUFF,
            Blocks.OAK_PLANKS
    );

    private static final List<Block> TERRAIN_FLICKER_SPOOF_BLOCKS = List.of(
            Blocks.NETHERRACK,
            Blocks.SOUL_SAND,
            Blocks.CRYING_OBSIDIAN,
            Blocks.CONCRETE.black()
    );

    public enum CorruptionEffect {
        NOCLIP_VOID_FALL,
        CAMERA_ROLL,
        ITEM_TEXTURE_SWAP,
        DEEP_FRY_PULSE,
        SKY_WARP,
        AUDIO_WARP,
        MOB_FREEZE_STARE,
        TEXT_CORRUPTION,
        TERRAIN_FLICKER,
        TIME_JITTER
    }

    public record NoclipCheckResult(boolean allowed, String rejectReason) {
    }

    private final AtomicBoolean eventsRegistered = new AtomicBoolean(false);
    private final Map<UUID, NoclipSession> activeNoclips = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> postReturnGraceTicks = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerCorruptionOverlay> playerOverlays = new ConcurrentHashMap<>();
    private final Map<UUID, TerrainFlickerSession> activeTerrainFlickers = new ConcurrentHashMap<>();
    private final Map<UUID, FrozenMobStareSession> frozenMobStares = new ConcurrentHashMap<>();
    private final List<DelayedServerAction> delayedActions = new ArrayList<>();

    private long serverTickCounter = 0L;
    private int autoEvalSeconds = 0;

    private Act3CorruptionManager() {
    }

    public static Act3CorruptionManager getInstance() {
        return INSTANCE;
    }

    public void register() {
        if (!eventsRegistered.compareAndSet(false, true)) {
            return;
        }
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer sp && isPlayerNoclipProtected(sp.getUUID(), source)) {
                return false;
            }
            return true;
        });
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_NOCLIP_VOID_FALL,
                this::executeNoclipVoidFall);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_CAMERA_ROLL,
                this::executeCameraRoll);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_ITEM_TEXTURE_SWAP,
                this::executeItemTextureSwap);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_DEEP_FRY_PULSE,
                this::executeDeepFryPulse);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_SKY_WARP,
                this::executeSkyWarp);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_AUDIO_WARP,
                this::executeAudioWarp);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_MOB_FREEZE_STARE,
                this::executeMobFreezeStare);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_TEXT_CORRUPTION,
                this::executeTextCorruption);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_TERRAIN_FLICKER,
                this::executeTerrainFlicker);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT3_TIME_JITTER,
                this::executeTimeJitter);
    }

    public static NoclipCheckResult evaluateNoclipPreconditions(
            boolean onGround,
            boolean standingOnSolidNonTileEntity,
            boolean twoBlockHeadroomClear,
            boolean inLiquid,
            boolean inVehicle,
            boolean inPortal,
            boolean inVoidPlane,
            boolean isSpectator,
            boolean inActiveChase,
            boolean alreadyInNoclip,
            float health,
            double configuredMinHearts
    ) {
        if (alreadyInNoclip) {
            return new NoclipCheckResult(false, "Player is already inside an active noclip void-fall.");
        }
        if (isSpectator) {
            return new NoclipCheckResult(false, "Player is in spectator mode.");
        }
        if (inVoidPlane) {
            return new NoclipCheckResult(false, "Player is inside sigma_optimisation:void_plane.");
        }
        if (inActiveChase) {
            return new NoclipCheckResult(false, "Player is currently in an active Tier 3 chase.");
        }
        if (!onGround) {
            return new NoclipCheckResult(false, "Player must be standing solidly on the ground.");
        }
        if (!standingOnSolidNonTileEntity) {
            return new NoclipCheckResult(false, "Standing block must be a solid non-tile-entity block.");
        }
        if (!twoBlockHeadroomClear) {
            return new NoclipCheckResult(false, "Return coordinate does not have 2 blocks of clear headroom.");
        }
        if (inLiquid) {
            return new NoclipCheckResult(false, "Player cannot be in water or lava.");
        }
        if (inVehicle) {
            return new NoclipCheckResult(false, "Player cannot be riding a vehicle/entity.");
        }
        if (inPortal) {
            return new NoclipCheckResult(false, "Player cannot be inside a portal.");
        }
        double clampedHearts = Double.isNaN(configuredMinHearts)
                ? SigmaSettings.MIN_ALLOWED_NOCLIP_HEARTS
                : Math.max(SigmaSettings.MIN_ALLOWED_NOCLIP_HEARTS, configuredMinHearts);
        float minHealth = (float) (clampedHearts * 2.0);
        if (health <= minHealth) {
            return new NoclipCheckResult(false, String.format(
                    Locale.ROOT,
                    "Player health (%.1f) must exceed safety floor (> %.1f HP).",
                    health,
                    minHealth
            ));
        }
        return new NoclipCheckResult(true, "");
    }

    public static boolean isNoclipProtectedDamage(DamageSource source) {
        if (source == null) {
            return false;
        }
        return source.is(DamageTypes.FELL_OUT_OF_WORLD)
                || source.is(DamageTypes.FALL)
                || source.is(DamageTypes.IN_WALL)
                || source.is(DamageTypes.CRAMMING)
                || source.is(DamageTypes.FLY_INTO_WALL);
    }

    public boolean isPlayerNoclipActive(UUID playerUuid) {
        return playerUuid != null && activeNoclips.containsKey(playerUuid);
    }

    public boolean isPlayerNoclipProtected(UUID playerUuid, DamageSource source) {
        if (playerUuid == null || !isNoclipProtectedDamage(source)) {
            return false;
        }
        if (activeNoclips.containsKey(playerUuid)) {
            return true;
        }
        Integer grace = postReturnGraceTicks.get(playerUuid);
        return grace != null && grace > 0;
    }

    public static int computeAct3RollDurationTicks(int baseTicks) {
        return Math.max(40, Math.min(400, baseTicks));
    }

    public SigmaPayloads.CorruptionStatePayload buildEffectiveCorruptionPayload(
            ServerPlayer player,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        SigmaPayloads.CorruptionStatePayload base = ServerNetworkHandler.buildCorruptionPayload(state, settings);
        if (player == null || state == null || settings == null) {
            return base;
        }
        if (state.isShrineBanished() || state.getCurrentAct() == HorrorAct.EPILOGUE_BANISHED) {
            return base;
        }
        PlayerCorruptionOverlay overlay = playerOverlays.get(player.getUUID());
        if (overlay == null || overlay.expiresAtTick <= serverTickCounter) {
            return base;
        }

        float roll = settings.endgame.cameraRollEnabled
                ? Math.max(-12.0f, Math.min(12.0f, base.cameraRollDegrees() + overlay.extraRollDegrees))
                : 0.0f;
        long seed = settings.endgame.itemTextureSwapEnabled
                ? (overlay.itemSwapSeed != 0L ? overlay.itemSwapSeed : base.itemTextureSwapSeed())
                : 0L;
        float deepFry = settings.endgame.deepFryShaderEnabled
                ? Math.max(base.deepFryIntensity(), Math.min((float) settings.endgame.deepFryMaxIntensity, overlay.deepFryIntensity))
                : 0.0f;
        float moonScale = Math.max(base.moonScale(), overlay.moonScale);

        return new SigmaPayloads.CorruptionStatePayload(
                base.actNumber(),
                roll,
                seed,
                deepFry,
                moonScale,
                base.moonMode()
        );
    }

    public void onEnterAct3(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator() || VoidPlaneManager.isInVoidPlane(player)) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (dossier != null && dossier.exempt) {
                continue;
            }
            sendPlayerSound(player, SoundEvents.AMBIENT_CAVE.value(), 0.85f, 0.56f);
            sendPlayerSound(player, SoundEvents.PORTAL_AMBIENT, 0.55f, 0.62f);
            if (settings.integration.macBridgeEnabled && settings.integration.macBrightnessControlEnabled) {
                ServerNetworkHandler.send(player, new SigmaPayloads.MacDirectivePayload(
                        SigmaPayloads.MacDirectivePayload.Action.PULSE_BRIGHTNESS,
                        0.42f,
                        1800,
                        ""
                ));
            }
        }
        if (settings.endgame.act4ShrineEnabled && state.getAct4CluesDeliveredCount() == 0) {
            scheduleDelayed(80, srv -> Act4BanishmentManager.getInstance().deliverClueToOnlinePlayers(
                    srv, 1, WorldHorrorState.get(srv), SettingsManager.getInstance().get()
            ));
        }
        SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Entered Act 3: World Corruption active");
    }

    public DirectorTriggerRegistry.TriggerResult executeNoclipVoidFall(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.endgame.noclipVoidFallEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 3 Noclip Void-Fall is disabled in settings.");
        }
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Noclip Void-Fall requires an online target player.");
        }
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Suppressed during Act 4 finale or post-banishment.");
        }

        UUID uuid = target.getUUID();
        ServerLevel level = target.level();
        BlockPos feetPos = target.blockPosition();
        BlockPos belowPos = feetPos.below();
        BlockState belowState = level.getBlockState(belowPos);
        boolean solidNonTile = !belowState.isAir()
                && !belowState.hasBlockEntity()
                && !belowState.getCollisionShape(level, belowPos).isEmpty();
        boolean twoClear = level.getBlockState(feetPos).getCollisionShape(level, feetPos).isEmpty()
                && level.getBlockState(feetPos.above()).getCollisionShape(level, feetPos.above()).isEmpty();
        boolean inPortal = target.portalProcess != null && target.portalProcess.isInsidePortalThisTick();

        double minHearts = settings != null ? settings.endgame.noclipMinHealthHearts : SigmaSettings.MIN_ALLOWED_NOCLIP_HEARTS;
        NoclipCheckResult check = evaluateNoclipPreconditions(
                target.onGround(),
                solidNonTile,
                twoClear,
                target.isInLiquid(),
                target.isPassenger(),
                inPortal,
                VoidPlaneManager.isInVoidPlane(target),
                target.isSpectator(),
                HorrorSuppressionManager.getInstance().isPlayerInChase(uuid),
                activeNoclips.containsKey(uuid),
                target.getHealth(),
                minHearts
        );
        if (!check.allowed()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Noclip precondition failed: " + check.rejectReason());
        }

        WorldHorrorState.SavedReturnPos savedPos = new WorldHorrorState.SavedReturnPos(
                level.dimension().identifier().toString(),
                target.getX(),
                target.getY(),
                target.getZ(),
                target.getYRot(),
                target.getXRot()
        );
        if (state != null) {
            state.putNoclipReturnPosition(uuid, savedPos);
            state.addGlobalTension(8.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }

        int durationTicks = ThreadLocalRandom.current().nextInt(NOCLIP_MIN_DURATION_TICKS, NOCLIP_MAX_DURATION_TICKS + 1);
        NoclipSession session = new NoclipSession(uuid, savedPos, durationTicks);
        activeNoclips.put(uuid, session);

        resetAntiFlyCounters(target);
        target.noPhysics = true;
        target.resetFallDistance();
        target.setDeltaMovement(0.0, -0.58, 0.0);
        target.needsSync = true;
        target.addEffect(new MobEffectInstance(MobEffects.DARKNESS, durationTicks + 15, 0, false, false, false));

        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true, 0.45f, 0.65f, 0.85f, false, durationTicks + 12
        ));
        sendPlayerSound(target, SoundEvents.WARDEN_ROAR, 0.90f, 0.55f);
        sendPlayerSound(target, SoundEvents.AMBIENT_CAVE.value(), 1.10f, 0.52f);

        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 8);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Experienced Act 3 Noclip Void-Fall");
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(uuid, System.currentTimeMillis());

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Started safe Act 3 Noclip Void-Fall for {} ({} ticks, return=({}, {}, {}))",
                target.getName().getString(),
                durationTicks,
                String.format(Locale.ROOT, "%.1f", savedPos.x()),
                String.format(Locale.ROOT, "%.1f", savedPos.y()),
                String.format(Locale.ROOT, "%.1f", savedPos.z())
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format(Locale.ROOT, "Started safe Act 3 Noclip Void-Fall for %s (%d ticks).",
                        target.getName().getString(), durationTicks)
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeCameraRoll(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.endgame.cameraRollEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 3 Camera Roll is disabled in settings.");
        }
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Camera Roll", state);
        }
        float sign = ThreadLocalRandom.current().nextBoolean() ? 1.0f : -1.0f;
        float surgeDeg = sign * (5.0f + ThreadLocalRandom.current().nextFloat() * 4.5f);
        applyOverlayPulse(target, state, settings, surgeDeg, 0L, 0.0f, 1.0f, 160);
        sendPlayerSound(target, SoundEvents.AMBIENT_CAVE.value(), 0.70f, 0.65f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format(Locale.ROOT, "Dispatched %.1f deg horizon tilt surge to %s.",
                        surgeDeg, target.getName().getString())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeItemTextureSwap(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.endgame.itemTextureSwapEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 3 Item Texture Swap is disabled in settings.");
        }
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Item Texture Swap", state);
        }
        long seed = ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE);
        applyOverlayPulse(target, state, settings, 0.0f, seed, 0.0f, 1.0f, 240);
        sendPlayerSound(target, SoundEvents.ENDERMAN_STARE, 0.45f, 0.52f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Dispatched client item atlas glitch seed to " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeDeepFryPulse(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.endgame.deepFryShaderEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Deep-Fry shader is disabled in settings.");
        }
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Deep-Fry LUT Pulse", state);
        }
        float intensity = settings != null
                ? (float) Math.max(0.20, Math.min(1.0, settings.endgame.deepFryMaxIntensity))
                : 0.75f;
        applyOverlayPulse(target, state, settings, 1.8f, 0L, intensity, 1.0f, 160);
        sendPlayerSound(target, SoundEvents.WARDEN_HEARTBEAT, 0.90f, 0.75f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format(Locale.ROOT, "Dispatched Deep-Fry post-blit pulse (%.2f) to %s.",
                        intensity, target.getName().getString())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeSkyWarp(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Sky Warp", state);
        }
        float scale = 1.85f + ThreadLocalRandom.current().nextFloat() * 0.55f;
        applyOverlayPulse(target, state, settings, 0.0f, 0L, 0.0f, scale, 280);
        sendPlayerSound(target, SoundEvents.AMBIENT_CAVE.value(), 0.75f, 0.50f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format(Locale.ROOT, "Dispatched looming sky warp (moonScale=%.2f) to %s.",
                        scale, target.getName().getString())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeAudioWarp(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Audio Warp", state);
        }
        sendPlayerSound(target, SoundEvents.BELL_RESONATE, 0.90f, 0.50f);
        sendPlayerSound(target, SoundEvents.PORTAL_TRIGGER, 0.65f, 0.54f);
        if (settings != null && settings.integration.macBridgeEnabled && settings.integration.macVolumeDipEnabled) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.DIP_VOLUME, 0.0f, 18, ""
            ));
            UUID targetUuid = target.getUUID();
            scheduleDelayed(80, srv -> {
                ServerPlayer online = srv.getPlayerList().getPlayer(targetUuid);
                if (online != null) {
                    ServerNetworkHandler.send(online, new SigmaPayloads.MacDirectivePayload(
                            SigmaPayloads.MacDirectivePayload.Action.RESTORE_VOLUME, 1.0f, 0, ""
                    ));
                }
            });
        }
        PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 3);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played pitch-warped bell/portal distortion for " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeMobFreezeStare(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Mob Freeze Stare", state);
        }
        ServerLevel level = target.level();
        AABB box = target.getBoundingBox().inflate(24.0);
        List<Mob> mobs = level.getEntitiesOfClass(Mob.class, box,
                m -> (m instanceof Animal || m instanceof AbstractVillager) && m.isAlive() && !m.isRemoved());
        if (mobs.isEmpty()) {
            return new DirectorTriggerRegistry.TriggerResult(false,
                    "No passive mobs or villagers within 24 blocks of " + target.getName().getString() + ".");
        }

        List<UUID> mobUuids = new ArrayList<>();
        for (int i = 0; i < Math.min(8, mobs.size()); i++) {
            Mob mob = mobs.get(i);
            mobUuids.add(mob.getUUID());
            mob.getNavigation().stop();
            mob.setDeltaMovement(Vec3.ZERO);
            snapMobLookAtPlayer(mob, target);
        }
        frozenMobStares.put(target.getUUID(), new FrozenMobStareSession(
                target.getUUID(),
                level.dimension().identifier().toString(),
                mobUuids,
                100
        ));
        sendPlayerSound(target, SoundEvents.CREAKING_AMBIENT, 0.70f, 0.62f);
        PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 4);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Froze " + mobUuids.size() + " nearby passive mob(s) to stare at " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeTextCorruption(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Text Corruption", state);
        }
        UUID uuid = target.getUUID();
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
        String personalName = AsymmetricParanoiaManager.resolvePersonalName(dossier, target.getName().getString());

        target.sendOverlayMessage(Component.literal("§§§ ").withStyle(ChatFormatting.DARK_RED, ChatFormatting.OBFUSCATED)
                .append(Component.literal(personalName).withStyle(ChatFormatting.RED, ChatFormatting.BOLD))
                .append(Component.literal(" §§§").withStyle(ChatFormatting.DARK_RED, ChatFormatting.OBFUSCATED)));

        String whisperLine;
        if (dossier != null && dossier.lastTelemetry != null && dossier.lastTelemetry.batteryPercent > 0
                && dossier.lastTelemetry.batteryPercent <= 30) {
            whisperLine = String.format(Locale.ROOT,
                    "Herobrine whispers to you: %d%% left, %s. Will the screen go dark first?",
                    dossier.lastTelemetry.batteryPercent, personalName);
        } else if (dossier != null && dossier.lastTelemetry != null
                && (dossier.lastTelemetry.localHour >= 22 || dossier.lastTelemetry.localHour < 5)) {
            whisperLine = String.format(Locale.ROOT,
                    "Herobrine whispers to you: %02d:%02d is too late to still be awake, %s.",
                    dossier.lastTelemetry.localHour, dossier.lastTelemetry.localMinute, personalName);
        } else {
            whisperLine = "Herobrine whispers to you: The ground remembers your name, " + personalName + ".";
        }

        boolean sentWhisper = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                uuid,
                whisperLine,
                140
        ));
        if (!sentWhisper) {
            target.sendSystemMessage(Component.literal(whisperLine).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
        }

        if (settings != null && settings.integration.macBridgeEnabled && settings.integration.macWindowTitleEnabled) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.SET_WINDOW_TITLE,
                    0.0f,
                    0,
                    "Minecraft 26.3 — " + personalName
            ));
            scheduleDelayed(100, srv -> {
                ServerPlayer online = srv.getPlayerList().getPlayer(uuid);
                if (online != null) {
                    ServerNetworkHandler.send(online, new SigmaPayloads.MacDirectivePayload(
                            SigmaPayloads.MacDirectivePayload.Action.RESET_WINDOW_TITLE,
                            0.0f,
                            0,
                            ""
                    ));
                }
            });
        }
        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 4);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Sent obfuscated HUD, personal whisper, and window title glitch to " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeTerrainFlicker(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Terrain Flicker", state);
        }
        ServerLevel level = target.level();
        BlockPos origin = target.blockPosition();
        List<BlockPos> candidates = new ArrayList<>();
        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                for (int dy = -2; dy <= 2; dy++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!level.isLoaded(pos)) {
                        continue;
                    }
                    BlockState bs = level.getBlockState(pos);
                    if (!bs.hasBlockEntity() && TERRAIN_FLICKER_SOURCES.contains(bs.getBlock())) {
                        candidates.add(pos.immutable());
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            return new DirectorTriggerRegistry.TriggerResult(false,
                    "No natural solid terrain blocks found around " + target.getName().getString() + ".");
        }

        restorePlayerTerrainFlicker(server, target.getUUID());
        int count = Math.min(20, Math.max(1, candidates.size()));
        List<BlockPos> chosen = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int pick = ThreadLocalRandom.current().nextInt(candidates.size());
            BlockPos pos = candidates.remove(pick);
            chosen.add(pos);
            Block spoof = TERRAIN_FLICKER_SPOOF_BLOCKS.get(
                    ThreadLocalRandom.current().nextInt(TERRAIN_FLICKER_SPOOF_BLOCKS.size())
            );
            target.connection.send(new ClientboundBlockUpdatePacket(pos, spoof.defaultBlockState()));
        }
        activeTerrainFlickers.put(target.getUUID(), new TerrainFlickerSession(
                target.getUUID(),
                level.dimension().identifier().toString(),
                chosen,
                60
        ));
        sendPlayerSound(target, SoundEvents.NETHERRACK_BREAK, 0.70f, 0.65f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Flickered " + chosen.size() + " client-only terrain blocks around " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeTimeJitter(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return suppressed("Time Jitter", state);
        }
        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true, 0.12f, 0.32f, 0.88f, false, 70
        ));
        target.addEffect(new MobEffectInstance(MobEffects.DARKNESS, 60, 0, false, false, false));
        sendPlayerSound(target, SoundEvents.BELL_BLOCK, 0.80f, 0.55f);
        if (settings != null && settings.integration.macBridgeEnabled && settings.integration.macBrightnessControlEnabled) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.PULSE_BRIGHTNESS,
                    0.45f,
                    1600,
                    ""
            ));
        }
        PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 3);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Triggered 70-tick reality time jitter for " + target.getName().getString() + "."
        );
    }

    public synchronized void tick(MinecraftServer server) {
        if (server == null) {
            return;
        }
        serverTickCounter++;

        if (!delayedActions.isEmpty()) {
            List<java.util.function.Consumer<MinecraftServer>> ready = new ArrayList<>();
            Iterator<DelayedServerAction> it = delayedActions.iterator();
            while (it.hasNext()) {
                DelayedServerAction action = it.next();
                action.remainingTicks--;
                if (action.remainingTicks <= 0) {
                    ready.add(action.callback);
                    it.remove();
                }
            }
            for (java.util.function.Consumer<MinecraftServer> cb : ready) {
                try {
                    cb.accept(server);
                } catch (Exception ex) {
                    SigmaOptimisationMod.LOGGER.warn("[SigmaOptimisation] Act 3 delayed action error: {}", ex.getMessage());
                }
            }
        }

        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();

        // 1. Tick post-return noclip grace invulnerability
        if (!postReturnGraceTicks.isEmpty()) {
            Iterator<Map.Entry<UUID, Integer>> it = postReturnGraceTicks.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Integer> entry = it.next();
                int next = entry.getValue() - 1;
                if (next <= 0) {
                    it.remove();
                } else {
                    entry.setValue(next);
                }
            }
        }

        // 2. Tick active safe Noclip Void-Fall sessions
        if (!activeNoclips.isEmpty()) {
            Iterator<Map.Entry<UUID, NoclipSession>> it = activeNoclips.entrySet().iterator();
            while (it.hasNext()) {
                NoclipSession session = it.next().getValue();
                ServerPlayer player = server.getPlayerList().getPlayer(session.playerUuid);
                if (player == null) {
                    it.remove();
                    continue;
                }
                if (VoidPlaneManager.isInVoidPlane(player)
                        || HorrorSuppressionManager.getInstance().isPlayerInChase(session.playerUuid)) {
                    it.remove();
                    completeNoclipSession(server, player, session, state);
                    continue;
                }
                session.elapsedTicks++;
                resetAntiFlyCounters(player);
                player.noPhysics = true;
                player.resetFallDistance();

                if (session.elapsedTicks >= session.durationTicks) {
                    it.remove();
                    completeNoclipSession(server, player, session, state);
                    continue;
                }

                spoofColumnShaftForNoclip(player, session);
                player.setDeltaMovement(0.0, -0.58, 0.0);
                player.needsSync = true;
                if (session.elapsedTicks % 10 == 0) {
                    player.level().sendParticles(ParticleTypes.ASH,
                            player.getX(), player.getY() + 0.5, player.getZ(),
                            6, 0.35, 0.45, 0.35, 0.02);
                }
            }
        }

        // 3. Tick temporary terrain flickers
        if (!activeTerrainFlickers.isEmpty()) {
            Iterator<Map.Entry<UUID, TerrainFlickerSession>> it = activeTerrainFlickers.entrySet().iterator();
            while (it.hasNext()) {
                TerrainFlickerSession flicker = it.next().getValue();
                flicker.remainingTicks--;
                if (flicker.remainingTicks <= 0) {
                    it.remove();
                    restoreTerrainFlicker(server, flicker);
                }
            }
        }

        // 4. Tick frozen mob stares
        if (!frozenMobStares.isEmpty()) {
            Iterator<Map.Entry<UUID, FrozenMobStareSession>> it = frozenMobStares.entrySet().iterator();
            while (it.hasNext()) {
                FrozenMobStareSession stare = it.next().getValue();
                stare.remainingTicks--;
                ServerPlayer target = server.getPlayerList().getPlayer(stare.targetUuid);
                ServerLevel level = resolveLevel(server, stare.dimensionId);
                if (stare.remainingTicks <= 0 || target == null || !target.isAlive() || level == null) {
                    it.remove();
                    continue;
                }
                for (UUID mobId : stare.mobUuids) {
                    Entity raw = level.getEntity(mobId);
                    if (raw instanceof Mob mob && mob.isAlive() && !mob.isRemoved()) {
                        mob.getNavigation().stop();
                        mob.setDeltaMovement(Vec3.ZERO);
                        snapMobLookAtPlayer(mob, target);
                    }
                }
            }
        }

        // 5. Expire per-player corruption overlay pulses
        if (!playerOverlays.isEmpty()) {
            Iterator<Map.Entry<UUID, PlayerCorruptionOverlay>> it = playerOverlays.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, PlayerCorruptionOverlay> entry = it.next();
                if (entry.getValue().expiresAtTick <= serverTickCounter) {
                    UUID uuid = entry.getKey();
                    it.remove();
                    ServerPlayer online = server.getPlayerList().getPlayer(uuid);
                    if (online != null) {
                        ServerNetworkHandler.syncCorruptionState(online, state, settings);
                    }
                }
            }
        }
    }

    public synchronized void tickOneSecond(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        if (!settings.core.masterEnabled
                || state.isDirectorPaused()
                || state.getCurrentAct() != HorrorAct.ACT_3_CORRUPTION
                || !settings.endgame.act3CorruptionEnabled
                || HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
            return;
        }

        autoEvalSeconds++;
        if (autoEvalSeconds < AUTO_CORRUPTION_INTERVAL_SECONDS) {
            return;
        }
        autoEvalSeconds = 0;

        List<ServerPlayer> candidates = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!player.isAlive()
                    || player.isSpectator()
                    || VoidPlaneManager.isInVoidPlane(player)
                    || activeNoclips.containsKey(player.getUUID())
                    || HorrorSuppressionManager.getInstance().isPlayerInChase(player.getUUID())) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (dossier != null && dossier.exempt) {
                continue;
            }
            candidates.add(player);
        }
        if (candidates.isEmpty()) {
            return;
        }

        ServerPlayer target = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        List<CorruptionEffect> pool = new ArrayList<>();
        if (settings.endgame.noclipVoidFallEnabled
                && ThreadLocalRandom.current().nextInt(100) < settings.endgame.noclipVoidFallChancePercent) {
            pool.add(CorruptionEffect.NOCLIP_VOID_FALL);
        }
        if (settings.endgame.cameraRollEnabled) pool.add(CorruptionEffect.CAMERA_ROLL);
        if (settings.endgame.itemTextureSwapEnabled) pool.add(CorruptionEffect.ITEM_TEXTURE_SWAP);
        if (settings.endgame.deepFryShaderEnabled) pool.add(CorruptionEffect.DEEP_FRY_PULSE);
        pool.add(CorruptionEffect.SKY_WARP);
        pool.add(CorruptionEffect.AUDIO_WARP);
        pool.add(CorruptionEffect.MOB_FREEZE_STARE);
        pool.add(CorruptionEffect.TEXT_CORRUPTION);
        pool.add(CorruptionEffect.TERRAIN_FLICKER);
        pool.add(CorruptionEffect.TIME_JITTER);

        CorruptionEffect chosen = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
        switch (chosen) {
            case NOCLIP_VOID_FALL -> {
                DirectorTriggerRegistry.TriggerResult noclipRes = executeNoclipVoidFall(server, target, state, settings);
                if (!noclipRes.executed()) {
                    executeTerrainFlicker(server, target, state, settings);
                }
            }
            case CAMERA_ROLL -> executeCameraRoll(server, target, state, settings);
            case ITEM_TEXTURE_SWAP -> executeItemTextureSwap(server, target, state, settings);
            case DEEP_FRY_PULSE -> executeDeepFryPulse(server, target, state, settings);
            case SKY_WARP -> executeSkyWarp(server, target, state, settings);
            case AUDIO_WARP -> executeAudioWarp(server, target, state, settings);
            case MOB_FREEZE_STARE -> {
                DirectorTriggerRegistry.TriggerResult mobRes = executeMobFreezeStare(server, target, state, settings);
                if (!mobRes.executed()) {
                    executeTextCorruption(server, target, state, settings);
                }
            }
            case TEXT_CORRUPTION -> executeTextCorruption(server, target, state, settings);
            case TERRAIN_FLICKER -> executeTerrainFlicker(server, target, state, settings);
            case TIME_JITTER -> executeTimeJitter(server, target, state, settings);
        }

        // Progress Act 4 clues organically mid-Act 3
        if (settings.endgame.act4ShrineEnabled && !state.isShrineBanished()) {
            int clues = state.getAct4CluesDeliveredCount();
            if (clues == 1 && state.getGlobalTension() >= 55.0f) {
                Act4BanishmentManager.getInstance().deliverClueToOnlinePlayers(server, 2, state, settings);
            } else if (clues == 2 && state.getGlobalTension() >= 75.0f) {
                Act4BanishmentManager.getInstance().deliverClueToOnlinePlayers(server, 3, state, settings);
            }
        }
    }

    public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        WorldHorrorState state = WorldHorrorState.get(server);
        WorldHorrorState.SavedReturnPos savedNoclip = state.removeNoclipReturnPosition(uuid).orElse(null);
        if (savedNoclip != null) {
            player.noPhysics = false;
            player.resetFallDistance();
            player.setDeltaMovement(Vec3.ZERO);
            teleportToSavedPos(server, player, savedNoclip);
            resetAntiFlyCounters(player);
            postReturnGraceTicks.put(uuid, NOCLIP_POST_RETURN_GRACE_TICKS);
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Restored {} from interrupted noclip session on login",
                    player.getName().getString()
            );
        }
    }

    public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        playerOverlays.remove(uuid);
        postReturnGraceTicks.remove(uuid);
        frozenMobStares.remove(uuid);
        restorePlayerTerrainFlicker(server, uuid);

        NoclipSession active = activeNoclips.remove(uuid);
        if (active != null && server != null) {
            WorldHorrorState state = WorldHorrorState.get(server);
            completeNoclipSession(server, player, active, state);
        }
    }

    public synchronized void clearAll(MinecraftServer server) {
        if (server != null) {
            WorldHorrorState state = WorldHorrorState.get(server);
            for (NoclipSession session : new ArrayList<>(activeNoclips.values())) {
                ServerPlayer player = server.getPlayerList().getPlayer(session.playerUuid);
                if (player != null) {
                    completeNoclipSession(server, player, session, state);
                } else {
                    state.removeNoclipReturnPosition(session.playerUuid);
                }
            }
            for (TerrainFlickerSession flicker : new ArrayList<>(activeTerrainFlickers.values())) {
                restoreTerrainFlicker(server, flicker);
            }
        }
        activeNoclips.clear();
        postReturnGraceTicks.clear();
        playerOverlays.clear();
        activeTerrainFlickers.clear();
        frozenMobStares.clear();
        delayedActions.clear();
        if (server != null) {
            ServerNetworkHandler.broadcastCorruptionState(server, WorldHorrorState.get(server), SettingsManager.getInstance().get());
        }
    }

    public synchronized void reset() {
        activeNoclips.clear();
        postReturnGraceTicks.clear();
        playerOverlays.clear();
        activeTerrainFlickers.clear();
        frozenMobStares.clear();
        delayedActions.clear();
        serverTickCounter = 0L;
        autoEvalSeconds = 0;
    }

    private void applyOverlayPulse(
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings,
            float extraRollDegrees,
            long itemSwapSeed,
            float deepFryIntensity,
            float moonScale,
            int durationTicks
    ) {
        if (target == null) {
            return;
        }
        int safeDuration = computeAct3RollDurationTicks(durationTicks);
        playerOverlays.put(target.getUUID(), new PlayerCorruptionOverlay(
                extraRollDegrees,
                itemSwapSeed,
                deepFryIntensity,
                moonScale,
                serverTickCounter + safeDuration
        ));
        ServerNetworkHandler.syncCorruptionState(target, state, settings);
        if (state != null) {
            state.addGlobalTension(3.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 2);
    }

    private void completeNoclipSession(
            MinecraftServer server,
            ServerPlayer player,
            NoclipSession session,
            WorldHorrorState state
    ) {
        if (player == null || session == null) {
            return;
        }
        restoreNoclipSpoofedBlocks(server, player, session);
        player.noPhysics = false;
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
        player.needsSync = true;
        teleportToSavedPos(server, player, session.returnPos);
        resetAntiFlyCounters(player);
        postReturnGraceTicks.put(session.playerUuid, NOCLIP_POST_RETURN_GRACE_TICKS);
        if (state != null) {
            state.removeNoclipReturnPosition(session.playerUuid);
        }
        ServerNetworkHandler.send(player, new SigmaPayloads.ChaseOverlayPayload(
                false, 0.0f, 0.0f, 1.0f, false, 0
        ));
    }

    private static void spoofColumnShaftForNoclip(ServerPlayer player, NoclipSession session) {
        ServerLevel level = player.level();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int minY = level.getMinY();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -3; dy <= 1; dy++) {
                    int y = py + dy;
                    if (y < minY) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(px + dx, y, pz + dz);
                    if (!level.isLoaded(pos)) {
                        continue;
                    }
                    BlockState real = level.getBlockState(pos);
                    if (!real.isAir() && session.spoofedBlocks.add(pos.immutable())) {
                        player.connection.send(new ClientboundBlockUpdatePacket(pos, Blocks.AIR.defaultBlockState()));
                    }
                }
            }
        }
    }

    private static void restoreNoclipSpoofedBlocks(MinecraftServer server, ServerPlayer player, NoclipSession session) {
        if (player == null || session.spoofedBlocks.isEmpty()) {
            return;
        }
        ServerLevel returnLevel = resolveLevel(server, session.returnPos.dimensionId());
        if (returnLevel == null) {
            returnLevel = player.level();
        }
        for (BlockPos pos : session.spoofedBlocks) {
            if (returnLevel.isLoaded(pos)) {
                player.connection.send(new ClientboundBlockUpdatePacket(pos, returnLevel.getBlockState(pos)));
            }
        }
        session.spoofedBlocks.clear();
    }

    private static void teleportToSavedPos(
            MinecraftServer server,
            ServerPlayer player,
            WorldHorrorState.SavedReturnPos saved
    ) {
        if (server == null || player == null || saved == null) {
            return;
        }
        ServerLevel destLevel = resolveLevel(server, saved.dimensionId());
        if (destLevel == null) {
            destLevel = server.overworld();
        }
        player.stopRiding();
        player.teleport(new TeleportTransition(
                destLevel,
                new Vec3(saved.x(), saved.y(), saved.z()),
                Vec3.ZERO,
                saved.yaw(),
                saved.pitch(),
                Set.of(),
                TeleportTransition.DO_NOTHING
        ));
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
    }

    private static void resetAntiFlyCounters(ServerPlayer player) {
        if (player != null && player.connection instanceof ServerGamePacketListenerAccessor accessor) {
            accessor.sigma$setAboveGroundTickCount(0);
            accessor.sigma$setClientIsFloating(false);
            accessor.sigma$setAboveGroundVehicleTickCount(0);
            accessor.sigma$setClientVehicleIsFloating(false);
        }
    }

    private void restorePlayerTerrainFlicker(MinecraftServer server, UUID playerUuid) {
        if (playerUuid == null) {
            return;
        }
        TerrainFlickerSession flicker = activeTerrainFlickers.remove(playerUuid);
        if (flicker != null) {
            restoreTerrainFlicker(server, flicker);
        }
    }

    private static void restoreTerrainFlicker(MinecraftServer server, TerrainFlickerSession flicker) {
        if (server == null || flicker == null) {
            return;
        }
        ServerPlayer player = server.getPlayerList().getPlayer(flicker.playerUuid);
        ServerLevel level = resolveLevel(server, flicker.dimensionId);
        if (player == null || level == null) {
            return;
        }
        for (BlockPos pos : flicker.blocks) {
            if (level.isLoaded(pos)) {
                player.connection.send(new ClientboundBlockUpdatePacket(pos, level.getBlockState(pos)));
            }
        }
    }

    private static void snapMobLookAtPlayer(Mob mob, ServerPlayer target) {
        double dx = target.getX() - mob.getX();
        double dy = target.getEyeY() - mob.getEyeY();
        double dz = target.getZ() - mob.getZ();
        double horiz = Math.max(1.0E-4, Math.hypot(dx, dz));
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        mob.setYRot(yaw);
        mob.setYHeadRot(yaw);
        mob.setYBodyRot(yaw);
        mob.setXRot(pitch);
        mob.getLookControl().setLookAt(target, 90.0f, 90.0f);
    }

    private static void sendPlayerSound(ServerPlayer target, SoundEvent sound, float volume, float pitch) {
        if (target == null || sound == null) {
            return;
        }
        Holder<SoundEvent> holder = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound);
        target.connection.send(new ClientboundSoundPacket(
                holder,
                SoundSource.AMBIENT,
                target.getX(),
                target.getY() + 1.0,
                target.getZ(),
                volume,
                pitch,
                target.level().getRandom().nextLong()
        ));
    }

    private static ServerLevel resolveLevel(MinecraftServer server, String dimensionId) {
        if (server == null || dimensionId == null || dimensionId.isBlank()) {
            return null;
        }
        try {
            Identifier id = Identifier.parse(dimensionId);
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
            return server.getLevel(key);
        } catch (Exception ex) {
            return null;
        }
    }

    private synchronized void scheduleDelayed(int delayTicks, java.util.function.Consumer<MinecraftServer> callback) {
        delayedActions.add(new DelayedServerAction(Math.max(1, delayTicks), callback));
    }

    private static DirectorTriggerRegistry.TriggerResult suppressed(String label, WorldHorrorState state) {
        return new DirectorTriggerRegistry.TriggerResult(
                false,
                "Suppressed " + label + ": " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
        );
    }

    private static final class NoclipSession {
        final UUID playerUuid;
        final WorldHorrorState.SavedReturnPos returnPos;
        final int durationTicks;
        final Set<BlockPos> spoofedBlocks = new LinkedHashSet<>();
        int elapsedTicks = 0;

        NoclipSession(UUID playerUuid, WorldHorrorState.SavedReturnPos returnPos, int durationTicks) {
            this.playerUuid = playerUuid;
            this.returnPos = returnPos;
            this.durationTicks = durationTicks;
        }
    }

    private record PlayerCorruptionOverlay(
            float extraRollDegrees,
            long itemSwapSeed,
            float deepFryIntensity,
            float moonScale,
            long expiresAtTick
    ) {
    }

    private static final class TerrainFlickerSession {
        final UUID playerUuid;
        final String dimensionId;
        final List<BlockPos> blocks;
        int remainingTicks;

        TerrainFlickerSession(UUID playerUuid, String dimensionId, List<BlockPos> blocks, int remainingTicks) {
            this.playerUuid = playerUuid;
            this.dimensionId = dimensionId;
            this.blocks = blocks;
            this.remainingTicks = remainingTicks;
        }
    }

    private static final class FrozenMobStareSession {
        final UUID targetUuid;
        final String dimensionId;
        final List<UUID> mobUuids;
        int remainingTicks;

        FrozenMobStareSession(UUID targetUuid, String dimensionId, List<UUID> mobUuids, int remainingTicks) {
            this.targetUuid = targetUuid;
            this.dimensionId = dimensionId;
            this.mobUuids = mobUuids;
            this.remainingTicks = remainingTicks;
        }
    }

    private static final class DelayedServerAction {
        int remainingTicks;
        final java.util.function.Consumer<MinecraftServer> callback;

        DelayedServerAction(int remainingTicks, java.util.function.Consumer<MinecraftServer> callback) {
            this.remainingTicks = remainingTicks;
            this.callback = callback;
        }
    }
}
