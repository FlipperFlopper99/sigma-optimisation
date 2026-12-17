package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.mixin.PaintingVariantAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.decoration.painting.PaintingVariant;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RedstoneWallTorchBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Implements all Server-Side Horror atmospheric mechanics for Milestone 4:
 * - 2x2 natural tunnels (strictly non-griefing, natural terrain blocks only)
 * - Ominous server-side redstone torches (standing or wall)
 * - Stripped leafless natural trees (leaves with PERSISTENT=false + bark-stripped trunk)
 * - In-place Painting variant swaps (same dimensions, eerie variant preference)
 * - Door, trapdoor, fence gate, and chest lid open/slam tampering
 * - Crash-safe Flickering Torches (packet-level client flicker with guaranteed state restoration)
 * - Approaching Phantom Footsteps (surface-matched step sounds that stop dead on turn-around)
 * - Approaching Distant Mining echoes
 */
public final class Tier2AtmosphereManager {
    private static final Tier2AtmosphereManager INSTANCE = new Tier2AtmosphereManager();

    private static final Set<String> PREFERRED_EERIE_PAINTINGS = Set.of(
            "skull_and_roses",
            "wither",
            "skeleton",
            "burning_skull",
            "void",
            "creebet",
            "pointer",
            "pigscene",
            "graham",
            "wanderer",
            "match",
            "stage"
    );

    private static final Map<Block, Block> LOG_TO_STRIPPED = Map.ofEntries(
            Map.entry(Blocks.OAK_LOG, Blocks.STRIPPED_OAK_LOG),
            Map.entry(Blocks.SPRUCE_LOG, Blocks.STRIPPED_SPRUCE_LOG),
            Map.entry(Blocks.BIRCH_LOG, Blocks.STRIPPED_BIRCH_LOG),
            Map.entry(Blocks.JUNGLE_LOG, Blocks.STRIPPED_JUNGLE_LOG),
            Map.entry(Blocks.ACACIA_LOG, Blocks.STRIPPED_ACACIA_LOG),
            Map.entry(Blocks.DARK_OAK_LOG, Blocks.STRIPPED_DARK_OAK_LOG),
            Map.entry(Blocks.MANGROVE_LOG, Blocks.STRIPPED_MANGROVE_LOG),
            Map.entry(Blocks.CHERRY_LOG, Blocks.STRIPPED_CHERRY_LOG),
            Map.entry(Blocks.PALE_OAK_LOG, Blocks.STRIPPED_PALE_OAK_LOG),
            Map.entry(Blocks.POPLAR_LOG, Blocks.STRIPPED_POPLAR_LOG)
    );

    private static final Set<Block> NATURAL_TUNNEL_BLOCKS = Set.of(
            Blocks.STONE,
            Blocks.DEEPSLATE,
            Blocks.GRANITE,
            Blocks.DIORITE,
            Blocks.ANDESITE,
            Blocks.TUFF,
            Blocks.DIRT,
            Blocks.COARSE_DIRT,
            Blocks.ROOTED_DIRT,
            Blocks.GRAVEL,
            Blocks.SANDSTONE,
            Blocks.RED_SANDSTONE,
            Blocks.TERRACOTTA,
            Blocks.NETHERRACK,
            Blocks.BLACKSTONE,
            Blocks.BASALT,
            Blocks.CALCITE,
            Blocks.DRIPSTONE_BLOCK
    );

    private final List<ScheduledAction> scheduledActions = new ArrayList<>();
    private final List<FootstepSequence> activeFootsteps = new ArrayList<>();

    private Tier2AtmosphereManager() {
    }

    public static Tier2AtmosphereManager getInstance() {
        return INSTANCE;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_TWO_BY_TWO_TUNNEL,
                this::executeTwoByTwoTunnel);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_REDSTONE_TORCH,
                this::executeRedstoneTorch);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_STRIPPED_TREE,
                this::executeStrippedTree);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_PAINTING_SWAP,
                this::executePaintingSwap);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_DOOR_CHEST_TAMPER,
                this::executeDoorChestTamper);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_FLICKERING_TORCH,
                this::executeFlickeringTorch);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.T2_PHANTOM_FOOTSTEPS,
                this::executePhantomFootsteps);
    }

    public static boolean isNaturalTunnelCarvable(BlockState state) {
        if (state == null || state.isAir() || state.hasBlockEntity()) {
            return false;
        }
        if (!state.getFluidState().isEmpty()) {
            return false;
        }
        return NATURAL_TUNNEL_BLOCKS.contains(state.getBlock());
    }

    public static Optional<Block> getStrippedLogEquivalent(Block logBlock) {
        if (logBlock == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(LOG_TO_STRIPPED.get(logBlock));
    }

    public static boolean isFlickerableTorch(BlockState state) {
        if (state == null) {
            return false;
        }
        Block block = state.getBlock();
        return block == Blocks.TORCH
                || block == Blocks.WALL_TORCH
                || block == Blocks.SOUL_TORCH
                || block == Blocks.SOUL_WALL_TORCH
                || block == Blocks.REDSTONE_TORCH
                || block == Blocks.REDSTONE_WALL_TORCH
                || block == Blocks.COPPER_TORCH
                || block == Blocks.COPPER_WALL_TORCH;
    }

    public static Optional<Holder<PaintingVariant>> pickReplacementPaintingVariant(
            Holder<PaintingVariant> current,
            List<Holder<PaintingVariant>> allVariants
    ) {
        if (current == null || allVariants == null || allVariants.isEmpty()) {
            return Optional.empty();
        }
        PaintingVariant curVal = current.value();
        int targetW = curVal.width();
        int targetH = curVal.height();
        String curId = curVal.assetId().getPath();

        List<Holder<PaintingVariant>> eerieMatches = new ArrayList<>();
        List<Holder<PaintingVariant>> otherMatches = new ArrayList<>();
        for (Holder<PaintingVariant> candidate : allVariants) {
            if (candidate == null) {
                continue;
            }
            PaintingVariant val = candidate.value();
            if (val.width() != targetW || val.height() != targetH) {
                continue;
            }
            String candId = val.assetId().getPath();
            if (candId.equals(curId)) {
                continue;
            }
            if (PREFERRED_EERIE_PAINTINGS.contains(candId)) {
                eerieMatches.add(candidate);
            } else {
                otherMatches.add(candidate);
            }
        }
        List<Holder<PaintingVariant>> pool = !eerieMatches.isEmpty() ? eerieMatches : otherMatches;
        if (pool.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(pool.get(ThreadLocalRandom.current().nextInt(pool.size())));
    }

    public DirectorTriggerRegistry.TriggerResult executeTwoByTwoTunnel(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("2x2 Tunnel", state);
        }
        ServerLevel level = target.level();
        TunnelSite site = findNaturalTunnelSite(level, target);
        if (site == null) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "No safe natural hillside or underground rock wall found within 24 blocks of " + target.getName().getString() + "."
            );
        }

        int targetLength = 6 + ThreadLocalRandom.current().nextInt(4); // 6..9 blocks deep
        Direction dir = site.direction();
        Direction side = dir.getClockWise();
        int carvedSteps = 0;
        BlockPos torchAnchor = null;

        for (int step = 0; step < targetLength; step++) {
            BlockPos stepBase = site.entrance().relative(dir, step);
            List<BlockPos> slice = List.of(
                    stepBase,
                    stepBase.above(),
                    stepBase.relative(side),
                    stepBase.relative(side).above()
            );
            boolean allSafe = true;
            for (BlockPos p : slice) {
                if (!level.isInWorldBounds(p) || !isNaturalTunnelCarvable(level.getBlockState(p))) {
                    allSafe = false;
                    break;
                }
                // Avoid puncturing directly into lava/water pockets
                for (Direction neighbor : Direction.values()) {
                    if (!level.getFluidState(p.relative(neighbor)).isEmpty()) {
                        allSafe = false;
                        break;
                    }
                }
                if (!allSafe) {
                    break;
                }
            }
            if (!allSafe) {
                break;
            }
            for (BlockPos p : slice) {
                level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            }
            carvedSteps++;
            if (carvedSteps == 3) {
                torchAnchor = stepBase;
            }
        }

        if (carvedSteps == 0) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "Aborted 2x2 tunnel carve near " + target.getName().getString() + " to preserve non-natural blocks/fluids."
            );
        }

        if (torchAnchor != null && !level.getBlockState(torchAnchor.below()).getCollisionShape(level, torchAnchor.below()).isEmpty()) {
            level.setBlock(torchAnchor, Blocks.REDSTONE_TORCH.defaultBlockState(), Block.UPDATE_ALL);
        }
        if (state != null) {
            state.addGlobalTension(2.5f);
        }
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Carved 2x2x{} tunnel near {} at ({}, {}, {}) facing {}",
                carvedSteps,
                target.getName().getString(),
                site.entrance().getX(),
                site.entrance().getY(),
                site.entrance().getZ(),
                dir.getName()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Carved 2x2x%d natural tunnel at (%d, %d, %d) facing %s.",
                        carvedSteps, site.entrance().getX(), site.entrance().getY(), site.entrance().getZ(), dir.getName())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeRedstoneTorch(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Redstone Torch Anomaly", state);
        }
        ServerLevel level = target.level();
        TorchPlacement placement = findSafeRedstoneTorchPos(level, target, 6, 18);
        if (placement == null) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "No open air surface found for redstone torch anomaly near " + target.getName().getString() + "."
            );
        }

        level.setBlock(placement.pos(), placement.state(), Block.UPDATE_ALL);
        if (state != null) {
            state.addGlobalTension(1.5f);
        }
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Placed redstone torch anomaly at ({}, {}, {}) near {}",
                placement.pos().getX(),
                placement.pos().getY(),
                placement.pos().getZ(),
                target.getName().getString()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Placed ominous redstone torch at (%d, %d, %d).",
                        placement.pos().getX(), placement.pos().getY(), placement.pos().getZ())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeStrippedTree(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Stripped Tree", state);
        }
        ServerLevel level = target.level();
        BlockPos trunkSeed = findNaturalTreeTrunk(level, target, 32);
        if (trunkSeed == null) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "No natural tree with non-persistent leaves found within 32 blocks of " + target.getName().getString() + "."
            );
        }

        // Collect contiguous trunk logs (vertical + immediate diagonal canopy branches, max 40 logs)
        Set<BlockPos> trunkLogs = new LinkedHashSet<>();
        Queue<BlockPos> logQueue = new ArrayDeque<>();
        logQueue.add(trunkSeed);
        trunkLogs.add(trunkSeed);

        while (!logQueue.isEmpty() && trunkLogs.size() < 40) {
            BlockPos cur = logQueue.poll();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        BlockPos next = cur.offset(dx, dy, dz);
                        if (trunkLogs.contains(next) || next.distManhattan(trunkSeed) > 18) {
                            continue;
                        }
                        if (LOG_TO_STRIPPED.containsKey(level.getBlockState(next).getBlock())) {
                            trunkLogs.add(next);
                            logQueue.add(next);
                        }
                    }
                }
            }
        }

        // Collect natural (PERSISTENT == false) leaves attached around the trunk, capped at 140 blocks
        Set<BlockPos> canopyLeaves = new LinkedHashSet<>();
        Queue<BlockPos> leafQueue = new ArrayDeque<>();
        for (BlockPos logPos : trunkLogs) {
            for (Direction d : Direction.values()) {
                BlockPos adj = logPos.relative(d);
                if (!canopyLeaves.contains(adj) && isNaturalDecayableLeaf(level.getBlockState(adj))) {
                    canopyLeaves.add(adj);
                    leafQueue.add(adj);
                }
            }
        }
        while (!leafQueue.isEmpty() && canopyLeaves.size() < 140) {
            BlockPos cur = leafQueue.poll();
            for (Direction d : Direction.values()) {
                BlockPos next = cur.relative(d);
                if (canopyLeaves.contains(next) || next.distManhattan(trunkSeed) > 14) {
                    continue;
                }
                if (isNaturalDecayableLeaf(level.getBlockState(next))) {
                    canopyLeaves.add(next);
                    leafQueue.add(next);
                }
            }
        }

        int leavesRemoved = 0;
        for (BlockPos leafPos : canopyLeaves) {
            if (isNaturalDecayableLeaf(level.getBlockState(leafPos))) {
                level.setBlock(leafPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_NEIGHBORS);
                leavesRemoved++;
            }
        }

        int logsStripped = 0;
        for (BlockPos logPos : trunkLogs) {
            BlockState logState = level.getBlockState(logPos);
            Optional<Block> strippedOpt = getStrippedLogEquivalent(logState.getBlock());
            if (strippedOpt.isPresent()) {
                BlockState replacement = strippedOpt.get().defaultBlockState();
                if (logState.hasProperty(RotatedPillarBlock.AXIS) && replacement.hasProperty(RotatedPillarBlock.AXIS)) {
                    replacement = replacement.setValue(RotatedPillarBlock.AXIS, logState.getValue(RotatedPillarBlock.AXIS));
                }
                level.setBlock(logPos, replacement, Block.UPDATE_ALL);
                logsStripped++;
            }
        }

        if (state != null) {
            state.addGlobalTension(2.0f);
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format("Stripped natural tree at (%d, %d, %d): removed %d leaves, stripped %d logs.",
                        trunkSeed.getX(), trunkSeed.getY(), trunkSeed.getZ(), leavesRemoved, logsStripped)
        );
    }

    public DirectorTriggerRegistry.TriggerResult executePaintingSwap(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Painting Swap", state);
        }
        ServerLevel level = target.level();
        AABB box = target.getBoundingBox().inflate(24.0);
        List<Painting> paintings = level.getEntitiesOfClass(Painting.class, box);
        if (!paintings.isEmpty()) {
            Registry<PaintingVariant> registry = level.registryAccess().lookupOrThrow(Registries.PAINTING_VARIANT);
            List<Holder<PaintingVariant>> allVariants = new ArrayList<>();
            registry.listElements().forEach(allVariants::add);

            // Prefer paintings behind the player's gaze first
            Painting chosen = pickPreferredPainting(paintings, target);
            Optional<Holder<PaintingVariant>> replacement = pickReplacementPaintingVariant(chosen.getVariant(), allVariants);
            if (replacement.isPresent()) {
                String beforeName = chosen.getVariant().value().assetId().getPath();
                String afterName = replacement.get().value().assetId().getPath();
                ((PaintingVariantAccessor) chosen).sigma$setVariant(replacement.get());
                level.playSound(null, chosen.getX(), chosen.getY(), chosen.getZ(),
                        SoundEvents.PAINTING_PLACE, SoundSource.BLOCKS, 0.35f, 0.72f);
                if (state != null) {
                    state.addGlobalTension(1.5f);
                }
                return new DirectorTriggerRegistry.TriggerResult(
                        true,
                        "Swapped painting near " + target.getName().getString() + " (" + beforeName + " -> " + afterName + ")."
                );
            }
        }

        // Graceful fallback cue when no swappable painting is in range
        Vec3 behind = computeOffsetBehind(target, 5.0, 0.0);
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.PAINTING_PLACE),
                SoundSource.BLOCKS,
                behind.x,
                behind.y + 1.2,
                behind.z,
                0.40f,
                0.70f,
                level.getRandom().nextLong()
        ));
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played directional painting rustle behind " + target.getName().getString() + " (no swappable painting within 24 blocks)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeDoorChestTamper(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Door/Chest Tamper", state);
        }
        ServerLevel level = target.level();
        BlockPos origin = target.blockPosition();

        // Collect nearby chests and doors/gates/trapdoors (preferring behind player's gaze)
        BlockPos chestPos = findPreferredBlock(level, origin, 14,
                bs -> bs.getBlock() instanceof ChestBlock, target);
        BlockPos portalPos = findPreferredBlock(level, origin, 14,
                bs -> (bs.getBlock() instanceof DoorBlock && bs.getBlock() != Blocks.IRON_DOOR)
                        || (bs.getBlock() instanceof TrapDoorBlock && bs.getBlock() != Blocks.IRON_TRAPDOOR)
                        || bs.getBlock() instanceof FenceGateBlock,
                target);

        boolean preferChest = chestPos != null && (portalPos == null || ThreadLocalRandom.current().nextBoolean());
        if (preferChest) {
            BlockState chestState = level.getBlockState(chestPos);
            Block chestBlock = chestState.getBlock();
            if (ChestBlockEntity.getOpenCount(level, chestPos) == 0) {
                broadcastBlockEventNearby(level, chestPos, chestBlock, 1, 1);
                level.playSound(null, chestPos, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.65f, 0.62f);

                int closeDelay = 26 + ThreadLocalRandom.current().nextInt(20);
                BlockPos immutableChestPos = chestPos.immutable();
                String dimId = level.dimension().identifier().toString();
                scheduleAction(closeDelay, srv -> {
                    ServerLevel curLevel = resolveLevel(srv, dimId);
                    if (curLevel == null || !curLevel.isLoaded(immutableChestPos)) {
                        return;
                    }
                    BlockState curState = curLevel.getBlockState(immutableChestPos);
                    if (curState.getBlock() instanceof ChestBlock && ChestBlockEntity.getOpenCount(curLevel, immutableChestPos) == 0) {
                        broadcastBlockEventNearby(curLevel, immutableChestPos, curState.getBlock(), 1, 0);
                        curLevel.playSound(null, immutableChestPos, SoundEvents.CHEST_CLOSE, SoundSource.BLOCKS, 0.70f, 0.60f);
                    }
                });
                if (state != null) {
                    state.addGlobalTension(2.0f);
                }
                return new DirectorTriggerRegistry.TriggerResult(
                        true,
                        String.format("Tampered with chest lid at (%d, %d, %d) (opens then slams shut).",
                                chestPos.getX(), chestPos.getY(), chestPos.getZ())
                );
            }
        }

        if (portalPos != null) {
            BlockState bs = level.getBlockState(portalPos);
            if (bs.getBlock() instanceof DoorBlock door) {
                boolean nextOpen = !door.isOpen(bs);
                door.setOpen(null, level, bs, portalPos, nextOpen);
                level.playSound(null, portalPos,
                        nextOpen ? SoundEvents.WOODEN_DOOR_OPEN : SoundEvents.WOODEN_DOOR_CLOSE,
                        SoundSource.BLOCKS, 0.80f, 0.60f);
            } else if (bs.getBlock() instanceof TrapDoorBlock) {
                boolean nextOpen = !bs.getValue(TrapDoorBlock.OPEN);
                level.setBlock(portalPos, bs.setValue(TrapDoorBlock.OPEN, nextOpen), Block.UPDATE_ALL);
                level.playSound(null, portalPos,
                        nextOpen ? SoundEvents.WOODEN_TRAPDOOR_OPEN : SoundEvents.WOODEN_TRAPDOOR_CLOSE,
                        SoundSource.BLOCKS, 0.75f, 0.62f);
            } else if (bs.getBlock() instanceof FenceGateBlock) {
                boolean nextOpen = !bs.getValue(FenceGateBlock.OPEN);
                level.setBlock(portalPos, bs.setValue(FenceGateBlock.OPEN, nextOpen), Block.UPDATE_ALL);
                level.playSound(null, portalPos,
                        nextOpen ? SoundEvents.FENCE_GATE_OPEN : SoundEvents.FENCE_GATE_CLOSE,
                        SoundSource.BLOCKS, 0.75f, 0.62f);
            }
            if (state != null) {
                state.addGlobalTension(1.8f);
            }
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    String.format("Tampered with door/gate at (%d, %d, %d).",
                            portalPos.getX(), portalPos.getY(), portalPos.getZ())
            );
        }

        Vec3 behind = computeOffsetBehind(target, 6.0, 15.0);
        target.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.CHEST_CLOSE),
                SoundSource.BLOCKS,
                behind.x,
                behind.y + 1.0,
                behind.z,
                0.65f,
                0.60f,
                level.getRandom().nextLong()
        ));
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Played directional chest/door tamper sound behind " + target.getName().getString() + " (none within 14 blocks)."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeFlickeringTorch(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Flickering Torch", state);
        }
        ServerLevel level = target.level();
        List<BlockPos> torches = findNearbyBlocks(level, target.blockPosition(), 14,
                Tier2AtmosphereManager::isFlickerableTorch, 3);
        if (torches.isEmpty()) {
            Vec3 behind = computeOffsetBehind(target, 4.0, 0.0);
            target.connection.send(new ClientboundSoundPacket(
                    BuiltInRegistries.SOUND_EVENT.wrapAsHolder(SoundEvents.CANDLE_EXTINGUISH),
                    SoundSource.BLOCKS,
                    behind.x,
                    behind.y + 1.0,
                    behind.z,
                    0.65f,
                    0.75f,
                    level.getRandom().nextLong()
            ));
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    "Played subtle flame flicker cue behind " + target.getName().getString() + " (no torches within 14 blocks)."
            );
        }

        String dimId = level.dimension().identifier().toString();
        int[] offTicks = {0, 14, 30};
        int[] onTicks = {6, 22, 42};

        for (BlockPos torchPos : torches) {
            BlockPos immutablePos = torchPos.immutable();
            for (int pulse = 0; pulse < offTicks.length; pulse++) {
                int offDelay = offTicks[pulse];
                int onDelay = onTicks[pulse];
                Runnable extinguishPacket = () -> {
                    ServerLevel cur = resolveLevel(server, dimId);
                    if (cur == null || !cur.isLoaded(immutablePos)) {
                        return;
                    }
                    if (!isFlickerableTorch(cur.getBlockState(immutablePos))) {
                        return;
                    }
                    sendBlockUpdateNearby(cur, immutablePos, Blocks.AIR.defaultBlockState());
                    cur.sendParticles(ParticleTypes.SMOKE,
                            immutablePos.getX() + 0.5, immutablePos.getY() + 0.6, immutablePos.getZ() + 0.5,
                            4, 0.08, 0.12, 0.08, 0.01);
                    cur.playSound(null, immutablePos, SoundEvents.CANDLE_EXTINGUISH, SoundSource.BLOCKS, 0.40f, 0.85f);
                };
                if (offDelay == 0) {
                    extinguishPacket.run();
                } else {
                    scheduleAction(offDelay, srv -> extinguishPacket.run());
                }

                scheduleAction(onDelay, srv -> {
                    ServerLevel cur = resolveLevel(srv, dimId);
                    if (cur == null || !cur.isLoaded(immutablePos)) {
                        return;
                    }
                    // Always restore the authoritative server BlockState
                    BlockState realState = cur.getBlockState(immutablePos);
                    sendBlockUpdateNearby(cur, immutablePos, realState);
                    if (isFlickerableTorch(realState)) {
                        cur.sendParticles(ParticleTypes.FLAME,
                                immutablePos.getX() + 0.5, immutablePos.getY() + 0.65, immutablePos.getZ() + 0.5,
                                2, 0.04, 0.06, 0.04, 0.005);
                    }
                });
            }
        }
        if (state != null) {
            state.addGlobalTension(1.5f);
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Triggered 3-pulse torch flicker across " + torches.size() + " torch(es) near " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executePhantomFootsteps(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return suppressed("Phantom Footsteps", state);
        }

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
        // Approach vector starting 9.5 blocks behind the target and closing to 1.6 blocks
        double jitterRad = Math.toRadians(ThreadLocalRandom.current().nextDouble(-20.0, 20.0));
        double backX = -(lx * Math.cos(jitterRad) - lz * Math.sin(jitterRad));
        double backZ = -(lx * Math.sin(jitterRad) + lz * Math.cos(jitterRad));

        int totalSteps = 6 + ThreadLocalRandom.current().nextInt(3); // 6..8 steps
        FootstepSequence seq = new FootstepSequence(
                target.getUUID(),
                target.level().dimension().identifier().toString(),
                backX,
                backZ,
                9.5,
                1.6,
                totalSteps,
                0,
                1
        );
        synchronized (this) {
            activeFootsteps.removeIf(existing -> existing.targetUuid.equals(target.getUUID()));
            activeFootsteps.add(seq);
        }
        if (state != null) {
            state.addGlobalTension(2.5f);
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Started " + totalSteps + "-step approaching Phantom Footsteps behind " + target.getName().getString() + "."
        );
    }

    /**
     * Approaching Tier 2 cave mining cadence that halts abruptly if the target turns toward it.
     */
    public void triggerApproachingMiningEcho(MinecraftServer server, ServerPlayer target) {
        if (server == null || target == null) {
            return;
        }
        UUID uuid = target.getUUID();
        Vec3 soundPos = computeOffsetBehind(target, 16.0, ThreadLocalRandom.current().nextDouble(-55.0, 55.0));
        SoundEvent breakSound = target.getY() < 0.0 ? SoundEvents.DEEPSLATE_BREAK : SoundEvents.STONE_BREAK;
        Holder<SoundEvent> soundHolder = BuiltInRegistries.SOUND_EVENT.wrapAsHolder(breakSound);

        int[] delays = {0, 10, 21, 31, 43, 55};
        for (int i = 0; i < delays.length; i++) {
            int stepIdx = i;
            Runnable beat = () -> {
                ServerPlayer player = server.getPlayerList().getPlayer(uuid);
                if (player == null || !player.isAlive()) {
                    return;
                }
                if (Tier2SightingManager.hasTargetTurnedAround(player.getEyePosition(), player.getLookAngle(), soundPos, 0.55)) {
                    return;
                }
                Vec3 toPlayer = player.position().subtract(soundPos);
                Vec3 stepPos = soundPos.add(toPlayer.scale(stepIdx * 0.08));
                float vol = 0.42f + stepIdx * 0.06f;
                float pitch = 0.80f + (stepIdx % 3) * 0.05f;
                player.connection.send(new ClientboundSoundPacket(
                        soundHolder,
                        SoundSource.BLOCKS,
                        stepPos.x,
                        stepPos.y,
                        stepPos.z,
                        vol,
                        pitch,
                        player.level().getRandom().nextLong()
                ));
            };
            if (delays[i] == 0) {
                beat.run();
            } else {
                scheduleAction(delays[i], srv -> beat.run());
            }
        }
    }

    public synchronized void tick(MinecraftServer server, WorldHorrorState state) {
        if (server == null) {
            return;
        }

        if (!scheduledActions.isEmpty()) {
            List<java.util.function.Consumer<MinecraftServer>> ready = new ArrayList<>();
            Iterator<ScheduledAction> it = scheduledActions.iterator();
            while (it.hasNext()) {
                ScheduledAction act = it.next();
                act.remainingTicks--;
                if (act.remainingTicks <= 0) {
                    ready.add(act.callback);
                    it.remove();
                }
            }
            for (java.util.function.Consumer<MinecraftServer> cb : ready) {
                try {
                    cb.accept(server);
                } catch (Exception ex) {
                    SigmaOptimisationMod.LOGGER.warn("[SigmaOptimisation] Tier 2 atmospheric callback error: {}", ex.getMessage());
                }
            }
        }

        if (!activeFootsteps.isEmpty()) {
            boolean suppressed = HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state);
            if (suppressed) {
                activeFootsteps.clear();
                return;
            }
            Iterator<FootstepSequence> it = activeFootsteps.iterator();
            while (it.hasNext()) {
                FootstepSequence seq = it.next();
                seq.ticksUntilNextStep--;
                if (seq.ticksUntilNextStep > 0) {
                    continue;
                }
                ServerPlayer player = server.getPlayerList().getPlayer(seq.targetUuid);
                if (player == null
                        || !player.isAlive()
                        || !player.level().dimension().identifier().toString().equals(seq.dimensionId)) {
                    it.remove();
                    continue;
                }

                double t = seq.totalSteps <= 1 ? 1.0 : (double) seq.currentStep / (double) (seq.totalSteps - 1);
                double dist = seq.startDistance + (seq.endDistance - seq.startDistance) * t;
                double fx = player.getX() + seq.dirX * dist;
                double fz = player.getZ() + seq.dirZ * dist;
                double fy = LongRangeProxyManager.resolveStandingY(player.level(), fx, player.getY(), fz);
                Vec3 stepPos = new Vec3(fx, fy, fz);

                // Stop footsteps dead the moment the player turns around toward them!
                if (Tier2SightingManager.hasTargetTurnedAround(player.getEyePosition(), player.getLookAngle(), stepPos, 0.45)) {
                    it.remove();
                    continue;
                }

                BlockPos floorPos = BlockPos.containing(fx, fy - 0.5, fz);
                BlockState floorState = player.level().getBlockState(floorPos);
                SoundEvent stepSound = !floorState.isAir()
                        ? floorState.getSoundType().getStepSound()
                        : SoundEvents.STONE_STEP;
                float vol = (float) (0.35 + 0.45 * t);
                float pitch = 0.86f + ThreadLocalRandom.current().nextFloat() * 0.14f;
                player.connection.send(new ClientboundSoundPacket(
                        BuiltInRegistries.SOUND_EVENT.wrapAsHolder(stepSound),
                        SoundSource.PLAYERS,
                        fx,
                        fy,
                        fz,
                        vol,
                        pitch,
                        player.level().getRandom().nextLong()
                ));

                seq.currentStep++;
                if (seq.currentStep >= seq.totalSteps) {
                    it.remove();
                } else {
                    seq.ticksUntilNextStep = 7 + ThreadLocalRandom.current().nextInt(3);
                }
            }
        }
    }

    public synchronized void onPlayerDisconnect(UUID playerUuid) {
        if (playerUuid != null) {
            activeFootsteps.removeIf(seq -> seq.targetUuid.equals(playerUuid));
        }
    }

    public synchronized void reset() {
        scheduledActions.clear();
        activeFootsteps.clear();
    }

    private synchronized void scheduleAction(int delayTicks, java.util.function.Consumer<MinecraftServer> callback) {
        scheduledActions.add(new ScheduledAction(Math.max(1, delayTicks), callback));
    }

    private static DirectorTriggerRegistry.TriggerResult suppressed(String label, WorldHorrorState state) {
        return new DirectorTriggerRegistry.TriggerResult(
                false,
                "Suppressed " + label + ": " + HorrorSuppressionManager.getInstance().getSuppressionReason(state) + "."
        );
    }

    private static ServerLevel resolveLevel(MinecraftServer server, String dimensionId) {
        if (server == null || dimensionId == null) {
            return null;
        }
        for (ServerLevel level : server.getAllLevels()) {
            if (level.dimension().identifier().toString().equals(dimensionId)) {
                return level;
            }
        }
        return null;
    }

    private static void broadcastBlockEventNearby(ServerLevel level, BlockPos pos, Block block, int b0, int b1) {
        ClientboundBlockEventPacket packet = new ClientboundBlockEventPacket(pos, block, b0, b1);
        for (ServerPlayer player : level.players()) {
            if (player.blockPosition().distSqr(pos) <= 48.0 * 48.0) {
                player.connection.send(packet);
            }
        }
    }

    private static void sendBlockUpdateNearby(ServerLevel level, BlockPos pos, BlockState state) {
        ClientboundBlockUpdatePacket packet = new ClientboundBlockUpdatePacket(pos, state);
        for (ServerPlayer player : level.players()) {
            if (player.blockPosition().distSqr(pos) <= 48.0 * 48.0) {
                player.connection.send(packet);
            }
        }
    }

    private static boolean isNaturalDecayableLeaf(BlockState state) {
        if (state == null || !state.is(BlockTags.LEAVES)) {
            return false;
        }
        if (state.hasProperty(LeavesBlock.PERSISTENT) && state.getValue(LeavesBlock.PERSISTENT)) {
            return false;
        }
        return true;
    }

    private static BlockPos findNaturalTreeTrunk(ServerLevel level, ServerPlayer target, int radius) {
        BlockPos origin = target.blockPosition();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        Vec3 look = target.getLookAngle();
        Vec3 eye = target.getEyePosition();

        int minY = Math.max(level.getMinY() + 2, origin.getY() - 8);
        int maxY = Math.min(level.getMaxY() - 6, origin.getY() + 14);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // Sample every 2 blocks horizontally for fast zero-lag tree scanning
        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                if (dx * dx + dz * dz < 64 || dx * dx + dz * dz > radius * radius) {
                    continue;
                }
                int bx = origin.getX() + dx;
                int bz = origin.getZ() + dz;
                if (!level.hasChunk(bx >> 4, bz >> 4)) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(bx, y, bz);
                    Block block = level.getBlockState(cursor).getBlock();
                    if (!LOG_TO_STRIPPED.containsKey(block)) {
                        continue;
                    }
                    // Verify vertical trunk >= 3 logs and at least one natural (non-persistent) leaf nearby
                    if (!LOG_TO_STRIPPED.containsKey(level.getBlockState(cursor.above()).getBlock())
                            || !LOG_TO_STRIPPED.containsKey(level.getBlockState(cursor.above(2)).getBlock())) {
                        continue;
                    }
                    if (!hasNaturalLeavesNearby(level, cursor.above(2))) {
                        continue;
                    }
                    double score = cursor.distSqr(origin);
                    Vec3 dir = Vec3.atCenterOf(cursor).subtract(eye);
                    if (dir.lengthSqr() > 1.0 && look.dot(dir.normalize()) > 0.35) {
                        score += 225.0; // prefer trees out of direct sight
                    }
                    if (score < bestScore) {
                        bestScore = score;
                        best = cursor.immutable();
                    }
                    break;
                }
            }
        }
        return best;
    }

    private static boolean hasNaturalLeavesNearby(ServerLevel level, BlockPos trunkUpper) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = 0; dy <= 5; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (isNaturalDecayableLeaf(level.getBlockState(trunkUpper.offset(dx, dy, dz)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static TunnelSite findNaturalTunnelSite(ServerLevel level, ServerPlayer target) {
        BlockPos origin = target.blockPosition();
        Vec3 look = target.getLookAngle();
        Vec3 eye = target.getEyePosition();
        Direction[] horizontals = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

        TunnelSite best = null;
        double bestScore = Double.MAX_VALUE;
        int radius = 22;
        int minY = Math.max(level.getMinY() + 4, origin.getY() - 6);
        int maxY = Math.min(level.getMaxY() - 5, origin.getY() + 6);

        for (int dx = -radius; dx <= radius; dx += 2) {
            for (int dz = -radius; dz <= radius; dz += 2) {
                int distSq = dx * dx + dz * dz;
                if (distSq < 36 || distSq > radius * radius) {
                    continue;
                }
                int bx = origin.getX() + dx;
                int bz = origin.getZ() + dz;
                if (!level.hasChunk(bx >> 4, bz >> 4)) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    BlockPos airPos = new BlockPos(bx, y, bz);
                    if (!level.getBlockState(airPos).isAir() || !level.getBlockState(airPos.above()).isAir()) {
                        continue;
                    }
                    if (level.getBlockState(airPos.below()).getCollisionShape(level, airPos.below()).isEmpty()) {
                        continue;
                    }
                    for (Direction dir : horizontals) {
                        BlockPos face = airPos.relative(dir);
                        Direction side = dir.getClockWise();
                        if (isNaturalTunnelCarvable(level.getBlockState(face))
                                && isNaturalTunnelCarvable(level.getBlockState(face.above()))
                                && isNaturalTunnelCarvable(level.getBlockState(face.relative(side)))
                                && isNaturalTunnelCarvable(level.getBlockState(face.relative(side).above()))
                                && isNaturalTunnelCarvable(level.getBlockState(face.relative(dir)))
                                && isNaturalTunnelCarvable(level.getBlockState(face.relative(dir).above()))) {
                            double score = distSq;
                            Vec3 toFace = Vec3.atCenterOf(face).subtract(eye);
                            if (toFace.lengthSqr() > 1.0 && look.dot(toFace.normalize()) > 0.35) {
                                score += 180.0;
                            }
                            if (score < bestScore) {
                                bestScore = score;
                                best = new TunnelSite(face.immutable(), dir);
                            }
                        }
                    }
                }
            }
        }
        return best;
    }

    private static TorchPlacement findSafeRedstoneTorchPos(
            ServerLevel level,
            ServerPlayer target,
            int minDist,
            int maxDist
    ) {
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
        Direction[] horizontals = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

        for (int attempt = 0; attempt < 28; attempt++) {
            double angleDeg = attempt < 20
                    ? 180.0 + ThreadLocalRandom.current().nextDouble(-95.0, 95.0)
                    : ThreadLocalRandom.current().nextDouble(-180.0, 180.0);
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
            for (int dy = 0; dy <= 5; dy++) {
                int[] ys = dy == 0 ? new int[]{baseY} : new int[]{baseY + dy, baseY - dy};
                for (int y : ys) {
                    if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(bx, y, bz);
                    if (!level.getBlockState(pos).isAir()) {
                        continue;
                    }
                    // Standing redstone torch on solid top face
                    BlockPos below = pos.below();
                    if (level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)
                            && !level.getBlockState(below).hasBlockEntity()) {
                        return new TorchPlacement(pos, Blocks.REDSTONE_TORCH.defaultBlockState());
                    }
                    // Or wall redstone torch on sturdy horizontal face
                    for (Direction wallDir : horizontals) {
                        BlockPos support = pos.relative(wallDir.getOpposite());
                        if (level.getBlockState(support).isFaceSturdy(level, support, wallDir)
                                && !level.getBlockState(support).hasBlockEntity()) {
                            return new TorchPlacement(pos, Blocks.REDSTONE_WALL_TORCH.defaultBlockState()
                                    .setValue(RedstoneWallTorchBlock.FACING, wallDir));
                        }
                    }
                }
            }
        }
        return null;
    }

    private static Painting pickPreferredPainting(List<Painting> paintings, ServerPlayer target) {
        Vec3 eye = target.getEyePosition();
        Vec3 look = target.getLookAngle();
        Painting best = paintings.get(0);
        double bestScore = Double.MAX_VALUE;
        for (Painting p : paintings) {
            double score = p.distanceToSqr(target);
            Vec3 toP = p.position().subtract(eye);
            if (toP.lengthSqr() > 1.0 && look.dot(toP.normalize()) > 0.30) {
                score += 120.0;
            }
            if (score < bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    private static BlockPos findPreferredBlock(
            ServerLevel level,
            BlockPos origin,
            int radius,
            java.util.function.Predicate<BlockState> predicate,
            ServerPlayer player
    ) {
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        Vec3 look = player.getLookAngle();
        Vec3 eye = player.getEyePosition();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY() + 1, origin.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, origin.getY() + radius);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(origin.getX() + dx, y, origin.getZ() + dz);
                    if (!predicate.test(level.getBlockState(cursor))) {
                        continue;
                    }
                    double score = cursor.distSqr(origin);
                    Vec3 dir = Vec3.atCenterOf(cursor).subtract(eye);
                    if (dir.lengthSqr() > 1.0E-4 && look.dot(dir.normalize()) > 0.25) {
                        score += 64.0;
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

    private static List<BlockPos> findNearbyBlocks(
            ServerLevel level,
            BlockPos origin,
            int radius,
            java.util.function.Predicate<BlockState> predicate,
            int maxCount
    ) {
        List<BlockPos> found = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int minY = Math.max(level.getMinY() + 1, origin.getY() - radius);
        int maxY = Math.min(level.getMaxY() - 1, origin.getY() + radius);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int y = minY; y <= maxY; y++) {
                    cursor.set(origin.getX() + dx, y, origin.getZ() + dz);
                    if (predicate.test(level.getBlockState(cursor))) {
                        BlockPos imm = cursor.immutable();
                        if (seen.add(imm)) {
                            found.add(imm);
                        }
                    }
                }
            }
        }
        found.sort((a, b) -> Double.compare(a.distSqr(origin), b.distSqr(origin)));
        return found.size() <= maxCount ? found : new ArrayList<>(found.subList(0, maxCount));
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

    private record TunnelSite(BlockPos entrance, Direction direction) {
    }

    private record TorchPlacement(BlockPos pos, BlockState state) {
    }

    private static final class ScheduledAction {
        int remainingTicks;
        final java.util.function.Consumer<MinecraftServer> callback;

        ScheduledAction(int remainingTicks, java.util.function.Consumer<MinecraftServer> callback) {
            this.remainingTicks = remainingTicks;
            this.callback = callback;
        }
    }

    private static final class FootstepSequence {
        final UUID targetUuid;
        final String dimensionId;
        final double dirX;
        final double dirZ;
        final double startDistance;
        final double endDistance;
        final int totalSteps;
        int currentStep;
        int ticksUntilNextStep;

        FootstepSequence(
                UUID targetUuid,
                String dimensionId,
                double dirX,
                double dirZ,
                double startDistance,
                double endDistance,
                int totalSteps,
                int currentStep,
                int ticksUntilNextStep
        ) {
            this.targetUuid = targetUuid;
            this.dimensionId = dimensionId;
            this.dirX = dirX;
            this.dirZ = dirZ;
            this.startDistance = startDistance;
            this.endDistance = endDistance;
            this.totalSteps = totalSteps;
            this.currentStep = currentStep;
            this.ticksUntilNextStep = ticksUntilNextStep;
        }
    }
}
