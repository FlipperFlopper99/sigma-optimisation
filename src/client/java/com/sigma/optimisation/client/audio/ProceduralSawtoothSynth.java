package com.sigma.optimisation.client.audio;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java procedural audio buffer synthesizer with a strict -6.0 dBFS
 * brickwall ceiling limiter for calibration and sting synthesis.
 */
public final class ProceduralSawtoothSynth {
    public static final int SAMPLE_RATE = 48_000;
    public static final double MAX_LINEAR_AMPLITUDE = Math.pow(10.0, -6.0 / 20.0); // 0.5011872336272722
    public static final short MAX_PCM_SAMPLE = (short) Math.floor(MAX_LINEAR_AMPLITUDE * 32767.0); // 16422

    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");

    private ProceduralSawtoothSynth() {
    }

    /**
     * Generates a dual-oscillator swept sawtooth buffer (16-bit signed mono PCM @ 48 kHz)
     * strictly brickwall-limited to <= -6.0 dBFS regardless of gainScale.
     */
    public static short[] generateSweptSawtooth(
            double startHz,
            double endHz,
            double durationSeconds,
            float gainScale
    ) {
        if (durationSeconds <= 0.0) {
            return new short[0];
        }
        float clampedGain = Math.max(0.0f, Math.min(1.0f, gainScale));
        int totalSamples = (int) Math.round(SAMPLE_RATE * durationSeconds);
        short[] samples = new short[totalSamples];

        int envSamples = Math.max(1, (int) (SAMPLE_RATE * 0.008)); // 8 ms anti-click attack/release
        double phaseA = 0.0;
        double phaseB = 0.0;

        for (int i = 0; i < totalSamples; i++) {
            double progress = totalSamples > 1 ? (double) i / (totalSamples - 1) : 0.0;
            double freq = startHz + (endHz - startHz) * progress;
            phaseA += freq / SAMPLE_RATE;
            phaseB += (freq * 1.007) / SAMPLE_RATE; // slight detune for harmonic density
            phaseA -= Math.floor(phaseA);
            phaseB -= Math.floor(phaseB);

            double sawA = 2.0 * phaseA - 1.0;
            double sawB = 2.0 * phaseB - 1.0;
            double raw = 0.55 * sawA + 0.45 * sawB;

            double env = 1.0;
            if (i < envSamples) {
                env = (double) i / envSamples;
            } else if (i > totalSamples - envSamples) {
                env = (double) (totalSamples - i) / envSamples;
            }

            double scaled = raw * env * MAX_LINEAR_AMPLITUDE * clampedGain;
            samples[i] = brickwallLimit(scaled * 32767.0);
        }
        return samples;
    }

    public static short brickwallLimit(double sampleValue) {
        long rounded = Math.round(sampleValue);
        if (rounded > MAX_PCM_SAMPLE) {
            return MAX_PCM_SAMPLE;
        }
        if (rounded < -MAX_PCM_SAMPLE) {
            return (short) -MAX_PCM_SAMPLE;
        }
        return (short) rounded;
    }

    public static double measurePeakDbfs(short[] samples) {
        int maxAbs = 0;
        for (short s : samples) {
            int abs = s == Short.MIN_VALUE ? 32767 : Math.abs((int) s);
            if (abs > maxAbs) {
                maxAbs = abs;
            }
        }
        if (maxAbs == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        return 20.0 * Math.log10(maxAbs / 32767.0);
    }

    public static double measureRmsDbfs(short[] samples) {
        if (samples == null || samples.length == 0) {
            return Double.NEGATIVE_INFINITY;
        }
        double sumSq = 0.0;
        for (short s : samples) {
            double norm = s / 32767.0;
            sumSq += norm * norm;
        }
        double rms = Math.sqrt(sumSq / samples.length);
        if (rms <= 0.0) {
            return Double.NEGATIVE_INFINITY;
        }
        return 20.0 * Math.log10(rms);
    }

    public static byte[] toLittleEndianBytes(short[] samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }
        return buf.array();
    }

    public static void playPcmAsync(short[] samples, float sampleRate, int channels, String threadName) {
        if (samples == null || samples.length == 0) {
            return;
        }
        byte[] pcmBytes = toLittleEndianBytes(samples);
        Thread worker = new Thread(() -> {
            AudioFormat format = new AudioFormat(sampleRate, 16, channels, true, false);
            DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
            if (!AudioSystem.isLineSupported(info)) {
                LOGGER.warn("[SigmaOptimisation] Audio line format unsupported ({} Hz, {} ch)", sampleRate, channels);
                return;
            }
            try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
                line.open(format);
                line.start();
                int offset = 0;
                int chunk = 4096;
                while (offset < pcmBytes.length) {
                    int toWrite = Math.min(chunk, pcmBytes.length - offset);
                    offset += line.write(pcmBytes, offset, toWrite);
                }
                line.drain();
                line.stop();
            } catch (LineUnavailableException | IllegalArgumentException ex) {
                LOGGER.warn("[SigmaOptimisation] Audio buffer playback skipped: {}", ex.getMessage());
            }
        }, threadName);
        worker.setDaemon(true);
        worker.start();
    }
}
