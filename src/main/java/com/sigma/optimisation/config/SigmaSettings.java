package com.sigma.optimisation.config;

/**
 * Hot-reloadable configuration model persisted at config/sigma_optimisation/settings.json.
 * Organized into 6 tuning categories (Category 7 is Player Dossiers & Live Triggers).
 */
public class SigmaSettings {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final double MAX_ALLOWED_SAWTOOTH_DBFS = -6.0;
    public static final double MIN_ALLOWED_NOCLIP_HEARTS = 2.0;

    public int schemaVersion = CURRENT_SCHEMA_VERSION;
    public CoreSettings core = new CoreSettings();
    public Tier1AndMoonSettings tier1 = new Tier1AndMoonSettings();
    public Tier2ParanoiaSettings tier2 = new Tier2ParanoiaSettings();
    public Tier3ChasePunishSettings tier3 = new Tier3ChasePunishSettings();
    public EndgameSettings endgame = new EndgameSettings();
    public VoiceAiMacSettings integration = new VoiceAiMacSettings();

    public SigmaSettings() {
    }

    public void normalizeAndValidate() {
        schemaVersion = CURRENT_SCHEMA_VERSION;
        if (core == null) {
            core = new CoreSettings();
        }
        if (tier1 == null) {
            tier1 = new Tier1AndMoonSettings();
        }
        if (tier2 == null) {
            tier2 = new Tier2ParanoiaSettings();
        }
        if (tier3 == null) {
            tier3 = new Tier3ChasePunishSettings();
        }
        if (endgame == null) {
            endgame = new EndgameSettings();
        }
        if (integration == null) {
            integration = new VoiceAiMacSettings();
        }

        core.normalizeAndValidate();
        tier1.normalizeAndValidate();
        tier2.normalizeAndValidate();
        tier3.normalizeAndValidate();
        endgame.normalizeAndValidate();
        integration.normalizeAndValidate();
    }

    public static int clampPercent(int value) {
        return Math.max(0, Math.min(100, value));
    }

    public static double clampDouble(double value, double min, double max, double fallback) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }

    public static final class BreakerSetting {
        public boolean enabled;
        public int chancePercent;

        public BreakerSetting() {
            this(true, 20);
        }

        public BreakerSetting(boolean enabled, int chancePercent) {
            this.enabled = enabled;
            this.chancePercent = clampPercent(chancePercent);
        }

        public void normalize() {
            this.chancePercent = clampPercent(this.chancePercent);
        }
    }

    public static final class CoreSettings {
        public boolean masterEnabled = true;
        public boolean autoActProgression = true;
        public int activePlayerMinPlaytimeMinutes = 60;
        public int activePlayerRecencyHours = 72;
        public int act4MinKeepsakes = 1;
        public boolean act4RequireAllOnlinePresent = true;
        public int globalEventCooldownSeconds = 120;
        public double intensityScale = 1.0;

        public void normalizeAndValidate() {
            activePlayerMinPlaytimeMinutes = Math.max(0, Math.min(10_080, activePlayerMinPlaytimeMinutes));
            activePlayerRecencyHours = Math.max(1, Math.min(720, activePlayerRecencyHours));
            act4MinKeepsakes = Math.max(0, Math.min(64, act4MinKeepsakes));
            globalEventCooldownSeconds = Math.max(0, Math.min(3_600, globalEventCooldownSeconds));
            intensityScale = clampDouble(intensityScale, 0.0, 5.0, 1.0);
        }
    }

    public static final class Tier1AndMoonSettings {
        public boolean enabled = true;
        public int baseChancePercent = 25;
        public double postScareWeightMultiplier = 1.5;

        public BreakerSetting fullHungerBedBreak = new BreakerSetting(true, 20);
        public BreakerSetting dankSheep = new BreakerSetting(true, 15);
        public BreakerSetting ambientSoundSting = new BreakerSetting(true, 30);
        public BreakerSetting torchExtinguish = new BreakerSetting(true, 25);
        public BreakerSetting doorCreak = new BreakerSetting(true, 25);
        public BreakerSetting distantMiningEcho = new BreakerSetting(true, 30);
        public BreakerSetting shadowFlicker = new BreakerSetting(true, 20);

        public boolean bloodMoonEnabled = true;
        public int bloodMoonChancePercent = 12;
        public double bloodMoonMobMultiplier = 2.0;

        public boolean dualMoonEnabled = true;
        public int dualMoonChancePercent = 10;
        public double dualMoonSightingMultiplier = 1.5;

        public void normalizeAndValidate() {
            baseChancePercent = clampPercent(baseChancePercent);
            postScareWeightMultiplier = clampDouble(postScareWeightMultiplier, 0.5, 5.0, 1.5);

            if (fullHungerBedBreak == null) fullHungerBedBreak = new BreakerSetting(true, 20);
            if (dankSheep == null) dankSheep = new BreakerSetting(true, 15);
            if (ambientSoundSting == null) ambientSoundSting = new BreakerSetting(true, 30);
            if (torchExtinguish == null) torchExtinguish = new BreakerSetting(true, 25);
            if (doorCreak == null) doorCreak = new BreakerSetting(true, 25);
            if (distantMiningEcho == null) distantMiningEcho = new BreakerSetting(true, 30);
            if (shadowFlicker == null) shadowFlicker = new BreakerSetting(true, 20);

            fullHungerBedBreak.normalize();
            dankSheep.normalize();
            ambientSoundSting.normalize();
            torchExtinguish.normalize();
            doorCreak.normalize();
            distantMiningEcho.normalize();
            shadowFlicker.normalize();

            bloodMoonChancePercent = clampPercent(bloodMoonChancePercent);
            bloodMoonMobMultiplier = clampDouble(bloodMoonMobMultiplier, 1.0, 5.0, 2.0);
            dualMoonChancePercent = clampPercent(dualMoonChancePercent);
            dualMoonSightingMultiplier = clampDouble(dualMoonSightingMultiplier, 1.0, 5.0, 1.5);
        }
    }

    public static final class Tier2ParanoiaSettings {
        public boolean enabled = true;
        public int stalkSightingChancePercent = 25;
        public int longRangeSightingChancePercent = 30;
        public int groupStalkerChancePercent = 20;
        public int twoByTwoTunnelChancePercent = 15;
        public int redstoneTorchChancePercent = 20;
        public int strippedTreeChancePercent = 15;
        public int paintingSwapChancePercent = 20;
        public int doorChestTamperChancePercent = 25;
        public int flickeringTorchChancePercent = 25;
        public int phantomFootstepsChancePercent = 30;
        public int phantomSignTorchChancePercent = 20;
        public int fakeWhisperLeaveChancePercent = 20;
        public int twistedNeckStareChancePercent = 15;
        public boolean stareIntoRealDisconnectEnabled = true;
        public int stareIntoRealDisconnectChancePercent = 10;

        public void normalizeAndValidate() {
            stalkSightingChancePercent = clampPercent(stalkSightingChancePercent);
            longRangeSightingChancePercent = clampPercent(longRangeSightingChancePercent);
            groupStalkerChancePercent = clampPercent(groupStalkerChancePercent);
            twoByTwoTunnelChancePercent = clampPercent(twoByTwoTunnelChancePercent);
            redstoneTorchChancePercent = clampPercent(redstoneTorchChancePercent);
            strippedTreeChancePercent = clampPercent(strippedTreeChancePercent);
            paintingSwapChancePercent = clampPercent(paintingSwapChancePercent);
            doorChestTamperChancePercent = clampPercent(doorChestTamperChancePercent);
            flickeringTorchChancePercent = clampPercent(flickeringTorchChancePercent);
            phantomFootstepsChancePercent = clampPercent(phantomFootstepsChancePercent);
            phantomSignTorchChancePercent = clampPercent(phantomSignTorchChancePercent);
            fakeWhisperLeaveChancePercent = clampPercent(fakeWhisperLeaveChancePercent);
            twistedNeckStareChancePercent = clampPercent(twistedNeckStareChancePercent);
            stareIntoRealDisconnectChancePercent = clampPercent(stareIntoRealDisconnectChancePercent);
        }
    }

    public static final class Tier3ChasePunishSettings {
        public boolean enabled = true;
        public int signatureChaseChancePercent = 15;
        public double chaseGazeSpeedMultiplier = 1.65;
        public boolean chaseSilentSvcMuteEnabled = true;
        public boolean chaseDissolveSvcGroups = false;
        public boolean chaseWitnessVanishEnabled = true;
        public int chaseAntiCheeseSeconds = 8;
        public boolean oakDoorDimensionEnabled = true;
        public boolean punishmentChaseKillEnabled = true;
        public boolean punishmentSkyStrikeEnabled = true;
        public boolean punishmentForcedGameCloseEnabled = true;

        public void normalizeAndValidate() {
            signatureChaseChancePercent = clampPercent(signatureChaseChancePercent);
            chaseGazeSpeedMultiplier = clampDouble(chaseGazeSpeedMultiplier, 1.0, 4.0, 1.65);
            chaseAntiCheeseSeconds = Math.max(2, Math.min(120, chaseAntiCheeseSeconds));
        }
    }

    public static final class EndgameSettings {
        public boolean act3CorruptionEnabled = true;
        public boolean noclipVoidFallEnabled = true;
        public int noclipVoidFallChancePercent = 12;
        public double noclipMinHealthHearts = MIN_ALLOWED_NOCLIP_HEARTS;
        public boolean cameraRollEnabled = true;
        public boolean itemTextureSwapEnabled = true;
        public boolean deepFryShaderEnabled = true;
        public double deepFryMaxIntensity = 0.75;
        public boolean act4ShrineEnabled = true;
        public boolean act4EpilogueWhisperEnabled = true;
        public int act4EpilogueDelaySeconds = 180;

        public void normalizeAndValidate() {
            noclipVoidFallChancePercent = clampPercent(noclipVoidFallChancePercent);
            noclipMinHealthHearts = clampDouble(noclipMinHealthHearts, MIN_ALLOWED_NOCLIP_HEARTS, 20.0, MIN_ALLOWED_NOCLIP_HEARTS);
            deepFryMaxIntensity = clampDouble(deepFryMaxIntensity, 0.0, 1.0, 0.75);
            act4EpilogueDelaySeconds = Math.max(10, Math.min(3_600, act4EpilogueDelaySeconds));
        }
    }

    public static final class VoiceAiMacSettings {
        public boolean voicePipelineEnabled = true;
        public String sidecarWebsocketUrl = "ws://127.0.0.1:8765";
        public boolean aiDirectorEnabled = true;
        public int aiWakeIntervalSeconds = 180;
        public double sttConfidenceThreshold = -0.85;
        public double sttNoSpeechThreshold = 0.60;
        public boolean voiceMimicryEnabled = true;
        public int voiceMimicryChancePercent = 20;
        public boolean macBridgeEnabled = true;
        public boolean macBrightnessControlEnabled = true;
        public boolean macVolumeDipEnabled = true;
        public boolean macWindowTitleEnabled = true;
        public boolean macWhisperTtsEnabled = true;
        public double sawtoothMaxDbfs = MAX_ALLOWED_SAWTOOTH_DBFS;

        public void normalizeAndValidate() {
            if (sidecarWebsocketUrl == null || sidecarWebsocketUrl.isBlank()) {
                sidecarWebsocketUrl = "ws://127.0.0.1:8765";
            } else {
                sidecarWebsocketUrl = sidecarWebsocketUrl.trim();
            }
            aiWakeIntervalSeconds = Math.max(15, Math.min(1_800, aiWakeIntervalSeconds));
            sttConfidenceThreshold = clampDouble(sttConfidenceThreshold, -5.0, 0.0, -0.85);
            sttNoSpeechThreshold = clampDouble(sttNoSpeechThreshold, 0.0, 1.0, 0.60);
            voiceMimicryChancePercent = clampPercent(voiceMimicryChancePercent);
            sawtoothMaxDbfs = clampDouble(sawtoothMaxDbfs, -60.0, MAX_ALLOWED_SAWTOOTH_DBFS, MAX_ALLOWED_SAWTOOTH_DBFS);
        }
    }
}
