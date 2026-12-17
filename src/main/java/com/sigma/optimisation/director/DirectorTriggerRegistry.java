package com.sigma.optimisation.director;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Central registry for live horror triggers invocable from the OP 54-slot Chest GUI
 * (Category 7C) and /sigma trigger commands. Milestones 2-7 attach full gameplay handlers
 * via registerHandler(...).
 */
public final class DirectorTriggerRegistry {
    private static final DirectorTriggerRegistry INSTANCE = new DirectorTriggerRegistry();

    private final Map<TriggerId, TriggerHandler> handlers = new EnumMap<>(TriggerId.class);
    private final AtomicInteger sightingSequence = new AtomicInteger(1);

    private DirectorTriggerRegistry() {
        registerDefaultHandlers();
    }

    public static DirectorTriggerRegistry getInstance() {
        return INSTANCE;
    }

    public synchronized void registerHandler(TriggerId id, TriggerHandler handler) {
        if (id != null && handler != null) {
            handlers.put(id, handler);
        }
    }

    public synchronized TriggerResult execute(
            TriggerId id,
            MinecraftServer server,
            ServerPlayer targetPlayer,
            WorldHorrorState state,
            SettingsManager settingsManager
    ) {
        if (id == null) {
            return new TriggerResult(false, "Unknown trigger ID.");
        }
        if (id.requiresTargetPlayer() && targetPlayer == null) {
            return new TriggerResult(false, "Trigger '" + id.getId() + "' requires an online target player.");
        }
        TriggerHandler handler = handlers.get(id);
        if (handler == null) {
            return recordPendingMilestoneHandler(id, targetPlayer, state, "Milestone 3-7");
        }
        TriggerResult result = handler.execute(server, targetPlayer, state, settingsManager.get());
        if (result.executed() && state != null) {
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        return result;
    }

    private void registerDefaultHandlers() {
        // Moon overrides (functional in Milestone 1 via WorldHorrorState + CorruptionStatePayload)
        registerHandler(TriggerId.BLOOD_MOON, (server, target, state, settings) ->
                applyMoonMode(MoonMode.BLOOD_MOON, server, state, settings));
        registerHandler(TriggerId.DUAL_MOON, (server, target, state, settings) ->
                applyMoonMode(MoonMode.DUAL_MOON, server, state, settings));
        registerHandler(TriggerId.DUAL_BLOOD_MOON, (server, target, state, settings) ->
                applyMoonMode(MoonMode.DUAL_BLOOD_MOON, server, state, settings));
        registerHandler(TriggerId.CLEAR_MOON, (server, target, state, settings) ->
                applyMoonMode(MoonMode.NONE, server, state, settings));

        // macOS hardware / calibration directives
        registerHandler(TriggerId.MAC_BRIGHTNESS_PULSE, (server, target, state, settings) -> {
            if (settings != null && (!settings.integration.macBridgeEnabled || !settings.integration.macBrightnessControlEnabled)) {
                return new TriggerResult(false, "MAC brightness control is disabled in settings.");
            }
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.PULSE_BRIGHTNESS,
                    0.20f,
                    1200,
                    ""
            ));
            return new TriggerResult(true, sent
                    ? "Dispatched MAC brightness pulse to " + target.getName().getString()
                    : "Target client lacks payload channel; MAC brightness pulse recorded.");
        });
        registerHandler(TriggerId.MAC_VOLUME_DIP, (server, target, state, settings) -> {
            if (settings != null && (!settings.integration.macBridgeEnabled || !settings.integration.macVolumeDipEnabled)) {
                return new TriggerResult(false, "MAC output volume dip is disabled in settings.");
            }
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.DIP_VOLUME,
                    0.0f,
                    15,
                    ""
            ));
            return new TriggerResult(true, sent
                    ? "Dispatched safe downward MAC volume dip to " + target.getName().getString()
                    : "Target client lacks payload channel; MAC volume dip recorded.");
        });
        registerHandler(TriggerId.MAC_RESTORE_ALL, (server, target, state, settings) -> {
            if (target != null) {
                boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                        SigmaPayloads.MacDirectivePayload.Action.RESTORE_ALL,
                        1.0f,
                        0,
                        ""
                ));
                return new TriggerResult(true, sent
                        ? "Dispatched MAC restore-all to " + target.getName().getString()
                        : "Target client lacks payload channel; restore-all logged.");
            }
            if (server != null) {
                int count = ServerNetworkHandler.broadcast(server, new SigmaPayloads.MacDirectivePayload(
                        SigmaPayloads.MacDirectivePayload.Action.RESTORE_ALL,
                        1.0f,
                        0,
                        ""
                ));
                return new TriggerResult(true, "Broadcast MAC restore-all to " + count + " client(s).");
            }
            return new TriggerResult(true, "MAC restore-all recorded (no server instance).");
        });

        // S2C Paranoia / Sighting / Overlay / Sawtooth / Forced Exit payload triggers
        registerHandler(TriggerId.T2_LONG_RANGE_SIGHTING, (server, target, state, settings) -> {
            Vec3 look = target.getLookAngle();
            double len = Math.hypot(look.x, look.z);
            double hx = len < 1.0E-4 ? 0.0 : look.x / len;
            double hz = len < 1.0E-4 ? 1.0 : look.z / len;
            double px = target.getX() - hx * 42.0;
            double py = target.getY();
            double pz = target.getZ() - hz * 42.0;
            if (state != null) {
                state.incrementSightingsTriggered();
            }
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.LongRangeSightingPayload(
                    true,
                    sightingSequence.getAndIncrement(),
                    px,
                    py,
                    pz,
                    target.getYRot(),
                    0.0f,
                    (byte) 0,
                    120
            ));
            return new TriggerResult(true, sent
                    ? "Dispatched long-range sighting proxy behind " + target.getName().getString()
                    : "Long-range sighting counter incremented (client channel inactive).");
        });

        registerHandler(TriggerId.PARANOIA_PHANTOM_SIGN, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.PHANTOM_SIGN,
                    target.getBlockX(),
                    target.getBlockY(),
                    target.getBlockZ(),
                    target.getUUID(),
                    "I know your name.",
                    200
            ));
            return new TriggerResult(true, sent
                    ? "Sent phantom sign hallucination to " + target.getName().getString()
                    : "Phantom sign hallucination recorded.");
        });
        registerHandler(TriggerId.PARANOIA_FAKE_WHISPER, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                    target.getBlockX(),
                    target.getBlockY(),
                    target.getBlockZ(),
                    target.getUUID(),
                    "Herobrine whispers to you: Behind you.",
                    120
            ));
            return new TriggerResult(true, sent
                    ? "Sent fake whisper hallucination to " + target.getName().getString()
                    : "Fake whisper hallucination recorded.");
        });
        registerHandler(TriggerId.PARANOIA_FAKE_LEAVE, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_LEAVE,
                    target.getBlockX(),
                    target.getBlockY(),
                    target.getBlockZ(),
                    new UUID(0L, 0L),
                    target.getName().getString() + " left the game",
                    120
            ));
            return new TriggerResult(true, sent
                    ? "Sent fake leave hallucination to " + target.getName().getString()
                    : "Fake leave hallucination recorded.");
        });
        registerHandler(TriggerId.PARANOIA_TWISTED_NECK_STARE, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                    SigmaPayloads.ParanoiaHallucinationPayload.Kind.TWISTED_NECK_STARE,
                    target.getBlockX(),
                    target.getBlockY(),
                    target.getBlockZ(),
                    target.getUUID(),
                    "",
                    100
            ));
            return new TriggerResult(true, sent
                    ? "Sent twisted-neck stare cue to " + target.getName().getString()
                    : "Twisted-neck stare cue recorded.");
        });

        registerHandler(TriggerId.T3_CHASE_OVERLAY_TEST, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ChaseOverlayPayload(
                    true,
                    0.75f,
                    0.45f,
                    0.88f,
                    true,
                    80
            ));
            return new TriggerResult(true, sent
                    ? "Sent chase overlay test to " + target.getName().getString()
                    : "Chase overlay test recorded.");
        });

        registerHandler(TriggerId.ACT3_DEEP_FRY_PULSE, (server, target, state, settings) -> {
            int actNum = state != null ? state.getCurrentAct().getActNumber() : 3;
            byte moonCode = state != null ? state.getActiveMoon().getWireCode() : (byte) 0;
            float deepFry = (float) Math.min(1.0, settings.endgame.deepFryMaxIntensity);
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.CorruptionStatePayload(
                    actNum,
                    2.0f,
                    0x51A09C4BL,
                    deepFry,
                    moonCode >= 2 ? 1.5f : 1.0f,
                    moonCode
            ));
            return new TriggerResult(true, sent
                    ? "Sent deep-fry LUT pulse (" + deepFry + ") to " + target.getName().getString()
                    : "Deep-fry LUT pulse recorded.");
        });

        registerHandler(TriggerId.T3_SAWTOOTH_JUMPSCARE_TEST, (server, target, state, settings) -> {
            double clampedDbfs = Math.min(SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS, settings.integration.sawtoothMaxDbfs);
            float gainScale = (float) Math.max(0.0, Math.min(1.0, Math.pow(10.0, (clampedDbfs - SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS) / 20.0)));
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.SawtoothFlashPayload(
                    250.0f,
                    350.0f,
                    950,
                    gainScale,
                    true,
                    (byte) 0
            ));
            return new TriggerResult(true, sent
                    ? "Sent -6 dBFS capped sawtooth flash test to " + target.getName().getString()
                    : "Sawtooth flash test recorded.");
        });

        registerHandler(TriggerId.PUNISH_FORCED_GAME_CLOSE, (server, target, state, settings) -> {
            boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ForcedExitPayload(
                    "you failed",
                    true,
                    ""
            ));
            return new TriggerResult(true, sent
                    ? "Dispatched forced-exit notice to " + target.getName().getString()
                    : "Forced-exit punishment recorded.");
        });

        // Milestone 3-7 Gameplay Stubs (increment state counters & log cleanly until their milestone wires full logic)
        registerHandler(TriggerId.T1_FULL_HUNGER_BED_BREAK, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_FULL_HUNGER_BED_BREAK, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_DANK_SHEEP, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_DANK_SHEEP, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_AMBIENT_SOUND_STING, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_AMBIENT_SOUND_STING, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_TORCH_EXTINGUISH, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_TORCH_EXTINGUISH, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_DOOR_CREAK, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_DOOR_CREAK, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_DISTANT_MINING_ECHO, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_DISTANT_MINING_ECHO, t, st, "Milestone 3"));
        registerHandler(TriggerId.T1_SHADOW_FLICKER, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T1_SHADOW_FLICKER, t, st, "Milestone 3"));

        registerHandler(TriggerId.T2_STALK_SIGHTING, (s, t, st, cfg) -> {
            if (st != null) st.incrementSightingsTriggered();
            return recordPendingMilestoneHandler(TriggerId.T2_STALK_SIGHTING, t, st, "Milestone 4");
        });
        registerHandler(TriggerId.T2_GROUP_STALKER, (s, t, st, cfg) -> {
            if (st != null) st.incrementSightingsTriggered();
            return recordPendingMilestoneHandler(TriggerId.T2_GROUP_STALKER, t, st, "Milestone 4");
        });
        registerHandler(TriggerId.T2_TWO_BY_TWO_TUNNEL, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_TWO_BY_TWO_TUNNEL, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_REDSTONE_TORCH, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_REDSTONE_TORCH, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_STRIPPED_TREE, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_STRIPPED_TREE, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_PAINTING_SWAP, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_PAINTING_SWAP, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_DOOR_CHEST_TAMPER, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_DOOR_CHEST_TAMPER, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_FLICKERING_TORCH, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_FLICKERING_TORCH, t, st, "Milestone 4"));
        registerHandler(TriggerId.T2_PHANTOM_FOOTSTEPS, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T2_PHANTOM_FOOTSTEPS, t, st, "Milestone 4"));
        registerHandler(TriggerId.PARANOIA_STARE_DISCONNECT, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.PARANOIA_STARE_DISCONNECT, t, st, "Milestone 4"));

        registerHandler(TriggerId.T3_SIGNATURE_CHASE, (s, t, st, cfg) -> {
            if (st != null) st.incrementChasesTriggered();
            return recordPendingMilestoneHandler(TriggerId.T3_SIGNATURE_CHASE, t, st, "Milestone 5");
        });
        registerHandler(TriggerId.T3_OAK_DOOR_DIMENSION, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.T3_OAK_DOOR_DIMENSION, t, st, "Milestone 5"));
        registerHandler(TriggerId.PUNISH_CHASE_KILL, (s, t, st, cfg) -> {
            if (st != null) st.incrementChasesTriggered();
            return recordPendingMilestoneHandler(TriggerId.PUNISH_CHASE_KILL, t, st, "Milestone 5");
        });
        registerHandler(TriggerId.PUNISH_SKY_STRIKE, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.PUNISH_SKY_STRIKE, t, st, "Milestone 5"));
        registerHandler(TriggerId.VOICE_MIMICRY_TEST, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.VOICE_MIMICRY_TEST, t, st, "Milestone 6"));
        registerHandler(TriggerId.ACT3_NOCLIP_VOID_FALL, (s, t, st, cfg) ->
                recordPendingMilestoneHandler(TriggerId.ACT3_NOCLIP_VOID_FALL, t, st, "Milestone 7"));
    }

    private static TriggerResult applyMoonMode(
            MoonMode mode,
            MinecraftServer server,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        long nightDay = server != null ? server.overworld().getOverworldClockTime() / 24_000L : 0L;
        if (state != null) {
            state.setActiveMoon(mode, nightDay);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
            if (server != null) {
                ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
            }
        }
        return new TriggerResult(true, "Set active moon to " + mode.getDisplayName() + ".");
    }

    private static TriggerResult recordPendingMilestoneHandler(
            TriggerId id,
            ServerPlayer targetPlayer,
            WorldHorrorState state,
            String milestoneTag
    ) {
        if (state != null) {
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        String targetDesc = targetPlayer != null ? targetPlayer.getName().getString() : "global";
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Trigger {} recorded for {} (full handler lands in {})",
                id.getId(),
                targetDesc,
                milestoneTag
        );
        return new TriggerResult(true,
                "Recorded '" + id.getDisplayName() + "' for " + targetDesc + " (handler activates in " + milestoneTag + ").");
    }

    @FunctionalInterface
    public interface TriggerHandler {
        TriggerResult execute(
                MinecraftServer server,
                ServerPlayer targetPlayer,
                WorldHorrorState state,
                SigmaSettings settings
        );
    }

    public record TriggerResult(boolean executed, String message) {
    }

    public enum Category {
        TIER_1("Tier 1"),
        MOONS("Moons"),
        TIER_2("Tier 2"),
        PARANOIA("Paranoia"),
        TIER_3("Tier 3"),
        ENDGAME_VOICE_MAC("Endgame/Mac");

        private final String label;

        Category(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    public enum TriggerId {
        T1_FULL_HUNGER_BED_BREAK("t1_bed_break", "Full-Hunger Bed Break", Category.TIER_1, true),
        T1_DANK_SHEEP("t1_dank_sheep", "Dank Sheep", Category.TIER_1, true),
        T1_AMBIENT_SOUND_STING("t1_ambient_sting", "Ambient Sound Sting", Category.TIER_1, true),
        T1_TORCH_EXTINGUISH("t1_torch_extinguish", "Torch Extinguish", Category.TIER_1, true),
        T1_DOOR_CREAK("t1_door_creak", "Door Creak", Category.TIER_1, true),
        T1_DISTANT_MINING_ECHO("t1_mining_echo", "Distant Mining Echo", Category.TIER_1, true),
        T1_SHADOW_FLICKER("t1_shadow_flicker", "Shadow Flicker", Category.TIER_1, true),

        BLOOD_MOON("blood_moon", "Trigger Blood Moon", Category.MOONS, false),
        DUAL_MOON("dual_moon", "Trigger Dual Moon", Category.MOONS, false),
        DUAL_BLOOD_MOON("dual_blood_moon", "Trigger Dual Blood Moon", Category.MOONS, false),
        CLEAR_MOON("clear_moon", "Clear Custom Moon", Category.MOONS, false),

        T2_STALK_SIGHTING("t2_stalk_sighting", "Stalking Sighting", Category.TIER_2, true),
        T2_LONG_RANGE_SIGHTING("t2_long_range_sighting", "Long-Range Render Proxy", Category.TIER_2, true),
        T2_GROUP_STALKER("t2_group_stalker", "Group Stalker Sighting", Category.TIER_2, true),
        T2_TWO_BY_TWO_TUNNEL("t2_2x2_tunnel", "2x2 Tunnel", Category.TIER_2, true),
        T2_REDSTONE_TORCH("t2_redstone_torch", "Redstone Torch Anomaly", Category.TIER_2, true),
        T2_STRIPPED_TREE("t2_stripped_tree", "Stripped Tree", Category.TIER_2, true),
        T2_PAINTING_SWAP("t2_painting_swap", "Painting Swap", Category.TIER_2, true),
        T2_DOOR_CHEST_TAMPER("t2_door_chest_tamper", "Door/Chest Tamper", Category.TIER_2, true),
        T2_FLICKERING_TORCH("t2_flickering_torch", "Flickering Torch", Category.TIER_2, true),
        T2_PHANTOM_FOOTSTEPS("t2_phantom_footsteps", "Phantom Footsteps", Category.TIER_2, true),

        PARANOIA_PHANTOM_SIGN("paranoia_phantom_sign", "Phantom Sign", Category.PARANOIA, true),
        PARANOIA_FAKE_WHISPER("paranoia_fake_whisper", "Fake Whisper", Category.PARANOIA, true),
        PARANOIA_FAKE_LEAVE("paranoia_fake_leave", "Fake Leave", Category.PARANOIA, true),
        PARANOIA_TWISTED_NECK_STARE("paranoia_twisted_neck", "Twisted-Neck Player Stare", Category.PARANOIA, true),
        PARANOIA_STARE_DISCONNECT("paranoia_stare_disconnect", "Stare-Into-Real-Disconnect", Category.PARANOIA, true),

        T3_SIGNATURE_CHASE("t3_signature_chase", "Signature Chase", Category.TIER_3, true),
        T3_CHASE_OVERLAY_TEST("t3_chase_overlay", "Chase Overlay Test", Category.TIER_3, true),
        T3_OAK_DOOR_DIMENSION("t3_oak_door", "Oak Door Void Sequence", Category.TIER_3, true),
        T3_SAWTOOTH_JUMPSCARE_TEST("t3_sawtooth_flash", "Sawtooth + Flash Test", Category.TIER_3, true),
        PUNISH_CHASE_KILL("punish_chase_kill", "Punishment: Chase Kill", Category.TIER_3, true),
        PUNISH_SKY_STRIKE("punish_sky_strike", "Punishment: Sky Strike", Category.TIER_3, true),
        PUNISH_FORCED_GAME_CLOSE("punish_forced_close", "Punishment: Forced Exit", Category.TIER_3, true),

        ACT3_NOCLIP_VOID_FALL("act3_noclip_void", "Act 3 Noclip Void Fall", Category.ENDGAME_VOICE_MAC, true),
        ACT3_DEEP_FRY_PULSE("act3_deep_fry", "Act 3 Deep-Fry LUT Pulse", Category.ENDGAME_VOICE_MAC, true),
        VOICE_MIMICRY_TEST("voice_mimicry_test", "Spatial Voice Mimicry", Category.ENDGAME_VOICE_MAC, true),
        MAC_BRIGHTNESS_PULSE("mac_brightness_pulse", "macOS Brightness Pulse", Category.ENDGAME_VOICE_MAC, true),
        MAC_VOLUME_DIP("mac_volume_dip", "macOS Safe Volume Dip", Category.ENDGAME_VOICE_MAC, true),
        MAC_RESTORE_ALL("mac_restore_all", "macOS Restore All", Category.ENDGAME_VOICE_MAC, false);

        private final String id;
        private final String displayName;
        private final Category category;
        private final boolean requiresTargetPlayer;

        TriggerId(String id, String displayName, Category category, boolean requiresTargetPlayer) {
            this.id = id;
            this.displayName = displayName;
            this.category = category;
            this.requiresTargetPlayer = requiresTargetPlayer;
        }

        public String getId() {
            return id;
        }

        public String getDisplayName() {
            return displayName;
        }

        public Category getCategory() {
            return category;
        }

        public boolean requiresTargetPlayer() {
            return requiresTargetPlayer;
        }

        public static Optional<TriggerId> fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (TriggerId trigger : values()) {
                if (trigger.id.equals(norm) || trigger.name().toLowerCase(Locale.ROOT).equals(norm)) {
                    return Optional.of(trigger);
                }
            }
            return Optional.empty();
        }
    }
}
