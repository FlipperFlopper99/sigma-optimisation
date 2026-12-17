from __future__ import annotations

import argparse
import ctypes
import math
import re
import site
import struct
import subprocess
import sys
import sysconfig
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


def discover_nvidia_lib_dirs(search_roots: list[Path] | None = None) -> list[Path]:
    """
    Find installed NVIDIA CUDA/cuDNN wheel `lib` directories (e.g. `nvidia/cublas/lib`)
    without relying on namespace package `__file__` attributes.
    """
    roots: list[Path] = []
    if search_roots is not None:
        roots.extend(Path(r) for r in search_roots)
    else:
        candidates: list[str] = []
        if hasattr(site, "getsitepackages"):
            try:
                candidates.extend(site.getsitepackages())
            except Exception:
                pass
        if hasattr(site, "getusersitepackages"):
            try:
                user_site = site.getusersitepackages()
                if user_site:
                    candidates.append(user_site)
            except Exception:
                pass
        sys_paths = sysconfig.get_paths()
        for key in ("purelib", "platlib"):
            val = sys_paths.get(key)
            if val:
                candidates.append(val)
        seen_roots: set[str] = set()
        for item in candidates:
            if item and item not in seen_roots:
                seen_roots.add(item)
                roots.append(Path(item))

    discovered: dict[str, Path] = {}
    for root in roots:
        nvidia_dir = root / "nvidia"
        if not nvidia_dir.is_dir():
            continue
        for lib_dir in sorted(nvidia_dir.glob("*/lib")):
            if lib_dir.is_dir():
                resolved = str(lib_dir.resolve())
                if resolved not in discovered:
                    discovered[resolved] = lib_dir
    return sorted(discovered.values(), key=lambda p: str(p))


def preload_cuda_shared_libs(lib_dirs: list[Path] | None = None) -> list[str]:
    """
    Preload CUDA 12 / cuDNN 9 shared libraries via RTLD_GLOBAL on Linux before importing
    faster_whisper/ctranslate2 so dlopen finds pip-installed libraries even without ldconfig.
    """
    if not sys.platform.startswith("linux"):
        return []
    dirs = lib_dirs if lib_dirs is not None else discover_nvidia_lib_dirs()
    target_libs = (
        "libcublasLt.so.12",
        "libcublas.so.12",
        "libcudnn.so.9",
        "libcudnn_ops.so.9",
        "libcudnn_cnn.so.9",
    )
    loaded: list[str] = []
    for lib_name in target_libs:
        for d in dirs:
            candidate = d / lib_name
            if candidate.is_file():
                try:
                    ctypes.CDLL(str(candidate), mode=ctypes.RTLD_GLOBAL)
                    loaded.append(lib_name)
                    break
                except OSError:
                    continue
    return loaded


def compute_cuda_vram_delta_mb(free_before_bytes: int, free_after_bytes: int, total_bytes: int) -> dict[str, float]:
    mib = 1024.0 * 1024.0
    total_mb = max(0.0, total_bytes / mib)
    used_before_mb = max(0, total_bytes - free_before_bytes) / mib
    used_after_mb = max(0, total_bytes - free_after_bytes) / mib
    delta_mb = max(0.0, used_after_mb - used_before_mb)
    return {
        "total_mb": total_mb,
        "used_before_mb": used_before_mb,
        "used_after_mb": used_after_mb,
        "delta_mb": delta_mb,
    }


def _query_nvidia_smi() -> tuple[str, str | None]:
    try:
        res = subprocess.run(
            ["nvidia-smi", "--query-gpu=name,memory.used,memory.total", "--format=csv,noheader"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except Exception as exc:
        return ("unavailable", str(exc))

    combined = "\n".join(part.strip() for part in (res.stderr, res.stdout) if part and part.strip())
    if res.returncode == 0 and res.stdout.strip():
        return (res.stdout.strip(), None)
    if "Driver/library version mismatch" in combined:
        return ("nvml-mismatch", combined)
    return ("unavailable", combined or f"exit={res.returncode}")


def run_cuda_benchmark(
    model_size: str,
    wav_path: Path | None,
    runs: int,
    max_vram_mb: float,
    max_latency_ms: float,
) -> int:
    loaded_libs = preload_cuda_shared_libs()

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

    smi_status, smi_detail = _query_nvidia_smi()
    print(f"[Phase 0.4] GPU: {smi_status} | torch.cuda.device={torch.cuda.get_device_name(0)}")
    if loaded_libs:
        print(f"[Phase 0.4] Preloaded CUDA runtime libs: {', '.join(loaded_libs)}")
    if smi_status == "nvml-mismatch":
        print(
            "[WARN] nvidia-smi reported a Proxmox host/LXC NVML Driver/library version mismatch "
            f"({smi_detail}). Measuring real CUDA device VRAM directly via torch.cuda.mem_get_info(0)."
        )

    torch.cuda.reset_peak_memory_stats()
    free_before, _total_before = torch.cuda.mem_get_info(0)

    with tempfile.TemporaryDirectory() as tmpdir:
        audio_file = wav_path if wav_path is not None else generate_synthetic_speech_wav(Path(tmpdir) / "probe.wav")
        pcm_16k = _load_wav_48k_or_16k(audio_file)

        vad_model = load_silero_vad()
        audio_tensor = torch.tensor(pcm_16k, dtype=torch.float32)
        audio_np = np.asarray(pcm_16k, dtype=np.float32)

        try:
            model = WhisperModel(model_size, device="cuda", compute_type="int8")

            # Warm-up run (loads CUDA kernels / cuBLAS / CTranslate2 buffers)
            _ = get_speech_timestamps(audio_tensor, vad_model, sampling_rate=16_000)
            segs, _ = model.transcribe(audio_np, language="en", beam_size=1, vad_filter=False)
            _ = list(segs)
        except RuntimeError as exc:
            err_msg = str(exc)
            if "libcublas" in err_msg or "libcudnn" in err_msg:
                print(
                    f"[FAIL] CUDA shared library error while running faster-whisper: {exc}\n"
                    "Install the Linux CUDA 12 / cuDNN 9 runtime wheels and run via the wrapper:\n"
                    "  director-sidecar/.venv/bin/pip install -e 'director-sidecar[stt,server]'\n"
                    "  ./scripts/phase0/run_04_proxmox_stt.sh",
                    file=sys.stderr,
                )
                return 1
            raise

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

        free_after, total_after = torch.cuda.mem_get_info(0)
        vram_stats = compute_cuda_vram_delta_mb(free_before, free_after, total_after)
        peak_torch_mb = torch.cuda.max_memory_allocated() / (1024.0 * 1024.0)
        effective_vram_mb = max(peak_torch_mb, vram_stats["delta_mb"])
        avg_stt_ms = sum(stt_times_ms) / len(stt_times_ms)
        smi_after, _ = _query_nvidia_smi()
        print(
            f"[Phase 0.4 Summary] model={model_size} int8 | avg_vad={sum(vad_times_ms)/len(vad_times_ms):.1f}ms "
            f"| avg_stt={avg_stt_ms:.1f}ms | cuda_delta_vram={vram_stats['delta_mb']:.1f}MB "
            f"| gpu_used={vram_stats['used_after_mb']:.1f}/{vram_stats['total_mb']:.0f}MB "
            f"| peak_torch_vram={peak_torch_mb:.1f}MB | nvidia-smi={smi_after}"
        )

        vram_ok = effective_vram_mb <= max_vram_mb
        latency_ok = avg_stt_ms <= max_latency_ms
        if not (vram_ok and latency_ok):
            print(
                f"[FAIL] Budget exceeded: vram_ok={vram_ok} ({effective_vram_mb:.1f} <= {max_vram_mb} MB), "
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
