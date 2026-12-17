package com.sigma.optimisation.event;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.MoonMode;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.clock.ClockTimeMarkers;
import net.minecraft.world.clock.WorldClocks;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates Act 4 Banishment Endgame:
 * - Clues 1-3 (WrittenBookContent lore pages guiding players to the Herobrine Shrine)
 * - Personal Cursed Keepsakes (ECHO_SHARD + owner UUID CustomData + automatic collection tracking)
 * - Classic Herobrine Shrine structure detection & ignition gating (Section 7.1 Keepsake Gate)
 * - Dual Blood Moon Shrine Climax boss encounter & combat acceleration
 * - Complete Banishment cure, Trophy (NETHER_STAR), playable Music Disc, clean world recovery,
 *   and ~3-minute post-banishment Epilogue Whisper.
 */
public final class Act4BanishmentManager {
    private static final Act4BanishmentManager INSTANCE = new Act4BanishmentManager();

    public static final double SHRINE_PRESENCE_RADIUS = 48.0;
    public static final int CLIMAX_DURATION_TICKS = 900; // 45s @ 20 TPS (accelerated on player hits)
    public static final int CLIMAX_COLLAPSE_TICKS = 40;  // 2s final glitch-freeze before banishment
    public static final int HIT_PROGRESS_BOOST_TICKS = 40;

    public static final String TAG_SIGMA_ITEM = "sigma_item";
    public static final String TAG_KIND_CLUE = "act4_clue";
    public static final String TAG_KIND_KEEPSAKE = "cursed_keepsake";
    public static final String TAG_KIND_TROPHY = "banishment_trophy";
    public static final String TAG_KIND_DISC = "banishment_disc";
    public static final String TAG_CLUE_INDEX = "clue_index";
    public static final String TAG_OWNER_UUID = "owner_uuid";
    public static final String TAG_OWNER_NAME = "owner_name";

    private final AtomicBoolean eventsRegistered = new AtomicBoolean(false);
    private final Set<UUID> manifestedKeepsakePlayers = ConcurrentHashMap.newKeySet();
    private volatile ShrineClimaxSession activeClimax;

    private Act4BanishmentManager() {
    }

    public static Act4BanishmentManager getInstance() {
        return INSTANCE;
    }

    public void register() {
        if (!eventsRegistered.compareAndSet(false, true)) {
            return;
        }
        UseBlockCallback.EVENT.register((player, level, hand, hitResult) -> {
            if (level.isClientSide() || !(player instanceof ServerPlayer serverPlayer) || hitResult == null) {
                return InteractionResult.PASS;
            }
            BlockPos pos = hitResult.getBlockPos();
            if (!level.getBlockState(pos).is(Blocks.NETHERRACK)) {
                return InteractionResult.PASS;
            }
            ItemStack held = player.getItemInHand(hand);
            boolean validIgniter = held.is(Items.FLINT_AND_STEEL)
                    || held.is(Items.FIRE_CHARGE)
                    || isCursedKeepsake(held);
            if (!validIgniter || !isValidShrineStructure(level, pos)) {
                return InteractionResult.PASS;
            }
            MinecraftServer server = serverPlayer.level().getServer();
            if (server == null) {
                return InteractionResult.PASS;
            }
            WorldHorrorState state = WorldHorrorState.get(server);
            SigmaSettings settings = SettingsManager.getInstance().get();
            if (!settings.core.masterEnabled || !settings.endgame.act4ShrineEnabled || state.isShrineBanished()) {
                return InteractionResult.PASS;
            }
            DirectorTriggerRegistry.TriggerResult res = tryInitiateShrineClimaxAt(
                    server, serverPlayer, pos, state, settings
            );
            if (!res.executed()) {
                serverPlayer.sendSystemMessage(Component.literal(res.message()).withStyle(ChatFormatting.RED));
            }
            return InteractionResult.SUCCESS;
        });

        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            ShrineClimaxSession climax = activeClimax;
            if (climax == null || !(entity instanceof HerobrineEntity hb)) {
                return true;
            }
            if (!hb.getUUID().equals(climax.entityUuid)) {
                return true;
            }
            // During active climax, hits advance the banishment progress without premature vanilla death
            if (climax.collapsingTicksRemaining <= 0) {
                climax.elapsedTicks += HIT_PROGRESS_BOOST_TICKS;
                ServerLevel lvl = hb.level() instanceof ServerLevel sl ? sl : null;
                if (lvl != null) {
                    lvl.sendParticles(ParticleTypes.SOUL_FIRE_FLAME,
                            hb.getX(), hb.getY() + 1.1, hb.getZ(),
                            18, 0.45, 0.65, 0.45, 0.06);
                    lvl.sendParticles(ParticleTypes.PORTAL,
                            hb.getX(), hb.getY() + 1.0, hb.getZ(),
                            24, 0.50, 0.70, 0.50, 0.14);
                    lvl.playSound(null, hb.blockPosition(), SoundEvents.LIGHTNING_BOLT_THUNDER,
                            SoundSource.HOSTILE, 0.90f, 1.35f);
                }
            }
            return false;
        });
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT4_DELIVER_CLUE,
                this::executeDeliverClueTrigger);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT4_SPAWN_KEEPSAKE,
                this::executeSpawnKeepsakeTrigger);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT4_START_SHRINE_CLIMAX,
                this::executeStartShrineClimaxTrigger);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT4_COMPLETE_BANISHMENT,
                this::executeCompleteBanishmentTrigger);
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.ACT4_EPILOGUE_WHISPER,
                this::executeEpilogueWhisperTrigger);
    }

    public static ItemStack createClueBook(int clueIndex, String personalName) {
        int clamped = Math.max(1, Math.min(3, clueIndex));
        String safeName = (personalName != null && !personalName.isBlank()) ? personalName.trim() : "Traveler";
        String title;
        String pageText;
        switch (clamped) {
            case 1 -> {
                title = "Torn Page I — The Shrine";
                pageText = safeName + ",\n\nIt binds itself to an ancient altar:\n"
                        + "A 3x3 floor of Gold Blocks (gold or mossy stone beneath the heart).\n"
                        + "Netherrack at the center.\n"
                        + "Four Redstone Torches facing each side.";
            }
            case 2 -> {
                title = "Torn Page II — The Keepsakes";
                pageText = "The altar rejects empty hands.\n\n"
                        + "Every soul active under the sky must claim their own Cursed Keepsake "
                        + "and stand together beside the Shrine when the flame touches Netherrack.";
            }
            default -> {
                title = "Torn Page III — The Rite";
                pageText = "Strike Netherrack with flint and steel while every present companion "
                        + "bears their Keepsake.\n\nEndure the Dual Blood Moon. Drive your blade "
                        + "into the manifestation until silence returns.";
            }
        }
        ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
        WrittenBookContent content = new WrittenBookContent(
                Filterable.passThrough(title),
                "???",
                0,
                List.of(Filterable.passThrough(Component.literal(pageText))),
                true
        );
        book.set(DataComponents.WRITTEN_BOOK_CONTENT, content);
        CompoundTag tag = new CompoundTag();
        tag.putString(TAG_SIGMA_ITEM, TAG_KIND_CLUE);
        tag.putInt(TAG_CLUE_INDEX, clamped);
        book.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return book;
    }

    public static boolean isClueBook(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && TAG_KIND_CLUE.equals(data.copyTag().getStringOr(TAG_SIGMA_ITEM, ""));
    }

    public static ItemStack createCursedKeepsake(UUID ownerUuid, String displayName) {
        UUID safeUuid = ownerUuid != null ? ownerUuid : new UUID(0L, 0L);
        String safeName = (displayName != null && !displayName.isBlank()) ? displayName.trim() : "Wanderer";
        ItemStack keepsake = new ItemStack(Items.ECHO_SHARD);
        keepsake.set(DataComponents.CUSTOM_NAME, Component.literal(safeName + "'s Cursed Keepsake")
                .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.DARK_PURPLE).withBold(true)));
        keepsake.set(DataComponents.LORE, new ItemLore(List.of(
                Component.literal("Bound to " + safeName).withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GRAY)),
                Component.literal("Required at the Shrine to seal the Dual Blood Moon.")
                        .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.DARK_GRAY))
        )));
        keepsake.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        CompoundTag tag = new CompoundTag();
        tag.putString(TAG_SIGMA_ITEM, TAG_KIND_KEEPSAKE);
        tag.putString(TAG_OWNER_UUID, safeUuid.toString());
        tag.putString(TAG_OWNER_NAME, safeName);
        keepsake.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return keepsake;
    }

    public static boolean isCursedKeepsake(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        return data != null && TAG_KIND_KEEPSAKE.equals(data.copyTag().getStringOr(TAG_SIGMA_ITEM, ""));
    }

    public static boolean isCursedKeepsakeOwnedBy(ItemStack stack, UUID ownerUuid) {
        if (!isCursedKeepsake(stack) || ownerUuid == null) {
            return false;
        }
        CustomData data = stack.get(DataComponents.CUSTOM_DATA);
        if (data == null) {
            return false;
        }
        String stored = data.copyTag().getStringOr(TAG_OWNER_UUID, "");
        return ownerUuid.toString().equalsIgnoreCase(stored);
    }

    public static ItemStack createBanishmentTrophy(List<String> victorNames) {
        ItemStack trophy = new ItemStack(Items.NETHER_STAR);
        trophy.set(DataComponents.CUSTOM_NAME, Component.literal("Trophy of the Banished")
                .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GOLD).withBold(true)));
        String victorsLine = (victorNames == null || victorNames.isEmpty())
                ? "Vanquished at the Shrine"
                : "Vanquished by: " + String.join(", ", victorNames);
        trophy.set(DataComponents.LORE, new ItemLore(List.of(
                Component.literal("Remnant of the extinguished Dual Blood Moon")
                        .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.AQUA)),
                Component.literal(victorsLine).withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GRAY))
        )));
        trophy.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        CompoundTag tag = new CompoundTag();
        tag.putString(TAG_SIGMA_ITEM, TAG_KIND_TROPHY);
        trophy.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return trophy;
    }

    public static ItemStack createBanishmentMusicDisc() {
        ItemStack disc = new ItemStack(Items.MUSIC_DISC_OTHERSIDE);
        disc.set(DataComponents.CUSTOM_NAME, Component.literal("Music Disc — Echoes of the Shrine")
                .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.AQUA).withBold(true)));
        disc.set(DataComponents.LORE, new ItemLore(List.of(
                Component.literal("Recovered when the Dual Blood Moon shattered.")
                        .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.GRAY)),
                Component.literal("Playable in any Jukebox.")
                        .withStyle(s -> s.withItalic(false).withColor(ChatFormatting.DARK_GRAY))
        )));
        disc.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        CompoundTag tag = new CompoundTag();
        tag.putString(TAG_SIGMA_ITEM, TAG_KIND_DISC);
        disc.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return disc;
    }

    public static boolean isValidShrineStructure(LevelReader level, BlockPos netherrackPos) {
        if (level == null || netherrackPos == null) {
            return false;
        }
        Block center = level.getBlockState(netherrackPos).getBlock();
        BlockPos baseCenter = netherrackPos.below();
        Block underCenter = level.getBlockState(baseCenter).getBlock();

        List<Block> ring8 = new ArrayList<>(8);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                ring8.add(level.getBlockState(baseCenter.offset(dx, 0, dz)).getBlock());
            }
        }
        List<Block> cardinal4 = List.of(
                level.getBlockState(netherrackPos.north()).getBlock(),
                level.getBlockState(netherrackPos.south()).getBlock(),
                level.getBlockState(netherrackPos.east()).getBlock(),
                level.getBlockState(netherrackPos.west()).getBlock()
        );
        return isValidShrineBlocks(center, underCenter, ring8, cardinal4);
    }

    public static boolean isValidShrineBlocks(
            Block center,
            Block underCenter,
            List<Block> ring8,
            List<Block> cardinal4
    ) {
        if (center != Blocks.NETHERRACK) {
            return false;
        }
        if (underCenter != Blocks.GOLD_BLOCK && underCenter != Blocks.MOSSY_COBBLESTONE) {
            return false;
        }
        if (ring8 == null || ring8.size() != 8) {
            return false;
        }
        for (Block b : ring8) {
            if (b != Blocks.GOLD_BLOCK) {
                return false;
            }
        }
        if (cardinal4 == null || cardinal4.size() != 4) {
            return false;
        }
        for (Block b : cardinal4) {
            if (b != Blocks.REDSTONE_TORCH) {
                return false;
            }
        }
        return true;
    }

    public static String buildEpilogueWhisperText(String personalName) {
        String safeName = (personalName != null && !personalName.isBlank()) ? personalName.trim() : "friend";
        return "Herobrine whispers to you: You really think I'm gone, " + safeName + "?";
    }

    public void onEnterAct4(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        if (state.isShrineBanished()) {
            return;
        }
        ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
        if (settings.endgame.act4ShrineEnabled && state.getAct4CluesDeliveredCount() < 3) {
            deliverClueToOnlinePlayers(server, 3, state, settings);
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator() || VoidPlaneManager.isInVoidPlane(player)) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (dossier != null && dossier.exempt) {
                continue;
            }
            player.sendOverlayMessage(Component.literal("The Shrine awaits its Keepsakes...")
                    .withStyle(ChatFormatting.DARK_RED, ChatFormatting.ITALIC));
            if (settings.endgame.act4ShrineEnabled
                    && (dossier == null || !dossier.keepsakeCollected)
                    && !playerHoldsOwnKeepsake(player)
                    && !manifestedKeepsakePlayers.contains(player.getUUID())) {
                manifestKeepsakeForPlayer(player, state);
            }
        }
        SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Entered Act 4: Banishment preparation");
    }

    public int deliverClueToOnlinePlayers(
            MinecraftServer server,
            int clueIndex,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null) {
            return 0;
        }
        int delivered = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator() || VoidPlaneManager.isInVoidPlane(player)) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (dossier != null && dossier.exempt) {
                continue;
            }
            String personal = AsymmetricParanoiaManager.resolvePersonalName(dossier, player.getName().getString());
            ItemStack book = createClueBook(clueIndex, personal);
            giveOrDrop(player, book);
            sendQuietSound(player, SoundEvents.CHISELED_BOOKSHELF_INSERT, 0.75f, 0.72f);
            delivered++;
        }
        if (delivered > 0 && state != null) {
            state.incrementAct4CluesDeliveredCount();
        }
        return delivered;
    }

    public DirectorTriggerRegistry.TriggerResult executeDeliverClueTrigger(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 4 Clue delivery requires an online target player.");
        }
        if (state != null && state.isShrineBanished()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Shrine has already been banished.");
        }
        int nextClue = state != null ? Math.min(3, Math.max(1, state.getAct4CluesDeliveredCount() + 1)) : 1;
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(target.getUUID()).orElse(null);
        String personal = AsymmetricParanoiaManager.resolvePersonalName(dossier, target.getName().getString());
        giveOrDrop(target, createClueBook(nextClue, personal));
        sendQuietSound(target, SoundEvents.CHISELED_BOOKSHELF_INSERT, 0.80f, 0.72f);
        if (state != null) {
            state.incrementAct4CluesDeliveredCount();
        }
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Delivered Act 4 Clue #" + nextClue + " to " + target.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeSpawnKeepsakeTrigger(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Spawning a Cursed Keepsake requires an online target player.");
        }
        if (state != null && state.isShrineBanished()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Shrine has already been banished.");
        }
        return manifestKeepsakeForPlayer(target, state);
    }

    public DirectorTriggerRegistry.TriggerResult manifestKeepsakeForPlayer(
            ServerPlayer player,
            WorldHorrorState state
    ) {
        if (player == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Target player is offline.");
        }
        UUID uuid = player.getUUID();
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
        String personal = AsymmetricParanoiaManager.resolvePersonalName(dossier, player.getName().getString());
        ItemStack keepsake = createCursedKeepsake(uuid, personal);

        ServerLevel level = player.level();
        Vec3 spawnPos = findSafeKeepsakeSpot(level, player);
        if (spawnPos != null) {
            ItemEntity entity = new ItemEntity(level, spawnPos.x, spawnPos.y, spawnPos.z, keepsake);
            entity.setDefaultPickUpDelay();
            entity.setPermanentlyInvulnerable(true);
            entity.setUnlimitedLifetime();
            entity.setGlowingTag(true);
            entity.setDeltaMovement(Vec3.ZERO);
            level.addFreshEntity(entity);
            manifestedKeepsakePlayers.add(uuid);
            level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME,
                    spawnPos.x, spawnPos.y + 0.4, spawnPos.z,
                    20, 0.30, 0.45, 0.30, 0.03);
            player.sendSystemMessage(Component.literal(String.format(
                    Locale.ROOT,
                    "A cold pulse echoes nearby (%d, %d, %d) — something bound to %s lies waiting.",
                    (int) Math.floor(spawnPos.x), (int) Math.floor(spawnPos.y), (int) Math.floor(spawnPos.z), personal
            )).withStyle(ChatFormatting.DARK_PURPLE, ChatFormatting.ITALIC));
            sendQuietSound(player, SoundEvents.AMETHYST_BLOCK_CHIME, 0.85f, 0.60f);
            return new DirectorTriggerRegistry.TriggerResult(
                    true,
                    String.format(Locale.ROOT, "Manifested %s's Cursed Keepsake at (%d, %d, %d).",
                            player.getName().getString(),
                            (int) Math.floor(spawnPos.x), (int) Math.floor(spawnPos.y), (int) Math.floor(spawnPos.z))
            );
        }

        giveOrDrop(player, keepsake);
        manifestedKeepsakePlayers.add(uuid);
        PlayerRegistry.getInstance().setKeepsakeCollected(uuid.toString(), true);
        sendQuietSound(player, SoundEvents.AMETHYST_BLOCK_CHIME, 0.85f, 0.65f);
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Granted Cursed Keepsake directly to " + player.getName().getString() + "."
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeStartShrineClimaxTrigger(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 4 Shrine Climax requires a running MinecraftServer.");
        }
        if (settings != null && !settings.endgame.act4ShrineEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Act 4 Shrine Finale is disabled in settings.");
        }
        if (state != null && state.isShrineBanished()) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Shrine is already banished. Reset World State or rewind Act to replay.");
        }
        if (activeClimax != null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Herobrine Shrine climax is already active.");
        }
        ServerLevel level = target != null ? target.level() : server.overworld();
        BlockPos shrinePos = target != null ? target.blockPosition() : level.getRespawnData().pos();
        return startShrineClimax(server, level, shrinePos, state, settings);
    }

    public DirectorTriggerRegistry.TriggerResult tryInitiateShrineClimaxAt(
            MinecraftServer server,
            ServerPlayer igniter,
            BlockPos shrinePos,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (activeClimax != null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "The Shrine climax is already underway.");
        }
        syncHeldKeepsakesForPlayers(server);

        ServerLevel level = igniter.level();
        Set<UUID> presentUuids = new LinkedHashSet<>();
        double radiusSq = SHRINE_PRESENCE_RADIUS * SHRINE_PRESENCE_RADIUS;
        for (ServerPlayer player : level.players()) {
            if (!player.isSpectator() && player.blockPosition().distSqr(shrinePos) <= radiusSq) {
                presentUuids.add(player.getUUID());
            }
        }
        presentUuids.add(igniter.getUUID());

        ActivePlayerEvaluator.GateEvaluation eval = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                PlayerRegistry.getInstance().getAllDossiers(),
                presentUuids,
                settings.core,
                state
        );
        if (!eval.unlocked()) {
            level.sendParticles(ParticleTypes.LARGE_SMOKE,
                    shrinePos.getX() + 0.5, shrinePos.getY() + 1.1, shrinePos.getZ() + 0.5,
                    12, 0.3, 0.25, 0.3, 0.02);
            sendQuietSound(igniter, SoundEvents.FIRE_EXTINGUISH, 0.85f, 0.65f);
            String missing = eval.pendingPlayerNames().isEmpty()
                    ? "minimum keepsakes (" + eval.completedCount() + "/" + settings.core.act4MinKeepsakes + ")"
                    : String.join(", ", eval.pendingPlayerNames());
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "The Shrine rejects ignition! Missing Cursed Keepsakes from: " + missing
                            + " (" + eval.completedCount() + "/" + Math.max(eval.activeCount(), settings.core.act4MinKeepsakes) + ")."
            );
        }

        return startShrineClimax(server, level, shrinePos, state, settings);
    }

    public DirectorTriggerRegistry.TriggerResult startShrineClimax(
            MinecraftServer server,
            ServerLevel level,
            BlockPos shrinePos,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null || level == null || shrinePos == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Cannot start shrine climax without server/level.");
        }
        if (activeClimax != null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Shrine climax already running.");
        }

        // Cleanly suppress conflicting Tier 1-3 mechanics
        Tier3ChaseManager.getInstance().clearAll(server);
        Tier2SightingManager.getInstance().clearAll(server);
        AsymmetricParanoiaManager.getInstance().clearAll(server);
        LongRangeProxyManager.getInstance().clearAll(server);
        Act3CorruptionManager.getInstance().clearAll(server);

        long now = System.currentTimeMillis();
        long day = MoonCycleManager.getCurrentDay(server.overworld().getOverworldClockTime());
        if (state != null) {
            state.setCurrentAct(HorrorAct.ACT_4_BANISHMENT, now);
            state.setActiveMoon(MoonMode.DUAL_BLOOD_MOON, day);
            state.setShrineLocation(level.dimension().identifier().toString(),
                    shrinePos.getX(), shrinePos.getY(), shrinePos.getZ());
            state.setLastMajorEventEpochMs(now);
            state.addGlobalTension(20.0f);
        }

        moveOverworldClockToMarker(server, ClockTimeMarkers.MIDNIGHT);
        ServerNetworkHandler.broadcastCorruptionState(server, state, settings);

        List<UUID> participants = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (!player.isSpectator() && !VoidPlaneManager.isInVoidPlane(player)) {
                participants.add(player.getUUID());
                if (settings != null && settings.tier3.chaseDissolveSvcGroups) {
                    SigmaVoicechatPlugin.getInstance().detachPlayerFromGroup(player.getUUID());
                }
                ServerNetworkHandler.send(player, new SigmaPayloads.ChaseOverlayPayload(
                        true, 0.55f, 0.25f, 0.94f, false, 120
                ));
                sendQuietSound(player, SoundEvents.WITHER_SPAWN, 0.80f, 0.68f);
            }
        }

        Vec3 spawnPos = new Vec3(shrinePos.getX() + 0.5, shrinePos.getY() + 1.5, shrinePos.getZ() + 3.5);
        HerobrineEntity boss = SigmaEntities.spawnHerobrine(
                level,
                spawnPos,
                180.0f,
                HerobrineEntity.BehaviorState.GLITCHED_CHASE,
                participants.isEmpty() ? null : participants.get(0),
                CLIMAX_DURATION_TICKS + CLIMAX_COLLAPSE_TICKS + 120
        );
        if (boss == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Failed to spawn Shrine climax entity.");
        }
        boss.setManagedChase(true);
        boss.setVanishOnLook(false);
        boss.setProximityVanishDistance(0.0);

        strikeCornerLightning(level, shrinePos);

        activeClimax = new ShrineClimaxSession(
                level.dimension().identifier().toString(),
                shrinePos.immutable(),
                boss.getUUID(),
                participants
        );

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Started Act 4 Dual Blood Moon Shrine Climax at ({}, {}, {})",
                shrinePos.getX(), shrinePos.getY(), shrinePos.getZ()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                String.format(Locale.ROOT, "Initiated Act 4 Dual Blood Moon Shrine Climax at (%d, %d, %d)!",
                        shrinePos.getX(), shrinePos.getY(), shrinePos.getZ())
        );
    }

    public DirectorTriggerRegistry.TriggerResult executeCompleteBanishmentTrigger(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Banishment requires a running MinecraftServer.");
        }
        return completeBanishment(server, state, settings);
    }

    public DirectorTriggerRegistry.TriggerResult executeEpilogueWhisperTrigger(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Epilogue whisper requires a running MinecraftServer.");
        }
        int sent = triggerEpilogueWhisperNow(server, state, settings);
        return new DirectorTriggerRegistry.TriggerResult(
                sent > 0,
                sent > 0
                        ? "Delivered Act 4 epilogue whisper to " + sent + " online player(s)."
                        : "No eligible online players available for epilogue whisper."
        );
    }

    public synchronized void tick(MinecraftServer server) {
        if (server == null || activeClimax == null) {
            return;
        }
        ShrineClimaxSession climax = activeClimax;
        ServerLevel level = resolveLevel(server, climax.dimensionId);
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        if (level == null) {
            cancelClimax(server);
            return;
        }

        Entity raw = level.getEntity(climax.entityUuid);
        HerobrineEntity boss = raw instanceof HerobrineEntity hb ? hb : null;
        if (raw != null && (boss == null || boss.isRemoved() || !boss.isAlive())) {
            completeBanishment(server, state, settings);
            return;
        }

        if (climax.collapsingTicksRemaining > 0) {
            climax.collapsingTicksRemaining--;
            if (boss != null) {
                boss.setGlitchFrozen(true);
                level.sendParticles(ParticleTypes.END_ROD,
                        boss.getX(), boss.getY() + 1.1, boss.getZ(),
                        14, 0.55, 0.90, 0.55, 0.08);
            }
            if (climax.collapsingTicksRemaining == 0) {
                completeBanishment(server, state, settings);
            }
            return;
        }

        climax.elapsedTicks++;
        // Orbit around the shrine and keep focus on nearby defenders when boss chunk is loaded
        if (boss != null) {
            ServerPlayer nearest = findNearestParticipant(level, climax.shrinePos, climax.participantUuids);
            if (nearest != null) {
                boss.getLookControl().setLookAt(nearest, 45.0f, 45.0f);
                double angle = climax.elapsedTicks * 0.055;
                double targetX = climax.shrinePos.getX() + 0.5 + Math.cos(angle) * 5.0;
                double targetZ = climax.shrinePos.getZ() + 0.5 + Math.sin(angle) * 5.0;
                boss.getNavigation().moveTo(targetX, climax.shrinePos.getY() + 1.0, targetZ, 1.35);
            }
        }

        if (climax.elapsedTicks % 40 == 0) {
            if (level.hasChunk(climax.shrinePos.getX() >> 4, climax.shrinePos.getZ() >> 4)) {
                strikeCornerLightning(level, climax.shrinePos);
            }
            for (UUID participant : climax.participantUuids) {
                ServerPlayer online = server.getPlayerList().getPlayer(participant);
                if (online != null) {
                    ServerNetworkHandler.send(online, new SigmaPayloads.ChaseOverlayPayload(
                            true, 0.62f, 0.30f, 0.92f, false, 60
                    ));
                    sendQuietSound(online, SoundEvents.WARDEN_HEARTBEAT, 0.95f, 0.72f);
                }
            }
        }

        if (climax.elapsedTicks >= CLIMAX_DURATION_TICKS) {
            climax.collapsingTicksRemaining = CLIMAX_COLLAPSE_TICKS;
            if (boss != null) {
                boss.setGlitchFrozen(true);
            }
            for (UUID participant : climax.participantUuids) {
                ServerPlayer online = server.getPlayerList().getPlayer(participant);
                if (online != null) {
                    sendQuietSound(online, SoundEvents.WARDEN_ROAR, 0.95f, 0.55f);
                }
            }
        }
    }

    public synchronized void tickOneSecond(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        syncHeldKeepsakesForPlayers(server);

        if (state.isShrineBanished()
                && state.isEpilogueWhisperPending()
                && settings.endgame.act4EpilogueWhisperEnabled) {
            long now = System.currentTimeMillis();
            if (now >= state.getEpilogueWhisperAtEpochMs()) {
                triggerEpilogueWhisperNow(server, state, settings);
            }
        }
    }

    public synchronized DirectorTriggerRegistry.TriggerResult completeBanishment(
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (server == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Cannot complete banishment without server.");
        }
        ShrineClimaxSession climax = activeClimax;
        activeClimax = null;
        manifestedKeepsakePlayers.clear();

        if (climax != null) {
            ServerLevel climaxLevel = resolveLevel(server, climax.dimensionId);
            if (climaxLevel != null) {
                Entity raw = climaxLevel.getEntity(climax.entityUuid);
                if (raw instanceof HerobrineEntity hb && !hb.isRemoved()) {
                    hb.vanishWithGlitchBurst(climaxLevel);
                }
                BlockPos fireAbove = climax.shrinePos.above();
                if (climaxLevel.getBlockState(fireAbove).is(Blocks.FIRE)
                        || climaxLevel.getBlockState(fireAbove).is(Blocks.SOUL_FIRE)) {
                    climaxLevel.setBlock(fireAbove, Blocks.AIR.defaultBlockState(), 3);
                }
                climaxLevel.sendParticles(ParticleTypes.TOTEM_OF_UNDYING,
                        climax.shrinePos.getX() + 0.5, climax.shrinePos.getY() + 1.5, climax.shrinePos.getZ() + 0.5,
                        65, 1.2, 1.4, 1.2, 0.25);
            }
            for (UUID participant : climax.participantUuids) {
                SigmaVoicechatPlugin.getInstance().setSpeakerMuted(participant, false);
                SigmaVoicechatPlugin.getInstance().restorePlayerGroup(participant);
            }
        }

        // Clear all active horror modules
        Tier3ChaseManager.getInstance().clearAll(server);
        Tier2SightingManager.getInstance().clearAll(server);
        AsymmetricParanoiaManager.getInstance().clearAll(server);
        LongRangeProxyManager.getInstance().clearAll(server);
        Act3CorruptionManager.getInstance().clearAll(server);
        HorrorSuppressionManager.getInstance().clearAllChases();

        long now = System.currentTimeMillis();
        long day = MoonCycleManager.getCurrentDay(server.overworld().getOverworldClockTime());
        if (state != null) {
            state.setShrineBanished(true);
            state.setCurrentAct(HorrorAct.EPILOGUE_BANISHED, now);
            state.setActiveMoon(MoonMode.NONE, day);
            state.setGlobalTension(0.0f);
            state.clearShrineActive();
            if (settings != null && settings.endgame.act4EpilogueWhisperEnabled) {
                long delayMs = Math.max(10L, settings.endgame.act4EpilogueDelaySeconds) * 1000L;
                state.setEpilogueWhisperPending(true, now + delayMs);
            } else {
                state.setEpilogueWhisperPending(false, 0L);
            }
        }

        // Clean world recovery: clear storm & restore crisp daytime sky
        ServerLevel overworld = server.overworld();
        overworld.resetWeatherCycle();
        overworld.getWeatherData().setClearWeatherTime(12_000);
        moveOverworldClockToMarker(server, ClockTimeMarkers.DAY);

        // Broadcast zeroed corruption & hardware restoration
        ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
        ServerNetworkHandler.broadcast(server, new SigmaPayloads.ChaseOverlayPayload(
                false, 0.0f, 0.0f, 1.0f, false, 0
        ));
        ServerNetworkHandler.broadcast(server, new SigmaPayloads.MacDirectivePayload(
                SigmaPayloads.MacDirectivePayload.Action.RESTORE_ALL, 1.0f, 0, ""
        ));

        List<String> victorNames = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            SigmaVoicechatPlugin.getInstance().setSpeakerMuted(uuid, false);
            SigmaVoicechatPlugin.getInstance().restorePlayerGroup(uuid);
            consumePlayerKeepsakes(player);
            if (!player.isSpectator()) {
                PlayerDossier d = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
                victorNames.add(AsymmetricParanoiaManager.resolvePersonalName(d, player.getName().getString()));
            }
        }

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator()) {
                continue;
            }
            curePlayer(player);
            giveOrDrop(player, createBanishmentTrophy(victorNames));
            giveOrDrop(player, createBanishmentMusicDisc());
            sendQuietSound(player, SoundEvents.TOTEM_USE, 0.85f, 1.0f);
            sendQuietSound(player, SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 0.85f, 1.0f);
            player.sendSystemMessage(Component.literal("The Dual Blood Moon shatters. The world falls quiet.")
                    .withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
            PlayerRegistry.getInstance().addNote(player.getUUID().toString(), "Completed Act 4 Shrine Banishment");
        }

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Act 4 Banishment complete (victors={}, epilogueWhisperPending={})",
                victorNames,
                state != null && state.isEpilogueWhisperPending()
        );
        return new DirectorTriggerRegistry.TriggerResult(
                true,
                "Completed Act 4 Banishment: cured players, granted Trophy & Music Disc, and restored peaceful world."
        );
    }

    public int triggerEpilogueWhisperNow(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null) {
            return 0;
        }
        int delivered = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isSpectator()) {
                continue;
            }
            PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
            if (dossier != null && dossier.exempt) {
                continue;
            }
            String personal = AsymmetricParanoiaManager.resolvePersonalName(dossier, player.getName().getString());
            String line = buildEpilogueWhisperText(personal);

            boolean sent = ServerNetworkHandler.send(player, new SigmaPayloads.ParanoiaHallucinationPayload(
                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                    player.getBlockX(),
                    player.getBlockY(),
                    player.getBlockZ(),
                    player.getUUID(),
                    line,
                    140
            ));
            if (!sent) {
                player.sendSystemMessage(Component.literal(line).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
            }
            sendQuietSound(player, SoundEvents.AMBIENT_CAVE.value(), 0.45f, 0.58f);
            if (settings != null && settings.integration.macBridgeEnabled && settings.integration.macWhisperTtsEnabled) {
                ServerNetworkHandler.send(player, new SigmaPayloads.MacDirectivePayload(
                        SigmaPayloads.MacDirectivePayload.Action.WHISPER_TTS,
                        0.10f,
                        0,
                        "You really think I'm gone, " + personal + "?"
                ));
            }
            delivered++;
        }
        if (delivered > 0 && state != null) {
            state.setEpilogueWhisperPending(false, 0L);
            SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Delivered Act 4 post-banishment epilogue whisper to {} player(s)", delivered);
        }
        return delivered;
    }

    public void onPlayerJoin(MinecraftServer server, ServerPlayer player) {
        if (server == null || player == null) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        if (state.isShrineBanished() || state.getCurrentAct() == HorrorAct.EPILOGUE_BANISHED) {
            ServerNetworkHandler.syncCorruptionState(player, state, settings);
            ServerNetworkHandler.send(player, new SigmaPayloads.ChaseOverlayPayload(false, 0.0f, 0.0f, 1.0f, false, 0));
            return;
        }
        if (state.getCurrentAct() == HorrorAct.ACT_4_BANISHMENT && !state.isShrineBanished()) {
            if (settings.endgame.act4ShrineEnabled && activeClimax == null
                    && !player.isSpectator() && !VoidPlaneManager.isInVoidPlane(player)) {
                PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
                if ((dossier == null || (!dossier.exempt && !dossier.keepsakeCollected))
                        && !playerHoldsOwnKeepsake(player)
                        && !manifestedKeepsakePlayers.contains(player.getUUID())) {
                    manifestKeepsakeForPlayer(player, state);
                }
            }
            if (activeClimax != null && settings.tier3.chaseDissolveSvcGroups) {
                SigmaVoicechatPlugin.getInstance().detachPlayerFromGroup(player.getUUID());
            }
        }
    }

    public void onPlayerDisconnect(MinecraftServer server, ServerPlayer player) {
        if (player == null) {
            return;
        }
        SigmaVoicechatPlugin.getInstance().restorePlayerGroup(player.getUUID());
    }

    public synchronized void cancelClimax(MinecraftServer server) {
        ShrineClimaxSession climax = activeClimax;
        activeClimax = null;
        if (climax != null) {
            if (server != null) {
                ServerLevel level = resolveLevel(server, climax.dimensionId);
                if (level != null) {
                    Entity raw = level.getEntity(climax.entityUuid);
                    if (raw != null && !raw.isRemoved()) {
                        raw.discard();
                    }
                }
                ServerNetworkHandler.broadcast(server, new SigmaPayloads.ChaseOverlayPayload(
                        false, 0.0f, 0.0f, 1.0f, false, 0
                ));
            }
            for (UUID participant : climax.participantUuids) {
                SigmaVoicechatPlugin.getInstance().restorePlayerGroup(participant);
            }
        }
    }

    public synchronized void reset() {
        activeClimax = null;
        manifestedKeepsakePlayers.clear();
    }

    public boolean isClimaxActive() {
        return activeClimax != null;
    }

    private void syncHeldKeepsakesForPlayers(MinecraftServer server) {
        if (server == null) {
            return;
        }
        PlayerRegistry registry = PlayerRegistry.getInstance();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            PlayerDossier dossier = registry.findByUuid(uuid).orElse(null);
            if (dossier != null && dossier.keepsakeCollected) {
                continue;
            }
            if (playerHoldsOwnKeepsake(player)) {
                registry.setKeepsakeCollected(uuid.toString(), true);
                sendQuietSound(player, SoundEvents.AMETHYST_BLOCK_CHIME, 0.90f, 0.85f);
                player.sendOverlayMessage(Component.literal("Cursed Keepsake bound.")
                        .withStyle(ChatFormatting.LIGHT_PURPLE));
            }
        }
    }

    private static boolean playerHoldsOwnKeepsake(ServerPlayer player) {
        UUID uuid = player.getUUID();
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (isCursedKeepsakeOwnedBy(inv.getItem(i), uuid)) {
                return true;
            }
        }
        return false;
    }

    private static void consumePlayerKeepsakes(ServerPlayer player) {
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (isCursedKeepsake(inv.getItem(i))) {
                inv.setItem(i, ItemStack.EMPTY);
            }
        }
    }

    private static void curePlayer(ServerPlayer player) {
        player.removeEffect(MobEffects.DARKNESS);
        player.removeEffect(MobEffects.BLINDNESS);
        player.removeEffect(MobEffects.NAUSEA);
        player.removeEffect(MobEffects.SLOWNESS);
        player.removeEffect(MobEffects.WEAKNESS);
        player.removeEffect(MobEffects.WITHER);
        player.setHealth(player.getMaxHealth());
        player.getFoodData().setFoodLevel(20);
        player.getFoodData().setSaturation(10.0f);
        player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 200, 1, false, false, true));
        player.addEffect(new MobEffectInstance(MobEffects.ABSORPTION, 600, 0, false, false, true));
    }

    private static void giveOrDrop(ServerPlayer player, ItemStack stack) {
        if (player == null || stack == null || stack.isEmpty()) {
            return;
        }
        if (!player.getInventory().add(stack)) {
            player.spawnAtLocation(player.level(), stack);
        }
    }

    private static Vec3 findSafeKeepsakeSpot(ServerLevel level, ServerPlayer player) {
        for (int attempt = 0; attempt < 16; attempt++) {
            double angle = ThreadLocalRandom.current().nextDouble(Math.PI * 2.0);
            double dist = 8.0 + ThreadLocalRandom.current().nextDouble(8.0);
            double px = player.getX() + Math.cos(angle) * dist;
            double pz = player.getZ() + Math.sin(angle) * dist;
            int bx = (int) Math.floor(px);
            int bz = (int) Math.floor(pz);
            if (!level.hasChunk(bx >> 4, bz >> 4)) {
                continue;
            }
            double py = LongRangeProxyManager.resolveStandingY(level, px, player.getY(), pz);
            BlockPos pos = BlockPos.containing(px, py, pz);
            if (!level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty()
                    && level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
                return new Vec3(bx + 0.5, py + 0.25, bz + 0.5);
            }
        }
        return null;
    }

    private static void strikeCornerLightning(ServerLevel level, BlockPos shrinePos) {
        int[][] offsets = {{-3, -3}, {3, 3}};
        for (int[] off : offsets) {
            LightningBolt bolt = new LightningBolt(EntityTypes.LIGHTNING_BOLT, level);
            bolt.setPos(shrinePos.getX() + off[0] + 0.5, shrinePos.getY(), shrinePos.getZ() + off[1] + 0.5);
            bolt.setVisualOnly(true);
            level.addFreshEntity(bolt);
        }
    }

    private static void moveOverworldClockToMarker(MinecraftServer server, ResourceKey<net.minecraft.world.clock.ClockTimeMarker> marker) {
        if (server == null || marker == null) {
            return;
        }
        server.registryAccess()
                .lookup(Registries.WORLD_CLOCK)
                .flatMap(reg -> reg.get(WorldClocks.OVERWORLD))
                .ifPresent(clockHolder -> server.clockManager().moveToTimeMarker(clockHolder, marker));
    }

    private static ServerPlayer findNearestParticipant(ServerLevel level, BlockPos pos, List<UUID> participants) {
        ServerPlayer best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (UUID uuid : participants) {
            ServerPlayer p = level.getServer().getPlayerList().getPlayer(uuid);
            if (p != null && p.level() == level && p.isAlive() && !p.isSpectator()) {
                double d2 = p.blockPosition().distSqr(pos);
                if (d2 < bestDistSq) {
                    bestDistSq = d2;
                    best = p;
                }
            }
        }
        return best;
    }

    private static void sendQuietSound(ServerPlayer player, net.minecraft.sounds.SoundEvent sound, float vol, float pitch) {
        if (player == null || sound == null) {
            return;
        }
        player.connection.send(new ClientboundSoundPacket(
                BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound),
                SoundSource.AMBIENT,
                player.getX(),
                player.getY() + 1.0,
                player.getZ(),
                vol,
                pitch,
                player.level().getRandom().nextLong()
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

    private static final class ShrineClimaxSession {
        final String dimensionId;
        final BlockPos shrinePos;
        final UUID entityUuid;
        final List<UUID> participantUuids;
        int elapsedTicks = 0;
        int collapsingTicksRemaining = 0;

        ShrineClimaxSession(String dimensionId, BlockPos shrinePos, UUID entityUuid, List<UUID> participantUuids) {
            this.dimensionId = dimensionId;
            this.shrinePos = shrinePos;
            this.entityUuid = entityUuid;
            this.participantUuids = List.copyOf(participantUuids);
        }
    }
}
