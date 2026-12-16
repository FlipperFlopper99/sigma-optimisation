from __future__ import annotations

import argparse
import math
import re
import struct
import subprocess
import sys
import tempfile
import time
import wave
from pathlib import Path
from typing import Any

DEFAULT_TARGET_PHRASES = [
    "dank sheep",
    "herobrine",
    "say my name",
    "not real",
]


def resample_pcm16_48k_to_16k(pcm_bytes: bytes) -> list[float]:
    """
    Decimate 48 kHz signed 16-bit mono PCM bytes to 16 kHz normalized float32 [-1.0, 1.0]
    using a 3-sample anti-aliasing box average. Zero external dependencies.
    """
    usable_bytes = len(pcm_bytes) - (len(pcm_bytes) % 2)
    sample_count = usable_bytes // 2
    if sample_count < 3:
        return []

    samples = struct.unpack(f"<{sample_count}h", pcm_bytes[:usable_bytes])
    out_len = sample_count // 3
    out: list[float] = []
    inv_scale = 1.0 / (3.0 * 32768.0)

    for i in range(out_len):
        base = i * 3
        val = (samples[base] + samples[base + 1] + samples[base + 2]) * inv_scale
        if val > 1.0:
            val = 1.0
        elif val < -1.0:
            val = -1.0
        out.append(val)
    return out


def normalize_transcript(text: str) -> str:
    cleaned = re.sub(r"[^a-z0-9\s]", " ", text.lower())
    return re.sub(r"\s+", " ", cleaned).strip()


def _consonant_skeleton(word: str) -> str:
    if len(word) <= 2:
        return word
    return word[0] + re.sub(r"[aeiouyh]", "", word[1:])


def _levenshtein(a: str, b: str) -> int:
    if a == b:
        return 0
    if len(a) < len(b):
        a, b = b, a
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, start=1):
        curr = [i]
        for j, cb in enumerate(b, start=1):
            cost = 0 if ca == cb else 1
            curr.append(min(curr[-1] + 1, prev[j] + 1, prev[j - 1] + cost))
        prev = curr
    return prev[-1]


def _words_phonetically_close(heard: str, target: str) -> bool:
    if heard == target:
        return True
    if not heard or not target:
        return False
    if len(target) >= 4 and heard[0] == target[0]:
        if _consonant_skeleton(heard) == _consonant_skeleton(target):
            return True
    if len(target) >= 5 and heard[0] == target[0]:
        if _levenshtein(heard, target) <= 1:
            return True
    return False


def phonetic_match(text: str, phrase: str) -> bool:
    norm_text = normalize_transcript(text)
    norm_phrase = normalize_transcript(phrase)
    if not norm_text or not norm_phrase:
        return False

    if norm_phrase in norm_text:
        return True

    text_words = norm_text.split()
    phrase_words = norm_phrase.split()
    joined_phrase = "".join(phrase_words)

    # Check concatenated multi-word tokens (e.g. "hero brine" <-> "herobrine")
    for w in text_words:
        if _words_phonetically_close(w, joined_phrase):
            return True

    if len(phrase_words) == 1:
        for i in range(len(text_words) - 1):
            if _words_phonetically_close(text_words[i] + text_words[i + 1], joined_phrase):
                return True
        return False

    n = len(phrase_words)
    if len(text_words) < n:
        return False
    for start in range(len(text_words) - n + 1):
        window = text_words[start : start + n]
        if all(_words_phonetically_close(hw, tw) for hw, tw in zip(window, phrase_words)):
            return True
    return False


def evaluate_phonetic_gate(
    text: str,
    avg_logprob: float,
    no_speech_prob: float,
    target_phrases: list[str],
    min_logprob: float = -0.8,
    max_no_speech: float = 0.5,
) -> dict[str, Any]:
    norm = normalize_transcript(text)
    confidence_ok = (avg_logprob >= min_logprob) and (no_speech_prob <= max_no_speech)
    matched = [p for p in target_phrases if phonetic_match(norm, p)]

    if not confidence_ok:
        reason = f"rejected_low_confidence (avg_logprob={avg_logprob:.2f}, no_speech_prob={no_speech_prob:.2f})"
    elif not matched:
        reason = "rejected_no_phrase_match"
    else:
        reason = "accepted"

    return {
        "passed": confidence_ok and len(matched) > 0,
        "confidence_ok": confidence_ok,
        "matched_phrases": matched,
        "normalized_text": norm,
        "reason": reason,
    }


def generate_synthetic_speech_wav(path: Path, duration_s: float = 2.0, sample_rate: int = 48_000) -> Path:
    total = int(duration_s * sample_rate)
    frames = bytearray()
    for i in range(total):
        t = i / sample_rate
        # 250ms leading silence -> 1.2s multi-formant modulated carrier -> trailing silence
        if 0.25 <= t <= 1.45:
            env = 0.5 + 0.5 * math.sin(2.0 * math.pi * 4.0 * (t - 0.25))
            sig = (
                0.45 * math.sin(2.0 * math.pi * 165.0 * t)
                + 0.30 * math.sin(2.0 * math.pi * 520.0 * t)
                + 0.15 * math.sin(2.0 * math.pi * 1350.0 * t)
            ) * env * 0.45
        else:
            sig = 0.0
        sample = max(-32767, min(32767, int(round(sig * 32767.0))))
        frames.extend(struct.pack("<h", sample))

    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(bytes(frames))
    return path


def _load_wav_48k_or_16k(path: Path) -> list[float]:
    with wave.open(str(path), "rb") as wf:
        channels = wf.getnchannels()
        width = wf.getsampwidth()
        rate = wf.getframerate()
        raw = wf.readframes(wf.getnframes())
    if width != 2:
        raise ValueError(f"Expected 16-bit PCM WAV, got sampwidth={width}")
    if channels > 1:
        count = len(raw) // (2 * channels)
        samples = struct.unpack(f"<{count * channels}h", raw[: count * 2 * channels])
        mono = bytearray()
        for i in range(count):
            avg = sum(samples[i * channels : (i + 1) * channels]) // channels
            mono.extend(struct.pack("<h", avg))
        raw = bytes(mono)
    if rate == 48_000:
        return resample_pcm16_48k_to_16k(raw)
    if rate == 16_000:
        count = len(raw) // 2
        samples = struct.unpack(f"<{count}h", raw[: count * 2])
        return [s / 32768.0 for s in samples]
    raise ValueError(f"Unsupported sample rate {rate} Hz (expected 48000 or 16000)")


def _query_nvidia_smi() -> str:
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=name,memory.used,memory.total", "--format=csv,noheader"],
            text=True,
            timeout=5,
        )
        return out.strip()
    except Exception:
        return "unavailable"


def run_cuda_benchmark(
    model_size: str,
    wav_path: Path | None,
    runs: int,
    max_vram_mb: float,
    max_latency_ms: float,
) -> int:
    try:
        import numpy as np  # type: ignore
        import torch  # type: ignore
        from faster_whisper import WhisperModel  # type: ignore
        from silero_vad import get_speech_timestamps, load_silero_vad  # type: ignore
    except ImportError as exc:
        print(
            f"[FAIL] Missing Proxmox STT dependencies ({exc}). "
            "Install with: pip install -e '.[stt]'",
            file=sys.stderr,
        )
        return 1

    if not torch.cuda.is_available():
        print("[FAIL] CUDA is not available to PyTorch on this host.", file=sys.stderr)
        return 1

    print(f"[Phase 0.4] GPU: {_query_nvidia_smi()} | torch.cuda.device={torch.cuda.get_device_name(0)}")
    torch.cuda.reset_peak_memory_stats()

    with tempfile.TemporaryDirectory() as tmpdir:
        audio_file = wav_path if wav_path is not None else generate_synthetic_speech_wav(Path(tmpdir) / "probe.wav")
        pcm_16k = _load_wav_48k_or_16k(audio_file)

        vad_model = load_silero_vad()
        model = WhisperModel(model_size, device="cuda", compute_type="int8")

        audio_tensor = torch.tensor(pcm_16k, dtype=torch.float32)
        audio_np = np.asarray(pcm_16k, dtype=np.float32)

        # Warm-up run (loads CUDA kernels / cuBLAS / CTranslate2 buffers)
        _ = get_speech_timestamps(audio_tensor, vad_model, sampling_rate=16_000)
        segs, _ = model.transcribe(audio_np, language="en", beam_size=1, vad_filter=False)
        _ = list(segs)

        vad_times_ms: list[float] = []
        stt_times_ms: list[float] = []
        last_text = ""
        last_gate: dict[str, Any] = {}

        for i in range(runs):
            t0 = time.perf_counter()
            speech_ts = get_speech_timestamps(audio_tensor, vad_model, sampling_rate=16_000)
            vad_ms = (time.perf_counter() - t0) * 1000.0
            vad_times_ms.append(vad_ms)

            t1 = time.perf_counter()
            segments_iter, _ = model.transcribe(audio_np, language="en", beam_size=1, vad_filter=False)
            segments = list(segments_iter)
            stt_ms = (time.perf_counter() - t1) * 1000.0
            stt_times_ms.append(stt_ms)

            last_text = " ".join(s.text.strip() for s in segments).strip()
            avg_lp = (sum(s.avg_logprob for s in segments) / len(segments)) if segments else -9.9
            no_sp = (sum(s.no_speech_prob for s in segments) / len(segments)) if segments else 1.0
            last_gate = evaluate_phonetic_gate(last_text, avg_lp, no_sp, DEFAULT_TARGET_PHRASES)
            print(
                f"[Run #{i + 1}] vad={vad_ms:.1f}ms stt={stt_ms:.1f}ms "
                f"speech_chunks={len(speech_ts)} text={last_text!r} gate={last_gate['reason']}"
            )

        peak_torch_mb = torch.cuda.max_memory_allocated() / (1024.0 * 1024.0)
        avg_stt_ms = sum(stt_times_ms) / len(stt_times_ms)
        smi_after = _query_nvidia_smi()
        print(
            f"[Phase 0.4 Summary] model={model_size} int8 | avg_vad={sum(vad_times_ms)/len(vad_times_ms):.1f}ms "
            f"| avg_stt={avg_stt_ms:.1f}ms | peak_torch_vram={peak_torch_mb:.1f}MB | nvidia-smi={smi_after}"
        )

        vram_ok = peak_torch_mb <= max_vram_mb
        latency_ok = avg_stt_ms <= max_latency_ms
        if not (vram_ok and latency_ok):
            print(
                f"[FAIL] Budget exceeded: vram_ok={vram_ok} ({peak_torch_mb:.1f} <= {max_vram_mb} MB), "
                f"latency_ok={latency_ok} ({avg_stt_ms:.1f} <= {max_latency_ms} ms)",
                file=sys.stderr,
            )
            return 1

        print("[PASS] Phase 0.4 CUDA STT latency and VRAM budgets satisfied.")
        return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Phase 0.4 Proxmox CUDA STT & Phonetic Gate Smoke Test")
    parser.add_argument("--model", default="base.en", choices=["base.en", "small.en"], help="faster-whisper model")
    parser.add_argument("--wav", default="", help="Optional 16k/48k mono PCM WAV clip to transcribe")
    parser.add_argument("--runs", type=int, default=5, help="Number of timed iterations after warm-up")
    parser.add_argument("--max-vram-mb", type=float, default=1300.0, help="VRAM budget threshold in MB")
    parser.add_argument("--max-latency-ms", type=float, default=500.0, help="Average latency threshold in ms")
    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    wav_path = Path(args.wav).resolve() if args.wav else None
    return run_cuda_benchmark(
        model_size=args.model,
        wav_path=wav_path,
        runs=args.runs,
        max_vram_mb=args.max_vram_mb,
        max_latency_ms=args.max_latency_ms,
    )


if __name__ == "__main__":
    raise SystemExit(main())
