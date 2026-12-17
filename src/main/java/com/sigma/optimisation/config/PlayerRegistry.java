package com.sigma.optimisation.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sigma.optimisation.network.SigmaPayloads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Thread-safe registry for config/sigma_optimisation/players.json supporting Day-1 username
 * pre-seeding and seamless migration to UUID keys upon player join.
 */
public final class PlayerRegistry {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static volatile PlayerRegistry defaultInstance;

    private final Path playersPath;
    private final Map<String, PlayerDossier> dossiers = new LinkedHashMap<>();
    private volatile boolean dirty = false;

    public PlayerRegistry(Path playersPath) {
        this.playersPath = playersPath;
    }

    public static PlayerRegistry getInstance() {
        PlayerRegistry inst = defaultInstance;
        if (inst == null) {
            synchronized (PlayerRegistry.class) {
                inst = defaultInstance;
                if (inst == null) {
                    inst = new PlayerRegistry(SettingsManager.getDefaultConfigDir().resolve("players.json"));
                    defaultInstance = inst;
                }
            }
        }
        return inst;
    }

    public Path getPlayersPath() {
        return playersPath;
    }

    public synchronized void loadOrCreate() {
        if (!Files.exists(playersPath)) {
            dossiers.clear();
            dirty = false;
            saveInternal();
            LOGGER.info("[SigmaOptimisation] Created empty player dossier registry at {}", playersPath);
            return;
        }
        reload();
    }

    public synchronized void reload() {
        if (!Files.exists(playersPath)) {
            loadOrCreate();
            return;
        }
        try {
            String raw = Files.readString(playersPath, StandardCharsets.UTF_8);
            JsonElement parsedRoot = JsonParser.parseString(raw);
            if (parsedRoot == null || !parsedRoot.isJsonObject()) {
                throw new JsonParseException("players.json root must be a JSON object");
            }
            JsonObject rootObj = parsedRoot.getAsJsonObject();
            Map<String, PlayerDossier> loaded = new LinkedHashMap<>();

            JsonObject entriesObj;
            if (rootObj.has("players") && rootObj.get("players").isJsonObject()) {
                entriesObj = rootObj.getAsJsonObject("players");
            } else {
                // Gracefully support flat Day-1 map {"Steve": {"realName": "Steven"}}
                entriesObj = rootObj;
            }

            for (Map.Entry<String, JsonElement> entry : entriesObj.entrySet()) {
                String key = entry.getKey();
                if ("schemaVersion".equals(key) || !entry.getValue().isJsonObject()) {
                    continue;
                }
                PlayerDossier dossier = GSON.fromJson(entry.getValue(), PlayerDossier.class);
                if (dossier == null) {
                    dossier = new PlayerDossier();
                }
                normalizeLoadedKey(key, dossier);
                dossier.normalize();
                loaded.put(dossier.getPrimaryKey(), dossier);
            }

            dossiers.clear();
            dossiers.putAll(loaded);
            dirty = false;
            LOGGER.info("[SigmaOptimisation] Loaded {} player dossiers from {}", dossiers.size(), playersPath);
        } catch (JsonParseException | IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Corrupt or unreadable players.json ({}); backing up and resetting",
                    ex.getMessage());
            backupCorruptFile();
            dossiers.clear();
            dirty = false;
            saveInternal();
        }
    }

    private static void normalizeLoadedKey(String mapKey, PlayerDossier dossier) {
        UUID parsedUuid = tryParseUuid(mapKey);
        if (parsedUuid != null) {
            if (dossier.uuid == null || dossier.uuid.isBlank()) {
                dossier.uuid = parsedUuid.toString();
            }
            if ((dossier.username == null || dossier.username.isBlank()) && !mapKey.isBlank()) {
                dossier.username = "";
            }
        } else {
            if (dossier.username == null || dossier.username.isBlank()) {
                dossier.username = mapKey;
            }
            if (dossier.uuid != null && dossier.uuid.isBlank()) {
                dossier.uuid = null;
            }
        }
    }

    public synchronized void save() {
        saveInternal();
        dirty = false;
    }

    public synchronized void saveIfDirty() {
        if (dirty) {
            saveInternal();
            dirty = false;
        }
    }

    public synchronized List<PlayerDossier> getAllDossiers() {
        List<PlayerDossier> list = new ArrayList<>(dossiers.values());
        list.sort(Comparator.comparing(
                d -> d.username != null && !d.username.isBlank() ? d.username.toLowerCase() : d.getPrimaryKey().toLowerCase()
        ));
        return Collections.unmodifiableList(list);
    }

    public synchronized Optional<PlayerDossier> findByUuid(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        String key = uuid.toString();
        PlayerDossier direct = dossiers.get(key);
        if (direct != null) {
            return Optional.of(direct);
        }
        for (PlayerDossier dossier : dossiers.values()) {
            if (key.equalsIgnoreCase(dossier.uuid)) {
                return Optional.of(dossier);
            }
        }
        return Optional.empty();
    }

    public synchronized Optional<PlayerDossier> findByUsername(String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        String trimmed = username.trim();
        for (PlayerDossier dossier : dossiers.values()) {
            if (dossier.username != null && dossier.username.equalsIgnoreCase(trimmed)) {
                return Optional.of(dossier);
            }
        }
        PlayerDossier exact = dossiers.get(trimmed);
        return Optional.ofNullable(exact);
    }

    public synchronized Optional<PlayerDossier> findByKeyOrName(String keyOrName) {
        if (keyOrName == null || keyOrName.isBlank()) {
            return Optional.empty();
        }
        String trimmed = keyOrName.trim();
        UUID parsed = tryParseUuid(trimmed);
        if (parsed != null) {
            Optional<PlayerDossier> byUuid = findByUuid(parsed);
            if (byUuid.isPresent()) {
                return byUuid;
            }
        }
        PlayerDossier direct = dossiers.get(trimmed);
        if (direct != null) {
            return Optional.of(direct);
        }
        return findByUsername(trimmed);
    }

    public synchronized PlayerDossier preseed(String usernameOrUuid, String realName) {
        if (usernameOrUuid == null || usernameOrUuid.isBlank()) {
            throw new IllegalArgumentException("Player identifier cannot be blank");
        }
        String trimmed = usernameOrUuid.trim();
        PlayerDossier dossier = findByKeyOrName(trimmed).orElse(null);
        if (dossier == null) {
            UUID parsedUuid = tryParseUuid(trimmed);
            if (parsedUuid != null) {
                dossier = new PlayerDossier(parsedUuid.toString(), "");
            } else {
                dossier = new PlayerDossier(null, trimmed);
            }
        }
        if (realName != null) {
            dossier.realName = realName.trim();
        }
        dossier.normalize();
        dossiers.put(dossier.getPrimaryKey(), dossier);
        save();
        return dossier;
    }

    public synchronized PlayerDossier onPlayerJoin(UUID uuid, String username, long nowEpochMs) {
        String uuidKey = uuid.toString();
        PlayerDossier existingByUuid = findByUuid(uuid).orElse(null);
        if (existingByUuid != null) {
            existingByUuid.uuid = uuidKey;
            existingByUuid.username = username != null ? username : existingByUuid.username;
            existingByUuid.lastSeenEpochMs = nowEpochMs;
            existingByUuid.normalize();
            dossiers.put(uuidKey, existingByUuid);
            save();
            return existingByUuid;
        }

        // Check for a Day-1 username pre-seed and migrate its key to the real UUID.
        String migratedFromKey = null;
        PlayerDossier preseeded = null;
        if (username != null && !username.isBlank()) {
            for (Map.Entry<String, PlayerDossier> entry : dossiers.entrySet()) {
                PlayerDossier cand = entry.getValue();
                if ((cand.uuid == null || cand.uuid.isBlank())
                        && cand.username != null
                        && cand.username.equalsIgnoreCase(username.trim())) {
                    migratedFromKey = entry.getKey();
                    preseeded = cand;
                    break;
                }
            }
        }

        PlayerDossier active;
        if (preseeded != null) {
            dossiers.remove(migratedFromKey);
            active = preseeded;
            active.uuid = uuidKey;
            active.username = username;
            active.lastSeenEpochMs = nowEpochMs;
            LOGGER.info("[SigmaOptimisation] Migrated pre-seeded player dossier '{}' -> UUID {}", username, uuidKey);
        } else {
            active = new PlayerDossier(uuidKey, username);
            active.lastSeenEpochMs = nowEpochMs;
        }
        active.normalize();
        dossiers.put(uuidKey, active);
        save();
        return active;
    }

    public synchronized void onPlayerDisconnect(UUID uuid, long nowEpochMs) {
        findByUuid(uuid).ifPresent(dossier -> {
            dossier.lastSeenEpochMs = nowEpochMs;
            save();
        });
    }

    public synchronized void addPlaytimeSeconds(UUID uuid, long deltaSeconds, long nowEpochMs) {
        if (deltaSeconds <= 0L) {
            return;
        }
        findByUuid(uuid).ifPresent(dossier -> {
            dossier.totalPlaytimeSeconds += deltaSeconds;
            dossier.lastSeenEpochMs = nowEpochMs;
            dirty = true;
        });
    }

    public synchronized void updateTelemetry(UUID uuid, SigmaPayloads.ClientTelemetryPayload payload, long nowEpochMs) {
        findByUuid(uuid).ifPresent(dossier -> {
            dossier.updateTelemetry(payload, nowEpochMs);
            dirty = true;
        });
    }

    public synchronized Optional<PlayerDossier> setRealName(String keyOrName, String realName) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.realName = realName != null ? realName.trim() : "";
        dossier.normalize();
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> addNickname(String keyOrName, String nickname) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.addNickname(nickname);
        dossier.normalize();
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> removeNickname(String keyOrName, String nickname) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.removeNickname(nickname);
        dossier.normalize();
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> setExempt(String keyOrName, boolean exempt) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.exempt = exempt;
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> setJumpscared(String keyOrName, boolean jumpscared) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.jumpscared = jumpscared;
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> setForceCompleteAct2(String keyOrName, boolean forceComplete) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.forceCompleteAct2 = forceComplete;
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> setKeepsakeCollected(String keyOrName, boolean collected) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.keepsakeCollected = collected;
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> setPendingAntiCheeseWhisper(String keyOrName, boolean pending) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.pendingAntiCheeseWhisper = pending;
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> adjustParanoia(String keyOrName, int delta) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.paranoiaScore = Math.max(0, Math.min(100, dossier.paranoiaScore + delta));
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> adjustDareCount(String keyOrName, int delta) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.dareCount = Math.max(0, dossier.dareCount + delta);
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> addNote(String keyOrName, String note) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.addNote(note);
        dossier.normalize();
        save();
        return Optional.of(dossier);
    }

    public synchronized Optional<PlayerDossier> clearNotes(String keyOrName) {
        Optional<PlayerDossier> opt = findByKeyOrName(keyOrName);
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        PlayerDossier dossier = opt.get();
        dossier.notes.clear();
        save();
        return Optional.of(dossier);
    }

    private void saveInternal() {
        try {
            Path parent = playersPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            PlayersFileEnvelope envelope = new PlayersFileEnvelope();
            envelope.schemaVersion = CURRENT_SCHEMA_VERSION;
            envelope.players = new LinkedHashMap<>(dossiers);
            Path tmp = playersPath.resolveSibling(playersPath.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(envelope) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tmp, playersPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, playersPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOGGER.error("[SigmaOptimisation] Failed saving players.json: {}", ex.getMessage());
        }
    }

    private void backupCorruptFile() {
        try {
            if (Files.exists(playersPath)) {
                Path backup = playersPath.resolveSibling(
                        playersPath.getFileName() + ".bak." + System.currentTimeMillis()
                );
                Files.move(playersPath, backup, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed backing up corrupt players.json: {}", ex.getMessage());
        }
    }

    public static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static final class PlayersFileEnvelope {
        int schemaVersion = CURRENT_SCHEMA_VERSION;
        Map<String, PlayerDossier> players = new LinkedHashMap<>();
    }
}
