package com.sigma.optimisation.client.audio;

import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.JOrbisAudioStream;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.AudioFormat;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;

/**
 * Probes Minecraft's built-in C418 Mutation music asset via ResourceManager + JOrbisAudioStream
 * and applies lightweight client-side DSP (slowdown/tape-drift, soft-clip, 10-bit quantization,
 * and -6 dBFS brickwall limiter) without bundling any external audio files.
 */
public final class VanillaMutationProbe {
    public static final Identifier MUTATION_RESOURCE =
            Identifier.withDefaultNamespace("sounds/music/menu/mutation.ogg");

    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final double MAX_CLIP_SECONDS = 6.0;
    private static final double RELAUNCH_CLIP_SECONDS = 14.0;
    private static final double PITCH_SPEED_RATIO = 0.85;
    private static final double TAPE_BASE_SPEED_RATIO = 0.83;
    private static final double TAPE_DRIFT_DEPTH = 0.016;
    private static final double TAPE_DRIFT_HZ = 0.35;
    private static final double AUDIBLE_WINDOW_RMS_THRESHOLD = 0.05; // -26.0 dBFS
    private static final double MAX_SCAN_SECONDS = 75.0;
    private static final double TARGET_PRE_SAT_RMS = 0.28; // -11.1 dBFS before saturation & -6 dBFS ceiling
    private static final double MAX_MAKEUP_GAIN = 12.0; // +21.6 dB ceiling

    private VanillaMutationProbe() {
    }

    public static ProbeResult probeAndPlay(boolean playAudio) {
        Minecraft mc = Minecraft.getInstance();
        Optional<Resource> resourceOpt = mc.getResourceManager().getResource(MUTATION_RESOURCE);
        if (resourceOpt.isEmpty()) {
            LOGGER.warn("[SigmaOptimisation] Audio stream asset missing: {}", MUTATION_RESOURCE);
            return new ProbeResult(false, 0.0f, 0, 0, 0.0, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, "Resource not found");
        }

        try (InputStream is = resourceOpt.get().open();
             JOrbisAudioStream stream = new JOrbisAudioStream(is)) {
            AudioFormat fmt = stream.getFormat();
            ByteBuffer pcmBuf = stream.readAll();
            int decodedBytes = pcmBuf.remaining();
            int channels = Math.max(1, fmt.getChannels());
            float sampleRate = fmt.getSampleRate();

            short[] sourceSamples = readLittleEndianShorts(pcmBuf);
            CalibrationResult calibration = applyCalibrationDsp(sourceSamples, channels, sampleRate);
            short[] processed = calibration.samples();

            LOGGER.info(
                    "[SigmaOptimisation] Audio stream probe OK: rate={} Hz ch={} decodedBytes={} start={}s gain={}x processedSamples={} peak={} dBFS rms={} dBFS",
                    sampleRate,
                    channels,
                    decodedBytes,
                    String.format("%.1f", calibration.startSeconds()),
                    String.format("%.2f", calibration.makeupGain()),
                    processed.length,
                    String.format("%.2f", calibration.peakDbfs()),
                    String.format("%.2f", calibration.rmsDbfs())
            );

            if (playAudio && processed.length > 0) {
                float masterVol = mc.options.getSoundSourceVolume(SoundSource.MASTER);
                float playbackGain = masterVol <= 0.001f ? 0.0f : Math.max(0.55f, Math.min(1.0f, masterVol));
                short[] scaled = new short[processed.length];
                for (int i = 0; i < processed.length; i++) {
                    scaled[i] = ProceduralSawtoothSynth.brickwallLimit(processed[i] * playbackGain);
                }
                ProceduralSawtoothSynth.playPcmAsync(scaled, sampleRate, channels, "sigma-audio-probe");
            }

            return new ProbeResult(
                    true,
                    sampleRate,
                    channels,
                    decodedBytes,
                    calibration.startSeconds(),
                    calibration.peakDbfs(),
                    calibration.rmsDbfs(),
                    "OK"
            );
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Audio stream decode error: {}", ex.getMessage());
            return new ProbeResult(false, 0.0f, 0, 0, 0.0, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, ex.getMessage());
        }
    }

    public static void playRelaunchCalibrationAsync(
            Minecraft mc,
            Runnable onStarted,
            Runnable onFinished
    ) {
        if (mc == null) {
            if (onFinished != null) {
                onFinished.run();
            }
            return;
        }
        Thread worker = new Thread(() -> {
            boolean handedToPlayback = false;
            try {
                Optional<Resource> resourceOpt = mc.getResourceManager().getResource(MUTATION_RESOURCE);
                if (resourceOpt.isEmpty()) {
                    LOGGER.warn("[SigmaOptimisation] Audio calibration asset unavailable");
                    return;
                }
                try (InputStream is = resourceOpt.get().open();
                     JOrbisAudioStream stream = new JOrbisAudioStream(is)) {
                    AudioFormat fmt = stream.getFormat();
                    ByteBuffer pcmBuf = stream.readAll();
                    int channels = Math.max(1, fmt.getChannels());
                    float sampleRate = fmt.getSampleRate();

                    short[] sourceSamples = readLittleEndianShorts(pcmBuf);
                    CalibrationResult calibration = applyCalibrationDsp(
                            sourceSamples,
                            channels,
                            sampleRate,
                            RELAUNCH_CLIP_SECONDS,
                            true
                    );
                    short[] processed = calibration.samples();
                    if (processed.length == 0) {
                        return;
                    }

                    float masterVol = mc.options.getSoundSourceVolume(SoundSource.MASTER);
                    if (masterVol <= 0.001f) {
                        return;
                    }
                    float playbackGain = Math.max(0.55f, Math.min(1.0f, masterVol));
                    short[] scaled = new short[processed.length];
                    for (int i = 0; i < processed.length; i++) {
                        scaled[i] = ProceduralSawtoothSynth.brickwallLimit(processed[i] * playbackGain);
                    }

                    if (onStarted != null) {
                        onStarted.run();
                    }
                    LOGGER.info(
                            "[SigmaOptimisation] Running startup audio buffer calibration (start={}s peak={} dBFS)",
                            String.format("%.1f", calibration.startSeconds()),
                            String.format("%.2f", calibration.peakDbfs())
                    );
                    handedToPlayback = true;
                    ProceduralSawtoothSynth.playPcmAsync(
                            scaled,
                            sampleRate,
                            channels,
                            "sigma-relaunch-audio",
                            onFinished
                    );
                }
            } catch (Throwable t) {
                LOGGER.warn("[SigmaOptimisation] Startup audio calibration skipped: {}", t.getMessage());
            } finally {
                if (!handedToPlayback && onFinished != null) {
                    onFinished.run();
                }
            }
        }, "sigma-audio-relaunch-prep");
        worker.setDaemon(true);
        worker.start();
    }

    private static short[] readLittleEndianShorts(ByteBuffer buffer) {
        ByteBuffer dup = buffer.slice().order(ByteOrder.LITTLE_ENDIAN);
        int count = dup.remaining() / 2;
        short[] out = new short[count];
        for (int i = 0; i < count; i++) {
            out[i] = dup.getShort();
        }
        return out;
    }

    public static CalibrationResult applyCalibrationDsp(short[] input, int channels, float sampleRate) {
        return applyCalibrationDsp(input, channels, sampleRate, MAX_CLIP_SECONDS, false);
    }

    public static CalibrationResult applyCalibrationDsp(
            short[] input,
            int channels,
            float sampleRate,
            double maxClipSeconds,
            boolean applyTapeDrift
    ) {
        int chCount = Math.max(1, channels);
        if (input == null || input.length == 0 || sampleRate <= 0.0f || maxClipSeconds <= 0.0) {
            return new CalibrationResult(new short[0], 0.0, 1.0, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY);
        }
        int inputFrames = input.length / chCount;
        if (inputFrames <= 1) {
            return new CalibrationResult(new short[0], 0.0, 1.0, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY);
        }

        double maxSpeedBound = applyTapeDrift ? (TAPE_BASE_SPEED_RATIO + TAPE_DRIFT_DEPTH) : PITCH_SPEED_RATIO;
        int maxOutFrames = Math.min(
                (int) Math.round(sampleRate * maxClipSeconds),
                Math.max(1, (int) Math.floor((inputFrames - 1) / maxSpeedBound))
        );
        int sourceSpanFrames = Math.min(inputFrames, Math.max(1, (int) Math.ceil(maxOutFrames * maxSpeedBound)));
        int maxStartFrame = Math.max(0, Math.min(inputFrames - sourceSpanFrames, (int) Math.round(sampleRate * MAX_SCAN_SECONDS)));
        int stepFrames = Math.max(1, (int) Math.round(sampleRate));

        int bestStart = 0;
        int highestStart = 0;
        double highestRms = -1.0;
        boolean foundAudible = false;
        int onsetSpanFrames = Math.min(sourceSpanFrames, Math.max(1, (int) Math.round(sampleRate * 2.0)));
        double onsetThreshold = AUDIBLE_WINDOW_RMS_THRESHOLD * 0.70;

        for (int start = 0; start <= maxStartFrame; start += stepFrames) {
            double candSumSq = 0.0;
            int candCount = 0;
            double onsetSumSq = 0.0;
            int onsetCount = 0;
            int endFrame = Math.min(inputFrames, start + sourceSpanFrames);
            int onsetEndFrame = Math.min(endFrame, start + onsetSpanFrames);
            for (int f = start; f < endFrame; f += 4) {
                int base = f * chCount;
                boolean inOnset = f < onsetEndFrame;
                for (int ch = 0; ch < chCount; ch++) {
                    double n = input[base + ch] / 32767.0;
                    double sq = n * n;
                    candSumSq += sq;
                    candCount++;
                    if (inOnset) {
                        onsetSumSq += sq;
                        onsetCount++;
                    }
                }
            }
            double candRms = candCount > 0 ? Math.sqrt(candSumSq / candCount) : 0.0;
            double onsetRms = onsetCount > 0 ? Math.sqrt(onsetSumSq / onsetCount) : 0.0;
            if (candRms > highestRms) {
                highestRms = candRms;
                highestStart = start;
            }
            if (candRms >= AUDIBLE_WINDOW_RMS_THRESHOLD && onsetRms >= onsetThreshold) {
                bestStart = start;
                foundAudible = true;
                break;
            }
        }
        if (!foundAudible) {
            bestStart = highestStart;
        }

        int windowEnd = Math.min(inputFrames, bestStart + sourceSpanFrames);
        double srcPeak = 0.0;
        double srcSumSq = 0.0;
        int srcCount = 0;
        for (int f = bestStart; f < windowEnd; f++) {
            int base = f * chCount;
            for (int ch = 0; ch < chCount; ch++) {
                double n = input[base + ch] / 32767.0;
                double abs = Math.abs(n);
                if (abs > srcPeak) {
                    srcPeak = abs;
                }
                srcSumSq += n * n;
                srcCount++;
            }
        }
        double srcRms = srcCount > 0 ? Math.sqrt(srcSumSq / srcCount) : 0.0;
        double inputGain = srcPeak < 1e-5
                ? 1.0
                : Math.min(MAX_MAKEUP_GAIN, Math.max(1.0, TARGET_PRE_SAT_RMS / Math.max(srcRms, 1e-4)));

        short[] out = new short[maxOutFrames * chCount];
        int fadeInFrames = applyTapeDrift && maxClipSeconds >= 8.0
                ? Math.max(1, (int) (sampleRate * 0.25))
                : Math.max(1, (int) (sampleRate * 0.06));
        int fadeOutFrames = applyTapeDrift && maxClipSeconds >= 8.0
                ? Math.max(1, (int) (sampleRate * 1.20))
                : Math.max(1, (int) (sampleRate * 0.06));

        double srcPos = bestStart;
        for (int frame = 0; frame < maxOutFrames; frame++) {
            int idx0 = Math.min(inputFrames - 1, (int) srcPos);
            int idx1 = Math.min(inputFrames - 1, idx0 + 1);
            double frac = Math.max(0.0, srcPos - idx0);

            double env = 1.0;
            if (frame < fadeInFrames) {
                env = (double) frame / fadeInFrames;
            } else if (frame > maxOutFrames - fadeOutFrames) {
                env = Math.max(0.0, (double) (maxOutFrames - frame) / fadeOutFrames);
            }

            for (int ch = 0; ch < chCount; ch++) {
                double s0 = input[idx0 * chCount + ch] / 32767.0;
                double s1 = input[idx1 * chCount + ch] / 32767.0;
                double interp = s0 + (s1 - s0) * frac;

                // Makeup drive + soft saturation + 10-bit quantization + -6 dBFS brickwall limit
                double driven = interp * inputGain;
                double saturated = Math.tanh(driven * 1.45);
                double quantized = Math.round(saturated * 512.0) / 512.0;
                double limited = quantized * env * ProceduralSawtoothSynth.MAX_LINEAR_AMPLITUDE;
                out[frame * chCount + ch] = ProceduralSawtoothSynth.brickwallLimit(limited * 32767.0);
            }

            if (applyTapeDrift) {
                double tSec = frame / (double) sampleRate;
                double speedRatio = TAPE_BASE_SPEED_RATIO + TAPE_DRIFT_DEPTH * Math.sin(2.0 * Math.PI * TAPE_DRIFT_HZ * tSec);
                srcPos += speedRatio;
            } else {
                srcPos += PITCH_SPEED_RATIO;
            }
        }

        double peakDbfs = ProceduralSawtoothSynth.measurePeakDbfs(out);
        double rmsDbfs = ProceduralSawtoothSynth.measureRmsDbfs(out);
        return new CalibrationResult(out, bestStart / (double) sampleRate, inputGain, peakDbfs, rmsDbfs);
    }

    public record CalibrationResult(
            short[] samples,
            double startSeconds,
            double makeupGain,
            double peakDbfs,
            double rmsDbfs
    ) {
    }

    public record ProbeResult(
            boolean found,
            float sampleRate,
            int channels,
            int decodedBytes,
            double startSeconds,
            double peakDbfs,
            double rmsDbfs,
            String detail
    ) {
    }
}
