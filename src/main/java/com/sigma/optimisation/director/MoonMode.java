package com.sigma.optimisation.director;

import com.mojang.serialization.Codec;
import net.minecraft.util.StringRepresentable;

import java.util.Locale;
import java.util.Optional;

/**
 * Custom lunar cycle mode synchronized to clients via CorruptionStatePayload.
 */
public enum MoonMode implements StringRepresentable {
    NONE((byte) 0, "none", "Normal Moon"),
    BLOOD_MOON((byte) 1, "blood_moon", "Blood Moon"),
    DUAL_MOON((byte) 2, "dual_moon", "Dual Moon"),
    DUAL_BLOOD_MOON((byte) 3, "dual_blood_moon", "Dual Blood Moon");

    public static final Codec<MoonMode> CODEC = StringRepresentable.fromEnum(MoonMode::values);

    private final byte wireCode;
    private final String id;
    private final String displayName;

    MoonMode(byte wireCode, String id, String displayName) {
        this.wireCode = wireCode;
        this.id = id;
        this.displayName = displayName;
    }

    public byte getWireCode() {
        return wireCode;
    }

    public String getId() {
        return id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public MoonMode next() {
        MoonMode[] all = values();
        return all[(ordinal() + 1) % all.length];
    }

    @Override
    public String getSerializedName() {
        return id;
    }

    public static MoonMode fromWireCode(byte code) {
        for (MoonMode mode : values()) {
            if (mode.wireCode == code) {
                return mode;
            }
        }
        return NONE;
    }

    public static Optional<MoonMode> fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (MoonMode mode : values()) {
            if (mode.id.equals(norm) || mode.name().toLowerCase(Locale.ROOT).equals(norm)) {
                return Optional.of(mode);
            }
        }
        return Optional.empty();
    }
}
