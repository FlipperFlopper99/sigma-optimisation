package com.sigma.optimisation.config;

import com.sigma.optimisation.network.SigmaPayloads;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Per-player profile & horror progression record stored in config/sigma_optimisation/players.json.
 * Supports Day-1 pre-seeding by username prior to first login.
 */
public class PlayerDossier {
    public static final int MAX_NOTES = 50;

    public String uuid;
    public String username = "";
    public String realName = "";
    public List<String> nicknames = new ArrayList<>();
    public boolean exempt = false;
    public boolean jumpscared = false;
    public boolean forceCompleteAct2 = false;
    public boolean keepsakeCollected = false;
    public boolean pendingAntiCheeseWhisper = false;
    public long totalPlaytimeSeconds = 0L;
    public long lastSeenEpochMs = 0L;
    public int paranoiaScore = 0;
    public int dareCount = 0;
    public List<String> notes = new ArrayList<>();
    public TelemetrySnapshot lastTelemetry;

    public PlayerDossier() {
    }

    public PlayerDossier(String uuid, String username) {
        this.uuid = uuid;
        this.username = username != null ? username : "";
    }

    public void normalize() {
        if (username == null) {
            username = "";
        }
        if (realName == null) {
            realName = "";
        }
        if (nicknames == null) {
            nicknames = new ArrayList<>();
        } else {
            Set<String> dedup = new LinkedHashSet<>();
            for (String nick : nicknames) {
                if (nick != null && !nick.isBlank()) {
                    dedup.add(nick.trim());
                }
            }
            nicknames = new ArrayList<>(dedup);
        }
        if (notes == null) {
            notes = new ArrayList<>();
        } else {
            List<String> cleaned = new ArrayList<>();
            for (String note : notes) {
                if (note != null && !note.isBlank()) {
                    cleaned.add(note.trim());
                }
            }
            if (cleaned.size() > MAX_NOTES) {
                cleaned = new ArrayList<>(cleaned.subList(cleaned.size() - MAX_NOTES, cleaned.size()));
            }
            notes = cleaned;
        }
        totalPlaytimeSeconds = Math.max(0L, totalPlaytimeSeconds);
        lastSeenEpochMs = Math.max(0L, lastSeenEpochMs);
        paranoiaScore = Math.max(0, Math.min(100, paranoiaScore));
        dareCount = Math.max(0, dareCount);
    }

    public void addNote(String note) {
        if (note == null || note.isBlank()) {
            return;
        }
        if (notes == null) {
            notes = new ArrayList<>();
        }
        notes.add(note.trim());
        while (notes.size() > MAX_NOTES) {
            notes.remove(0);
        }
    }

    public boolean addNickname(String nickname) {
        if (nickname == null || nickname.isBlank()) {
            return false;
        }
        String trimmed = nickname.trim();
        if (nicknames == null) {
            nicknames = new ArrayList<>();
        }
        for (String existing : nicknames) {
            if (existing.equalsIgnoreCase(trimmed)) {
                return false;
            }
        }
        nicknames.add(trimmed);
        return true;
    }

    public boolean removeNickname(String nickname) {
        if (nickname == null || nickname.isBlank() || nicknames == null) {
            return false;
        }
        String trimmed = nickname.trim();
        return nicknames.removeIf(existing -> existing.equalsIgnoreCase(trimmed));
    }

    public void updateTelemetry(SigmaPayloads.ClientTelemetryPayload payload, long nowEpochMs) {
        this.lastTelemetry = new TelemetrySnapshot(
                payload.localHour(),
                payload.localMinute(),
                payload.batteryPercent(),
                payload.onBatteryPower(),
                payload.macOs(),
                payload.ffmAvailable(),
                nowEpochMs
        );
    }

    public String getEffectiveDisplayName() {
        if (realName != null && !realName.isBlank()) {
            return realName;
        }
        if (username != null && !username.isBlank()) {
            return username;
        }
        return uuid != null ? uuid : "unknown";
    }

    public String getPrimaryKey() {
        if (uuid != null && !uuid.isBlank()) {
            return uuid;
        }
        return username != null ? username : "";
    }

    public static final class TelemetrySnapshot {
        public int localHour;
        public int localMinute;
        public int batteryPercent;
        public boolean onBatteryPower;
        public boolean macOs;
        public boolean ffmAvailable;
        public long updatedAtEpochMs;

        public TelemetrySnapshot() {
        }

        public TelemetrySnapshot(
                int localHour,
                int localMinute,
                int batteryPercent,
                boolean onBatteryPower,
                boolean macOs,
                boolean ffmAvailable,
                long updatedAtEpochMs
        ) {
            this.localHour = localHour;
            this.localMinute = localMinute;
            this.batteryPercent = batteryPercent;
            this.onBatteryPower = onBatteryPower;
            this.macOs = macOs;
            this.ffmAvailable = ffmAvailable;
            this.updatedAtEpochMs = updatedAtEpochMs;
        }
    }
}
