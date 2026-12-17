package com.sigma.optimisation.client.render;

import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWallTorchBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RotationSegment;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages temporary client-local block overlays (calibration signs and light markers)
 * without mutating server chunk state. Guarantees restoration on expiry, close inspection,
 * disconnect, or calibration reset.
 */
public final class ClientTransientBlockManager {
    private static final int MAX_ACTIVE_BLOCKS = 16;
    private static final double PROXIMITY_CLEAR_DIST_SQ = 1.85 * 1.85;
    private static final int MIN_TICKS_BEFORE_PROXIMITY_CLEAR = 35;

    private static final Map<BlockPos, ActiveTransientBlock> ACTIVE = new ConcurrentHashMap<>();

    private ClientTransientBlockManager() {
    }

    public static void applyPayload(Minecraft client, SigmaPayloads.ParanoiaHallucinationPayload payload) {
        if (client == null || payload == null) {
            return;
        }
        if (payload.kind() == SigmaPayloads.ParanoiaHallucinationPayload.Kind.CLEAR_ALL) {
            client.execute(() -> clearAll(client));
            return;
        }
        if (payload.kind() != SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN
                && payload.kind() != SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_TORCH) {
            return;
        }
        client.execute(() -> placeTransientBlock(client, payload));
    }

    private static void placeTransientBlock(Minecraft client, SigmaPayloads.ParanoiaHallucinationPayload payload) {
        ClientLevel level = client.level;
        if (level == null || client.player == null) {
            return;
        }
        BlockPos pos = new BlockPos(payload.blockX(), payload.blockY(), payload.blockZ());
        if (!level.hasChunkAt(pos)) {
            return;
        }
        BlockState existing = level.getBlockState(pos);
        // Never overwrite real non-air player structures
        if (!existing.isAir() && !ACTIVE.containsKey(pos)) {
            return;
        }

        BlockState originalState = ACTIVE.containsKey(pos) ? ACTIVE.get(pos).originalState() : existing;
        BlockState placedState;

        if (payload.kind() == SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN) {
            float yawToViewer = (float) (Math.toDegrees(Math.atan2(
                    client.player.getZ() - (pos.getZ() + 0.5),
                    client.player.getX() - (pos.getX() + 0.5)
            )) - 90.0);
            int rot = RotationSegment.convertToSegment(yawToViewer + 180.0f);
            placedState = Blocks.OAK_SIGN.defaultBlockState().setValue(StandingSignBlock.ROTATION, rot);
        } else {
            placedState = resolveTorchState(level, pos);
            if (placedState == null) {
                return;
            }
        }

        if (ACTIVE.size() >= MAX_ACTIVE_BLOCKS) {
            BlockPos oldest = ACTIVE.keySet().iterator().next();
            restorePos(level, oldest);
        }

        int duration = Math.max(20, Math.min(2_400, payload.durationTicks()));
        level.setBlock(pos, placedState, Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE);

        if (payload.kind() == SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof SignBlockEntity signBe) {
                List<Component> lines = parseSignLines(payload.text());
                SignText signText = new SignText(lines, lines, DyeColor.BLACK, false);
                signBe.setText(signText, SignTextSlot.FRONT);
            }
        }

        ACTIVE.put(pos.immutable(), new ActiveTransientBlock(
                pos.immutable(),
                originalState,
                placedState,
                duration,
                0
        ));
    }

    public static void tick(Minecraft client) {
        if (ACTIVE.isEmpty()) {
            return;
        }
        if (client == null || client.level == null) {
            ACTIVE.clear();
            return;
        }
        ClientLevel level = client.level;
        Vec3 playerPos = client.player != null ? client.player.position() : null;

        Iterator<Map.Entry<BlockPos, ActiveTransientBlock>> it = ACTIVE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, ActiveTransientBlock> entry = it.next();
            ActiveTransientBlock block = entry.getValue();
            int nextRemaining = block.remainingTicks() - 1;
            int nextAge = block.ageTicks() + 1;

            boolean expired = nextRemaining <= 0;
            boolean tooCloseAfterReveal = playerPos != null
                    && nextAge >= MIN_TICKS_BEFORE_PROXIMITY_CLEAR
                    && playerPos.distanceToSqr(Vec3.atCenterOf(block.pos())) <= PROXIMITY_CLEAR_DIST_SQ;

            if (expired || tooCloseAfterReveal) {
                it.remove();
                if (level.hasChunkAt(block.pos())
                        && level.getBlockState(block.pos()).getBlock() == block.placedState().getBlock()) {
                    level.setBlock(block.pos(), block.originalState(), Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE);
                }
            } else {
                entry.setValue(new ActiveTransientBlock(
                        block.pos(),
                        block.originalState(),
                        block.placedState(),
                        nextRemaining,
                        nextAge
                ));
            }
        }
    }

    public static void clearAll(Minecraft client) {
        if (ACTIVE.isEmpty()) {
            return;
        }
        List<ActiveTransientBlock> snapshot = new ArrayList<>(ACTIVE.values());
        ACTIVE.clear();
        if (client == null || client.level == null) {
            return;
        }
        ClientLevel level = client.level;
        for (ActiveTransientBlock block : snapshot) {
            if (level.hasChunkAt(block.pos())
                    && level.getBlockState(block.pos()).getBlock() == block.placedState().getBlock()) {
                level.setBlock(block.pos(), block.originalState(), Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE);
            }
        }
    }

    public static int getActiveCount() {
        return ACTIVE.size();
    }

    /**
     * Parses a newline-delimited payload string into exactly SignText.LINES (4) non-null Components.
     */
    public static List<Component> parseSignLines(String rawText) {
        String[] split = rawText != null ? rawText.split("\\R", -1) : new String[0];
        List<Component> lines = new ArrayList<>(SignText.LINES);
        for (int i = 0; i < SignText.LINES; i++) {
            String line = i < split.length && split[i] != null ? split[i].trim() : "";
            if (line.length() > 24) {
                line = line.substring(0, 24);
            }
            lines.add(Component.literal(line));
        }
        return List.copyOf(lines);
    }

    private static void restorePos(ClientLevel level, BlockPos pos) {
        ActiveTransientBlock removed = ACTIVE.remove(pos);
        if (removed != null && level.hasChunkAt(pos)
                && level.getBlockState(pos).getBlock() == removed.placedState().getBlock()) {
            level.setBlock(pos, removed.originalState(), Block.UPDATE_CLIENTS | Block.UPDATE_IMMEDIATE);
        }
    }

    private static BlockState resolveTorchState(ClientLevel level, BlockPos pos) {
        BlockPos below = pos.below();
        if (level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)) {
            return Blocks.REDSTONE_TORCH.defaultBlockState();
        }
        for (Direction wallDir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos support = pos.relative(wallDir.getOpposite());
            if (level.getBlockState(support).isFaceSturdy(level, support, wallDir)) {
                return Blocks.REDSTONE_WALL_TORCH.defaultBlockState().setValue(RedstoneWallTorchBlock.FACING, wallDir);
            }
        }
        return Blocks.REDSTONE_TORCH.defaultBlockState();
    }

    private record ActiveTransientBlock(
            BlockPos pos,
            BlockState originalState,
            BlockState placedState,
            int remainingTicks,
            int ageTicks
    ) {
    }
}
