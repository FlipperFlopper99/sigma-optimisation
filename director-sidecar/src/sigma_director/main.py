from __future__ import annotations

import argparse
import asyncio
import base64
import json
import signal
import sys
import time
from collections import deque
from pathlib import Path
from typing import Any

from sigma_director import ws_compat
from sigma_director.agy_orchestrator import DEFAULT_SCHEMA_PATH, AgyConfig, AgyOrchestrator
from sigma_director.mimicry_buffer import (
    SAMPLE_RATE,
    MimicryRingBuffer,
    apply_mimicry_dsp,
    synthesize_whisper_probe_pcm,
)
from sigma_director.stt_pipeline import CompletedUtterance, CudaSttEngine, SpeakerAudioAssembler

MAX_WS_MESSAGE_BYTES = 4 * 1024 * 1024


class SigmaDirectorServer:
    """
    Async WebSocket sidecar coordinating:
      - Streaming 48 kHz PCM assembly + CUDA Silero VAD / faster-whisper STT
      - Strictly in-RAM 2-4s voice mimicry ring buffer & horror DSP
      - Event-driven headless `agy` CLI Director with 3-tier quota fallback
    """

    def __init__(
        self,
        *,
        host: str = "127.0.0.1",
        port: int = 8765,
        whisper_model: str = "base.en",
        stt_backend: str = "auto",
        agy_config: AgyConfig | None = None,
        stt_engine: CudaSttEngine | None = None,
        orchestrator: AgyOrchestrator | None = None,
        prefer_stdlib_ws: bool = False,
    ) -> None:
        self.host = host
        self.port = int(port)
        self.bound_port = int(port)
        self.prefer_stdlib_ws = prefer_stdlib_ws

        self.mimicry_buffer = MimicryRingBuffer(max_clips_per_speaker=10)
        self.assembler = SpeakerAudioAssembler()
        self.stt_engine = stt_engine or CudaSttEngine(
            model_size=whisper_model,
            backend_mode=stt_backend,
        )
        self.orchestrator = orchestrator or AgyOrchestrator(agy_config or AgyConfig())

        self.stt_confidence_threshold = -0.85
        self.stt_no_speech_threshold = 0.60
        self.voice_mimicry_enabled = True
        self.ai_director_enabled = True
        self.last_stt_ms = 0.0

        self._clients: set[Any] = set()
        self._stt_queue: asyncio.Queue[CompletedUtterance] = asyncio.Queue(maxsize=32)
        self._recent_transcripts: deque[dict[str, Any]] = deque(maxlen=40)
        self._worker_tasks: list[asyncio.Task[None]] = []
        self._wake_tasks: set[asyncio.Task[None]] = set()
        self._ws_server: Any = None
        self._stop_event = asyncio.Event()

    async def start(self) -> int:
        await asyncio.to_thread(self.stt_engine.initialize)
        self._stop_event.clear()

        self._worker_tasks = [
            asyncio.create_task(self._stt_worker(), name="sigma-stt-worker"),
            asyncio.create_task(self._stale_audio_sweeper(), name="sigma-audio-sweeper"),
        ]

        ws_mod = None
        if not self.prefer_stdlib_ws:
            try:
                import websockets.asyncio.server as ws_asyncio_server  # type: ignore

                ws_mod = ws_asyncio_server
            except ImportError:
                ws_mod = None

        if ws_mod is not None:
            self._ws_server = await ws_mod.serve(
                self._handle_client,
                self.host,
                self.port,
                max_size=MAX_WS_MESSAGE_BYTES,
            )
            if getattr(self._ws_server, "sockets", None):
                self.bound_port = int(self._ws_server.sockets[0].getsockname()[1])
        else:
            compat_srv = ws_compat.serve_ws(
                self._handle_client,
                self.host,
                self.port,
                max_size=MAX_WS_MESSAGE_BYTES,
            )
            await compat_srv.start()
            self._ws_server = compat_srv
            self.bound_port = compat_srv.port

        return self.bound_port

    async def stop(self) -> None:
        self._stop_event.set()
        for task in list(self._wake_tasks):
            if not task.done():
                task.cancel()
        if self._wake_tasks:
            await asyncio.gather(*self._wake_tasks, return_exceptions=True)
        self._wake_tasks.clear()

        for task in self._worker_tasks:
            if not task.done():
                task.cancel()
        if self._worker_tasks:
            await asyncio.gather(*self._worker_tasks, return_exceptions=True)
        self._worker_tasks.clear()

        for ws in list(self._clients):
            try:
                await ws.close()
            except Exception:
                pass
        self._clients.clear()

        if self._ws_server is not None:
            try:
                self._ws_server.close()
                await self._ws_server.wait_closed()
            except Exception:
                pass
            self._ws_server = None

        await self.orchestrator.close()

    async def serve_forever(self) -> None:
        await self.start()
        try:
            await self._stop_event.wait()
        finally:
            await self.stop()

    def build_status_message(self) -> dict[str, Any]:
        buf_stats = self.mimicry_buffer.stats()
        return {
            "type": "sidecar_status",
            "stt_ready": bool(self.stt_engine.ready),
            "stt_backend": self.stt_engine.backend,
            "stt_model": self.stt_engine.model_size,
            "stt_vram_mb": self.stt_engine.vram_mb,
            "last_stt_ms": self.last_stt_ms,
            "active_tier": self.orchestrator.active_tier,
            "active_model": self.orchestrator.active_model,
            "last_agy_wall_s": round(self.orchestrator.last_wall_seconds, 3),
            "mimicry_buffered_speakers": buf_stats["buffered_speakers"],
            "mimicry_total_clips": buf_stats["total_clips"],
            "simulate_quota_exhaustion": self.orchestrator.config.simulate_quota_exhaustion,
        }

    async def _handle_client(self, ws: Any) -> None:
        self._clients.add(ws)
        try:
            await self._safe_send(ws, self.build_status_message())
            async for raw_msg in ws:
                if isinstance(raw_msg, bytes):
                    raw_text = raw_msg.decode("utf-8", errors="replace")
                else:
                    raw_text = str(raw_msg)
                try:
                    payload = json.loads(raw_text)
                except json.JSONDecodeError:
                    continue
                if isinstance(payload, dict):
                    await self._dispatch_message(ws, payload)
        except Exception:
            pass
        finally:
            self._clients.discard(ws)

    async def _dispatch_message(self, ws: Any, msg: dict[str, Any]) -> None:
        mtype = str(msg.get("type") or "").strip().lower()

        if mtype == "config_sync":
            self.stt_confidence_threshold = float(msg.get("stt_confidence_threshold", self.stt_confidence_threshold))
            self.stt_no_speech_threshold = float(msg.get("stt_no_speech_threshold", self.stt_no_speech_threshold))
            self.voice_mimicry_enabled = bool(msg.get("voice_mimicry_enabled", self.voice_mimicry_enabled))
            self.ai_director_enabled = bool(msg.get("ai_director_enabled", self.ai_director_enabled))
            await self._safe_send(ws, self.build_status_message())
            return

        if mtype == "status_request":
            await self._safe_send(ws, self.build_status_message())
            return

        if mtype == "audio_chunk":
            b64 = msg.get("pcm16_b64")
            speaker_uuid = str(msg.get("speaker_uuid") or "")
            speaker_name = str(msg.get("speaker_name") or speaker_uuid)
            if not b64 or not speaker_uuid:
                return
            try:
                pcm_bytes = base64.b64decode(b64)
            except Exception:
                return
            completed = self.assembler.push_chunk(
                speaker_uuid,
                speaker_name,
                pcm_bytes,
                x=float(msg.get("x", 0.0)),
                y=float(msg.get("y", 0.0)),
                z=float(msg.get("z", 0.0)),
                whispering=bool(msg.get("whispering", False)),
                timestamp_ms=msg.get("timestamp_ms"),
            )
            for utt in completed:
                self._enqueue_utterance(utt)
            return

        if mtype == "audio_end_of_speech":
            speaker_uuid = str(msg.get("speaker_uuid") or "")
            if speaker_uuid:
                utt = self.assembler.flush_speaker(speaker_uuid, timestamp_ms=msg.get("timestamp_ms"))
                if utt is not None:
                    self._enqueue_utterance(utt)
            return

        if mtype == "chat_message":
            speaker = str(msg.get("speaker_name") or msg.get("speaker_uuid") or "unknown")
            text = str(msg.get("text") or "").strip()
            if text:
                self._recent_transcripts.append(
                    {
                        "speaker": speaker,
                        "text": text[:240],
                        "source": "chat",
                        "ts": int(msg.get("timestamp_ms") or time.time() * 1000),
                    }
                )
            return

        if mtype == "mimicry_request":
            target_player = msg.get("target_player")
            target_uuid = msg.get("target_uuid")
            source_player = msg.get("source_player")
            allow_synth = bool(msg.get("allow_synthetic_fallback", True))
            task = asyncio.create_task(
                self._dispatch_mimicry_clip(
                    target_player=str(target_player) if target_player else None,
                    target_uuid=str(target_uuid) if target_uuid else None,
                    source_player=str(source_player) if source_player else None,
                    allow_synthetic_fallback=allow_synth,
                )
            )
            self._track_bg_task(task)
            return

        if mtype == "director_wake":
            if not self.ai_director_enabled:
                return
            task = asyncio.create_task(self._handle_director_wake(msg))
            self._track_bg_task(task)

    def _enqueue_utterance(self, utt: CompletedUtterance) -> None:
        if self._stt_queue.full():
            try:
                self._stt_queue.get_nowait()
            except asyncio.QueueEmpty:
                pass
        try:
            self._stt_queue.put_nowait(utt)
        except asyncio.QueueFull:
            pass

    async def _stt_worker(self) -> None:
        while not self._stop_event.is_set():
            try:
                utt = await asyncio.wait_for(self._stt_queue.get(), timeout=0.5)
            except asyncio.TimeoutError:
                continue
            except asyncio.CancelledError:
                return

            try:
                result = await asyncio.to_thread(
                    self.stt_engine.transcribe_utterance,
                    utt,
                    min_logprob=self.stt_confidence_threshold,
                    max_no_speech=self.stt_no_speech_threshold,
                )
                self.last_stt_ms = result.stt_ms

                if result.vad_speech_detected and self.voice_mimicry_enabled:
                    self.mimicry_buffer.ingest_speech_segment(
                        utt.speaker_uuid,
                        utt.speaker_name,
                        utt.pcm48k_bytes,
                    )

                if result.text and result.confidence_ok:
                    self._recent_transcripts.append(
                        {
                            "speaker": utt.speaker_name or utt.speaker_uuid,
                            "text": result.text[:240],
                            "source": "voice",
                            "ts": utt.timestamp_ms,
                        }
                    )

                for trigger_kind, matched_phrase in result.triggers:
                    await self._broadcast(
                        {
                            "type": "voice_trigger",
                            "speaker_uuid": utt.speaker_uuid,
                            "speaker_name": utt.speaker_name,
                            "trigger_kind": trigger_kind,
                            "matched_phrase": matched_phrase,
                            "transcript": result.text,
                            "avg_logprob": round(result.avg_logprob, 3),
                            "no_speech_prob": round(result.no_speech_prob, 3),
                            "stt_ms": result.stt_ms,
                            "source": "voice",
                        }
                    )
            except asyncio.CancelledError:
                return
            except Exception as exc:
                print(f"[SigmaDirector] STT worker error: {exc}", file=sys.stderr)

    async def _stale_audio_sweeper(self) -> None:
        while not self._stop_event.is_set():
            try:
                await asyncio.sleep(2.0)
                for utt in self.assembler.prune_stale(max_idle_s=15.0):
                    self._enqueue_utterance(utt)
            except asyncio.CancelledError:
                return
            except Exception:
                pass

    async def _handle_director_wake(self, wake_msg: dict[str, Any]) -> None:
        request_id = str(wake_msg.get("request_id") or "")

        async def _on_fallback(from_tier: str, to_tier: str, to_model: str, reason: str) -> None:
            await self._broadcast(
                {
                    "type": "fallback_notice",
                    "from_tier": from_tier,
                    "to_tier": to_tier,
                    "to_model": to_model,
                    "reason": reason[:240],
                }
            )

        res = await self.orchestrator.decide(
            wake_msg,
            list(self._recent_transcripts),
            self.mimicry_buffer.available_speakers(),
            on_fallback=_on_fallback,
        )

        await self._broadcast(
            {
                "type": "director_decision",
                "request_id": request_id,
                "tier": res.tier,
                "model": res.model,
                "wall_seconds": res.wall_seconds,
                "fallback_to_java": res.fallback_to_java,
                "error": res.error[:240],
                "decision": res.decision,
            }
        )
        await self._broadcast(self.build_status_message())

        if (
            res.decision is not None
            and res.decision.get("action") == "voice_mimicry"
            and self.voice_mimicry_enabled
        ):
            target_name = res.decision.get("target_player")
            source_name = res.decision.get("mimicry_source_player")
            target_uuid = self._resolve_player_uuid(wake_msg.get("players") or [], target_name)
            await self._dispatch_mimicry_clip(
                target_player=target_name,
                target_uuid=target_uuid,
                source_player=source_name,
                allow_synthetic_fallback=False,
            )

    async def _dispatch_mimicry_clip(
        self,
        *,
        target_player: str | None,
        target_uuid: str | None,
        source_player: str | None,
        allow_synthetic_fallback: bool,
    ) -> None:
        clip = self.mimicry_buffer.select_clip(
            preferred_source=source_player,
            exclude_uuid=target_uuid,
        )
        synthetic = False
        dsp_profile = ""
        src_name = ""
        processed_pcm = b""

        if clip is not None:
            processed_pcm, dsp_profile = await asyncio.to_thread(apply_mimicry_dsp, clip.pcm16_bytes)
            src_name = clip.speaker_name
        elif allow_synthetic_fallback:
            synthetic = True
            processed_pcm = await asyncio.to_thread(synthesize_whisper_probe_pcm, 2.4, SAMPLE_RATE)
            src_name = "synthetic_probe"
            dsp_profile = "synthetic_whisper,cap=-9.0dBFS"

        if not processed_pcm:
            return

        duration_ms = int(round(((len(processed_pcm) / 2.0) / float(SAMPLE_RATE)) * 1000.0))
        await self._broadcast(
            {
                "type": "voice_mimicry_audio",
                "target_player": target_player,
                "target_uuid": target_uuid,
                "source_player": src_name,
                "pcm16_b64": base64.b64encode(processed_pcm).decode("ascii"),
                "sample_rate": SAMPLE_RATE,
                "duration_ms": duration_ms,
                "synthetic": synthetic,
                "dsp_profile": dsp_profile,
            }
        )
        await self._broadcast(self.build_status_message())

    def _track_bg_task(self, task: asyncio.Task[None]) -> None:
        self._wake_tasks.add(task)
        task.add_done_callback(lambda t: self._wake_tasks.discard(t))

    async def _broadcast(self, obj: dict[str, Any]) -> None:
        if not self._clients:
            return
        raw = json.dumps(obj, separators=(",", ":"))
        for ws in list(self._clients):
            try:
                await ws.send(raw)
            except Exception:
                self._clients.discard(ws)

    @staticmethod
    async def _safe_send(ws: Any, obj: dict[str, Any]) -> None:
        try:
            await ws.send(json.dumps(obj, separators=(",", ":")))
        except Exception:
            pass

    @staticmethod
    def _resolve_player_uuid(players: list[dict[str, Any]], target_name: str | None) -> str | None:
        if not target_name:
            return None
        needle = target_name.strip().lower()
        for p in players:
            if str(p.get("username", "")).strip().lower() == needle or str(p.get("real_name", "")).strip().lower() == needle:
                uid = p.get("uuid")
                if uid:
                    return str(uid)
        return None


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Sigma Optimisation Proxmox Director & CUDA STT Sidecar")
    parser.add_argument("--host", default="127.0.0.1", help="WebSocket bind host")
    parser.add_argument("--port", type=int, default=8765, help="WebSocket bind port")
    parser.add_argument("--whisper-model", default="base.en", choices=["base.en", "small.en"], help="faster-whisper model")
    parser.add_argument("--stt-backend", default="auto", choices=["auto", "cuda", "cpu", "stub"], help="STT backend mode")
    parser.add_argument("--agy-mode", default="auto", choices=["auto", "stream", "oneshot", "mock"], help="agy CLI execution mode")
    parser.add_argument("--tier-a-model", default="gemini-4-hydrogen-medium", help="Primary Tier A agy model")
    parser.add_argument("--tier-a-heavy-model", default="gemini-4-carbon-medium", help="Heavy Tier A agy model")
    parser.add_argument("--tier-b-model", default="", help="Optional explicit Tier B third-party model")
    parser.add_argument("--agy-timeout", type=int, default=45, help="agy CLI timeout in seconds")
    parser.add_argument(
        "--simulate-quota-exhaustion",
        default="none",
        choices=["none", "tier_a", "all"],
        help="Simulate quota exhaustion for testing Tier B / Tier C fallback",
    )
    parser.add_argument("--schema", default=str(DEFAULT_SCHEMA_PATH), help="Path to director_decision.schema.json")
    return parser


async def _run_server_cli(args: argparse.Namespace) -> int:
    cfg = AgyConfig(
        schema_path=Path(args.schema).resolve(),
        tier_a_model=args.tier_a_model,
        tier_a_heavy_model=args.tier_a_heavy_model,
        tier_b_model=args.tier_b_model,
        timeout_s=args.agy_timeout,
        mode=args.agy_mode,
        simulate_quota_exhaustion=args.simulate_quota_exhaustion,
    )
    server = SigmaDirectorServer(
        host=args.host,
        port=args.port,
        whisper_model=args.whisper_model,
        stt_backend=args.stt_backend,
        agy_config=cfg,
    )

    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, server._stop_event.set)
        except NotImplementedError:
            pass

    bound_port = await server.start()
    print(
        f"[SigmaDirector] Listening on ws://{args.host}:{bound_port} "
        f"(stt={server.stt_engine.backend}, agy_mode={cfg.mode}, sim_quota={cfg.simulate_quota_exhaustion})",
        flush=True,
    )
    try:
        await server._stop_event.wait()
    finally:
        await server.stop()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return asyncio.run(_run_server_cli(args))
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
