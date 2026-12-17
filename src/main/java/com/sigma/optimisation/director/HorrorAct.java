package com.sigma.optimisation.director;

import com.mojang.serialization.Codec;
import net.minecraft.util.StringRepresentable;

import java.util.Locale;
import java.util.Optional;

/**
 * Global narrative act progression for Sigma Optimisation.
 */
public enum HorrorAct implements StringRepresentable {
    ACT_1_UNSETTLING(1, "act1", "Act 1: Unsettling"),
    ACT_2_ESCALATION(2, "act2", "Act 2: Escalation"),
    ACT_3_CORRUPTION(3, "act3", "Act 3: World Corruption"),
    ACT_4_BANISHMENT(4, "act4", "Act 4: Banishment"),
    EPILOGUE_BANISHED(5, "epilogue", "Epilogue: Banished");

    public static final Codec<HorrorAct> CODEC = StringRepresentable.fromEnum(HorrorAct::values);

    private final int actNumber;
    private final String id;
    private final String displayName;

    HorrorAct(int actNumber, String id, String displayName) {
        this.actNumber = actNumber;
        this.id = id;
        this.displayName = displayName;
    }

    public int getActNumber() {
        return actNumber;
    }

    public String getId() {
        return id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public HorrorAct next() {
        HorrorAct[] all = values();
        return all[(ordinal() + 1) % all.length];
    }

    @Override
    public String getSerializedName() {
        return id;
    }

    public static Optional<HorrorAct> fromString(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        for (HorrorAct act : values()) {
            if (act.id.equals(norm)
                    || act.name().toLowerCase(Locale.ROOT).equals(norm)
                    || String.valueOf(act.actNumber).equals(norm)) {
                return Optional.of(act);
            }
        }
        return Optional.empty();
    }
}
