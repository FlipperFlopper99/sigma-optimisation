package com.sigma.optimisation.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Thread-safe, hot-reloadable manager for config/sigma_optimisation/settings.json.
 */
public final class SettingsManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    private static volatile SettingsManager defaultInstance;

    private final Path settingsPath;
    private final List<Consumer<SigmaSettings>> reloadListeners = new CopyOnWriteArrayList<>();
    private volatile SigmaSettings current;

    public SettingsManager(Path settingsPath) {
        this.settingsPath = settingsPath;
        this.current = new SigmaSettings();
        this.current.normalizeAndValidate();
    }

    public static Path getDefaultConfigDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("sigma_optimisation");
    }

    public static SettingsManager getInstance() {
        SettingsManager inst = defaultInstance;
        if (inst == null) {
            synchronized (SettingsManager.class) {
                inst = defaultInstance;
                if (inst == null) {
                    inst = new SettingsManager(getDefaultConfigDir().resolve("settings.json"));
                    defaultInstance = inst;
                }
            }
        }
        return inst;
    }

    public Path getSettingsPath() {
        return settingsPath;
    }

    public SigmaSettings get() {
        return current;
    }

    public void addReloadListener(Consumer<SigmaSettings> listener) {
        if (listener != null) {
            reloadListeners.add(listener);
        }
    }

    public synchronized SigmaSettings loadOrCreate() {
        if (!Files.exists(settingsPath)) {
            SigmaSettings defaults = new SigmaSettings();
            defaults.normalizeAndValidate();
            this.current = defaults;
            saveInternal(defaults);
            LOGGER.info("[SigmaOptimisation] Generated default settings at {}", settingsPath);
            notifyListeners(defaults);
            return defaults;
        }
        return reload();
    }

    public synchronized SigmaSettings reload() {
        if (!Files.exists(settingsPath)) {
            return loadOrCreate();
        }
        try {
            String raw = Files.readString(settingsPath, StandardCharsets.UTF_8);
            SigmaSettings parsed = GSON.fromJson(raw, SigmaSettings.class);
            if (parsed == null) {
                throw new JsonParseException("Empty or null settings JSON root");
            }
            parsed.normalizeAndValidate();
            this.current = parsed;
            LOGGER.info("[SigmaOptimisation] Loaded settings from {}", settingsPath);
            notifyListeners(parsed);
            return parsed;
        } catch (JsonParseException | IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Corrupt or unreadable settings.json ({}); backing up and restoring defaults",
                    ex.getMessage());
            backupCorruptFile();
            SigmaSettings defaults = new SigmaSettings();
            defaults.normalizeAndValidate();
            this.current = defaults;
            saveInternal(defaults);
            notifyListeners(defaults);
            return defaults;
        }
    }

    public synchronized void save() {
        current.normalizeAndValidate();
        saveInternal(current);
    }

    public synchronized SigmaSettings mutateAndSave(Consumer<SigmaSettings> mutator) {
        SigmaSettings snapshot = deepCopy(current);
        mutator.accept(snapshot);
        snapshot.normalizeAndValidate();
        this.current = snapshot;
        saveInternal(snapshot);
        notifyListeners(snapshot);
        return snapshot;
    }

    private static SigmaSettings deepCopy(SigmaSettings source) {
        SigmaSettings copy = GSON.fromJson(GSON.toJson(source), SigmaSettings.class);
        if (copy == null) {
            copy = new SigmaSettings();
        }
        copy.normalizeAndValidate();
        return copy;
    }

    private void saveInternal(SigmaSettings settings) {
        try {
            Path parent = settingsPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = settingsPath.resolveSibling(settingsPath.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(settings) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tmp, settingsPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, settingsPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOGGER.error("[SigmaOptimisation] Failed saving settings.json: {}", ex.getMessage());
        }
    }

    private void backupCorruptFile() {
        try {
            if (Files.exists(settingsPath)) {
                Path backup = settingsPath.resolveSibling(
                        settingsPath.getFileName() + ".bak." + System.currentTimeMillis()
                );
                Files.move(settingsPath, backup, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed backing up corrupt settings file: {}", ex.getMessage());
        }
    }

    private void notifyListeners(SigmaSettings settings) {
        for (Consumer<SigmaSettings> listener : reloadListeners) {
            try {
                listener.accept(settings);
            } catch (Exception ex) {
                LOGGER.warn("[SigmaOptimisation] Settings reload listener error: {}", ex.getMessage());
            }
        }
    }
}
