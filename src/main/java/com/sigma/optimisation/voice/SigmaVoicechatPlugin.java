package com.sigma.optimisation.voice;

import com.sigma.optimisation.SigmaOptimisationMod;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.Position;
import de.maxhenkel.voicechat.api.ServerLevel;
import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.AudioPlayer;
import de.maxhenkel.voicechat.api.audiochannel.LocationalAudioChannel;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import de.maxhenkel.voicechat.api.opus.OpusEncoder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Simple Voice Chat plugin enforcing a strict threading boundary:
 * MicrophonePacketEvent executes on SVC's UDP network thread and NEVER
 * touches Minecraft ServerLevel, ServerPlayer, or entity state.
 */
public final class SigmaVoicechatPlugin implements VoicechatPlugin {
    public static final int CAPTURE_QUEUE_CAPACITY = 512;
    private static final int SAMPLE_RATE = 48_000;
    private static final double TONE_AMPLITUDE_MINUS_12_DBFS = Math.pow(10.0, -12.0 / 20.0) * 32767.0;

    private static volatile SigmaVoicechatPlugin instance;

    private final ConcurrentHashMap<UUID, Boolean> mutedSpeakers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, UUID> detachedPreviousGroups = new ConcurrentHashMap<>();
    private final ArrayBlockingQueue<CapturedOpusFrame> capturedQueue =
            new ArrayBlockingQueue<>(CAPTURE_QUEUE_CAPACITY);
    private final AtomicLong capturedPackets = new AtomicLong();
    private final AtomicLong droppedPackets = new AtomicLong();
    private final AtomicLong cancelledPackets = new AtomicLong();
    private final AtomicReference<VoicechatServerApi> serverApiRef = new AtomicReference<>();

    public SigmaVoicechatPlugin() {
        instance = this;
    }

    public static SigmaVoicechatPlugin getInstance() {
        SigmaVoicechatPlugin current = instance;
        if (current == null) {
            current = new SigmaVoicechatPlugin();
        }
        return current;
    }

    @Override
    public String getPluginId() {
        return SigmaOptimisationMod.MOD_ID;
    }

    @Override
    public void initialize(VoicechatApi api) {
        SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Voice channel plugin initialized (id={})", getPluginId());
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, this::onServerStarted);
        registration.registerEvent(VoicechatServerStoppedEvent.class, this::onServerStopped);
        registration.registerEvent(MicrophonePacketEvent.class, this::onMicrophonePacket);
    }

    private void onServerStarted(VoicechatServerStartedEvent event) {
        serverApiRef.set(event.getVoicechat());
        SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Voice channel pipeline ready");
    }

    private void onServerStopped(VoicechatServerStoppedEvent event) {
        serverApiRef.set(null);
        capturedQueue.clear();
        detachedPreviousGroups.clear();
    }

    /**
     * Runs asynchronously on SVC's UDP network thread.
     * Strictly lock-free / non-blocking; zero Minecraft world/entity state access.
     */
    private void onMicrophonePacket(MicrophonePacketEvent event) {
        VoicechatConnection sender = event.getSenderConnection();
        if (sender == null || sender.getPlayer() == null) {
            return;
        }

        UUID speakerUuid = sender.getPlayer().getUuid();
        if (Boolean.TRUE.equals(mutedSpeakers.get(speakerUuid))) {
            event.cancel();
            cancelledPackets.incrementAndGet();
            return;
        }

        byte[] rawOpus = event.getPacket().getOpusEncodedData();
        if (rawOpus == null || rawOpus.length == 0) {
            return;
        }

        Position pos = sender.getPlayer().getPosition();
        CapturedOpusFrame frame = new CapturedOpusFrame(
                speakerUuid,
                System.nanoTime(),
                pos.getX(),
                pos.getY(),
                pos.getZ(),
                event.getPacket().isWhispering(),
                Arrays.copyOf(rawOpus, rawOpus.length)
        );

        if (!capturedQueue.offer(frame)) {
            capturedQueue.poll();
            if (!capturedQueue.offer(frame)) {
                droppedPackets.incrementAndGet();
                return;
            }
            droppedPackets.incrementAndGet();
        }
        capturedPackets.incrementAndGet();
    }

    public void setSpeakerMuted(UUID playerUuid, boolean muted) {
        if (playerUuid == null) {
            return;
        }
        if (muted) {
            mutedSpeakers.put(playerUuid, Boolean.TRUE);
        } else {
            mutedSpeakers.remove(playerUuid);
        }
    }

    public boolean isSpeakerMuted(UUID playerUuid) {
        return playerUuid != null && Boolean.TRUE.equals(mutedSpeakers.get(playerUuid));
    }

    /**
     * Server-thread helper: temporarily detaches a player from their SVC group
     * during chases or finale sequences when chaseDissolveSvcGroups is enabled.
     */
    public boolean detachPlayerFromGroup(UUID playerUuid) {
        VoicechatServerApi api = serverApiRef.get();
        if (api == null || playerUuid == null) {
            return false;
        }
        VoicechatConnection conn = api.getConnectionOf(playerUuid);
        if (conn == null || !conn.isInGroup()) {
            return false;
        }
        Group currentGroup = conn.getGroup();
        if (currentGroup != null) {
            detachedPreviousGroups.put(playerUuid, currentGroup.getId());
        }
        conn.setGroup(null);
        return true;
    }

    /**
     * Server-thread helper: restores the player to their previously detached SVC group
     * if the group still exists and the player is not currently in another group.
     */
    public boolean restorePlayerGroup(UUID playerUuid) {
        if (playerUuid == null) {
            return false;
        }
        UUID groupId = detachedPreviousGroups.remove(playerUuid);
        VoicechatServerApi api = serverApiRef.get();
        if (groupId == null || api == null) {
            return false;
        }
        Group group = api.getGroup(groupId);
        VoicechatConnection conn = api.getConnectionOf(playerUuid);
        if (group != null && conn != null && !conn.isInGroup()) {
            conn.setGroup(group);
            return true;
        }
        return false;
    }

    public void clearDetachedGroup(UUID playerUuid) {
        if (playerUuid != null) {
            detachedPreviousGroups.remove(playerUuid);
        }
    }

    public CapturedOpusFrame pollCapturedFrame() {
        return capturedQueue.poll();
    }

    public Stats getStats() {
        return new Stats(
                serverApiRef.get() != null,
                capturedQueue.size(),
                capturedPackets.get(),
                droppedPackets.get(),
                cancelledPackets.get(),
                mutedSpeakers.size()
        );
    }

    /**
     * Server-thread test helper for Phase 0.4: injects a 1.5s 440 Hz (-12 dBFS)
     * locational PCM stream behind the target player so Sound Physics Remastered
     * occlusion and reverb can be verified in-game.
     */
    public boolean playLocationalTestTone(ServerPlayer targetPlayer, double behindDistanceBlocks) {
        VoicechatServerApi api = serverApiRef.get();
        if (api == null || targetPlayer == null) {
            return false;
        }

        Vec3 look = targetPlayer.getLookAngle();
        double hx = look.x;
        double hz = look.z;
        double len = Math.hypot(hx, hz);
        if (len < 1.0E-4) {
            hx = 0.0;
            hz = 1.0;
        } else {
            hx /= len;
            hz /= len;
        }

        double tx = targetPlayer.getX() - hx * behindDistanceBlocks;
        double ty = targetPlayer.getY() + targetPlayer.getEyeHeight();
        double tz = targetPlayer.getZ() - hz * behindDistanceBlocks;

        ServerLevel svcLevel = api.fromServerLevel(targetPlayer.level());
        Position svcPos = api.createPosition(tx, ty, tz);
        LocationalAudioChannel channel = api.createLocationalAudioChannel(UUID.randomUUID(), svcLevel, svcPos);
        if (channel == null) {
            return false;
        }
        channel.setDistance(32.0f);

        short[] pcm = synthesizeTestTone(440.0, 1.5);
        OpusEncoder encoder = api.createEncoder();
        AudioPlayer audioPlayer = api.createAudioPlayer(channel, encoder, pcm);
        audioPlayer.setOnStopped(() -> {
            encoder.close();
            channel.flush();
        });
        audioPlayer.startPlaying();
        SigmaOptimisationMod.LOGGER.info(
                "[SigmaOptimisation] Dispatched spatial audio calibration tone at ({}, {}, {})",
                String.format("%.2f", tx),
                String.format("%.2f", ty),
                String.format("%.2f", tz)
        );
        return true;
    }

    private static short[] synthesizeTestTone(double frequencyHz, double durationSeconds) {
        int totalSamples = (int) Math.round(SAMPLE_RATE * durationSeconds);
        short[] samples = new short[totalSamples];
        int fadeSamples = (int) (SAMPLE_RATE * 0.015);
        for (int i = 0; i < totalSamples; i++) {
            double t = (double) i / SAMPLE_RATE;
            double env = 1.0;
            if (i < fadeSamples) {
                env = (double) i / fadeSamples;
            } else if (i > totalSamples - fadeSamples) {
                env = (double) (totalSamples - i) / fadeSamples;
            }
            double val = Math.sin(2.0 * Math.PI * frequencyHz * t) * TONE_AMPLITUDE_MINUS_12_DBFS * env;
            int clamped = (int) Math.round(Math.max(-32767.0, Math.min(32767.0, val)));
            samples[i] = (short) clamped;
        }
        return samples;
    }

    public record CapturedOpusFrame(
            UUID speakerUuid,
            long timestampNanos,
            double x,
            double y,
            double z,
            boolean whispering,
            byte[] opusData
    ) {
    }

    public record Stats(
            boolean apiReady,
            int queueDepth,
            long capturedPackets,
            long droppedPackets,
            long cancelledPackets,
            int mutedCount
    ) {
    }
}
