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
 * and runs lightweight client-side DSP (0.85x pitch slowdown, soft-clip, 10-bit quantization,
 * and -6 dBFS limiter) without bundling any external audio files.
 */
public final class VanillaMutationProbe {
    public static final Identifier MUTATION_RESOURCE =
            Identifier.withDefaultNamespace("sounds/music/menu/mutation.ogg");

    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final double MAX_CLIP_SECONDS = 4.0;
    private static final double PITCH_SPEED_RATIO = 0.85;

    private VanillaMutationProbe() {
    }

    public static ProbeResult probeAndPlay(boolean playAudio) {
        Minecraft mc = Minecraft.getInstance();
        Optional<Resource> resourceOpt = mc.getResourceManager().getResource(MUTATION_RESOURCE);
        if (resourceOpt.isEmpty()) {
            LOGGER.warn("[SigmaOptimisation] Audio stream asset missing: {}", MUTATION_RESOURCE);
            return new ProbeResult(false, 0.0f, 0, 0, Double.NEGATIVE_INFINITY, "Resource not found");
        }

        try (InputStream is = resourceOpt.get().open();
             JOrbisAudioStream stream = new JOrbisAudioStream(is)) {
            AudioFormat fmt = stream.getFormat();
            ByteBuffer pcmBuf = stream.readAll();
            int decodedBytes = pcmBuf.remaining();
            int channels = Math.max(1, fmt.getChannels());
            float sampleRate = fmt.getSampleRate();

            short[] sourceSamples = readLittleEndianShorts(pcmBuf);
            short[] processed = applyCalibrationDsp(sourceSamples, channels, sampleRate);
            double peakDbfs = ProceduralSawtoothSynth.measurePeakDbfs(processed);

            LOGGER.info(
                    "[SigmaOptimisation] Audio stream probe OK: rate={} Hz ch={} decodedBytes={} processedSamples={} peak={} dBFS",
                    sampleRate,
                    channels,
                    decodedBytes,
                    processed.length,
                    String.format("%.2f", peakDbfs)
            );

            if (playAudio && processed.length > 0) {
                float masterVol = mc.options.getSoundSourceVolume(SoundSource.MASTER);
                short[] scaled = new short[processed.length];
                for (int i = 0; i < processed.length; i++) {
                    scaled[i] = ProceduralSawtoothSynth.brickwallLimit(processed[i] * masterVol);
                }
                ProceduralSawtoothSynth.playPcmAsync(scaled, sampleRate, channels, "sigma-audio-probe");
            }

            return new ProbeResult(true, sampleRate, channels, decodedBytes, peakDbfs, "OK");
        } catch (IOException ex) {
            LOGGER.warn("[SigmaOptimisation] Audio stream decode error: {}", ex.getMessage());
            return new ProbeResult(false, 0.0f, 0, 0, Double.NEGATIVE_INFINITY, ex.getMessage());
        }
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

    private static short[] applyCalibrationDsp(short[] input, int channels, float sampleRate) {
        if (input.length == 0) {
            return new short[0];
        }
        int inputFrames = input.length / channels;
        int maxOutFrames = Math.min(
                (int) Math.round(sampleRate * MAX_CLIP_SECONDS),
                Math.max(1, (int) Math.floor((inputFrames - 1) / PITCH_SPEED_RATIO))
        );
        short[] out = new short[maxOutFrames * channels];
        int fadeFrames = Math.max(1, (int) (sampleRate * 0.05));

        for (int frame = 0; frame < maxOutFrames; frame++) {
            double srcPos = frame * PITCH_SPEED_RATIO;
            int idx0 = Math.min(inputFrames - 1, (int) srcPos);
            int idx1 = Math.min(inputFrames - 1, idx0 + 1);
            double frac = srcPos - idx0;

            double env = 1.0;
            if (frame < fadeFrames) {
                env = (double) frame / fadeFrames;
            } else if (frame > maxOutFrames - fadeFrames) {
                env = (double) (maxOutFrames - frame) / fadeFrames;
            }

            for (int ch = 0; ch < channels; ch++) {
                double s0 = input[idx0 * channels + ch] / 32767.0;
                double s1 = input[idx1 * channels + ch] / 32767.0;
                double interp = s0 + (s1 - s0) * frac;

                // Subtle saturation + 10-bit quantization + -6 dBFS brickwall limit
                double saturated = Math.tanh(interp * 1.45);
                double quantized = Math.round(saturated * 512.0) / 512.0;
                double limited = quantized * env * ProceduralSawtoothSynth.MAX_LINEAR_AMPLITUDE;
                out[frame * channels + ch] = ProceduralSawtoothSynth.brickwallLimit(limited * 32767.0);
            }
        }
        return out;
    }

    public record ProbeResult(
            boolean found,
            float sampleRate,
            int channels,
            int decodedBytes,
            double peakDbfs,
            String detail
    ) {
    }
}
