package com.sigma.optimisation.director;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.dimension.VoidPlaneManager;
import com.sigma.optimisation.event.Act3CorruptionManager;
import com.sigma.optimisation.event.Act4BanishmentManager;
import com.sigma.optimisation.event.AsymmetricParanoiaManager;
import com.sigma.optimisation.event.MoonCycleManager;
import com.sigma.optimisation.event.Tier3PunishmentManager;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.network.SigmaPayloads;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import com.sigma.optimisation.voice.VoiceMimicryManager;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates the event-driven AI Director (`agy` sidecar + 3-tier quota fallback +
 * 0ms deterministic voice/chat engine) strictly dispatching all gameplay actions onto
 * Minecraft's server tick thread.
 */
public final class AiDirectorCoordinator implements SidecarWebSocketClient.SidecarEventListener {
    private static final AiDirectorCoordinator INSTANCE = new AiDirectorCoordinator();

    private static final long HIGH_PRIORITY_WAKE_MIN_SPACING_MS = 15_000L;
    private static final long LONE_UNDERGROUND_COOLDOWN_MS = 300_000L;

    private final DeterministicDirectorEngine deterministicEngine = new DeterministicDirectorEngine();
    private final AtomicReference<MinecraftServer> serverRef = new AtomicReference<>();
    private final SidecarWebSocketClient wsClient;
    private final Map<UUID, Long> loneUndergroundLastWakeMs = new ConcurrentHashMap<>();

    private volatile int routineWakeElapsedSeconds = 0;
    private volatile int nextRoutineWakeSeconds = 180;
    private volatile long lastHighPriorityWakeMs = 0L;

    private AiDirectorCoordinator() {
        this.wsClient = new SidecarWebSocketClient(
                this,
                () -> SettingsManager.getInstance().get(),
                uuid -> {
                    MinecraftServer server = serverRef.get();
                    if (server != null && uuid != null) {
                        ServerPlayer p = server.getPlayerList().getPlayer(uuid);
                        if (p != null) {
                            return p.getName().getString();
                        }
                    }
                    PlayerDossier d = uuid != null ? PlayerRegistry.getInstance().findByUuid(uuid).orElse(null) : null;
                    return d != null && d.username != null && !d.username.isBlank() ? d.username : String.valueOf(uuid);
                }
        );
    }

    public static AiDirectorCoordinator getInstance() {
        return INSTANCE;
    }

    public void start(MinecraftServer server) {
        serverRef.set(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        nextRoutineWakeSeconds = Math.max(15, settings.integration.aiWakeIntervalSeconds);
        routineWakeElapsedSeconds = 0;
        SigmaVoicechatPlugin.getInstance().setCaptureEnabled(settings.integration.voicePipelineEnabled);
        if (settings.integration.voicePipelineEnabled || settings.integration.aiDirectorEnabled) {
            wsClient.start(settings.integration.sidecarWebsocketUrl);
        }
    }

    public void stop() {
        wsClient.stop();
        serverRef.set(null);
        loneUndergroundLastWakeMs.clear();
        deterministicEngine.reset();
        routineWakeElapsedSeconds = 0;
        lastHighPriorityWakeMs = 0L;
    }

    public void reset() {
        stop();
    }

    public void onPlayerDisconnect(UUID uuid) {
        if (uuid != null) {
            loneUndergroundLastWakeMs.remove(uuid);
            deterministicEngine.onPlayerDisconnect(uuid);
        }
    }

    public void onSettingsReloaded(SigmaSettings settings) {
        if (settings == null) {
            return;
        }
        SigmaVoicechatPlugin.getInstance().setCaptureEnabled(settings.integration.voicePipelineEnabled);
        nextRoutineWakeSeconds = Math.max(15, settings.integration.aiWakeIntervalSeconds);
        if (settings.integration.voicePipelineEnabled || settings.integration.aiDirectorEnabled) {
            if (!wsClient.isRunning()) {
                if (serverRef.get() != null) {
                    wsClient.start(settings.integration.sidecarWebsocketUrl);
                }
            } else {
                wsClient.updateTargetUrl(settings.integration.sidecarWebsocketUrl, settings);
            }
        } else if (wsClient.isRunning()) {
            wsClient.stop();
        }
    }

    public boolean isSidecarConnected() {
        return wsClient.isConnected();
    }

    public void requestReconnect() {
        SigmaSettings settings = SettingsManager.getInstance().get();
        if (serverRef.get() != null && !wsClient.isRunning()) {
            wsClient.start(settings.integration.sidecarWebsocketUrl);
        } else {
            wsClient.requestReconnect();
        }
    }

    public boolean requestMimicryClip(String targetPlayer, UUID targetUuid, String sourcePlayer, boolean allowSyntheticFallback) {
        if (!wsClient.isConnected()) {
            return false;
        }
        return wsClient.sendJson(SidecarProtocol.buildMimicryRequestJson(
                targetPlayer,
                targetUuid != null ? targetUuid.toString() : null,
                sourcePlayer,
                allowSyntheticFallback
        ));
    }

    public void onChatMessage(MinecraftServer server, ServerPlayer sender, String rawMessage) {
        if (server == null || sender == null || rawMessage == null || rawMessage.isBlank()) {
            return;
        }
        if (wsClient.isConnected()) {
            wsClient.sendJson(SidecarProtocol.buildChatMessageJson(
                    sender.getUUID().toString(),
                    sender.getName().getString(),
                    rawMessage,
                    System.currentTimeMillis()
            ));
        }

        SigmaSettings settings = SettingsManager.getInstance().get();
        WorldHorrorState state = WorldHorrorState.get(server);
        List<DeterministicDirectorEngine.MatchedTrigger> matches =
                DeterministicDirectorEngine.classifyChatOrTranscript(rawMessage);
        for (DeterministicDirectorEngine.MatchedTrigger m : matches) {
            deterministicEngine.handleVoiceOrChatTrigger(
                    server,
                    sender,
                    m.triggerKind(),
                    m.matchedPhrase(),
                    rawMessage,
                    "chat",
                    state,
                    settings,
                    wsClient.isConnected(),
                    wsClient.getActiveTier(),
                    (reason, heavy) -> requestHighPriorityWake(server, reason, "chat:" + rawMessage, heavy)
            );
        }
    }

    public void onChaseEnded(MinecraftServer server, UUID targetUuid, String reason) {
        if (server == null) {
            return;
        }
        SigmaSettings settings = SettingsManager.getInstance().get();
        if (!settings.core.masterEnabled || !settings.integration.aiDirectorEnabled) {
            return;
        }
        requestHighPriorityWake(server, "post_chase", "target=" + targetUuid + " reason=" + reason, false);
    }

    public void tickOneSecond(MinecraftServer server, WorldHorrorState state, SigmaSettings settings) {
        if (server == null || state == null || settings == null) {
            return;
        }
        SigmaVoicechatPlugin.getInstance().setCaptureEnabled(settings.integration.voicePipelineEnabled);
        if (!settings.core.masterEnabled || state.isDirectorPaused()) {
            return;
        }

        long now = System.currentTimeMillis();
        // Lone underground high-priority check
        if (settings.integration.aiDirectorEnabled && !HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!player.isAlive() || player.isSpectator() || VoidPlaneManager.isInVoidPlane(player)) {
                    continue;
                }
                if (player.getY() >= 40.0 || !isPlayerAlone(player, 32.0)) {
                    continue;
                }
                PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
                if (dossier != null && dossier.exempt) {
                    continue;
                }
                Long lastWake = loneUndergroundLastWakeMs.get(player.getUUID());
                if (lastWake == null || (now - lastWake) >= LONE_UNDERGROUND_COOLDOWN_MS) {
                    if (requestHighPriorityWake(server, "lone_underground",
                            "player=" + player.getName().getString() + " y=" + player.getBlockY(), false)) {
                        loneUndergroundLastWakeMs.put(player.getUUID(), now);
                    }
                    break;
                }
            }
        }

        routineWakeElapsedSeconds++;
        if (routineWakeElapsedSeconds < nextRoutineWakeSeconds) {
            return;
        }
        routineWakeElapsedSeconds = 0;
        nextRoutineWakeSeconds = Math.max(15, settings.integration.aiWakeIntervalSeconds);

        if (settings.integration.aiDirectorEnabled) {
            triggerDirectorWake(server, "routine_cadence", "", false);
        }
    }

    public boolean requestHighPriorityWake(MinecraftServer server, String reason, String context, boolean requireHeavy) {
        long now = System.currentTimeMillis();
        if ((now - lastHighPriorityWakeMs) < HIGH_PRIORITY_WAKE_MIN_SPACING_MS) {
            return false;
        }
        lastHighPriorityWakeMs = now;
        triggerDirectorWake(server, reason, context, requireHeavy);
        return true;
    }

    public String triggerDirectorWake(MinecraftServer server, String reason, String context, boolean requireHeavy) {
        if (server == null) {
            return "No MinecraftServer instance.";
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        state.setLastDirectorWakeEpochMs(System.currentTimeMillis());

        if (wsClient.isConnected() && wsClient.getActiveTier() != SidecarProtocol.DirectorTier.TIER_C) {
            SidecarProtocol.WakeWorldState world = buildWakeWorldState(server, state);
            List<SidecarProtocol.WakePlayerState> players = buildWakePlayerStates(server);
            String wakeJson = SidecarProtocol.buildDirectorWakeJson(
                    UUID.randomUUID().toString(),
                    reason,
                    context,
                    requireHeavy,
                    world,
                    players
            );
            if (wsClient.sendJson(wakeJson)) {
                return "Dispatched AI director wake (" + reason + ") via " + wsClient.getActiveTier().getWireId() + ".";
            }
        }

        executeTierCFallback(server, reason);
        return "Executed Tier C deterministic fallback (" + reason + ").";
    }

    public void executeTierCFallback(MinecraftServer server, String reason) {
        if (server == null) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();

        Set<UUID> onlineUuids = new LinkedHashSet<>();
        Map<UUID, Boolean> loneMap = new HashMap<>();
        Map<UUID, Boolean> undergroundMap = new HashMap<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            onlineUuids.add(uuid);
            loneMap.put(uuid, isPlayerAlone(player, 32.0));
            undergroundMap.put(uuid, player.getY() < 40.0);
        }

        SidecarProtocol.DirectorDecision decision = DeterministicDirectorEngine.buildTierCFallbackDecision(
                state,
                PlayerRegistry.getInstance().getAllDossiers(),
                onlineUuids,
                loneMap,
                undergroundMap,
                settings
        );
        applyDirectorDecision(server, decision, SidecarProtocol.DirectorTier.TIER_C, "deterministic-java");
        SigmaOptimisationMod.LOGGER.debug(
                "[SigmaOptimisation] Tier C deterministic fallback executed (reason={}, action={})",
                reason,
                decision.action()
        );
    }

    public void applyDirectorDecision(
            MinecraftServer server,
            SidecarProtocol.DirectorDecision decision,
            SidecarProtocol.DirectorTier tier,
            String model
    ) {
        if (server == null || decision == null) {
            return;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        long now = System.currentTimeMillis();

        // Persist AI dossier updates, tension, and act gate evaluation
        Set<UUID> onlineUuids = new LinkedHashSet<>();
        for (ServerPlayer onlinePlayer : server.getPlayerList().getPlayers()) {
            onlineUuids.add(onlinePlayer.getUUID());
        }
        boolean actChanged = applyDecisionMetadataAndActGate(
                decision, state, PlayerRegistry.getInstance(), settings, onlineUuids, now
        );
        if (actChanged) {
            ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
            HorrorAct newAct = state.getCurrentAct();
            if (newAct == HorrorAct.ACT_3_CORRUPTION) {
                Act3CorruptionManager.getInstance().onEnterAct3(server, state, settings);
            } else if (newAct == HorrorAct.ACT_4_BANISHMENT) {
                Act4BanishmentManager.getInstance().onEnterAct4(server, state, settings);
            }
        }

        if (decision.cooldownSeconds() > 0) {
            nextRoutineWakeSeconds = Math.max(30, decision.cooldownSeconds());
            routineWakeElapsedSeconds = 0;
        }

        if (!settings.core.masterEnabled || state.isDirectorPaused()) {
            return;
        }

        ServerPlayer target = resolveTargetPlayer(server, decision.targetPlayer());
        String action = decision.action();

        switch (action) {
            case "none" -> {
            }
            case "ambient_whisper" -> {
                if (target != null && !HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                    dispatchAmbientWhisper(target, decision.whisperText(), settings);
                }
            }
            case "stalk_sighting" -> {
                if (target != null && settings.tier2.enabled
                        && !HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                    DirectorTriggerRegistry.TriggerId trig = ThreadLocalRandom.current().nextBoolean()
                            ? DirectorTriggerRegistry.TriggerId.T2_STALK_SIGHTING
                            : DirectorTriggerRegistry.TriggerId.T2_LONG_RANGE_SIGHTING;
                    DirectorTriggerRegistry.getInstance().execute(trig, server, target, state, SettingsManager.getInstance());
                }
            }
            case "paranoia_hallucination" -> {
                if (target != null && settings.tier2.enabled
                        && !HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                    DirectorTriggerRegistry.TriggerId[] options = {
                            DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_SIGN,
                            DirectorTriggerRegistry.TriggerId.PARANOIA_PHANTOM_TORCH,
                            DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_WHISPER,
                            DirectorTriggerRegistry.TriggerId.PARANOIA_TWISTED_NECK_STARE
                    };
                    DirectorTriggerRegistry.TriggerId picked = options[ThreadLocalRandom.current().nextInt(options.length)];
                    DirectorTriggerRegistry.getInstance().execute(picked, server, target, state, SettingsManager.getInstance());
                }
            }
            case "voice_mimicry" -> {
                // When sent from the Python sidecar, `voice_mimicry_audio` arrives right behind
                // `director_decision`. If triggered via Tier C / disconnected, play local probe.
                if (target != null && !wsClient.isConnected() && settings.integration.voiceMimicryEnabled
                        && SigmaVoicechatPlugin.getInstance().isApiReady()) {
                    VoiceMimicryManager.getInstance().executeVoiceMimicryTest(server, target, state, settings);
                }
            }
            case "trigger_chase" -> {
                if (target != null && settings.tier3.enabled
                        && !HorrorSuppressionManager.getInstance().isFinaleOrBanished(state)) {
                    DirectorTriggerRegistry.getInstance().execute(
                            DirectorTriggerRegistry.TriggerId.T3_SIGNATURE_CHASE,
                            server,
                            target,
                            state,
                            SettingsManager.getInstance()
                    );
                }
            }
            case "punish_dare" -> {
                if (target != null && settings.tier3.enabled
                        && !HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                    Tier3PunishmentManager.getInstance().executeRandomEnabledPunishment(server, target, state, settings);
                }
            }
            case "act_transition" -> {
                // Handled atomically in applyDecisionMetadataAndActGate above.
            }
            default -> {
            }
        }

        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Applied {} decision ({}): action={} target={} ({})",
                tier.getWireId(),
                model,
                action,
                target != null ? target.getName().getString() : "none",
                decision.reasoningSummary()
        );
    }

    /**
     * Pure/testable state applicator for AI director decisions: persists dossier updates,
     * applies global tension & wake timestamp, and evaluates safe Act 1 -> 2, Act 2 -> 3,
     * and Act 3 -> 4 transitions (honoring autoActProgression and the 72h active-player gate).
     */
    public static boolean applyDecisionMetadataAndActGate(
            SidecarProtocol.DirectorDecision decision,
            WorldHorrorState state,
            PlayerRegistry registry,
            SigmaSettings settings,
            Set<UUID> onlineUuids,
            long nowEpochMs
    ) {
        if (decision == null || state == null || registry == null || settings == null) {
            return false;
        }
        for (SidecarProtocol.DossierUpdate update : decision.dossierUpdates()) {
            registry.findByKeyOrName(update.player())
                    .or(() -> findDossierByRealName(registry, update.player()))
                    .ifPresent(d -> registry.addNote(d.getPrimaryKey(), update.note()));
        }
        if (Math.abs(decision.intensityDelta()) > 1.0E-4) {
            state.addGlobalTension((float) (decision.intensityDelta() * 15.0));
        }
        state.setLastDirectorWakeEpochMs(nowEpochMs);

        if (!"act_transition".equals(decision.action())
                || !settings.core.masterEnabled
                || !settings.core.autoActProgression
                || state.isDirectorPaused()) {
            return false;
        }

        HorrorAct current = state.getCurrentAct();
        if (current == HorrorAct.ACT_1_UNSETTLING) {
            state.setCurrentAct(HorrorAct.ACT_2_ESCALATION, nowEpochMs);
            SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Director advanced Act 1 -> Act 2");
            return true;
        }
        if (current == HorrorAct.ACT_2_ESCALATION) {
            ActivePlayerEvaluator.GateEvaluation eval = ActivePlayerEvaluator.evaluateAct3Gate(
                    registry.getAllDossiers(),
                    onlineUuids != null ? onlineUuids : Set.of(),
                    settings.core,
                    state,
                    nowEpochMs
            );
            if (eval.unlocked()) {
                state.setCurrentAct(HorrorAct.ACT_3_CORRUPTION, nowEpochMs);
                SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Director advanced Act 2 -> Act 3 (gate satisfied)");
                return true;
            }
            SigmaOptimisationMod.LOGGER.info(
                    "[SigmaOptimisation] Deferred AI Act 2 -> Act 3 request: 72h active-player gate locked ({}/{}, pending={})",
                    eval.completedCount(),
                    eval.activeCount(),
                    eval.pendingPlayerNames()
            );
        }
        if (current == HorrorAct.ACT_3_CORRUPTION
                && settings.endgame.act4ShrineEnabled
                && !state.isShrineBanished()) {
            state.setCurrentAct(HorrorAct.ACT_4_BANISHMENT, nowEpochMs);
            SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Director advanced Act 3 -> Act 4");
            return true;
        }
        return false;
    }

    private static void dispatchAmbientWhisper(ServerPlayer target, String whisperText, SigmaSettings settings) {
        String personal = AsymmetricParanoiaManager.resolvePersonalName(
                PlayerRegistry.getInstance().findByUuid(target.getUUID()).orElse(null),
                target.getName().getString()
        );
        String body = (whisperText != null && !whisperText.isBlank())
                ? whisperText.trim()
                : "Did you hear that, " + personal + "?";
        String formatted = body.contains("whispers") ? body : "Herobrine whispers to you: " + body;

        boolean sent = ServerNetworkHandler.send(target, new SigmaPayloads.ParanoiaHallucinationPayload(
                SigmaPayloads.ParanoiaHallucinationPayload.Kind.FAKE_WHISPER,
                target.getBlockX(),
                target.getBlockY(),
                target.getBlockZ(),
                target.getUUID(),
                formatted,
                120
        ));
        if (!sent) {
            target.sendSystemMessage(Component.literal(formatted).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
        }
        target.level().playSound(null, target.getX(), target.getY() + 1.2, target.getZ(),
                SoundEvents.AMBIENT_CAVE.value(), SoundSource.AMBIENT, 0.55f, 0.68f);

        if (settings.integration.macBridgeEnabled && settings.integration.macWhisperTtsEnabled) {
            ServerNetworkHandler.send(target, new SigmaPayloads.MacDirectivePayload(
                    SigmaPayloads.MacDirectivePayload.Action.WHISPER_TTS,
                    0.12f,
                    0,
                    body
            ));
        }
    }

    @Override
    public void onConnected(String url) {
        // Sidecar emits initial sidecar_status immediately upon accept
    }

    @Override
    public void onDisconnected(String reason) {
        if (reason != null && !reason.isBlank()) {
            SigmaOptimisationMod.LOGGER.warn("[SigmaOptimisation] Director sidecar disconnected: {}", reason);
        }
    }

    @Override
    public void onSidecarStatus(SidecarProtocol.SidecarStatusSnapshot status) {
        SigmaOptimisationMod.LOGGER.debug(
                "[SigmaOptimisation] Sidecar status: stt={}({}) tier={} model={} clips={}",
                status.sttReady(),
                status.sttBackend(),
                status.activeTier().getWireId(),
                status.activeModel(),
                status.mimicryTotalClips()
        );
    }

    @Override
    public void onFallbackNotice(SidecarProtocol.FallbackNotice notice) {
        SigmaOptimisationMod.LOGGER.warn(
                "[SigmaOptimisation] Director quota fallback: {} -> {} ({}) reason={}",
                notice.fromTier().getWireId(),
                notice.toTier().getWireId(),
                notice.toModel(),
                notice.reason()
        );
    }

    @Override
    public void onVoiceTrigger(SidecarProtocol.VoiceTriggerEvent trigger) {
        MinecraftServer server = serverRef.get();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            UUID speakerUuid = PlayerRegistry.tryParseUuid(trigger.speakerUuid());
            ServerPlayer speaker = resolveTargetPlayer(server, trigger.speakerName(), speakerUuid);
            if (speaker == null) {
                return;
            }
            WorldHorrorState state = WorldHorrorState.get(server);
            SigmaSettings settings = SettingsManager.getInstance().get();
            deterministicEngine.handleVoiceOrChatTrigger(
                    server,
                    speaker,
                    trigger.triggerKind(),
                    trigger.matchedPhrase(),
                    trigger.transcript(),
                    trigger.source(),
                    state,
                    settings,
                    wsClient.isConnected(),
                    wsClient.getActiveTier(),
                    (reason, heavy) -> requestHighPriorityWake(server, reason, "voice:" + trigger.transcript(), heavy)
            );
        });
    }

    @Override
    public void onDirectorDecision(SidecarProtocol.DecisionEnvelope envelope) {
        MinecraftServer server = serverRef.get();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            if (envelope.fallbackToJava() || envelope.decision() == null) {
                executeTierCFallback(server, "sidecar_tier_c");
            } else {
                applyDirectorDecision(server, envelope.decision(), envelope.tier(), envelope.model());
            }
        });
    }

    @Override
    public void onMimicryAudio(SidecarProtocol.MimicryAudioPayload audio) {
        MinecraftServer server = serverRef.get();
        if (server == null) {
            return;
        }
        server.execute(() -> {
            UUID targetUuid = PlayerRegistry.tryParseUuid(audio.targetUuid());
            VoiceMimicryManager.getInstance().injectMimicryAudio(
                    server,
                    targetUuid,
                    audio.targetPlayer(),
                    audio.sourcePlayer(),
                    audio.pcm16Bytes(),
                    audio.synthetic(),
                    audio.dspProfile(),
                    audio.synthetic()
            );
        });
    }

    public StatusSnapshot getStatusSnapshot() {
        SidecarProtocol.SidecarStatusSnapshot s = wsClient.getLastStatus();
        return new StatusSnapshot(
                wsClient.isRunning(),
                wsClient.isConnected(),
                wsClient.getTargetUrl(),
                wsClient.getActiveTier(),
                wsClient.getActiveModel(),
                s.sttReady(),
                s.sttBackend(),
                s.lastSttMs(),
                s.lastAgyWallS(),
                wsClient.getSentAudioChunks(),
                wsClient.getReceivedTriggers(),
                wsClient.getReceivedDecisions(),
                s.mimicryBufferedSpeakers(),
                s.mimicryTotalClips(),
                wsClient.getLastError()
        );
    }

    private SidecarProtocol.WakeWorldState buildWakeWorldState(MinecraftServer server, WorldHorrorState state) {
        long overworldTime = server.overworld().getOverworldClockTime();
        return new SidecarProtocol.WakeWorldState(
                state.getCurrentAct().getId(),
                state.getActiveMoon().getId(),
                state.getGlobalTension(),
                MoonCycleManager.isNightTime(overworldTime),
                state.isDirectorPaused(),
                HorrorSuppressionManager.getInstance().isChaseActive()
        );
    }

    private List<SidecarProtocol.WakePlayerState> buildWakePlayerStates(MinecraftServer server) {
        List<SidecarProtocol.WakePlayerState> out = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            PlayerDossier d = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
            String localTime = d != null && d.lastTelemetry != null
                    ? String.format(Locale.ROOT, "%02d:%02d", d.lastTelemetry.localHour, d.lastTelemetry.localMinute)
                    : "";
            int battery = d != null && d.lastTelemetry != null ? d.lastTelemetry.batteryPercent : -1;
            List<String> notes = d != null && d.notes != null
                    ? d.notes.subList(Math.max(0, d.notes.size() - 3), d.notes.size())
                    : List.of();
            out.add(new SidecarProtocol.WakePlayerState(
                    uuid.toString(),
                    player.getName().getString(),
                    d != null ? d.realName : "",
                    d != null ? d.nicknames : List.of(),
                    d != null ? d.paranoiaScore : 0,
                    d != null ? d.dareCount : 0,
                    d != null && d.jumpscared,
                    d != null && d.exempt,
                    player.getY() < 40.0,
                    isPlayerAlone(player, 32.0),
                    player.getBlockY(),
                    localTime,
                    battery,
                    notes
            ));
        }
        return out;
    }

    private static boolean isPlayerAlone(ServerPlayer target, double radius) {
        double maxDistSq = radius * radius;
        for (ServerPlayer other : target.level().players()) {
            if (!other.getUUID().equals(target.getUUID())
                    && other.isAlive()
                    && !other.isSpectator()
                    && other.distanceToSqr(target) <= maxDistSq) {
                return false;
            }
        }
        return true;
    }

    private static java.util.Optional<PlayerDossier> findDossierByRealName(PlayerRegistry registry, String name) {
        if (registry == null || name == null || name.isBlank()) {
            return java.util.Optional.empty();
        }
        String trimmed = name.trim();
        for (PlayerDossier d : registry.getAllDossiers()) {
            if (d.realName != null && d.realName.equalsIgnoreCase(trimmed)) {
                return java.util.Optional.of(d);
            }
        }
        return java.util.Optional.empty();
    }

    private static ServerPlayer resolveTargetPlayer(MinecraftServer server, String targetName) {
        return resolveTargetPlayer(server, targetName, PlayerRegistry.tryParseUuid(targetName));
    }

    private static ServerPlayer resolveTargetPlayer(MinecraftServer server, String targetName, UUID targetUuid) {
        if (server == null) {
            return null;
        }
        if (targetUuid != null) {
            ServerPlayer byUuid = server.getPlayerList().getPlayer(targetUuid);
            if (byUuid != null && byUuid.isAlive() && !byUuid.isSpectator()) {
                return byUuid;
            }
        }
        if (targetName != null && !targetName.isBlank()) {
            String trimmed = targetName.trim();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (!player.isAlive() || player.isSpectator()) {
                    continue;
                }
                if (player.getName().getString().equalsIgnoreCase(trimmed)) {
                    return player;
                }
                PlayerDossier d = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
                if (d != null && d.realName != null && d.realName.equalsIgnoreCase(trimmed)) {
                    return player;
                }
            }
        }
        return null;
    }

    public record StatusSnapshot(
            boolean clientRunning,
            boolean connected,
            String url,
            SidecarProtocol.DirectorTier activeTier,
            String activeModel,
            boolean sttReady,
            String sttBackend,
            double lastSttMs,
            double lastAgyWallS,
            long sentAudioChunks,
            long receivedTriggers,
            long receivedDecisions,
            int mimicryBufferedSpeakers,
            int mimicryTotalClips,
            String lastError
    ) {
    }
}
