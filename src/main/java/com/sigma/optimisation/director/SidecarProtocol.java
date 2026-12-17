package com.sigma.optimisation.director;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sigma.optimisation.config.SigmaSettings;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Shared JSON WebSocket protocol DTOs, serializers, and strict schema validators
 * between the Fabric server and the Python Proxmox Director sidecar (ws://127.0.0.1:8765).
 */
public final class SidecarProtocol {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    public static final Set<String> VALID_ACTIONS = Set.of(
            "none",
            "ambient_whisper",
            "stalk_sighting",
            "paranoia_hallucination",
            "voice_mimicry",
            "trigger_chase",
            "punish_dare",
            "act_transition"
    );

    private SidecarProtocol() {
    }

    public enum DirectorTier {
        TIER_A("tier_a", "Tier A (Gemini Pro)"),
        TIER_B("tier_b", "Tier B (3rd-Party Pro)"),
        TIER_C("tier_c", "Tier C (Deterministic Java)");

        private final String wireId;
        private final String displayName;

        DirectorTier(String wireId, String displayName) {
            this.wireId = wireId;
            this.displayName = displayName;
        }

        public String getWireId() {
            return wireId;
        }

        public String getDisplayName() {
            return displayName;
        }

        public static DirectorTier fromWireId(String raw) {
            if (raw == null || raw.isBlank()) {
                return TIER_C;
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (DirectorTier tier : values()) {
                if (tier.wireId.equals(norm) || tier.name().toLowerCase(Locale.ROOT).equals(norm)) {
                    return tier;
                }
            }
            return TIER_C;
        }
    }

    public record DossierUpdate(String player, String note) {
    }

    public record DirectorDecision(
            String action,
            String targetPlayer,
            String whisperText,
            String mimicrySourcePlayer,
            double intensityDelta,
            int cooldownSeconds,
            List<DossierUpdate> dossierUpdates,
            String reasoningSummary
    ) {
    }

    public record DecisionEnvelope(
            String requestId,
            DirectorTier tier,
            String model,
            double wallSeconds,
            boolean fallbackToJava,
            String error,
            DirectorDecision decision
    ) {
    }

    public record VoiceTriggerEvent(
            String speakerUuid,
            String speakerName,
            String triggerKind,
            String matchedPhrase,
            String transcript,
            double avgLogprob,
            double noSpeechProb,
            double sttMs,
            String source
    ) {
    }

    public record SidecarStatusSnapshot(
            boolean sttReady,
            String sttBackend,
            String sttModel,
            double sttVramMb,
            double lastSttMs,
            DirectorTier activeTier,
            String activeModel,
            double lastAgyWallS,
            int mimicryBufferedSpeakers,
            int mimicryTotalClips,
            String simulateQuotaExhaustion
    ) {
        public static SidecarStatusSnapshot empty() {
            return new SidecarStatusSnapshot(
                    false, "offline", "", 0.0, 0.0,
                    DirectorTier.TIER_C, "deterministic-java", 0.0, 0, 0, "none"
            );
        }
    }

    public record MimicryAudioPayload(
            String targetPlayer,
            String targetUuid,
            String sourcePlayer,
            byte[] pcm16Bytes,
            int sampleRate,
            int durationMs,
            boolean synthetic,
            String dspProfile
    ) {
    }

    public record FallbackNotice(
            DirectorTier fromTier,
            DirectorTier toTier,
            String toModel,
            String reason
    ) {
    }

    public record WakePlayerState(
            String uuid,
            String username,
            String realName,
            List<String> nicknames,
            int paranoia,
            int dares,
            boolean jumpscared,
            boolean exempt,
            boolean underground,
            boolean alone,
            int y,
            String localTime,
            int batteryPct,
            List<String> notes
    ) {
    }

    public record WakeWorldState(
            String act,
            String moon,
            double tension,
            boolean isNight,
            boolean paused,
            boolean chaseActive
    ) {
    }

    public static String buildConfigSyncJson(SigmaSettings settings) {
        SigmaSettings.VoiceAiMacSettings m = settings != null ? settings.integration : new SigmaSettings.VoiceAiMacSettings();
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "config_sync");
        obj.addProperty("stt_confidence_threshold", m.sttConfidenceThreshold);
        obj.addProperty("stt_no_speech_threshold", m.sttNoSpeechThreshold);
        obj.addProperty("voice_mimicry_enabled", m.voiceMimicryEnabled);
        obj.addProperty("ai_director_enabled", m.aiDirectorEnabled);
        obj.addProperty("ai_wake_interval_seconds", m.aiWakeIntervalSeconds);
        return GSON.toJson(obj);
    }

    public static String buildAudioChunkJson(
            String speakerUuid,
            String speakerName,
            byte[] pcm16Bytes,
            double x,
            double y,
            double z,
            boolean whispering,
            long timestampMs
    ) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "audio_chunk");
        obj.addProperty("speaker_uuid", speakerUuid != null ? speakerUuid : "");
        obj.addProperty("speaker_name", speakerName != null ? speakerName : "");
        obj.addProperty("pcm16_b64", Base64.getEncoder().encodeToString(pcm16Bytes != null ? pcm16Bytes : new byte[0]));
        obj.addProperty("x", x);
        obj.addProperty("y", y);
        obj.addProperty("z", z);
        obj.addProperty("whispering", whispering);
        obj.addProperty("timestamp_ms", timestampMs);
        return GSON.toJson(obj);
    }

    public static String buildAudioEndOfSpeechJson(String speakerUuid, long timestampMs) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "audio_end_of_speech");
        obj.addProperty("speaker_uuid", speakerUuid != null ? speakerUuid : "");
        obj.addProperty("timestamp_ms", timestampMs);
        return GSON.toJson(obj);
    }

    public static String buildChatMessageJson(
            String speakerUuid,
            String speakerName,
            String text,
            long timestampMs
    ) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "chat_message");
        obj.addProperty("speaker_uuid", speakerUuid != null ? speakerUuid : "");
        obj.addProperty("speaker_name", speakerName != null ? speakerName : "");
        obj.addProperty("text", text != null ? text : "");
        obj.addProperty("timestamp_ms", timestampMs);
        return GSON.toJson(obj);
    }

    public static String buildDirectorWakeJson(
            String requestId,
            String reason,
            String context,
            boolean requireHeavyModel,
            WakeWorldState world,
            List<WakePlayerState> players
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "director_wake");
        root.addProperty("request_id", requestId != null ? requestId : "");
        root.addProperty("reason", reason != null ? reason : "routine_cadence");
        root.addProperty("context", context != null ? context : "");
        root.addProperty("require_heavy_model", requireHeavyModel);

        JsonObject wObj = new JsonObject();
        if (world != null) {
            wObj.addProperty("act", world.act());
            wObj.addProperty("moon", world.moon());
            wObj.addProperty("tension", world.tension());
            wObj.addProperty("is_night", world.isNight());
            wObj.addProperty("paused", world.paused());
            wObj.addProperty("chase_active", world.chaseActive());
        }
        root.add("world", wObj);

        JsonArray pArr = new JsonArray();
        if (players != null) {
            for (WakePlayerState p : players) {
                JsonObject pObj = new JsonObject();
                pObj.addProperty("uuid", p.uuid());
                pObj.addProperty("username", p.username());
                pObj.addProperty("real_name", p.realName());
                JsonArray nicks = new JsonArray();
                if (p.nicknames() != null) {
                    for (String n : p.nicknames()) {
                        nicks.add(n);
                    }
                }
                pObj.add("nicknames", nicks);
                pObj.addProperty("paranoia", p.paranoia());
                pObj.addProperty("dares", p.dares());
                pObj.addProperty("jumpscared", p.jumpscared());
                pObj.addProperty("exempt", p.exempt());
                pObj.addProperty("underground", p.underground());
                pObj.addProperty("alone", p.alone());
                pObj.addProperty("y", p.y());
                pObj.addProperty("local_time", p.localTime());
                pObj.addProperty("battery_pct", p.batteryPct());
                JsonArray notes = new JsonArray();
                if (p.notes() != null) {
                    for (String note : p.notes()) {
                        notes.add(note);
                    }
                }
                pObj.add("notes", notes);
                pArr.add(pObj);
            }
        }
        root.add("players", pArr);
        return GSON.toJson(root);
    }

    public static String buildMimicryRequestJson(
            String targetPlayer,
            String targetUuid,
            String sourcePlayer,
            boolean allowSyntheticFallback
    ) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "mimicry_request");
        if (targetPlayer != null) {
            obj.addProperty("target_player", targetPlayer);
        }
        if (targetUuid != null) {
            obj.addProperty("target_uuid", targetUuid);
        }
        if (sourcePlayer != null) {
            obj.addProperty("source_player", sourcePlayer);
        }
        obj.addProperty("allow_synthetic_fallback", allowSyntheticFallback);
        return GSON.toJson(obj);
    }

    public static String buildStatusRequestJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "status_request");
        return GSON.toJson(obj);
    }

    public static Optional<DirectorDecision> parseDirectorDecision(JsonObject obj) {
        if (obj == null) {
            return Optional.empty();
        }
        String action = getRequiredString(obj, "action");
        if (action == null || !VALID_ACTIONS.contains(action)) {
            return Optional.empty();
        }
        if (!obj.has("target_player") || !obj.has("whisper_text") || !obj.has("mimicry_source_player")) {
            return Optional.empty();
        }
        String targetPlayer = getNullableString(obj, "target_player");
        String whisperText = getNullableString(obj, "whisper_text");
        String mimicrySource = getNullableString(obj, "mimicry_source_player");

        if (!isValidNullableStringField(obj, "target_player")
                || !isValidNullableStringField(obj, "whisper_text")
                || !isValidNullableStringField(obj, "mimicry_source_player")) {
            return Optional.empty();
        }

        if (!obj.has("intensity_delta") || !obj.get("intensity_delta").isJsonPrimitive()
                || !obj.getAsJsonPrimitive("intensity_delta").isNumber()) {
            return Optional.empty();
        }
        double intensityDelta = obj.get("intensity_delta").getAsDouble();
        if (Double.isNaN(intensityDelta) || intensityDelta < -1.0 || intensityDelta > 1.0) {
            return Optional.empty();
        }

        if (!obj.has("cooldown_seconds") || !obj.get("cooldown_seconds").isJsonPrimitive()
                || !obj.getAsJsonPrimitive("cooldown_seconds").isNumber()) {
            return Optional.empty();
        }
        double rawCooldown = obj.get("cooldown_seconds").getAsDouble();
        if (Double.isNaN(rawCooldown) || rawCooldown != Math.rint(rawCooldown) || rawCooldown < 0 || rawCooldown > 900) {
            return Optional.empty();
        }
        int cooldownSeconds = (int) rawCooldown;

        if (!obj.has("dossier_updates") || !obj.get("dossier_updates").isJsonArray()) {
            return Optional.empty();
        }
        List<DossierUpdate> updates = new ArrayList<>();
        for (JsonElement el : obj.getAsJsonArray("dossier_updates")) {
            if (!el.isJsonObject()) {
                return Optional.empty();
            }
            JsonObject item = el.getAsJsonObject();
            String player = getRequiredString(item, "player");
            String note = getRequiredString(item, "note");
            if (player == null || note == null) {
                return Optional.empty();
            }
            updates.add(new DossierUpdate(player, note));
        }

        String reasoning = getRequiredString(obj, "reasoning_summary");
        if (reasoning == null) {
            return Optional.empty();
        }

        return Optional.of(new DirectorDecision(
                action,
                targetPlayer,
                whisperText,
                mimicrySource,
                intensityDelta,
                cooldownSeconds,
                List.copyOf(updates),
                reasoning
        ));
    }

    public static Optional<DecisionEnvelope> parseDecisionEnvelope(String rawJson) {
        JsonObject root = parseObject(rawJson);
        if (root == null || !"director_decision".equals(getString(root, "type", ""))) {
            return Optional.empty();
        }
        DirectorDecision decision = null;
        if (root.has("decision") && root.get("decision").isJsonObject()) {
            Optional<DirectorDecision> parsed = parseDirectorDecision(root.getAsJsonObject("decision"));
            if (parsed.isEmpty()) {
                return Optional.empty();
            }
            decision = parsed.get();
        }
        return Optional.of(new DecisionEnvelope(
                getString(root, "request_id", ""),
                DirectorTier.fromWireId(getString(root, "tier", "tier_c")),
                getString(root, "model", ""),
                getDouble(root, "wall_seconds", 0.0),
                getBoolean(root, "fallback_to_java", decision == null),
                getString(root, "error", ""),
                decision
        ));
    }

    public static Optional<VoiceTriggerEvent> parseVoiceTrigger(JsonObject root) {
        if (root == null || !"voice_trigger".equals(getString(root, "type", ""))) {
            return Optional.empty();
        }
        String kind = getString(root, "trigger_kind", "");
        if (kind.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new VoiceTriggerEvent(
                getString(root, "speaker_uuid", ""),
                getString(root, "speaker_name", ""),
                kind,
                getString(root, "matched_phrase", ""),
                getString(root, "transcript", ""),
                getDouble(root, "avg_logprob", -9.9),
                getDouble(root, "no_speech_prob", 1.0),
                getDouble(root, "stt_ms", 0.0),
                getString(root, "source", "voice")
        ));
    }

    public static Optional<SidecarStatusSnapshot> parseSidecarStatus(JsonObject root) {
        if (root == null || !"sidecar_status".equals(getString(root, "type", ""))) {
            return Optional.empty();
        }
        return Optional.of(new SidecarStatusSnapshot(
                getBoolean(root, "stt_ready", false),
                getString(root, "stt_backend", "unknown"),
                getString(root, "stt_model", ""),
                getDouble(root, "stt_vram_mb", 0.0),
                getDouble(root, "last_stt_ms", 0.0),
                DirectorTier.fromWireId(getString(root, "active_tier", "tier_a")),
                getString(root, "active_model", ""),
                getDouble(root, "last_agy_wall_s", 0.0),
                getInt(root, "mimicry_buffered_speakers", 0),
                getInt(root, "mimicry_total_clips", 0),
                getString(root, "simulate_quota_exhaustion", "none")
        ));
    }

    public static Optional<MimicryAudioPayload> parseMimicryAudio(JsonObject root) {
        if (root == null || !"voice_mimicry_audio".equals(getString(root, "type", ""))) {
            return Optional.empty();
        }
        String b64 = getString(root, "pcm16_b64", "");
        if (b64.isBlank()) {
            return Optional.empty();
        }
        byte[] pcm;
        try {
            pcm = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        return Optional.of(new MimicryAudioPayload(
                getNullableString(root, "target_player"),
                getNullableString(root, "target_uuid"),
                getString(root, "source_player", "unknown"),
                pcm,
                getInt(root, "sample_rate", 48_000),
                getInt(root, "duration_ms", 0),
                getBoolean(root, "synthetic", false),
                getString(root, "dsp_profile", "")
        ));
    }

    public static Optional<FallbackNotice> parseFallbackNotice(JsonObject root) {
        if (root == null || !"fallback_notice".equals(getString(root, "type", ""))) {
            return Optional.empty();
        }
        return Optional.of(new FallbackNotice(
                DirectorTier.fromWireId(getString(root, "from_tier", "tier_a")),
                DirectorTier.fromWireId(getString(root, "to_tier", "tier_c")),
                getString(root, "to_model", ""),
                getString(root, "reason", "")
        ));
    }

    public static JsonObject parseObject(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(rawJson);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isValidNullableStringField(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el.isJsonNull() || (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString());
    }

    private static String getRequiredString(JsonObject obj, String key) {
        if (!obj.has(key)) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            return null;
        }
        return el.getAsString();
    }

    private static String getNullableString(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
    }

    public static String getString(JsonObject obj, String key, String fallback) {
        String val = getNullableString(obj, key);
        return val != null ? val : fallback;
    }

    private static double getDouble(JsonObject obj, String key, double fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive() && obj.getAsJsonPrimitive(key).isNumber()) {
            return obj.get(key).getAsDouble();
        }
        return fallback;
    }

    private static int getInt(JsonObject obj, String key, int fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive() && obj.getAsJsonPrimitive(key).isNumber()) {
            return obj.get(key).getAsInt();
        }
        return fallback;
    }

    private static boolean getBoolean(JsonObject obj, String key, boolean fallback) {
        if (obj.has(key) && obj.get(key).isJsonPrimitive() && obj.getAsJsonPrimitive(key).isBoolean()) {
            return obj.get(key).getAsBoolean();
        }
        return fallback;
    }
}
