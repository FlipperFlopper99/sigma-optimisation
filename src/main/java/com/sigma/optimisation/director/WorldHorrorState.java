package com.sigma.optimisation.director;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import com.sigma.optimisation.SigmaOptimisationMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Overworld SavedData persisting global act state, tension, custom moon state,
 * gate overrides, and safe player return positions across server restarts.
 */
public final class WorldHorrorState extends SavedData {
    private static final Codec<UUID> UUID_STRING_CODEC = Codec.STRING.xmap(UUID::fromString, UUID::toString);
    private static final Codec<Map<UUID, SavedReturnPos>> RETURN_POS_MAP_CODEC =
            Codec.unboundedMap(UUID_STRING_CODEC, SavedReturnPos.CODEC);

    private HorrorAct currentAct;
    private long actStartedEpochMs;
    private long lastMajorEventEpochMs;
    private long lastDirectorWakeEpochMs;
    private float globalTension;
    private boolean directorPaused;
    private MoonMode activeMoon;
    private long activeMoonNightDay;
    private int totalSightingsTriggered;
    private int totalChasesTriggered;
    private int totalJumpscaresCompleted;
    private boolean shrineBanished;
    private boolean epilogueWhisperPending;
    private long epilogueWhisperAtEpochMs;
    private boolean act3GateForceUnlocked;
    private boolean act4KeepsakeGateForceUnlocked;
    private boolean shrineActive;
    private String shrineDimension;
    private int shrineX;
    private int shrineY;
    private int shrineZ;
    private int act4CluesDeliveredCount;
    private final Map<UUID, SavedReturnPos> voidPlaneReturnPositions;
    private final Map<UUID, SavedReturnPos> noclipReturnPositions;

    public static final Codec<WorldHorrorState> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            TimingSection.CODEC.fieldOf("timing").forGetter(WorldHorrorState::toTimingSection),
            CountersSection.CODEC.fieldOf("counters").forGetter(WorldHorrorState::toCountersSection),
            FlagsSection.CODEC.fieldOf("flags").forGetter(WorldHorrorState::toFlagsSection),
            RETURN_POS_MAP_CODEC.optionalFieldOf("voidPlaneReturnPositions", Map.of())
                    .forGetter(state -> Collections.unmodifiableMap(state.voidPlaneReturnPositions)),
            RETURN_POS_MAP_CODEC.optionalFieldOf("noclipReturnPositions", Map.of())
                    .forGetter(state -> Collections.unmodifiableMap(state.noclipReturnPositions)),
            ShrineSection.CODEC.optionalFieldOf("shrine", ShrineSection.EMPTY)
                    .forGetter(WorldHorrorState::toShrineSection)
    ).apply(instance, WorldHorrorState::fromSections));

    public static final SavedDataType<WorldHorrorState> TYPE = new SavedDataType<>(
            SigmaOptimisationMod.id("world_horror_state"),
            WorldHorrorState::new,
            CODEC,
            DataFixTypes.SAVED_DATA_COMMAND_STORAGE
    );

    public WorldHorrorState() {
        this.currentAct = HorrorAct.ACT_1_UNSETTLING;
        this.actStartedEpochMs = System.currentTimeMillis();
        this.lastMajorEventEpochMs = 0L;
        this.lastDirectorWakeEpochMs = 0L;
        this.globalTension = 0.0f;
        this.directorPaused = false;
        this.activeMoon = MoonMode.NONE;
        this.activeMoonNightDay = -1L;
        this.totalSightingsTriggered = 0;
        this.totalChasesTriggered = 0;
        this.totalJumpscaresCompleted = 0;
        this.shrineBanished = false;
        this.epilogueWhisperPending = false;
        this.epilogueWhisperAtEpochMs = 0L;
        this.act3GateForceUnlocked = false;
        this.act4KeepsakeGateForceUnlocked = false;
        this.shrineActive = false;
        this.shrineDimension = "";
        this.shrineX = 0;
        this.shrineY = 0;
        this.shrineZ = 0;
        this.act4CluesDeliveredCount = 0;
        this.voidPlaneReturnPositions = new LinkedHashMap<>();
        this.noclipReturnPositions = new LinkedHashMap<>();
    }

    private static WorldHorrorState fromSections(
            TimingSection timing,
            CountersSection counters,
            FlagsSection flags,
            Map<UUID, SavedReturnPos> voidPlaneReturns,
            Map<UUID, SavedReturnPos> noclipReturns,
            ShrineSection shrine
    ) {
        WorldHorrorState state = new WorldHorrorState();
        state.currentAct = timing.currentAct();
        state.actStartedEpochMs = timing.actStartedEpochMs();
        state.lastMajorEventEpochMs = timing.lastMajorEventEpochMs();
        state.lastDirectorWakeEpochMs = timing.lastDirectorWakeEpochMs();
        state.globalTension = clampTension(timing.globalTension());
        state.activeMoon = timing.activeMoon();
        state.activeMoonNightDay = timing.activeMoonNightDay();

        state.totalSightingsTriggered = Math.max(0, counters.totalSightingsTriggered());
        state.totalChasesTriggered = Math.max(0, counters.totalChasesTriggered());
        state.totalJumpscaresCompleted = Math.max(0, counters.totalJumpscaresCompleted());
        state.epilogueWhisperAtEpochMs = Math.max(0L, counters.epilogueWhisperAtEpochMs());

        state.directorPaused = flags.directorPaused();
        state.shrineBanished = flags.shrineBanished();
        state.epilogueWhisperPending = flags.epilogueWhisperPending();
        state.act3GateForceUnlocked = flags.act3GateForceUnlocked();
        state.act4KeepsakeGateForceUnlocked = flags.act4KeepsakeGateForceUnlocked();

        ShrineSection safeShrine = shrine != null ? shrine : ShrineSection.EMPTY;
        state.shrineActive = safeShrine.shrineActive();
        state.shrineDimension = safeShrine.shrineDimension() != null ? safeShrine.shrineDimension() : "";
        state.shrineX = safeShrine.shrineX();
        state.shrineY = safeShrine.shrineY();
        state.shrineZ = safeShrine.shrineZ();
        state.act4CluesDeliveredCount = Math.max(0, safeShrine.act4CluesDeliveredCount());

        state.voidPlaneReturnPositions.clear();
        state.voidPlaneReturnPositions.putAll(voidPlaneReturns);
        state.noclipReturnPositions.clear();
        state.noclipReturnPositions.putAll(noclipReturns);
        state.setDirty(false);
        return state;
    }

    private TimingSection toTimingSection() {
        return new TimingSection(
                currentAct,
                actStartedEpochMs,
                lastMajorEventEpochMs,
                lastDirectorWakeEpochMs,
                globalTension,
                activeMoon,
                activeMoonNightDay
        );
    }

    private CountersSection toCountersSection() {
        return new CountersSection(
                totalSightingsTriggered,
                totalChasesTriggered,
                totalJumpscaresCompleted,
                epilogueWhisperAtEpochMs
        );
    }

    private FlagsSection toFlagsSection() {
        return new FlagsSection(
                directorPaused,
                shrineBanished,
                epilogueWhisperPending,
                act3GateForceUnlocked,
                act4KeepsakeGateForceUnlocked
        );
    }

    private ShrineSection toShrineSection() {
        return new ShrineSection(
                shrineActive,
                shrineDimension != null ? shrineDimension : "",
                shrineX,
                shrineY,
                shrineZ,
                act4CluesDeliveredCount
        );
    }

    public static WorldHorrorState get(MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(TYPE);
    }

    public HorrorAct getCurrentAct() {
        return currentAct;
    }

    public void setCurrentAct(HorrorAct act, long nowEpochMs) {
        this.currentAct = act != null ? act : HorrorAct.ACT_1_UNSETTLING;
        this.actStartedEpochMs = nowEpochMs;
        setDirty();
    }

    public long getActStartedEpochMs() {
        return actStartedEpochMs;
    }

    public long getLastMajorEventEpochMs() {
        return lastMajorEventEpochMs;
    }

    public void setLastMajorEventEpochMs(long lastMajorEventEpochMs) {
        this.lastMajorEventEpochMs = Math.max(0L, lastMajorEventEpochMs);
        setDirty();
    }

    public long getLastDirectorWakeEpochMs() {
        return lastDirectorWakeEpochMs;
    }

    public void setLastDirectorWakeEpochMs(long lastDirectorWakeEpochMs) {
        this.lastDirectorWakeEpochMs = Math.max(0L, lastDirectorWakeEpochMs);
        setDirty();
    }

    public float getGlobalTension() {
        return globalTension;
    }

    public void setGlobalTension(float globalTension) {
        this.globalTension = clampTension(globalTension);
        setDirty();
    }

    public void addGlobalTension(float delta) {
        setGlobalTension(this.globalTension + delta);
    }

    public boolean isDirectorPaused() {
        return directorPaused;
    }

    public void setDirectorPaused(boolean directorPaused) {
        this.directorPaused = directorPaused;
        setDirty();
    }

    public MoonMode getActiveMoon() {
        return activeMoon;
    }

    public void setActiveMoon(MoonMode activeMoon, long nightDay) {
        this.activeMoon = activeMoon != null ? activeMoon : MoonMode.NONE;
        this.activeMoonNightDay = nightDay;
        setDirty();
    }

    public long getActiveMoonNightDay() {
        return activeMoonNightDay;
    }

    public int getTotalSightingsTriggered() {
        return totalSightingsTriggered;
    }

    public void incrementSightingsTriggered() {
        this.totalSightingsTriggered++;
        setDirty();
    }

    public int getTotalChasesTriggered() {
        return totalChasesTriggered;
    }

    public void incrementChasesTriggered() {
        this.totalChasesTriggered++;
        setDirty();
    }

    public int getTotalJumpscaresCompleted() {
        return totalJumpscaresCompleted;
    }

    public void incrementJumpscaresCompleted() {
        this.totalJumpscaresCompleted++;
        setDirty();
    }

    public boolean isShrineBanished() {
        return shrineBanished;
    }

    public void setShrineBanished(boolean shrineBanished) {
        this.shrineBanished = shrineBanished;
        setDirty();
    }

    public boolean isEpilogueWhisperPending() {
        return epilogueWhisperPending;
    }

    public void setEpilogueWhisperPending(boolean pending, long triggerAtEpochMs) {
        this.epilogueWhisperPending = pending;
        this.epilogueWhisperAtEpochMs = Math.max(0L, triggerAtEpochMs);
        setDirty();
    }

    public long getEpilogueWhisperAtEpochMs() {
        return epilogueWhisperAtEpochMs;
    }

    public boolean isAct3GateForceUnlocked() {
        return act3GateForceUnlocked;
    }

    public void setAct3GateForceUnlocked(boolean unlocked) {
        this.act3GateForceUnlocked = unlocked;
        setDirty();
    }

    public boolean isAct4KeepsakeGateForceUnlocked() {
        return act4KeepsakeGateForceUnlocked;
    }

    public void setAct4KeepsakeGateForceUnlocked(boolean unlocked) {
        this.act4KeepsakeGateForceUnlocked = unlocked;
        setDirty();
    }

    public boolean isShrineActive() {
        return shrineActive;
    }

    public void setShrineLocation(String dimension, int x, int y, int z) {
        this.shrineActive = true;
        this.shrineDimension = dimension != null ? dimension : "";
        this.shrineX = x;
        this.shrineY = y;
        this.shrineZ = z;
        setDirty();
    }

    public void clearShrineActive() {
        this.shrineActive = false;
        this.shrineDimension = "";
        this.shrineX = 0;
        this.shrineY = 0;
        this.shrineZ = 0;
        setDirty();
    }

    public String getShrineDimension() {
        return shrineDimension != null ? shrineDimension : "";
    }

    public int getShrineX() {
        return shrineX;
    }

    public int getShrineY() {
        return shrineY;
    }

    public int getShrineZ() {
        return shrineZ;
    }

    public int getAct4CluesDeliveredCount() {
        return act4CluesDeliveredCount;
    }

    public void incrementAct4CluesDeliveredCount() {
        this.act4CluesDeliveredCount++;
        setDirty();
    }

    public Map<UUID, SavedReturnPos> getVoidPlaneReturnPositions() {
        return Collections.unmodifiableMap(voidPlaneReturnPositions);
    }

    public void putVoidPlaneReturnPosition(UUID playerUuid, SavedReturnPos pos) {
        if (playerUuid != null && pos != null) {
            voidPlaneReturnPositions.put(playerUuid, pos);
            setDirty();
        }
    }

    public Optional<SavedReturnPos> removeVoidPlaneReturnPosition(UUID playerUuid) {
        if (playerUuid == null) {
            return Optional.empty();
        }
        SavedReturnPos removed = voidPlaneReturnPositions.remove(playerUuid);
        if (removed != null) {
            setDirty();
        }
        return Optional.ofNullable(removed);
    }

    public Map<UUID, SavedReturnPos> getNoclipReturnPositions() {
        return Collections.unmodifiableMap(noclipReturnPositions);
    }

    public void putNoclipReturnPosition(UUID playerUuid, SavedReturnPos pos) {
        if (playerUuid != null && pos != null) {
            noclipReturnPositions.put(playerUuid, pos);
            setDirty();
        }
    }

    public Optional<SavedReturnPos> removeNoclipReturnPosition(UUID playerUuid) {
        if (playerUuid == null) {
            return Optional.empty();
        }
        SavedReturnPos removed = noclipReturnPositions.remove(playerUuid);
        if (removed != null) {
            setDirty();
        }
        return Optional.ofNullable(removed);
    }

    public void resetToDefaults(long nowEpochMs) {
        this.currentAct = HorrorAct.ACT_1_UNSETTLING;
        this.actStartedEpochMs = nowEpochMs;
        this.lastMajorEventEpochMs = 0L;
        this.lastDirectorWakeEpochMs = 0L;
        this.globalTension = 0.0f;
        this.directorPaused = false;
        this.activeMoon = MoonMode.NONE;
        this.activeMoonNightDay = -1L;
        this.totalSightingsTriggered = 0;
        this.totalChasesTriggered = 0;
        this.totalJumpscaresCompleted = 0;
        this.shrineBanished = false;
        this.epilogueWhisperPending = false;
        this.epilogueWhisperAtEpochMs = 0L;
        this.act3GateForceUnlocked = false;
        this.act4KeepsakeGateForceUnlocked = false;
        this.shrineActive = false;
        this.shrineDimension = "";
        this.shrineX = 0;
        this.shrineY = 0;
        this.shrineZ = 0;
        this.act4CluesDeliveredCount = 0;
        this.voidPlaneReturnPositions.clear();
        this.noclipReturnPositions.clear();
        setDirty();
    }

    private static float clampTension(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(100.0f, value));
    }

    public record SavedReturnPos(
            String dimensionId,
            double x,
            double y,
            double z,
            float yaw,
            float pitch
    ) {
        public static final Codec<SavedReturnPos> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.STRING.fieldOf("dimensionId").forGetter(SavedReturnPos::dimensionId),
                Codec.DOUBLE.fieldOf("x").forGetter(SavedReturnPos::x),
                Codec.DOUBLE.fieldOf("y").forGetter(SavedReturnPos::y),
                Codec.DOUBLE.fieldOf("z").forGetter(SavedReturnPos::z),
                Codec.FLOAT.fieldOf("yaw").forGetter(SavedReturnPos::yaw),
                Codec.FLOAT.fieldOf("pitch").forGetter(SavedReturnPos::pitch)
        ).apply(instance, SavedReturnPos::new));
    }

    private record TimingSection(
            HorrorAct currentAct,
            long actStartedEpochMs,
            long lastMajorEventEpochMs,
            long lastDirectorWakeEpochMs,
            float globalTension,
            MoonMode activeMoon,
            long activeMoonNightDay
    ) {
        static final Codec<TimingSection> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                HorrorAct.CODEC.optionalFieldOf("currentAct", HorrorAct.ACT_1_UNSETTLING).forGetter(TimingSection::currentAct),
                Codec.LONG.optionalFieldOf("actStartedEpochMs", 0L).forGetter(TimingSection::actStartedEpochMs),
                Codec.LONG.optionalFieldOf("lastMajorEventEpochMs", 0L).forGetter(TimingSection::lastMajorEventEpochMs),
                Codec.LONG.optionalFieldOf("lastDirectorWakeEpochMs", 0L).forGetter(TimingSection::lastDirectorWakeEpochMs),
                Codec.FLOAT.optionalFieldOf("globalTension", 0.0f).forGetter(TimingSection::globalTension),
                MoonMode.CODEC.optionalFieldOf("activeMoon", MoonMode.NONE).forGetter(TimingSection::activeMoon),
                Codec.LONG.optionalFieldOf("activeMoonNightDay", -1L).forGetter(TimingSection::activeMoonNightDay)
        ).apply(instance, TimingSection::new));
    }

    private record CountersSection(
            int totalSightingsTriggered,
            int totalChasesTriggered,
            int totalJumpscaresCompleted,
            long epilogueWhisperAtEpochMs
    ) {
        static final Codec<CountersSection> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.INT.optionalFieldOf("totalSightingsTriggered", 0).forGetter(CountersSection::totalSightingsTriggered),
                Codec.INT.optionalFieldOf("totalChasesTriggered", 0).forGetter(CountersSection::totalChasesTriggered),
                Codec.INT.optionalFieldOf("totalJumpscaresCompleted", 0).forGetter(CountersSection::totalJumpscaresCompleted),
                Codec.LONG.optionalFieldOf("epilogueWhisperAtEpochMs", 0L).forGetter(CountersSection::epilogueWhisperAtEpochMs)
        ).apply(instance, CountersSection::new));
    }

    private record FlagsSection(
            boolean directorPaused,
            boolean shrineBanished,
            boolean epilogueWhisperPending,
            boolean act3GateForceUnlocked,
            boolean act4KeepsakeGateForceUnlocked
    ) {
        static final Codec<FlagsSection> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.BOOL.optionalFieldOf("directorPaused", false).forGetter(FlagsSection::directorPaused),
                Codec.BOOL.optionalFieldOf("shrineBanished", false).forGetter(FlagsSection::shrineBanished),
                Codec.BOOL.optionalFieldOf("epilogueWhisperPending", false).forGetter(FlagsSection::epilogueWhisperPending),
                Codec.BOOL.optionalFieldOf("act3GateForceUnlocked", false).forGetter(FlagsSection::act3GateForceUnlocked),
                Codec.BOOL.optionalFieldOf("act4KeepsakeGateForceUnlocked", false).forGetter(FlagsSection::act4KeepsakeGateForceUnlocked)
        ).apply(instance, FlagsSection::new));
    }

    private record ShrineSection(
            boolean shrineActive,
            String shrineDimension,
            int shrineX,
            int shrineY,
            int shrineZ,
            int act4CluesDeliveredCount
    ) {
        static final ShrineSection EMPTY = new ShrineSection(false, "", 0, 0, 0, 0);

        static final Codec<ShrineSection> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.BOOL.optionalFieldOf("shrineActive", false).forGetter(ShrineSection::shrineActive),
                Codec.STRING.optionalFieldOf("shrineDimension", "").forGetter(ShrineSection::shrineDimension),
                Codec.INT.optionalFieldOf("shrineX", 0).forGetter(ShrineSection::shrineX),
                Codec.INT.optionalFieldOf("shrineY", 0).forGetter(ShrineSection::shrineY),
                Codec.INT.optionalFieldOf("shrineZ", 0).forGetter(ShrineSection::shrineZ),
                Codec.INT.optionalFieldOf("act4CluesDeliveredCount", 0).forGetter(ShrineSection::act4CluesDeliveredCount)
        ).apply(instance, ShrineSection::new));
    }
}
