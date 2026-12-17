package com.sigma.optimisation.director;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.event.Tier3PunishmentManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic 0ms voice/chat trigger router and Tier C offline AI fallback Director.
 * Mirrors the Python phonetic gate for local chat parsing and scores online players
 * deterministically from persisted PlayerDossiers when sidecar AI buckets are unavailable.
 */
public final class DeterministicDirectorEngine {
    public static final long DANK_SHEEP_PLAYER_COOLDOWN_MS = 60_000L;
    private static final long DARE_PUNISHMENT_COOLDOWN_MS = 120_000L;

    private static final Pattern CONTRACTION_PATTERN =
            Pattern.compile("\\b([a-z]+)'(t|re|m|s|ve|ll|d)\\b", Pattern.CASE_INSENSITIVE);

    private static final List<String> DANK_SHEEP_PHRASES = List.of("dank sheep");
    private static final List<String> HEROBRINE_PHRASES = List.of("herobrine");
    private static final List<String> DARE_PHRASES = List.of(
            "not real",
            "isnt real",
            "aint real",
            "come at me",
            "fight me",
            "i dare you",
            "say my name",
            "show yourself",
            "do your worst",
            "fake mod",
            "not scary",
            "youre fake",
            "bet you wont"
    );

    public record MatchedTrigger(String triggerKind, String matchedPhrase) {
    }

    private final Map<UUID, Long> dankSheepLastTriggeredMs = new ConcurrentHashMap<>();
    private final Map<UUID, Long> dareLastPunishedMs = new ConcurrentHashMap<>();

    public void reset() {
        dankSheepLastTriggeredMs.clear();
        dareLastPunishedMs.clear();
    }

    public void onPlayerDisconnect(UUID uuid) {
        if (uuid != null) {
            dankSheepLastTriggeredMs.remove(uuid);
            dareLastPunishedMs.remove(uuid);
        }
    }

    public static String normalizeTranscript(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\s]", " ");
        return cleaned.replaceAll("\\s+", " ").trim();
    }

    private static String collapseContractions(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = CONTRACTION_PATTERN.matcher(text);
        return m.replaceAll("$1$2");
    }

    private static String consonantSkeleton(String word) {
        if (word.length() <= 2) {
            return word;
        }
        return word.charAt(0) + word.substring(1).replaceAll("[aeiouyh]", "");
    }

    private static int levenshtein(String a, String b) {
        if (a.equals(b)) {
            return 0;
        }
        if (a.length() < b.length()) {
            String tmp = a;
            a = b;
            b = tmp;
        }
        int[] prev = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] curr = new int[b.length() + 1];
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= b.length(); j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(curr[j - 1] + 1, Math.min(prev[j] + 1, prev[j - 1] + cost));
            }
            prev = curr;
        }
        return prev[b.length()];
    }

    private static boolean wordsPhoneticallyClose(String heard, String target) {
        if (heard.equals(target)) {
            return true;
        }
        if (heard.isEmpty() || target.isEmpty()) {
            return false;
        }
        if (target.length() >= 4 && heard.charAt(0) == target.charAt(0)) {
            if (consonantSkeleton(heard).equals(consonantSkeleton(target))) {
                return true;
            }
        }
        if (target.length() >= 5 && heard.charAt(0) == target.charAt(0)) {
            return levenshtein(heard, target) <= 1;
        }
        return false;
    }

    public static boolean phoneticMatch(String text, String phrase) {
        String normText = normalizeTranscript(text);
        String normPhrase = normalizeTranscript(phrase);
        if (normText.isEmpty() || normPhrase.isEmpty()) {
            return false;
        }
        if (normText.contains(normPhrase)) {
            return true;
        }
        String[] textWords = normText.split(" ");
        String[] phraseWords = normPhrase.split(" ");
        String joined = String.join("", phraseWords);

        for (String w : textWords) {
            if (wordsPhoneticallyClose(w, joined)) {
                return true;
            }
        }
        if (phraseWords.length == 1) {
            for (int i = 0; i < textWords.length - 1; i++) {
                if (wordsPhoneticallyClose(textWords[i] + textWords[i + 1], joined)) {
                    return true;
                }
            }
            return false;
        }
        int n = phraseWords.length;
        if (textWords.length < n) {
            return false;
        }
        for (int start = 0; start <= textWords.length - n; start++) {
            boolean allMatch = true;
            for (int k = 0; k < n; k++) {
                if (!wordsPhoneticallyClose(textWords[start + k], phraseWords[k])) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) {
                return true;
            }
        }
        return false;
    }

    public static List<MatchedTrigger> classifyChatOrTranscript(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String rawNorm = normalizeTranscript(text);
        String collapsedNorm = normalizeTranscript(collapseContractions(text));
        List<MatchedTrigger> out = new ArrayList<>();

        for (String phrase : DANK_SHEEP_PHRASES) {
            if (phoneticMatch(rawNorm, phrase) || phoneticMatch(collapsedNorm, phrase)) {
                out.add(new MatchedTrigger("dank_sheep", phrase));
                break;
            }
        }
        for (String phrase : HEROBRINE_PHRASES) {
            if (phoneticMatch(rawNorm, phrase) || phoneticMatch(collapsedNorm, phrase)) {
                out.add(new MatchedTrigger("herobrine_named", phrase));
                break;
            }
        }
        for (String phrase : DARE_PHRASES) {
            if (phoneticMatch(rawNorm, phrase) || phoneticMatch(collapsedNorm, phrase)) {
                out.add(new MatchedTrigger("dare_candidate", phrase));
                break;
            }
        }
        return List.copyOf(out);
    }

    public boolean canTriggerDankSheep(UUID playerUuid, long nowMs) {
        if (playerUuid == null) {
            return false;
        }
        Long last = dankSheepLastTriggeredMs.get(playerUuid);
        return last == null || (nowMs - last) >= DANK_SHEEP_PLAYER_COOLDOWN_MS;
    }

    public void recordDankSheepTriggered(UUID playerUuid, long nowMs) {
        if (playerUuid != null) {
            dankSheepLastTriggeredMs.put(playerUuid, nowMs);
        }
    }

    public void handleVoiceOrChatTrigger(
            MinecraftServer server,
            ServerPlayer speaker,
            String triggerKind,
            String matchedPhrase,
            String transcript,
            String source,
            WorldHorrorState state,
            SigmaSettings settings,
            boolean sidecarConnected,
            SidecarProtocol.DirectorTier activeTier,
            java.util.function.BiConsumer<String, Boolean> highPriorityWakeRequester
    ) {
        if (server == null || speaker == null || triggerKind == null || state == null || settings == null) {
            return;
        }
        if (!settings.core.masterEnabled || state.isDirectorPaused()) {
            return;
        }

        UUID uuid = speaker.getUUID();
        String key = uuid.toString();
        PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(uuid).orElse(null);
        if (dossier != null && dossier.exempt) {
            return;
        }

        long now = System.currentTimeMillis();
        String snippet = transcript != null && transcript.length() > 96
                ? transcript.substring(0, 96) + "..."
                : (transcript != null ? transcript : matchedPhrase);

        switch (triggerKind) {
            case "dank_sheep" -> {
                if (!settings.tier1.enabled || !settings.tier1.dankSheep.enabled) {
                    return;
                }
                if (!canTriggerDankSheep(uuid, now)) {
                    return;
                }
                DirectorTriggerRegistry.TriggerResult res = DirectorTriggerRegistry.getInstance().execute(
                        DirectorTriggerRegistry.TriggerId.T1_DANK_SHEEP,
                        server,
                        speaker,
                        state,
                        SettingsManager.getInstance()
                );
                if (res.executed()) {
                    recordDankSheepTriggered(uuid, now);
                    PlayerRegistry.getInstance().addNote(key, "Triggered Dank Sheep (" + source + ")");
                    SigmaOptimisationMod.LOGGER.info(
                            "[SigmaOptimisation] 0ms {} trigger 'dank_sheep' executed for {}",
                            source,
                            speaker.getName().getString()
                    );
                }
            }
            case "herobrine_named" -> {
                PlayerRegistry.getInstance().adjustParanoia(key, 3);
                PlayerRegistry.getInstance().addNote(key, "Named Herobrine (" + source + "): " + snippet);
                state.addGlobalTension(2.0f);

                boolean useSidecarAi = sidecarConnected
                        && activeTier != SidecarProtocol.DirectorTier.TIER_C
                        && settings.integration.aiDirectorEnabled
                        && highPriorityWakeRequester != null;
                if (useSidecarAi) {
                    highPriorityWakeRequester.accept("herobrine_named", false);
                } else if (!HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)
                        && settings.tier1.enabled && settings.tier1.ambientSoundSting.enabled) {
                    DirectorTriggerRegistry.getInstance().execute(
                            DirectorTriggerRegistry.TriggerId.T1_AMBIENT_SOUND_STING,
                            server,
                            speaker,
                            state,
                            SettingsManager.getInstance()
                    );
                }
            }
            case "dare_candidate" -> {
                PlayerRegistry.getInstance().adjustDareCount(key, 1);
                PlayerRegistry.getInstance().adjustParanoia(key, 5);
                PlayerRegistry.getInstance().addNote(key, "Provocation/dare (" + source + "): " + snippet);
                state.addGlobalTension(4.0f);

                boolean useSidecarAi = sidecarConnected
                        && activeTier != SidecarProtocol.DirectorTier.TIER_C
                        && settings.integration.aiDirectorEnabled
                        && highPriorityWakeRequester != null;
                if (useSidecarAi) {
                    highPriorityWakeRequester.accept("dare_candidate", true);
                    return;
                }

                // Tier C deterministic dare response
                if (HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
                    return;
                }
                int updatedDares = dossier != null ? dossier.dareCount + 1 : 1;
                Long lastPunish = dareLastPunishedMs.get(uuid);
                boolean offCooldown = lastPunish == null || (now - lastPunish) >= DARE_PUNISHMENT_COOLDOWN_MS;
                if (offCooldown && (updatedDares >= 2 || state.getCurrentAct().getActNumber() >= 2)
                        && settings.tier3.enabled) {
                    DirectorTriggerRegistry.TriggerResult res = Tier3PunishmentManager.getInstance()
                            .executeRandomEnabledPunishment(server, speaker, state, settings);
                    if (res.executed()) {
                        dareLastPunishedMs.put(uuid, now);
                        SigmaOptimisationMod.LOGGER.info(
                                "[SigmaOptimisation] Tier C deterministic dare punishment executed for {} ({})",
                                speaker.getName().getString(),
                                res.message()
                        );
                    }
                } else if (settings.tier2.enabled) {
                    DirectorTriggerRegistry.getInstance().execute(
                            DirectorTriggerRegistry.TriggerId.PARANOIA_FAKE_WHISPER,
                            server,
                            speaker,
                            state,
                            SettingsManager.getInstance()
                    );
                }
            }
            default -> {
            }
        }
    }

    public static SidecarProtocol.DirectorDecision buildTierCFallbackDecision(
            WorldHorrorState state,
            List<PlayerDossier> dossiers,
            Set<UUID> onlineUuids,
            Map<UUID, Boolean> loneMap,
            Map<UUID, Boolean> undergroundMap,
            SigmaSettings settings
    ) {
        if (state == null || dossiers == null || onlineUuids == null || onlineUuids.isEmpty() || settings == null) {
            return emptyNoneDecision("No active online players for Tier C evaluation.");
        }
        if (!settings.core.masterEnabled || state.isDirectorPaused()
                || HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return emptyNoneDecision("Global suppression or pause active.");
        }

        PlayerDossier bestTarget = null;
        double bestScore = -1.0;

        for (PlayerDossier d : dossiers) {
            UUID uuid = PlayerRegistry.tryParseUuid(d.uuid);
            if (uuid == null || !onlineUuids.contains(uuid) || d.exempt) {
                continue;
            }
            double score = 10.0 + d.paranoiaScore * 0.5 + Math.min(20.0, d.dareCount * 5.0);
            if (Boolean.TRUE.equals(loneMap != null ? loneMap.get(uuid) : Boolean.FALSE)) {
                score += 20.0;
            }
            if (Boolean.TRUE.equals(undergroundMap != null ? undergroundMap.get(uuid) : Boolean.FALSE)) {
                score += 20.0;
            }
            if (d.lastTelemetry != null) {
                if (d.lastTelemetry.localHour >= 22 || d.lastTelemetry.localHour < 5) {
                    score += 15.0;
                }
                if (d.lastTelemetry.onBatteryPower && d.lastTelemetry.batteryPercent >= 0 && d.lastTelemetry.batteryPercent <= 25) {
                    score += 15.0;
                }
            }
            if (state.getCurrentAct() == HorrorAct.ACT_2_ESCALATION && !d.jumpscared) {
                score += 25.0;
            }
            if (score > bestScore) {
                bestScore = score;
                bestTarget = d;
            }
        }

        if (bestTarget == null) {
            return emptyNoneDecision("All online players are exempt.");
        }

        String targetName = (bestTarget.username != null && !bestTarget.username.isBlank())
                ? bestTarget.username
                : bestTarget.getEffectiveDisplayName();
        String personalName = bestTarget.getEffectiveDisplayName();
        HorrorAct act = state.getCurrentAct();

        String action;
        String whisper = null;
        double delta;
        if (act == HorrorAct.ACT_2_ESCALATION
                && !bestTarget.jumpscared
                && settings.tier3.enabled
                && bestScore >= 60.0) {
            action = "trigger_chase";
            delta = 0.25;
        } else if (act.getActNumber() >= 2 && settings.tier2.enabled && bestScore >= 40.0) {
            action = "paranoia_hallucination";
            delta = 0.15;
        } else if (settings.tier2.enabled) {
            action = "stalk_sighting";
            delta = 0.12;
        } else {
            action = "ambient_whisper";
            whisper = "Did you hear something behind you, " + personalName + "?";
            delta = 0.08;
        }

        return new SidecarProtocol.DirectorDecision(
                action,
                targetName,
                whisper,
                null,
                delta,
                Math.max(30, settings.core.globalEventCooldownSeconds),
                List.of(new SidecarProtocol.DossierUpdate(
                        targetName,
                        String.format(Locale.ROOT, "Tier C fallback selected %s (score=%.1f)", action, bestScore)
                )),
                String.format(Locale.ROOT, "Deterministic Tier C director selected %s for %s (score=%.1f)", action, targetName, bestScore)
        );
    }

    private static SidecarProtocol.DirectorDecision emptyNoneDecision(String reason) {
        return new SidecarProtocol.DirectorDecision(
                "none",
                null,
                null,
                null,
                0.0,
                120,
                List.of(),
                reason
        );
    }
}
