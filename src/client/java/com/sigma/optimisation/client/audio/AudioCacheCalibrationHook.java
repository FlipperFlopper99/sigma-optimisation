package com.sigma.optimisation.client.audio;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32;

/**
 * Manages the opaque binary calibration flag (.minecraft/config/sigma_optimisation_cache.bin)
 * written prior to forced client exit and consumed exactly once on next TitleScreen launch
 * to trigger distorted Mutation playback while suppressing vanilla menu music.
 */
public final class AudioCacheCalibrationHook {
    public static final String CACHE_FILE_NAME = "sigma_optimisation_cache.bin";
    public static final int FLAG_SIZE_BYTES = 24;

    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final int MAGIC = 0x53474331; // "SGC1"
    private static final byte VERSION = 1;
    private static final byte FLAG_ARMED = 0x01;

    private static volatile boolean pendingRelaunchPlayback = false;
    private static volatile boolean playbackActive = false;

    private AudioCacheCalibrationHook() {
    }

    public static synchronized boolean writeArmedFlag(Path cacheFile) {
        if (cacheFile == null) {
            return false;
        }
        try {
            Path parent = cacheFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            byte[] payload = encodeFlagPayload(System.currentTimeMillis());
            Path tmp = cacheFile.resolveSibling(cacheFile.getFileName().toString() + ".tmp");
            Files.write(tmp, payload);
            try {
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed writing audio cache flag: {}", ex.getMessage());
            return false;
        }
    }

    public static boolean isArmedFlagValid(Path cacheFile) {
        if (cacheFile == null || !Files.isRegularFile(cacheFile)) {
            return false;
        }
        try {
            byte[] raw = Files.readAllBytes(cacheFile);
            if (raw.length != FLAG_SIZE_BYTES) {
                return false;
            }
            ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
            int magic = buf.getInt();
            byte version = buf.get();
            byte flags = buf.get();
            buf.getShort(); // reserved
            buf.getLong(); // epochMs
            int storedCrc = buf.getInt();
            if (magic != MAGIC || version != VERSION || (flags & FLAG_ARMED) == 0) {
                return false;
            }
            CRC32 crc = new CRC32();
            crc.update(raw, 0, 16);
            return (int) crc.getValue() == storedCrc;
        } catch (IOException ex) {
            return false;
        }
    }

    public static synchronized boolean consumeArmedFlag(Path cacheFile) {
        boolean valid = isArmedFlagValid(cacheFile);
        if (!valid) {
            return false;
        }
        try {
            Files.deleteIfExists(cacheFile);
            return true;
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Failed deleting consumed audio cache flag: {}", ex.getMessage());
            return false;
        }
    }

    public static synchronized void onClientInit(Path cacheFile) {
        pendingRelaunchPlayback = isArmedFlagValid(cacheFile);
        playbackActive = false;
        if (pendingRelaunchPlayback) {
            LOGGER.info("[SigmaOptimisation] Pending startup audio calibration armed");
        }
    }

    public static void onClientTick(Minecraft client, Path cacheFile) {
        if (client == null) {
            return;
        }
        if (client.level != null && playbackActive) {
            cancelActivePlayback();
            return;
        }
        if (playbackActive && client.level == null) {
            client.getMusicManager().stopPlaying();
            client.getSoundManager().stop(null, SoundSource.MUSIC);
        }
        boolean overlayCleared = client.gui.overlay() == null;
        boolean onTitleScreen = client.gui.screen() instanceof TitleScreen;
        tryTriggerRelaunch(overlayCleared, onTitleScreen, cacheFile, () -> startRelaunchPlayback(client));
    }

    public static synchronized boolean tryTriggerRelaunch(
            boolean overlayCleared,
            boolean onTitleScreen,
            Path cacheFile,
            Runnable playbackStarter
    ) {
        if (!pendingRelaunchPlayback || !overlayCleared || !onTitleScreen) {
            return false;
        }
        if (!consumeArmedFlag(cacheFile)) {
            pendingRelaunchPlayback = false;
            return false;
        }
        pendingRelaunchPlayback = false;
        playbackActive = true;
        if (playbackStarter != null) {
            playbackStarter.run();
        }
        return true;
    }

    private static void startRelaunchPlayback(Minecraft client) {
        client.getMusicManager().stopPlaying();
        client.getSoundManager().stop(null, SoundSource.MUSIC);
        VanillaMutationProbe.playRelaunchCalibrationAsync(
                client,
                () -> playbackActive = true,
                () -> playbackActive = false
        );
    }

    public static synchronized void cancelActivePlayback() {
        pendingRelaunchPlayback = false;
        playbackActive = false;
        ProceduralSawtoothSynth.stopAllActivePlayback();
    }

    public static boolean isPendingRelaunchPlayback() {
        return pendingRelaunchPlayback;
    }

    public static boolean isPlaybackActive() {
        return playbackActive;
    }

    public static synchronized void resetForTest() {
        pendingRelaunchPlayback = false;
        playbackActive = false;
    }

    private static byte[] encodeFlagPayload(long epochMs) {
        byte[] raw = new byte[FLAG_SIZE_BYTES];
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(MAGIC);
        buf.put(VERSION);
        buf.put(FLAG_ARMED);
        buf.putShort((short) 0);
        buf.putLong(epochMs);

        CRC32 crc = new CRC32();
        crc.update(raw, 0, 16);
        buf.putInt((int) crc.getValue());
        buf.putInt(0);
        return raw;
    }
}
