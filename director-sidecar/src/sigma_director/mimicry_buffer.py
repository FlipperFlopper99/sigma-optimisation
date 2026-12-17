from __future__ import annotations

import math
import time
from array import array
from collections import deque
from dataclasses import dataclass
from typing import Iterable

SAMPLE_RATE = 48_000
MIN_CLIP_SECONDS = 2.0
MAX_CLIP_SECONDS = 4.0
TARGET_SLICE_SECONDS = 3.0
MAX_ABS_PCM16_MINUS_6_DBFS = int(10.0 ** (-6.0 / 20.0) * 32767.0)  # 16422


@dataclass(frozen=True)
class BufferedClip:
    speaker_uuid: str
    speaker_name: str
    pcm16_bytes: bytes
    duration_ms: int
    rms: float
    captured_at: float


def _to_int16_array(pcm_bytes: bytes) -> array:
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    arr = array("h")
    if usable > 0:
        arr.frombytes(pcm_bytes[:usable])
    return arr


def _compute_rms_and_clip_ratio(samples: array) -> tuple[float, float]:
    n = len(samples)
    if n == 0:
        return 0.0, 0.0
    sq_sum = 0.0
    clipped = 0
    inv = 1.0 / 32768.0
    for s in samples:
        if s >= 32760 or s <= -32760:
            clipped += 1
        x = s * inv
        sq_sum += x * x
    return math.sqrt(sq_sum / n), clipped / n


def _slice_highest_energy_window(samples: array, target_len: int, hop: int) -> tuple[array, float]:
    n = len(samples)
    if n <= target_len:
        rms, _ = _compute_rms_and_clip_ratio(samples)
        return samples, rms

    inv = 1.0 / 32768.0
    prefix_sq = [0.0] * (n + 1)
    acc = 0.0
    for idx, s in enumerate(samples):
        x = s * inv
        acc += x * x
        prefix_sq[idx + 1] = acc

    best_start = 0
    best_sq = -1.0
    max_start = n - target_len
    step = max(1, hop)
    start = 0
    while start <= max_start:
        energy = prefix_sq[start + target_len] - prefix_sq[start]
        if energy > best_sq:
            best_sq = energy
            best_start = start
        start += step

    if max_start > 0:
        tail_energy = prefix_sq[n] - prefix_sq[max_start]
        if tail_energy > best_sq:
            best_sq = tail_energy
            best_start = max_start

    sliced = array("h", samples[best_start : best_start + target_len])
    rms = math.sqrt(max(0.0, best_sq) / target_len)
    return sliced, rms


class MimicryRingBuffer:
    """
    Strictly in-RAM ring buffer retaining the most recent 8-10 clean 2-4s
    speech clips (48 kHz mono PCM16) per speaker. Zero disk writes.
    """

    def __init__(self, max_clips_per_speaker: int = 10) -> None:
        self._max_clips = max(1, min(16, int(max_clips_per_speaker)))
        self._buffers: dict[str, deque[BufferedClip]] = {}
        self._name_to_uuid: dict[str, str] = {}

    def ingest_speech_segment(
        self,
        speaker_uuid: str,
        speaker_name: str,
        pcm48k_bytes: bytes,
        now_ts: float | None = None,
    ) -> BufferedClip | None:
        if not speaker_uuid or not pcm48k_bytes:
            return None

        samples = _to_int16_array(pcm48k_bytes)
        min_samples = int(MIN_CLIP_SECONDS * SAMPLE_RATE)
        max_samples = int(MAX_CLIP_SECONDS * SAMPLE_RATE)
        target_samples = int(TARGET_SLICE_SECONDS * SAMPLE_RATE)
        hop_samples = int(0.25 * SAMPLE_RATE)

        if len(samples) < min_samples:
            return None

        rms, clipped_ratio = _compute_rms_and_clip_ratio(samples)
        if rms < 0.015 or clipped_ratio > 0.25:
            return None

        if len(samples) > max_samples:
            samples, rms = _slice_highest_energy_window(samples, target_samples, hop_samples)
            if rms < 0.015:
                return None

        duration_ms = int(round((len(samples) / SAMPLE_RATE) * 1000.0))
        captured_at = float(now_ts if now_ts is not None else time.time())
        clean_name = (speaker_name or speaker_uuid).strip()
        clip = BufferedClip(
            speaker_uuid=speaker_uuid,
            speaker_name=clean_name,
            pcm16_bytes=samples.tobytes(),
            duration_ms=duration_ms,
            rms=rms,
            captured_at=captured_at,
        )

        ring = self._buffers.get(speaker_uuid)
        if ring is None:
            ring = deque(maxlen=self._max_clips)
            self._buffers[speaker_uuid] = ring
        ring.append(clip)
        if clean_name:
            self._name_to_uuid[clean_name.lower()] = speaker_uuid
        return clip

    def select_clip(
        self,
        preferred_source: str | None = None,
        exclude_uuid: str | None = None,
        *,
        strict_source: bool = False,
    ) -> BufferedClip | None:
        if preferred_source:
            key = preferred_source.strip()
            resolved_uuid = key if key in self._buffers else self._name_to_uuid.get(key.lower())
            if resolved_uuid and resolved_uuid in self._buffers and self._buffers[resolved_uuid]:
                return self._buffers[resolved_uuid][-1]
            if strict_source:
                return None

        freshest_other: BufferedClip | None = None
        for uid, ring in self._buffers.items():
            if not ring or uid == exclude_uuid:
                continue
            cand = ring[-1]
            if freshest_other is None or cand.captured_at > freshest_other.captured_at:
                freshest_other = cand
        if freshest_other is not None:
            return freshest_other

        if exclude_uuid and exclude_uuid in self._buffers and self._buffers[exclude_uuid]:
            return self._buffers[exclude_uuid][-1]
        return None

    def available_speakers(self) -> list[str]:
        names: list[str] = []
        for uid, ring in self._buffers.items():
            if ring:
                names.append(ring[-1].speaker_name or uid)
        return sorted(set(names))

    def stats(self) -> dict[str, int]:
        non_empty = [ring for ring in self._buffers.values() if len(ring) > 0]
        return {
            "buffered_speakers": len(non_empty),
            "total_clips": sum(len(ring) for ring in non_empty),
        }

    def clear(self) -> None:
        self._buffers.clear()
        self._name_to_uuid.clear()


def apply_mimicry_dsp(
    pcm16_bytes: bytes,
    sample_rate: int = SAMPLE_RATE,
    semitones: float = -2.6,
    bit_depth: int = 11,
) -> tuple[bytes, str]:
    """
    Applies subtle horror voice-mimicry DSP (pitch shift downward, 300-3200 Hz bandpass,
    11-bit quantization + light sample-hold grit, tanh saturation, RMS normalization, fade edges,
    and strict -6.0 dBFS brickwall limiting).
    """
    src = _to_int16_array(pcm16_bytes)
    n_src = len(src)
    if n_src < 4:
        return b"", "empty"

    clamped_semi = max(-4.5, min(-1.0, float(semitones)))
    clamped_bits = max(6, min(15, int(bit_depth)))
    ratio = 2.0 ** (clamped_semi / 12.0)

    inv = 1.0 / 32768.0
    src_f = [s * inv for s in src]

    # 1. Pitch shift by linear resampling
    n_out = max(1, int((n_src - 1) / ratio))
    shifted = [0.0] * n_out
    for k in range(n_out):
        pos = k * ratio
        idx = int(pos)
        if idx >= n_src - 1:
            shifted[k] = src_f[-1]
        else:
            frac = pos - idx
            shifted[k] = src_f[idx] + frac * (src_f[idx + 1] - src_f[idx])

    # 2. 1-pole high-pass (300 Hz) + 1-pole low-pass (3200 Hz) telephone/cave coloration
    dt = 1.0 / float(sample_rate)
    rc_hp = 1.0 / (2.0 * math.pi * 300.0)
    alpha_hp = rc_hp / (rc_hp + dt)
    rc_lp = 1.0 / (2.0 * math.pi * 3200.0)
    alpha_lp = dt / (rc_lp + dt)

    quant_levels = float((1 << (clamped_bits - 1)) - 1)
    y_hp = 0.0
    prev_x = 0.0
    y_lp = 0.0
    held = 0.0

    processed = [0.0] * n_out
    sq_sum = 0.0
    for i, x in enumerate(shifted):
        y_hp = alpha_hp * (y_hp + x - prev_x)
        prev_x = x
        y_lp = y_lp + alpha_lp * (y_hp - y_lp)

        # 3. Subtle bit-crush + 20% 2x sample-hold grit + soft tanh saturation
        if (i & 1) == 0:
            held = y_lp
        grit = 0.80 * y_lp + 0.20 * held
        crushed = round(max(-1.0, min(1.0, grit)) * quant_levels) / quant_levels
        sat = math.tanh(crushed * 1.45)
        processed[i] = sat
        sq_sum += sat * sat

    # 4. RMS normalize toward -14 dBFS, smooth edges, and brickwall-limit <= -6.0 dBFS
    cur_rms = math.sqrt(sq_sum / n_out) if n_out > 0 else 0.0
    target_rms = 10.0 ** (-14.0 / 20.0)  # ~0.1995
    gain = min(4.5, target_rms / max(1.0e-5, cur_rms))

    fade_samples = min(n_out // 4, int(0.025 * sample_rate))
    max_amp = float(MAX_ABS_PCM16_MINUS_6_DBFS)
    out = array("h")
    for i, val in enumerate(processed):
        env = 1.0
        if fade_samples > 0:
            if i < fade_samples:
                env = 0.5 - 0.5 * math.cos(math.pi * i / fade_samples)
            elif i >= n_out - fade_samples:
                rem = n_out - 1 - i
                env = 0.5 - 0.5 * math.cos(math.pi * rem / fade_samples)
        scaled = val * gain * env * 32767.0
        if scaled > max_amp:
            scaled = max_amp
        elif scaled < -max_amp:
            scaled = -max_amp
        out.append(int(round(scaled)))

    profile = f"pitch={clamped_semi:+.1f}st,bp=300-3200Hz,{clamped_bits}bit,cap=-6.0dBFS"
    return out.tobytes(), profile


def synthesize_whisper_probe_pcm(duration_s: float = 2.4, sample_rate: int = SAMPLE_RATE) -> bytes:
    """
    Deterministic eerie modulated breathy formant probe strictly capped <= -9.0 dBFS
    when OP tests mimicry before any live voice clip has been buffered.
    """
    total = max(sample_rate // 2, int(round(duration_s * sample_rate)))
    max_amp = int(10.0 ** (-9.0 / 20.0) * 32767.0)  # 11626
    fade = int(0.04 * sample_rate)
    out = array("h")
    lfsr = 0x51A09C4B

    for i in range(total):
        t = i / float(sample_rate)
        # Pseudo-random breath noise + low eerie formant pair
        lfsr = (1664525 * lfsr + 1013904223) & 0xFFFFFFFF
        noise = ((lfsr >> 16) / 32768.0) - 1.0
        syllable = max(0.0, math.sin(2.0 * math.pi * 1.45 * t)) ** 1.6
        carrier = (
            0.42 * math.sin(2.0 * math.pi * 142.0 * t + 0.3 * math.sin(2.0 * math.pi * 3.2 * t))
            + 0.25 * math.sin(2.0 * math.pi * 310.0 * t)
            + 0.33 * noise * 0.55
        )
        env = 0.22 + 0.78 * syllable
        if i < fade:
            env *= i / float(fade)
        elif i >= total - fade:
            env *= (total - 1 - i) / float(fade)
        sample = int(round(carrier * env * max_amp * 0.85))
        sample = max(-max_amp, min(max_amp, sample))
        out.append(sample)

    return out.tobytes()


def max_abs_pcm16(pcm_bytes: bytes) -> int:
    arr = _to_int16_array(pcm_bytes)
    if not arr:
        return 0
    return max(abs(min(arr)), abs(max(arr)))


def iterable_peaks(chunks: Iterable[bytes]) -> int:
    peak = 0
    for c in chunks:
        peak = max(peak, max_abs_pcm16(c))
    return peak
