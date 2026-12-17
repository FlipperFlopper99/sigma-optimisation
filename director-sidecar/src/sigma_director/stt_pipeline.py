from __future__ import annotations

import math
import re
import struct
import time
from dataclasses import dataclass
from typing import Any, Callable

from sigma_director.smoke_stt import (
    compute_cuda_vram_delta_mb,
    normalize_transcript,
    phonetic_match,
    preload_cuda_shared_libs,
    resample_pcm16_48k_to_16k,
)

SAMPLE_RATE_HZ = 48_000
DANK_SHEEP_PHRASES = ("dank sheep",)
HEROBRINE_PHRASES = ("herobrine",)
DARE_PHRASES = (
    "not real",
    "isnt real",
    "aint real",
    "come at me",
    "fight me",
    "i dare you",
    "say my name",
    "show yourself",
    "do your worst",
    "fake mod",
    "not scary",
    "youre fake",
    "bet you wont",
)

_CONTRACTION_RE = re.compile(r"\b([a-z]+)'(t|re|m|s|ve|ll|d)\b", re.IGNORECASE)


def _collapse_contractions(text: str) -> str:
    return _CONTRACTION_RE.sub(r"\1\2", text)


@dataclass(frozen=True)
class TriggerClassification:
    triggers: list[tuple[str, str]]
    confidence_ok: bool
    normalized_text: str
    reason: str


@dataclass(frozen=True)
class CompletedUtterance:
    speaker_uuid: str
    speaker_name: str
    pcm48k_bytes: bytes
    duration_s: float
    x: float
    y: float
    z: float
    whispering: bool
    timestamp_ms: int


@dataclass(frozen=True)
class SttResult:
    speaker_uuid: str
    speaker_name: str
    text: str
    normalized_text: str
    avg_logprob: float
    no_speech_prob: float
    vad_speech_detected: bool
    triggers: list[tuple[str, str]]
    stt_ms: float
    backend: str
    confidence_ok: bool
    reason: str


def _matches_any(variants: tuple[str, str], phrase: str) -> bool:
    return phonetic_match(variants[0], phrase) or phonetic_match(variants[1], phrase)


def classify_transcript(
    text: str,
    avg_logprob: float,
    no_speech_prob: float,
    min_logprob: float = -0.85,
    max_no_speech: float = 0.60,
    extra_target_phrases: list[str] | tuple[str, ...] | None = None,
) -> TriggerClassification:
    raw = text or ""
    norm = normalize_transcript(raw)
    collapsed_norm = normalize_transcript(_collapse_contractions(raw))
    variants = (norm, collapsed_norm)

    confidence_ok = (avg_logprob >= min_logprob) and (no_speech_prob <= max_no_speech)
    if not confidence_ok:
        return TriggerClassification(
            triggers=[],
            confidence_ok=False,
            normalized_text=norm,
            reason=f"rejected_low_confidence (avg_logprob={avg_logprob:.2f}, no_speech_prob={no_speech_prob:.2f})",
        )

    triggers: list[tuple[str, str]] = []
    seen_kinds: set[str] = set()

    for phrase in DANK_SHEEP_PHRASES:
        if "dank_sheep" not in seen_kinds and _matches_any(variants, phrase):
            triggers.append(("dank_sheep", phrase))
            seen_kinds.add("dank_sheep")
            break

    for phrase in HEROBRINE_PHRASES:
        if "herobrine_named" not in seen_kinds and _matches_any(variants, phrase):
            triggers.append(("herobrine_named", phrase))
            seen_kinds.add("herobrine_named")
            break

    for phrase in DARE_PHRASES:
        if "dare_candidate" not in seen_kinds and _matches_any(variants, phrase):
            triggers.append(("dare_candidate", phrase))
            seen_kinds.add("dare_candidate")
            break

    if extra_target_phrases:
        for phrase in extra_target_phrases:
            if not phrase or not phrase.strip():
                continue
            if _matches_any(variants, phrase):
                triggers.append(("custom_phrase", phrase.strip()))
                break

    reason = "matched" if triggers else "no_trigger_phrase"
    return TriggerClassification(
        triggers=triggers,
        confidence_ok=True,
        normalized_text=norm,
        reason=reason,
    )


def classify_chat_text(text: str) -> list[tuple[str, str]]:
    return classify_transcript(text or "", avg_logprob=0.0, no_speech_prob=0.0).triggers


def _pcm16_rms(pcm_bytes: bytes) -> tuple[float, int]:
    usable = len(pcm_bytes) - (len(pcm_bytes) % 2)
    count = usable // 2
    if count <= 0:
        return 0.0, 0
    samples = struct.unpack(f"<{count}h", pcm_bytes[:usable])
    inv = 1.0 / 32768.0
    sq = 0.0
    for s in samples:
        x = s * inv
        sq += x * x
    return math.sqrt(sq / count), count


class _SpeakerStream:
    def __init__(self, speaker_uuid: str, speaker_name: str) -> None:
        self.speaker_uuid = speaker_uuid
        self.speaker_name = speaker_name
        self.preroll = bytearray()
        self.pcm_chunks = bytearray()
        self.speech_started = False
        self.trailing_silence_samples = 0
        self.x = 0.0
        self.y = 0.0
        self.z = 0.0
        self.whispering = False
        self.last_updated_mono = time.monotonic()


class SpeakerAudioAssembler:
    """
    Aggregates streaming 48 kHz mono PCM16 chunks per speaker into complete
    utterances using trailing-silence endpointing or explicit end-of-speech.
    """

    def __init__(
        self,
        *,
        sample_rate: int = SAMPLE_RATE_HZ,
        rms_speech_threshold: float = 0.014,
        trailing_silence_ms: int = 550,
        min_utterance_ms: int = 350,
        max_utterance_ms: int = 8000,
    ) -> None:
        self._sample_rate = sample_rate
        self._rms_threshold = rms_speech_threshold
        self._trailing_silence_bytes = int((trailing_silence_ms / 1000.0) * sample_rate) * 2
        self._min_utterance_bytes = int((min_utterance_ms / 1000.0) * sample_rate) * 2
        self._max_utterance_bytes = int((max_utterance_ms / 1000.0) * sample_rate) * 2
        self._preroll_max_bytes = int(0.15 * sample_rate) * 2
        self._streams: dict[str, _SpeakerStream] = {}

    def push_chunk(
        self,
        speaker_uuid: str,
        speaker_name: str,
        pcm48k_bytes: bytes,
        *,
        x: float = 0.0,
        y: float = 0.0,
        z: float = 0.0,
        whispering: bool = False,
        timestamp_ms: int | None = None,
    ) -> list[CompletedUtterance]:
        if not speaker_uuid or not pcm48k_bytes:
            return []
        usable = len(pcm48k_bytes) - (len(pcm48k_bytes) % 2)
        if usable <= 0:
            return []
        chunk = pcm48k_bytes[:usable]

        stream = self._streams.get(speaker_uuid)
        if stream is None:
            stream = _SpeakerStream(speaker_uuid, speaker_name or speaker_uuid)
            self._streams[speaker_uuid] = stream
        elif speaker_name:
            stream.speaker_name = speaker_name

        stream.x = float(x)
        stream.y = float(y)
        stream.z = float(z)
        stream.whispering = bool(whispering)
        stream.last_updated_mono = time.monotonic()

        rms, _ = _pcm16_rms(chunk)
        emitted: list[CompletedUtterance] = []

        if not stream.speech_started:
            if rms < self._rms_threshold:
                stream.preroll.extend(chunk)
                if len(stream.preroll) > self._preroll_max_bytes:
                    excess = len(stream.preroll) - self._preroll_max_bytes
                    del stream.preroll[:excess]
                return emitted
            stream.speech_started = True
            stream.trailing_silence_samples = 0
            if stream.preroll:
                stream.pcm_chunks.extend(stream.preroll)
                stream.preroll.clear()

        stream.pcm_chunks.extend(chunk)
        if rms < self._rms_threshold:
            stream.trailing_silence_samples += len(chunk)
        else:
            stream.trailing_silence_samples = 0

        if (
            stream.trailing_silence_samples >= self._trailing_silence_bytes
            or len(stream.pcm_chunks) >= self._max_utterance_bytes
        ):
            utt = self._emit_and_reset(stream, timestamp_ms)
            if utt is not None:
                emitted.append(utt)

        return emitted

    def flush_speaker(
        self,
        speaker_uuid: str,
        *,
        timestamp_ms: int | None = None,
    ) -> CompletedUtterance | None:
        stream = self._streams.pop(speaker_uuid, None)
        if stream is None or not stream.speech_started:
            return None
        return self._emit_and_reset(stream, timestamp_ms)

    def prune_stale(self, max_idle_s: float = 15.0) -> list[CompletedUtterance]:
        now_mono = time.monotonic()
        stale_ids = [
            uid for uid, stream in self._streams.items() if (now_mono - stream.last_updated_mono) >= max_idle_s
        ]
        out: list[CompletedUtterance] = []
        now_ms = int(time.time() * 1000)
        for uid in stale_ids:
            flushed = self.flush_speaker(uid, timestamp_ms=now_ms)
            if flushed is not None:
                out.append(flushed)
        return out

    def _emit_and_reset(
        self,
        stream: _SpeakerStream,
        timestamp_ms: int | None,
    ) -> CompletedUtterance | None:
        trailing = stream.trailing_silence_samples
        raw = bytes(stream.pcm_chunks)
        stream.pcm_chunks.clear()
        stream.preroll.clear()
        stream.speech_started = False
        stream.trailing_silence_samples = 0

        active_bytes = max(0, len(raw) - min(len(raw), trailing))
        if active_bytes < self._min_utterance_bytes:
            return None

        # Trim excessive trailing silence down to at most 150 ms so STT and mimicry get clean clips.
        keep_tail_bytes = self._preroll_max_bytes
        if trailing > keep_tail_bytes:
            trim_bytes = (trailing - keep_tail_bytes) & ~1
            if trim_bytes > 0 and len(raw) > trim_bytes:
                raw = raw[: len(raw) - trim_bytes]

        duration_s = (len(raw) / 2.0) / float(self._sample_rate)
        ts = int(timestamp_ms if timestamp_ms is not None else time.time() * 1000)
        return CompletedUtterance(
            speaker_uuid=stream.speaker_uuid,
            speaker_name=stream.speaker_name,
            pcm48k_bytes=raw,
            duration_s=duration_s,
            x=stream.x,
            y=stream.y,
            z=stream.z,
            whispering=stream.whispering,
            timestamp_ms=ts,
        )


TranscribeHook = Callable[[CompletedUtterance, list[float]], tuple[str, float, float, bool]]


class CudaSttEngine:
    """
    Production Silero VAD + CUDA int8 faster-whisper STT engine with clean
    CPU / offline-stub fallback and injectable transcription hooks for tests.
    """

    def __init__(
        self,
        *,
        model_size: str = "base.en",
        backend_mode: str = "auto",
        transcribe_fn: TranscribeHook | None = None,
    ) -> None:
        self.model_size = model_size
        self.backend_mode = backend_mode
        self._transcribe_fn = transcribe_fn
        self._initialized = False
        self.ready = False
        self.backend = "uninitialized"
        self.vram_mb = 0.0
        self.last_error = ""
        self._vad_model: Any = None
        self._get_speech_timestamps: Any = None
        self._whisper_model: Any = None
        self._torch: Any = None
        self._np: Any = None

    def initialize(self) -> bool:
        if self._initialized:
            return self.ready
        self._initialized = True

        if self._transcribe_fn is not None:
            self.backend = "custom_stub"
            self.ready = True
            return True

        if self.backend_mode == "stub":
            self.backend = "offline_stub"
            self.ready = True
            return True

        preload_cuda_shared_libs()
        try:
            import numpy as np  # type: ignore
            import torch  # type: ignore
            from faster_whisper import WhisperModel  # type: ignore
            from silero_vad import get_speech_timestamps, load_silero_vad  # type: ignore
        except ImportError as exc:
            self.last_error = str(exc)
            if self.backend_mode == "auto":
                self.backend = "offline_stub"
                self.ready = True
                return True
            self.backend = "unavailable"
            self.ready = False
            return False

        self._np = np
        self._torch = torch
        self._get_speech_timestamps = get_speech_timestamps

        use_cuda = self.backend_mode == "cuda" or (
            self.backend_mode == "auto" and torch.cuda.is_available()
        )
        if self.backend_mode == "cuda" and not torch.cuda.is_available():
            self.last_error = "CUDA requested but torch.cuda.is_available() is False"
            self.backend = "unavailable"
            self.ready = False
            return False

        device = "cuda" if use_cuda else "cpu"
        compute_type = "int8"

        free_before = 0
        if use_cuda:
            torch.cuda.reset_peak_memory_stats()
            free_before, _ = torch.cuda.mem_get_info(0)

        try:
            self._vad_model = load_silero_vad()
            self._whisper_model = WhisperModel(self.model_size, device=device, compute_type=compute_type)
            # Warm-up inference
            warm = np.zeros(16_000, dtype=np.float32)
            _ = self._get_speech_timestamps(torch.tensor(warm, dtype=torch.float32), self._vad_model, sampling_rate=16_000)
            segs, _ = self._whisper_model.transcribe(warm, language="en", beam_size=1, vad_filter=False)
            _ = list(segs)
        except Exception as exc:
            self.last_error = str(exc)
            if self.backend_mode == "auto":
                self._whisper_model = None
                self._vad_model = None
                self.backend = "offline_stub"
                self.ready = True
                return True
            self.backend = "unavailable"
            self.ready = False
            return False

        if use_cuda:
            free_after, total_after = torch.cuda.mem_get_info(0)
            vram = compute_cuda_vram_delta_mb(free_before, free_after, total_after)
            peak_torch = torch.cuda.max_memory_allocated() / (1024.0 * 1024.0)
            self.vram_mb = round(max(peak_torch, vram["delta_mb"]), 1)
            self.backend = "cuda_int8"
        else:
            self.backend = "cpu_int8"

        self.ready = True
        return True

    def transcribe_utterance(
        self,
        utterance: CompletedUtterance,
        *,
        min_logprob: float = -0.85,
        max_no_speech: float = 0.60,
        extra_target_phrases: list[str] | tuple[str, ...] | None = None,
    ) -> SttResult:
        if not self._initialized:
            self.initialize()

        t0 = time.perf_counter()
        pcm_16k = resample_pcm16_48k_to_16k(utterance.pcm48k_bytes)
        if not pcm_16k:
            return SttResult(
                speaker_uuid=utterance.speaker_uuid,
                speaker_name=utterance.speaker_name,
                text="",
                normalized_text="",
                avg_logprob=-9.9,
                no_speech_prob=1.0,
                vad_speech_detected=False,
                triggers=[],
                stt_ms=0.0,
                backend=self.backend,
                confidence_ok=False,
                reason="empty_audio",
            )

        text = ""
        avg_lp = -9.9
        no_sp = 1.0
        vad_speech = True

        if self._transcribe_fn is not None:
            text, avg_lp, no_sp, vad_speech = self._transcribe_fn(utterance, pcm_16k)
        elif self._whisper_model is not None and self._np is not None and self._torch is not None:
            audio_tensor = self._torch.tensor(pcm_16k, dtype=self._torch.float32)
            speech_ts = self._get_speech_timestamps(audio_tensor, self._vad_model, sampling_rate=16_000)
            if not speech_ts:
                vad_speech = False
            else:
                audio_np = self._np.asarray(pcm_16k, dtype=self._np.float32)
                segments_iter, _ = self._whisper_model.transcribe(
                    audio_np,
                    language="en",
                    beam_size=1,
                    vad_filter=False,
                )
                segments = list(segments_iter)
                if segments:
                    text = " ".join(s.text.strip() for s in segments).strip()
                    avg_lp = sum(s.avg_logprob for s in segments) / len(segments)
                    no_sp = sum(s.no_speech_prob for s in segments) / len(segments)
        else:
            # Offline stub: compute speech presence by RMS only; zero ASR text unless hook provided
            rms, _ = _pcm16_rms(utterance.pcm48k_bytes)
            vad_speech = rms >= 0.014
            stt_ms = (time.perf_counter() - t0) * 1000.0
            return SttResult(
                speaker_uuid=utterance.speaker_uuid,
                speaker_name=utterance.speaker_name,
                text="",
                normalized_text="",
                avg_logprob=-0.25 if vad_speech else -9.9,
                no_speech_prob=0.10 if vad_speech else 1.0,
                vad_speech_detected=vad_speech,
                triggers=[],
                stt_ms=round(stt_ms, 2),
                backend=self.backend,
                confidence_ok=vad_speech,
                reason="stub_no_asr" if vad_speech else "vad_silence",
            )

        stt_ms = round((time.perf_counter() - t0) * 1000.0, 2)
        if not vad_speech:
            return SttResult(
                speaker_uuid=utterance.speaker_uuid,
                speaker_name=utterance.speaker_name,
                text="",
                normalized_text="",
                avg_logprob=-9.9,
                no_speech_prob=1.0,
                vad_speech_detected=False,
                triggers=[],
                stt_ms=stt_ms,
                backend=self.backend,
                confidence_ok=False,
                reason="vad_silence",
            )

        cls = classify_transcript(
            text,
            avg_logprob=avg_lp,
            no_speech_prob=no_sp,
            min_logprob=min_logprob,
            max_no_speech=max_no_speech,
            extra_target_phrases=extra_target_phrases,
        )
        return SttResult(
            speaker_uuid=utterance.speaker_uuid,
            speaker_name=utterance.speaker_name,
            text=text,
            normalized_text=cls.normalized_text,
            avg_logprob=avg_lp,
            no_speech_prob=no_sp,
            vad_speech_detected=True,
            triggers=cls.triggers,
            stt_ms=stt_ms,
            backend=self.backend,
            confidence_ok=cls.confidence_ok,
            reason=cls.reason,
        )
