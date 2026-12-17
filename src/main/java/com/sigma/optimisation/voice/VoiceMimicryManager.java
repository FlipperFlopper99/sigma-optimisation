package com.sigma.optimisation.voice;

import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Coordinates spatial Voice Mimicry injection via Simple Voice Chat LocationalAudioChannel
 * at occluded cave/corner coordinates so Sound Physics Remastered applies realistic reverb.
 * Strictly enforces the -6.0 dBFS peak safety ceiling on all decoded/synthesized PCM frames.
 */
public final class VoiceMimicryManager {
    private static final VoiceMimicryManager INSTANCE = new VoiceMimicryManager();

    public static final int SAMPLE_RATE = 48_000;
    public static final int MAX_ABS_PCM16_MINUS_6_DBFS = 16_422;

    private volatile long lastManualRequestEpochMs = 0L;

    private VoiceMimicryManager() {
    }

    public static VoiceMimicryManager getInstance() {
        return INSTANCE;
    }

    public void reset() {
        lastManualRequestEpochMs = 0L;
    }

    public void registerTriggerHandlers(DirectorTriggerRegistry registry) {
        if (registry == null) {
            return;
        }
        registry.registerHandler(DirectorTriggerRegistry.TriggerId.VOICE_MIMICRY_TEST,
                this::executeVoiceMimicryTest);
    }

    public static short[] decodeAndClampPcm16(byte[] leBytes, double maxDbfs) {
        if (leBytes == null || leBytes.length < 2) {
            return new short[0];
        }
        double effectiveDbfs = Double.isNaN(maxDbfs) || Double.isInfinite(maxDbfs)
                ? SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS
                : Math.min(SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS, maxDbfs);
        int maxSample = (int) Math.floor(Math.pow(10.0, effectiveDbfs / 20.0) * 32767.0);
        maxSample = Math.max(0, Math.min(MAX_ABS_PCM16_MINUS_6_DBFS, maxSample));

        int count = leBytes.length / 2;
        short[] samples = new short[count];
        for (int i = 0; i < count; i++) {
            int lo = leBytes[i * 2] & 0xFF;
            int hi = leBytes[i * 2 + 1];
            int val = (short) ((hi << 8) | lo);
            if (val > maxSample) {
                val = maxSample;
            } else if (val < -maxSample) {
                val = -maxSample;
            }
            samples[i] = (short) val;
        }
        return samples;
    }

    public static short[] synthesizeLocalWhisperProbe(double durationSeconds) {
        double clampedSec = Math.max(0.5, Math.min(4.0, durationSeconds));
        int total = (int) Math.round(SAMPLE_RATE * clampedSec);
        int maxAmp = (int) Math.floor(Math.pow(10.0, -9.0 / 20.0) * 32767.0); // 11626 (-9 dBFS)
        int fade = (int) (0.04 * SAMPLE_RATE);
        short[] out = new short[total];
        long lfsr = 0x51A09C4BL;

        for (int i = 0; i < total; i++) {
            double t = (double) i / SAMPLE_RATE;
            lfsr = (1664525L * lfsr + 1013904223L) & 0xFFFFFFFFL;
            double noise = ((lfsr >> 16) / 32768.0) - 1.0;
            double syllable = Math.pow(Math.max(0.0, Math.sin(2.0 * Math.PI * 1.45 * t)), 1.6);
            double carrier = 0.42 * Math.sin(2.0 * Math.PI * 142.0 * t + 0.3 * Math.sin(2.0 * Math.PI * 3.2 * t))
                    + 0.25 * Math.sin(2.0 * Math.PI * 310.0 * t)
                    + 0.33 * noise * 0.55;
            double env = 0.22 + 0.78 * syllable;
            if (i < fade) {
                env *= (double) i / fade;
            } else if (i >= total - fade) {
                env *= (double) (total - 1 - i) / fade;
            }
            int sample = (int) Math.round(carrier * env * maxAmp * 0.85);
            sample = Math.max(-maxAmp, Math.min(maxAmp, sample));
            out[i] = (short) sample;
        }
        return out;
    }

    /**
     * Picks a spatial anchor 7-16 blocks behind/flanking the target player, preferring a pocket
     * occluded by at least one solid block so Sound Physics Remastered generates realistic
     * corner/cave reverb rather than dry open-air playback.
     */
    public static Vec3 findOccludedAudioPosition(ServerLevel level, ServerPlayer target) {
        Vec3 look = target.getLookAngle();
        double lx = look.x;
        double lz = look.z;
        double len = Math.hypot(lx, lz);
        if (len < 1.0E-4) {
            lx = 0.0;
            lz = 1.0;
        } else {
            lx /= len;
            lz /= len;
        }

        Vec3 eye = target.getEyePosition();
        if (level != null) {
            Vec3 bestUnoccluded = null;
            for (int attempt = 0; attempt < 24; attempt++) {
                double angleDeg = 95.0 + ThreadLocalRandom.current().nextDouble(170.0);
                double rad = Math.toRadians(angleDeg);
                double rx = lx * Math.cos(rad) - lz * Math.sin(rad);
                double rz = lx * Math.sin(rad) + lz * Math.cos(rad);
                double dist = 7.0 + ThreadLocalRandom.current().nextDouble(9.0);
                double px = target.getX() + rx * dist;
                double py = target.getY() + target.getEyeHeight() + ThreadLocalRandom.current().nextDouble(-1.5, 2.0);
                double pz = target.getZ() + rz * dist;
                int bx = (int) Math.floor(px);
                int bz = (int) Math.floor(pz);
                if (!level.hasChunk(bx >> 4, bz >> 4)) {
                    continue;
                }
                BlockPos cell = BlockPos.containing(px, py, pz);
                if (!level.getBlockState(cell).getCollisionShape(level, cell).isEmpty()) {
                    continue;
                }
                Vec3 cand = new Vec3(px, py, pz);
                if (hasSolidOcclusionBetween(level, eye, cand)) {
                    return cand;
                }
                if (bestUnoccluded == null) {
                    bestUnoccluded = cand;
                }
            }
            if (bestUnoccluded != null) {
                return bestUnoccluded;
            }
        }

        return new Vec3(
                target.getX() - lx * 9.0,
                target.getY() + target.getEyeHeight(),
                target.getZ() - lz * 9.0
        );
    }

    private static boolean hasSolidOcclusionBetween(ServerLevel level, Vec3 from, Vec3 to) {
        Vec3 delta = to.subtract(from);
        double dist = delta.length();
        if (dist < 2.0) {
            return false;
        }
        int steps = Math.max(2, (int) Math.floor(dist * 2.0));
        for (int i = 2; i < steps - 1; i++) {
            double t = (double) i / steps;
            Vec3 p = from.add(delta.scale(t));
            BlockPos pos = BlockPos.containing(p.x, p.y, p.z);
            if (!level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public DirectorTriggerRegistry.TriggerResult executeVoiceMimicryTest(
            MinecraftServer server,
            ServerPlayer target,
            WorldHorrorState state,
            SigmaSettings settings
    ) {
        if (settings != null && !settings.integration.voiceMimicryEnabled) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Voice Mimicry is disabled in settings.");
        }
        if (server == null || target == null) {
            return new DirectorTriggerRegistry.TriggerResult(false, "Voice Mimicry requires an online target player.");
        }

        lastManualRequestEpochMs = System.currentTimeMillis();
        AiDirectorCoordinator coordinator = AiDirectorCoordinator.getInstance();
        if (coordinator.isSidecarConnected()) {
            boolean requested = coordinator.requestMimicryClip(
                    target.getName().getString(),
                    target.getUUID(),
                    null,
                    true
            );
            if (requested) {
                return new DirectorTriggerRegistry.TriggerResult(
                        true,
                        "Requested spatial voice mimicry clip from sidecar for " + target.getName().getString() + "."
                );
            }
        }

        if (!SigmaVoicechatPlugin.getInstance().isApiReady()) {
            return new DirectorTriggerRegistry.TriggerResult(
                    false,
                    "SVC server API is not ready and sidecar is disconnected; cannot play spatial mimicry."
            );
        }

        short[] probe = synthesizeLocalWhisperProbe(2.2);
        boolean ok = injectMimicryPcm(server, target, "local_probe", probe, true, "local_probe", true);
        return new DirectorTriggerRegistry.TriggerResult(
                ok,
                ok
                        ? "Dispatched occluded local voice mimicry probe behind " + target.getName().getString() + "."
                        : "Failed to dispatch local voice mimicry probe."
        );
    }

    public boolean injectMimicryAudio(
            MinecraftServer server,
            UUID targetUuid,
            String targetName,
            String sourcePlayer,
            byte[] pcm16Bytes,
            boolean synthetic,
            String dspProfile,
            boolean bypassSuppression
    ) {
        if (server == null || pcm16Bytes == null || pcm16Bytes.length < 2) {
            return false;
        }
        SigmaSettings settings = SettingsManager.getInstance().get();
        if (!bypassSuppression && !settings.integration.voiceMimicryEnabled) {
            return false;
        }
        ServerPlayer target = resolveOnlinePlayer(server, targetUuid, targetName);
        if (target == null || !target.isAlive() || target.isSpectator()) {
            return false;
        }

        boolean manualWindow = (System.currentTimeMillis() - lastManualRequestEpochMs) <= 10_000L;
        short[] samples = decodeAndClampPcm16(pcm16Bytes, SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS);
        return injectMimicryPcm(
                server,
                target,
                sourcePlayer,
                samples,
                synthetic,
                dspProfile,
                bypassSuppression || manualWindow
        );
    }

    private boolean injectMimicryPcm(
            MinecraftServer server,
            ServerPlayer target,
            String sourcePlayer,
            short[] pcm48k,
            boolean synthetic,
            String dspProfile,
            boolean bypassSuppression
    ) {
        if (server == null || target == null || pcm48k == null || pcm48k.length == 0) {
            return false;
        }
        WorldHorrorState state = WorldHorrorState.get(server);
        if (!bypassSuppression && HorrorSuppressionManager.getInstance().isSuppressedForTier1AndMoons(state)) {
            return false;
        }
        if (!SigmaVoicechatPlugin.getInstance().isApiReady()) {
            return false;
        }

        Vec3 pos = findOccludedAudioPosition(target.level(), target);
        boolean started = SigmaVoicechatPlugin.getInstance().playLocationalPcm(target.level(), pos, pcm48k, 32.0f);
        if (!started) {
            return false;
        }

        String src = sourcePlayer != null && !sourcePlayer.isBlank() ? sourcePlayer : "unknown";
        if (state != null) {
            state.addGlobalTension(3.5f);
            state.setLastMajorEventEpochMs(System.currentTimeMillis());
        }
        PlayerRegistry.getInstance().adjustParanoia(target.getUUID().toString(), 4);
        PlayerRegistry.getInstance().addNote(
                target.getUUID().toString(),
                "Spatial voice mimicry played (" + src + (synthetic ? ", probe" : "") + ")"
        );
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Dispatched spatial voice mimicry for {} (source={}, synthetic={}, profile={}, pos=({}, {}, {}))",
                target.getName().getString(),
                src,
                synthetic,
                dspProfile != null ? dspProfile : "",
                String.format("%.1f", pos.x),
                String.format("%.1f", pos.y),
                String.format("%.1f", pos.z)
        );
        return true;
    }

    private static ServerPlayer resolveOnlinePlayer(MinecraftServer server, UUID uuid, String name) {
        if (uuid != null) {
            ServerPlayer byId = server.getPlayerList().getPlayer(uuid);
            if (byId != null) {
                return byId;
            }
        }
        if (name != null && !name.isBlank()) {
            String trimmed = name.trim();
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.getName().getString().equalsIgnoreCase(trimmed)) {
                    return player;
                }
                PlayerDossier dossier = PlayerRegistry.getInstance().findByUuid(player.getUUID()).orElse(null);
                if (dossier != null && dossier.realName != null && dossier.realName.equalsIgnoreCase(trimmed)) {
                    return player;
                }
            }
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.isAlive() && !player.isSpectator()) {
                return player;
            }
        }
        return null;
    }
}
