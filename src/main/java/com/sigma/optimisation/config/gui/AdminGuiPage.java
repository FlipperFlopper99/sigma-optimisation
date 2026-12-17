package com.sigma.optimisation.config.gui;

/**
 * Navigation pages for the OP-only 54-slot Chest Admin GUI.
 */
public enum AdminGuiPage {
    HUB("Sigma Admin Console"),
    CAT1_CORE_ACTS("1. Core & Act Progression"),
    CAT2_TIER1_MOONS("2. Tier 1 & Custom Moons"),
    CAT3_TIER2_PARANOIA("3. Tier 2 & Paranoia"),
    CAT4_TIER3_CHASES("4. Tier 3 Chases & Punishments"),
    CAT5_ACT3_ACT4("5. Act 3 Corruption & Act 4"),
    CAT6_VOICE_AI_MAC("6. Voice, AI & macOS Bridge"),
    CAT7_PLAYER_DOSSIERS("7A. Player Dossiers"),
    CAT7_DOSSIER_DETAIL("7B. Player Dossier Detail"),
    CAT7_LIVE_TRIGGERS("7C. Live Trigger Menu");

    private final String title;

    AdminGuiPage(String title) {
        this.title = title;
    }

    public String getTitle() {
        return title;
    }
}
