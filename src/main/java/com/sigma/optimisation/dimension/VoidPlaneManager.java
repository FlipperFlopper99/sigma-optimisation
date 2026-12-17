package com.sigma.optimisation.dimension;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.event.AsymmetricParanoiaManager;
import com.sigma.optimisation.event.LongRangeProxyManager;
import com.sigma.optimisation.event.Tier1TensionBreakerManager;
import com.sigma.optimisation.event.Tier2SightingManager;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LightBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates the sigma_optimisation:void_plane dimension and scripted Oak Door sequence:
 * - Adventure-like mining/placing/pearl/chorus lock inside void_plane
 * - Persisted Overworld return coordinates across disconnects and crashes
 * - Dimmed macOS display + dark static tunnel -> Oak Door reveal -> -6 dBFS sawtooth + 100% brightness jumpscare -> clean return
 */
public final class VoidPlaneManager {
    private static final VoidPlaneManager INSTANCE = new VoidPlaneManager();

    public static final Identifier VOID_PLANE_ID = SigmaOptimisationMod.id("void_plane");
    public static final ResourceKey<Level> VOID_PLANE_KEY = ResourceKey.create(Registries.DIMENSION, VOID_PLANE_ID);

    public static final int FLOOR_Y = 63;
    public static final double STAND_Y = 64.0;
    public static final int ARENA_SPACING = 256;
    public static final int DOOR_OFFSET_Z = -18;
    public static final double DOOR_TRIGGER_DISTANCE = 2.6;
    public static final int APPROACH_TIMEOUT_TICKS = 700;
    public static final int DOOR_OPENING_TICKS = 6;
    public static final int JUMPSCARE_FLASH_TICKS = 22;

    private final AtomicBoolean eventsRegistered = new AtomicBoolean(false);
    private final AtomicInteger arenaSlotCounter = new AtomicInteger(0);
    private final Map<UUID, OakDoorSession> activeSessions = new ConcurrentHashMap<>();

    private VoidPlaneManager() {
    }

    public static VoidPlaneManager getInstance() {
        return INSTANCE;
    }

    public void register() {
        if (!eventsRegistered.compareAndSet(false, true)) {
            return;
        }
        PlayerBlockBreakEvents.BEFORE.register((level, player, pos, blockState, blockEntity) ->
                !isInVoidPlane(player));

        AttackBlockCallback.EVENT.register((player, level, hand, pos, direction) ->
                isInVoidPlane(player) ? InteractionResult.FAIL : InteractionResult.PASS);

        UseBlockCallback.EVENT.register((player, level, hand, hitResult) -> {
            if (!isInVoidPlane(player)) {
                return InteractionResult.PASS;
            }
            if (!level.isClientSide() && player instanceof ServerPlayer serverPlayer && hitResult != null) {
                OakDoorSession session = activeSessions.get(serverPlayer.getUUID());
                if (session != null && session.stage == Stage.APPROACH) {
                    BlockPos clicked = hitResult.getBlockPos();
                    if (clicked.equals(session.doorPos) || clicked.equals(session.doorPos.above())) {
                        MinecraftServer server = serverPlayer.level().getServer();
                        if (server != null) {
                            enterDoorOpeningStage(server, serverPlayer, session, WorldHorrorState.get(server));
                            return InteractionResult.SUCCESS;
                        }
                    }
                }
            }
            return InteractionResult.FAIL;
        });

        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (!isInVoidPlane(player)) {
                return InteractionResult.PASS;
            }
            if (isBlockedVoidPlaneItem(player.getItemInHand(hand))) {
                return InteractionResult.FAIL;
            }
            return InteractionResult.PASS;
        });

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer sp && isInVoidPlane(sp)) {
                return false;
            }
            return true;
        });
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T3_OAK_DOOR_DIMENSION,
                (server, target, state, settings) -> {
                    if (settings != null && !settings.tier3.oakDoorDimensionEnabled) {
                        return new DirectorTriggerRegistry.TriggerResult(
                                false,
                                "Oak Door Dimension sequence is disabled in settings."
                        );
                    }
                    return beginOakDoorSequence(server, target, state, settings);
                });
    }

    public static boolean isInVoidPlane(Entity entity) {
        return entity != null && entity.level().dimension().equals(VOID_PLANE_KEY);
    }

    public static boolean isBlockedVoidPlaneItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        if (item == Items.ENDER_PEARL
                || item == Items.CHORUS_FRUIT
                || item == Items.WIND_CHARGE
                || item == Items.WATER_BUCKET
                || item == Items.LAVA_BUCKET
                || item == Items.POWDER_SNOW_BUCKET
                || item == Items.FLINT_AND_STEEL
                || item == Items.FIRE_CHARGE
                || item == Items.TNT_MINECART) {
            return true;
        }
        return item instanceof BlockItem
                || item instanceof BucketItem
                || item instanceof SpawnEggItem
                || item instanceof BoatItem;
    }

    public static BlockPos computeArenaOrigin(int slotIndex) {
        return new BlockPos(slotIndex * ARENA_SPACING, (int) STAND_Y, 0);
    }

    public static BlockPos computeDoorPosition(BlockPos arenaOrigin) {
        BlockPos safeOrigin = arenaOrigin != null ? arenaOrigin : new BlockPos(0, (int) STAND_Y, 0);
        return safeOrigin.offset(0, 0, DOOR_OFFSET_Z);
    }

    public static boolean isWithinDoorTriggerRange(Vec3 playerPos, BlockPos doorPos) {
        if (playerPos == null || doorPos == null) {
            return false;
        }
        Vec3 doorCenter = new Vec3(doorPos.getX() + 0.5, doorPos.getY(), doorPos.getZ() + 0.5);
        return playerPos.distanceTo(doorCenter) <= DOOR_TRIGGER_DISTANCE;
    }

    public static float computeSawtoothGainScale(SigmaSettings settings) {
        double maxAllowed = SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS;
        double configured = settings != null ? settings.integration.sawtoothMaxDbfs : maxAllowed;
        double clampedDbfs = Math.min(maxAllowed, configured);
        return (float) Math.max(0.0, Math.min(1.0, Math.pow(10.0, (clampedDbfs - maxAllowed) / 20.0)));
    }

    public DirectorTriggerRegistry.TriggerResult beginOakDoorSequence(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Cannot start Oak Door sequence without server and target.");
        }
        UUID uuid = target.getUUID();
        if (activeSessions.containsKey(uuid)) {
            cleanupSessionArena(server, activeSessions.remove(uuid));
        }

        Tier2SightingManager.getInstance().despawnGroupStalker(server, uuid, false);
        AsymmetricParanoiaManager.getInstance().onPlayerDisconnect(server, uuid);
        LongRangeProxyManager.getInstance().clearProxy(target);

        ServerLevel voidLevel = server.getLevel(VOID_PLANE_KEY);
        if (voidLevel == null) {
            SigmaOptimisationMod.LOGGER.warn(
                    "[SigmaOptimisation] Dimension {} unavailable; falling back to direct signature jumpscare for {}",
                    VOID_PLANE_ID,
                    target.getName().getString()
            );
            executeDirectSignatureJumpscare(target, state, settings);
            HorrorSuppressionManager.getInstance().setChaseActive(uuid, false);
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, false);
            SigmaVoicechatPlugin.getInstance().restorePlayerGroup(uuid);
            ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                    false, 0.0f, 0.0f, 1.0f, false, 0
            ));
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    "Void plane unavailable; executed direct signature jumpscare fallback for "
                            + target.getName().getString() + "."
            );
        }

        if (!isInVoidPlane(target) && state != null) {
            WorldHorrorState.SavedReturnPos returnPos = new WorldHorrorState.SavedReturnPos(
                    target.level().dimension().identifier().toString(),
                    target.getX(),
                    target.getY(),
                    target.getZ(),
                    target.getYRot(),
                    target.getXRot()
            );
            state.putVoidPlaneReturnPosition(uuid, returnPos);
        }

        int slot = arenaSlotCounter.getAndIncrement();
        BlockPos origin = computeArenaOrigin(slot);
        BlockPos doorPos = computeDoorPosition(origin);
        BlockPos lightPos = doorPos.above().south();

        buildArenaStructure(voidLevel, origin, doorPos, lightPos);

        target.stopRiding();
        Vec3 spawnVec = new Vec3(origin.getX() + 0.5, STAND_Y, origin.getZ() + 0.5);
        target.teleport(new TeleportTransition(
                voidLevel,
                spawnVec,
                Vec3.ZERO,
                180.0f,
                0.0f,
                Set.of(),
                TeleportTransition.DO_NOTHING
        ));
        target.resetFallDistance();
        target.setDeltaMovement(Vec3.ZERO);

        HorrorSuppressionManager.getInstance().setChaseActive(uuid, true);
        if (settings == null || settings.tier3.chaseSilentSvcMuteEnabled) {
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, true);
        }
        if (settings != null && settings.tier3.chaseDissolveSvcGroups) {
            SigmaVoicechatPlugin.getInstance().detachPlayerFromGroup(uuid);
        }
        if (settings == null || (settings.integration.macBridgeEnabled && settings.integration.macBrightnessControlEnabled)) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.SET_BRIGHTNESS,
                    0.18f,
                    0,
                    ""
            ));
        }
        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true,
                0.0f,
                0.24f,
                0.94f,
                true,
                60
        ));

        OakDoorSession session = new OakDoorSession(uuid, origin, doorPos, lightPos);
        activeSessions.put(uuid, session);

        if (state != null) {
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Entered {} Oak Door sequence for {} (slot={}, door=({}, {}, {}))",
                VOID_PLANE_ID,
                target.getName().getString(),
                slot,
                doorPos.getX(),
                doorPos.getY(),
                doorPos.getZ()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Teleported " + target.getName().getString() + " to void_plane Oak Door sequence."
        );
    }

    public void executeDirectSignatureJumpscare(
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (target == null) {
            return;
        }
        fireSignatureJumpscarePayload(target, state, settings);
    }

    public void tick(MinecraftServer server) {
        if (server == null || activeSessions.isEmpty()) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        ServerLevel voidLevel = server.getLevel(VOID_PLANE_KEY);

        Iterator<Map.Entry<UUID, OakDoorSession>> it = activeSessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, OakDoorSession> entry = it.next();
            OakDoorSession session = entry.getValue();
            ServerPlayer target = server.getPlayerList().getPlayer(session.playerUuid);
            if (target == null || !target.isAlive() || voidLevel == null) {
                it.remove();
                cleanupSessionArena(server, session);
                restorePostSequenceControls(target, session.playerUuid, settings);
                continue;
            }
            if (!isInVoidPlane(target)) {
                it.remove();
                cleanupSessionArena(server, session);
                restorePostSequenceControls(target, session.playerUuid, settings);
                continue;
            }

            session.stageTicks++;
            switch (session.stage) {
                case APPROACH -> {
                    double dist = target.position().distanceTo(
                            new Vec3(session.doorPos.getX() + 0.5, STAND_Y, session.doorPos.getZ() + 0.5)
                    );
                    if (target.position().distanceTo(new Vec3(session.origin.getX() + 0.5, STAND_Y, session.origin.getZ() + 0.5)) > 44.0) {
                        target.teleportTo(session.origin.getX() + 0.5, STAND_Y, session.origin.getZ() + 0.5);
                        target.setDeltaMovement(Vec3.ZERO);
                    }
                    if (session.stageTicks % 10 == 0) {
                        float closeness = (float) Math.max(0.0, Math.min(1.0, 1.0 - (dist / 20.0)));
                        float noise = 0.24f + closeness * 0.42f;
                        float fov = 0.94f - closeness * 0.16f;
                        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                                true,
                                closeness * 0.16f,
                                noise,
                                fov,
                                true,
                                30
                        ));
                    }
                    if (session.stageTicks % 50 == 1) {
                        target.connection.send(new ClientboundSoundPacket(
                                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.WARDEN_HEARTBEAT),
                                SoundSource.AMBIENT,
                                session.doorPos.getX() + 0.5,
                                STAND_Y + 1.0,
                                session.doorPos.getZ() + 0.5,
                                0.70f,
                                0.75f,
                                voidLevel.getRandom().nextLong()
                        ));
                    }
                    if (isWithinDoorTriggerRange(target.position(), session.doorPos)
                            || session.stageTicks >= APPROACH_TIMEOUT_TICKS) {
                        enterDoorOpeningStage(server, target, session, state);
                    }
                }
                case DOOR_OPENING -> {
                    if (session.stageTicks >= DOOR_OPENING_TICKS) {
                        session.stage = Stage.JUMPSCARE_FLASH;
                        session.stageTicks = 0;
                        fireSignatureJumpscarePayload(target, state, settings);
                    }
                }
                case JUMPSCARE_FLASH -> {
                    if (session.stageTicks >= JUMPSCARE_FLASH_TICKS) {
                        it.remove();
                        completeAndReturnPlayer(server, target, session, state, settings);
                    }
                }
            }
        }
    }

    public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player) {
        if (player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        OakDoorSession session = activeSessions.remove(uuid);
        if (session == null) {
            return;
        }
        if (session.stage != Stage.JUMPSCARE_FLASH) {
            PlayerRegistry.getInstance().setPendingAntiCheeseWhisper(uuid.toString(), true);
            PlayerRegistry.getInstance().addNote(uuid.toString(), "Disconnected in void_plane before Oak Door climax");
        }
        cleanupSessionArena(server, session);
        SigmaSettings settings = SettingsManager.getInstance().get();
        restorePostSequenceControls(null, uuid, settings);
    }

    public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null) {
            return;
        }
        UUID uuid = player.getUUID();
        WorldHorrorState state = WorldHorrorState.get(server);
        Optional<WorldHorrorState.SavedReturnPos> saved = state.removeVoidPlaneReturnPosition(uuid);
        if (saved.isEmpty() && !isInVoidPlane(player)) {
            return;
        }

        SigmaSettings settings = SettingsManager.getInstance().get();
        server.execute(() -> {
            ServerPlayer online = server.getPlayerList().getPlayer(uuid);
            if (online == null) {
                return;
            }
            teleportToSavedOrOverworld(server, online, saved.orElse(null));
            restorePostSequenceControls(online, uuid, settings);
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Returned {} safely from void_plane upon rejoin",
                    online.getName().getString()
            );
        });
    }

    public void returnAllPlayers(MinecraftServer server) {
        if (server == null) {
            activeSessions.clear();
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        List<OakDoorSession> snapshot = new ArrayList<>(activeSessions.values());
        activeSessions.clear();
        for (OakDoorSession session : snapshot) {
            ServerPlayer target = server.getPlayerList().getPlayer(session.playerUuid);
            if (target != null) {
                completeAndReturnPlayer(server, target, session, state, settings);
            } else {
                cleanupSessionArena(server, session);
                restorePostSequenceControls(null, session.playerUuid, settings);
            }
        }
    }

    public void reset() {
        activeSessions.clear();
        arenaSlotCounter.set(0);
    }

    public boolean hasActiveSession(UUID playerUuid) {
        return playerUuid != null && activeSessions.containsKey(playerUuid);
    }

    private void enterDoorOpeningStage(
            MinecraftServer server,
            ServerPlayer target,
            OakDoorSession session,
            WorldHorrorState state
    ) {
        ServerLevel voidLevel = server.getLevel(VOID_PLANE_KEY);
        if (voidLevel == null) {
            return;
        }
        session.stage = Stage.DOOR_OPENING;
        session.stageTicks = 0;

        BlockState doorState = voidLevel.getBlockState(session.doorPos);
        if (doorState.getBlock() instanceof DoorBlock door) {
            door.setOpen(null, voidLevel, doorState, session.doorPos, true);
        }
        voidLevel.playSound(null, session.doorPos, SoundEvents.WOODEN_DOOR_OPEN, SoundSource.BLOCKS, 1.0f, 0.55f);

        Vec3 figurePos = new Vec3(session.doorPos.getX() + 0.5, STAND_Y, session.doorPos.getZ() - 0.8);
        HerobrineEntity figure = SigmaEntities.spawnHerobrine(
                voidLevel,
                figurePos,
                0.0f,
                HerobrineEntity.BehaviorState.GLITCHED_CHASE,
                target.getUUID(),
                DOOR_OPENING_TICKS + JUMPSCARE_FLASH_TICKS + 40
        );
        if (figure != null) {
            figure.setManagedChase(true);
            figure.setGlitchFrozen(true);
            session.doorEntityUuid = figure.getUUID();
        }

        ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                true,
                0.25f,
                0.72f,
                0.72f,
                true,
                40
        ));
    }

    private static void fireSignatureJumpscarePayload(
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        UUID uuid = target.getUUID();
        float gainScale = computeSawtoothGainScale(settings);
        ServerNetworkHandler.send(target, new SigmaPayloads.SawtoothFlashPayload(
                250.0f,
                350.0f,
                950,
                gainScale,
                true,
                (byte) 0
        ));
        PlayerRegistry.getInstance().setJumpscared(uuid.toString(), true);
        PlayerRegistry.getInstance().adjustParanoia(uuid.toString(), 15);
        PlayerRegistry.getInstance().addNote(uuid.toString(), "Completed Oak Door Signature Jumpscare");
        if (state != null) {
            state.incrementJumpscaresCompleted();
            state.addGlobalTension(15.0f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        Tier1TensionBreakerManager.getInstance().recordHighIntensityScare(uuid, System.currentTimeMillis());
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Executed Oak Door Signature Jumpscare for {}",
                target.getName().getString()
        );
    }

    private void completeAndReturnPlayer(
            MinecraftServer server,
            ServerPlayer target,
            OakDoorSession session,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        cleanupSessionArena(server, session);
        WorldHorrorState.SavedReturnPos saved = state != null
                ? state.removeVoidPlaneReturnPosition(session.playerUuid).orElse(null)
                : null;
        teleportToSavedOrOverworld(server, target, saved);
        restorePostSequenceControls(target, session.playerUuid, settings);
        AiDirectorCoordinator.getInstance().onChaseEnded(server, session.playerUuid, "oak_door_complete");
    }

    private static void teleportToSavedOrOverworld(
            MinecraftServer server,
            ServerPlayer player,
            WorldHorrorState.SavedReturnPos saved
    ) {
        if (server == null || player == null) {
            return;
        }
        ServerLevel destLevel = server.overworld();
        Vec3 destPos = new Vec3(
                destLevel.getRespawnData().pos().getX() + 0.5,
                destLevel.getRespawnData().pos().getY() + 1.0,
                destLevel.getRespawnData().pos().getZ() + 0.5
        );
        float yaw = player.getYRot();
        float pitch = player.getXRot();

        if (saved != null) {
            try {
                Identifier dimId = Identifier.parse(saved.dimensionId());
                ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, dimId);
                ServerLevel resolved = server.getLevel(key);
                if (resolved != null && !key.equals(VOID_PLANE_KEY)) {
                    destLevel = resolved;
                    destPos = new Vec3(saved.x(), saved.y(), saved.z());
                    yaw = saved.yaw();
                    pitch = saved.pitch();
                }
            } catch (Exception ex) {
                SigmaOptimisationMod.LOGGER.warn(
                        "[SigmaOptimisation] Invalid saved return dimension '{}'; falling back to Overworld",
                        saved.dimensionId()
                );
            }
        }

        player.stopRiding();
        player.teleport(new TeleportTransition(
                destLevel,
                destPos,
                Vec3.ZERO,
                yaw,
                pitch,
                Set.of(),
                TeleportTransition.DO_NOTHING
        ));
        player.resetFallDistance();
        player.setDeltaMovement(Vec3.ZERO);
    }

    private static void restorePostSequenceControls(
            ServerPlayer target,
            UUID uuid,
            SigmaSettings settings
    ) {
        if (uuid != null) {
            HorrorSuppressionManager.getInstance().setChaseActive(uuid, false);
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, false);
            SigmaVoicechatPlugin.getInstance().restorePlayerGroup(uuid);
        }
        if (target != null) {
            ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                    false, 0.0f, 0.0f, 1.0f, false, 0
            ));
            if (settings == null || (settings.integration.macBridgeEnabled && settings.integration.macBrightnessControlEnabled)) {
                ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                        SigmaPayloads.MacDirectivePayload.Action.RESTORE_BRIGHTNESS,
                        1.0f,
                        0,
                        ""
                ));
            }
        }
    }

    private static void buildArenaStructure(
            ServerLevel voidLevel,
            BlockPos origin,
            BlockPos doorPos,
            BlockPos lightPos
    ) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = DOOR_OFFSET_Z - 3; dz <= 2; dz++) {
                BlockPos floorPos = new BlockPos(origin.getX() + dx, FLOOR_Y, origin.getZ() + dz);
                if (!voidLevel.getBlockState(floorPos).is(Blocks.CONCRETE.black())) {
                    voidLevel.setBlock(floorPos, Blocks.CONCRETE.black().defaultBlockState(), Block.UPDATE_CLIENTS);
                }
                for (int dy = 1; dy <= 3; dy++) {
                    BlockPos airPos = new BlockPos(origin.getX() + dx, FLOOR_Y + dy, origin.getZ() + dz);
                    if (!voidLevel.getBlockState(airPos).isAir()) {
                        voidLevel.setBlock(airPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
                    }
                }
            }
        }

        BlockState lower = Blocks.OAK_DOOR.defaultBlockState()
                .setValue(DoorBlock.FACING, Direction.SOUTH)
                .setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)
                .setValue(DoorBlock.OPEN, false);
        BlockState upper = Blocks.OAK_DOOR.defaultBlockState()
                .setValue(DoorBlock.FACING, Direction.SOUTH)
                .setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)
                .setValue(DoorBlock.OPEN, false);
        voidLevel.setBlock(doorPos, lower, Block.UPDATE_CLIENTS);
        voidLevel.setBlock(doorPos.above(), upper, Block.UPDATE_ALL);
        voidLevel.setBlock(lightPos, Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, 6), Block.UPDATE_ALL);
    }

    private static void cleanupSessionArena(MinecraftServer server, OakDoorSession session) {
        if (server == null || session == null) {
            return;
        }
        ServerLevel voidLevel = server.getLevel(VOID_PLANE_KEY);
        if (voidLevel == null) {
            return;
        }
        if (session.doorEntityUuid != null) {
            Entity entity = voidLevel.getEntity(session.doorEntityUuid);
            if (entity != null && !entity.isRemoved()) {
                entity.discard();
            }
        }
        voidLevel.setBlock(session.doorPos.above(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        voidLevel.setBlock(session.doorPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        voidLevel.setBlock(session.lightPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
    }

    private enum Stage {
        APPROACH,
        DOOR_OPENING,
        JUMPSCARE_FLASH
    }

    private static final class OakDoorSession {
        final UUID playerUuid;
        final BlockPos origin;
        final BlockPos doorPos;
        final BlockPos lightPos;
        Stage stage = Stage.APPROACH;
        int stageTicks = 0;
        UUID doorEntityUuid;

        OakDoorSession(UUID playerUuid, BlockPos origin, BlockPos doorPos, BlockPos lightPos) {
            this.playerUuid = playerUuid;
            this.origin = origin;
            this.doorPos = doorPos;
            this.lightPos = lightPos;
        }
    }
}
