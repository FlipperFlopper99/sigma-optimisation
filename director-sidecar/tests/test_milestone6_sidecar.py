from __future__ import annotations

import asyncio
import base64
import json
import math
import os
import struct
import tempfile
import unittest
from pathlib import Path

from sigma_director import ws_compat
from sigma_director.agy_orchestrator import AgyConfig, AgyOrchestrator, AgyStreamSession
from sigma_director.main import SigmaDirectorServer
from sigma_director.mimicry_buffer import (
    MAX_ABS_PCM16_MINUS_6_DBFS,
    SAMPLE_RATE,
    MimicryRingBuffer,
    apply_mimicry_dsp,
    max_abs_pcm16,
    synthesize_whisper_probe_pcm,
)
from sigma_director.smoke_agy import validate_director_decision
from sigma_director.stt_pipeline import (
    CompletedUtterance,
    CudaSttEngine,
    SpeakerAudioAssembler,
    classify_chat_text,
    classify_transcript,
)

SCHEMA_PATH = Path(__file__).resolve().parents[1] / "schemas" / "director_decision.schema.json"


def _make_speech_pcm(duration_s: float, *, amp: float = 0.45, freq_hz: float = 180.0, sample_rate: int = SAMPLE_RATE) -> bytes:
    total = int(round(duration_s * sample_rate))
    raw = bytearray()
    for i in range(total):
        t = i / float(sample_rate)
        env = 0.65 + 0.35 * math.sin(2.0 * math.pi * 3.0 * t)
        val = (0.65 * math.sin(2.0 * math.pi * freq_hz * t) + 0.35 * math.sin(2.0 * math.pi * 530.0 * t)) * env * amp
        s = max(-32767, min(32767, int(round(val * 32767.0))))
        raw.extend(struct.pack("<h", s))
    return bytes(raw)


def _make_silence_pcm(duration_s: float, sample_rate: int = SAMPLE_RATE) -> bytes:
    return b"\x00\x00" * int(round(duration_s * sample_rate))


class _FakeStreamSession(AgyStreamSession):
    def __init__(self, model: str, schema_path: Path, handler) -> None:
        super().__init__(model, schema_path)
        self._handler = handler

    async def send_turn(self, prompt: str, timeout_s: float):
        self._turns += 1
        return await self._handler(self.model, prompt, self._turns)

    async def close(self) -> None:
        self._turns = 0


class Milestone6SidecarTests(unittest.TestCase):
    def test_mimicry_ring_buffer_limits_slicing_and_dsp_ceiling(self) -> None:
        buf = MimicryRingBuffer(max_clips_per_speaker=8)

        # Reject < 2.0s
        self.assertIsNone(buf.ingest_speech_segment("u1", "Alex", _make_speech_pcm(1.2)))
        # Reject silence
        self.assertIsNone(buf.ingest_speech_segment("u1", "Alex", _make_silence_pcm(2.5)))
        # Reject clipped square signal (>25% saturated)
        clipped_sample = struct.pack("<h", 32767) * int(2.5 * SAMPLE_RATE)
        self.assertIsNone(buf.ingest_speech_segment("u1", "Alex", clipped_sample))

        # > 4.0s clip slices highest-energy 3.0s segment
        quiet = _make_speech_pcm(2.0, amp=0.05)
        loud = _make_speech_pcm(3.2, amp=0.55)
        tail = _make_speech_pcm(1.0, amp=0.05)
        sliced = buf.ingest_speech_segment("u1", "Alex", quiet + loud + tail, now_ts=100.0)
        self.assertIsNotNone(sliced)
        assert sliced is not None
        self.assertEqual(sliced.duration_ms, 3000)
        self.assertGreater(sliced.rms, 0.16)

        # Ring cap maxlen=8 per speaker
        for idx in range(12):
            buf.ingest_speech_segment("u1", "Alex", _make_speech_pcm(2.2, amp=0.4), now_ts=200.0 + idx)
        self.assertEqual(buf.stats()["total_clips"], 8)

        # Second speaker selection prefers other speaker over target
        buf.ingest_speech_segment("u2", "Steve", _make_speech_pcm(2.5, amp=0.5), now_ts=500.0)
        picked_for_alex = buf.select_clip(preferred_source=None, exclude_uuid="u1")
        self.assertIsNotNone(picked_for_alex)
        assert picked_for_alex is not None
        self.assertEqual(picked_for_alex.speaker_name, "Steve")

        # Explicit source match by name
        picked_alex = buf.select_clip(preferred_source="alex", exclude_uuid="u2")
        self.assertIsNotNone(picked_alex)
        assert picked_alex is not None
        self.assertEqual(picked_alex.speaker_uuid, "u1")

        # DSP strictly enforces -6.0 dBFS ceiling even on full-scale input
        full_scale = _make_speech_pcm(2.3, amp=0.98)
        processed, profile = apply_mimicry_dsp(full_scale)
        self.assertTrue(processed)
        self.assertIn("cap=-6.0dBFS", profile)
        self.assertLessEqual(max_abs_pcm16(processed), MAX_ABS_PCM16_MINUS_6_DBFS)

        # Synthetic probe is also safely capped
        probe = synthesize_whisper_probe_pcm(2.0)
        self.assertLessEqual(max_abs_pcm16(probe), MAX_ABS_PCM16_MINUS_6_DBFS)

    def test_stt_assembler_and_phonetic_classifier(self) -> None:
        # Phonetic & confidence gate checks
        ds = classify_transcript("Wait was that a dank sheep?", avg_logprob=-0.25, no_speech_prob=0.05)
        self.assertTrue(ds.confidence_ok)
        self.assertEqual(ds.triggers[0][0], "dank_sheep")

        hb = classify_transcript("hero brine is right there", avg_logprob=-0.40, no_speech_prob=0.10)
        self.assertEqual(hb.triggers[0][0], "herobrine_named")

        dare = classify_transcript("He isn't real, I dare you!", avg_logprob=-0.22, no_speech_prob=0.04)
        self.assertEqual(dare.triggers[0][0], "dare_candidate")

        false_pos = classify_transcript("the heroine escaped safely", avg_logprob=-0.10, no_speech_prob=0.02)
        self.assertEqual(false_pos.triggers, [])

        low_conf = classify_transcript("dank sheep", avg_logprob=-1.50, no_speech_prob=0.05)
        self.assertFalse(low_conf.confidence_ok)
        self.assertEqual(low_conf.triggers, [])

        chat_triggers = classify_chat_text("Herobrine isn't real come at me")
        kinds = {t[0] for t in chat_triggers}
        self.assertEqual(kinds, {"herobrine_named", "dare_candidate"})

        # Assembler discards short clicks and endpoints on trailing silence
        assembler = SpeakerAudioAssembler()
        self.assertEqual(assembler.push_chunk("u1", "Alex", _make_speech_pcm(0.15)), [])
        self.assertEqual(assembler.push_chunk("u1", "Alex", _make_silence_pcm(0.65)), [])

        # Multi-chunk speech + trailing silence -> 1 utterance
        emitted: list[CompletedUtterance] = []
        for _ in range(10):
            emitted.extend(assembler.push_chunk("u1", "Alex", _make_speech_pcm(0.10, amp=0.45)))
        self.assertEqual(emitted, [])
        for _ in range(7):
            emitted.extend(assembler.push_chunk("u1", "Alex", _make_silence_pcm(0.10)))
        self.assertEqual(len(emitted), 1)
        self.assertGreaterEqual(emitted[0].duration_s, 0.9)

        # Injectable STT hook end-to-end
        engine = CudaSttEngine(
            transcribe_fn=lambda utt, pcm16k: ("Herobrine is watching", -0.20, 0.05, True),
        )
        res = engine.transcribe_utterance(emitted[0])
        self.assertTrue(res.vad_speech_detected)
        self.assertEqual(res.triggers[0][0], "herobrine_named")

    def test_agy_orchestrator_stream_fallback_and_three_tier_quota_chain(self) -> None:
        async def _scenario() -> None:
            decision_ok = {
                "action": "ambient_whisper",
                "target_player": "Alex",
                "whisper_text": "Turn around.",
                "mimicry_source_player": None,
                "intensity_delta": 0.15,
                "cooldown_seconds": 180,
                "dossier_updates": [{"player": "Alex", "note": "Looked over shoulder."}],
                "reasoning_summary": "Low tension escalation.",
            }
            cli_calls: list[list[str]] = []
            fallbacks: list[tuple[str, str, str, str]] = []

            async def _on_fb(f: str, t: str, m: str, r: str) -> None:
                fallbacks.append((f, t, m, r))

            # 1. Warm stream-json failure falls back transparently to single-shot `agy -p`
            async def _failing_stream(model: str, prompt: str, turn: int):
                raise EOFError("stream-json unsupported")

            async def _fake_cli_tier_a(args: list[str], timeout_s: float):
                cli_calls.append(args)
                if args[:2] == ["agy", "usage"]:
                    return 0, json.dumps({"buckets": [{"name": "gemini", "remaining_percent": 80}]}), "", 0.05
                if args[:2] == ["agy", "models"]:
                    return 0, "gemini-4-hydrogen-medium\ngemini-4-carbon-medium\nclaude-haiku-4.5\n", "", 0.05
                env = json.dumps({
                    "status": "SUCCESS",
                    "structured_output": decision_ok,
                    "duration_seconds": 1.2,
                })
                return 0, env, "", 0.2

            orch1 = AgyOrchestrator(
                AgyConfig(schema_path=SCHEMA_PATH, mode="auto"),
                cli_runner=_fake_cli_tier_a,
                stream_factory=lambda m, s: _FakeStreamSession(m, s, _failing_stream),
            )
            res1 = await orch1.decide({"reason": "routine_cadence", "players": []}, [], [], on_fallback=_on_fb)
            self.assertEqual(res1.tier, "tier_a")
            self.assertEqual(res1.model, "gemini-4-hydrogen-medium")
            self.assertEqual(validate_director_decision(res1.decision, SCHEMA_PATH), [])
            p_calls = [c for c in cli_calls if "-p" in c]
            self.assertEqual(len(p_calls), 1)
            self.assertIn("--json-schema", p_calls[0])
            await orch1.close()

            # 2. Tier A quota exhausted -> Tier B fallback -> Tier B quota exhausted -> Tier C Java fallback
            fallbacks.clear()
            quota_state = {"tier_a_empty": True, "tier_b_empty": False}

            async def _fake_cli_quota(args: list[str], timeout_s: float):
                if args[:2] == ["agy", "usage"]:
                    return 0, "{}", "", 0.02
                if args[:2] == ["agy", "models"]:
                    return 0, "gemini-4-hydrogen-medium\nclaude-haiku-4.5\n", "", 0.02
                model_idx = args.index("--model") + 1
                model_slug = args[model_idx]
                if "gemini" in model_slug and quota_state["tier_a_empty"]:
                    return 1, "", "Error 429: quota exhausted (0% remaining)", 0.1
                if "claude" in model_slug and quota_state["tier_b_empty"]:
                    return 1, "", "Rate limit reached: third-party quota exhausted", 0.1
                return 0, json.dumps({"status": "SUCCESS", "structured_output": decision_ok}), "", 0.2

            orch2 = AgyOrchestrator(
                AgyConfig(schema_path=SCHEMA_PATH, mode="oneshot"),
                cli_runner=_fake_cli_quota,
            )
            res_b = await orch2.decide({"reason": "routine_cadence", "players": []}, [], [], on_fallback=_on_fb)
            self.assertEqual(res_b.tier, "tier_b")
            self.assertEqual(res_b.model, "claude-haiku-4.5")
            self.assertFalse(res_b.fallback_to_java)
            self.assertEqual(fallbacks[-1][0], "tier_a")
            self.assertEqual(fallbacks[-1][1], "tier_b")

            # Now exhaust Tier B as well -> Tier C fallback
            quota_state["tier_b_empty"] = True
            res_c = await orch2.decide({"reason": "routine_cadence", "players": []}, [], [], on_fallback=_on_fb)
            self.assertEqual(res_c.tier, "tier_c")
            self.assertTrue(res_c.fallback_to_java)
            self.assertIsNone(res_c.decision)
            self.assertEqual(fallbacks[-1][0], "tier_b")
            self.assertEqual(fallbacks[-1][1], "tier_c")

            # Empty `{}` usage must NOT clear Tier A exhaustion cooldown
            usage_state = {"resp": "{}"}
            async def _fake_cli_usage_recover(args: list[str], timeout_s: float):
                if args[:2] == ["agy", "usage"]:
                    return 0, usage_state["resp"], "", 0.02
                return await _fake_cli_quota(args, timeout_s)
            orch2._cli_runner = _fake_cli_usage_recover
            orch2._last_usage_check_mono = 0.0
            res_still_c = await orch2.decide({"reason": "routine_cadence", "players": []}, [], [], on_fallback=_on_fb)
            self.assertEqual(res_still_c.tier, "tier_c")

            # Explicit >0% Gemini usage clears Tier A cooldown cleanly
            quota_state["tier_a_empty"] = False
            usage_state["resp"] = json.dumps({"buckets": [{"name": "gemini", "remaining_percent": 100.0}]})
            orch2._last_usage_check_mono = 0.0
            res_recovered = await orch2.decide({"reason": "routine_cadence", "players": []}, [], [], on_fallback=_on_fb)
            self.assertEqual(res_recovered.tier, "tier_a")
            self.assertEqual(res_recovered.model, "gemini-4-hydrogen-medium")
            await orch2.close()

        asyncio.run(_scenario())

    def test_loopback_websocket_server_stt_mimicry_and_director_flow(self) -> None:
        async def _scenario() -> None:
            def _stt_hook(utt: CompletedUtterance, pcm16k: list[float]):
                return ("Wait did you see that dank sheep?", -0.20, 0.05, True)

            engine = CudaSttEngine(transcribe_fn=_stt_hook)
            server = SigmaDirectorServer(
                host="127.0.0.1",
                port=0,
                agy_config=AgyConfig(schema_path=SCHEMA_PATH, mode="mock"),
                stt_engine=engine,
                prefer_stdlib_ws=True,
            )
            bound_port = await server.start()
            self.assertGreater(bound_port, 0)

            with tempfile.TemporaryDirectory() as tmpdir:
                before_files = set(os.listdir(tmpdir))
                try:
                    async with await ws_compat.connect_ws(f"ws://127.0.0.1:{bound_port}") as ws:
                        # Initial sidecar_status frame
                        first = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                        self.assertEqual(first["type"], "sidecar_status")
                        self.assertTrue(first["stt_ready"])

                        # Config sync
                        await ws.send(json.dumps({
                            "type": "config_sync",
                            "stt_confidence_threshold": -0.85,
                            "stt_no_speech_threshold": 0.60,
                            "voice_mimicry_enabled": True,
                            "ai_director_enabled": True,
                            "ai_wake_interval_seconds": 180,
                        }))
                        synced = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                        self.assertEqual(synced["type"], "sidecar_status")

                        # Stream 2.4s audio clip in 100ms chunks -> expect voice_trigger + buffered mimicry clip
                        pcm = _make_speech_pcm(2.4, amp=0.45)
                        chunk_bytes = int(0.1 * SAMPLE_RATE) * 2
                        for offset in range(0, len(pcm), chunk_bytes):
                            chunk = pcm[offset : offset + chunk_bytes]
                            await ws.send(json.dumps({
                                "type": "audio_chunk",
                                "speaker_uuid": "11111111-1111-1111-1111-111111111111",
                                "speaker_name": "FriendVoice",
                                "pcm16_b64": base64.b64encode(chunk).decode("ascii"),
                                "x": 10.0,
                                "y": 64.0,
                                "z": 20.0,
                                "whispering": False,
                            }))
                        await ws.send(json.dumps({
                            "type": "audio_end_of_speech",
                            "speaker_uuid": "11111111-1111-1111-1111-111111111111",
                        }))

                        trigger_msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                        self.assertEqual(trigger_msg["type"], "voice_trigger")
                        self.assertEqual(trigger_msg["trigger_kind"], "dank_sheep")
                        self.assertEqual(server.mimicry_buffer.stats()["total_clips"], 1)

                        # Request mimicry audio over WS and assert -6.0 dBFS ceiling
                        await ws.send(json.dumps({
                            "type": "mimicry_request",
                            "target_player": "Alex",
                            "target_uuid": "22222222-2222-2222-2222-222222222222",
                            "source_player": "FriendVoice",
                            "allow_synthetic_fallback": False,
                        }))
                        mimic_msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                        self.assertEqual(mimic_msg["type"], "voice_mimicry_audio")
                        self.assertFalse(mimic_msg["synthetic"])
                        self.assertEqual(mimic_msg["source_player"], "FriendVoice")
                        decoded_pcm = base64.b64decode(mimic_msg["pcm16_b64"])
                        self.assertLessEqual(max_abs_pcm16(decoded_pcm), MAX_ABS_PCM16_MINUS_6_DBFS)
                        _ = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))  # updated status

                        # Director wake with lone_underground triggers mimicry decision + follow-up audio
                        await ws.send(json.dumps({
                            "type": "director_wake",
                            "request_id": "wake-01",
                            "reason": "lone_underground",
                            "world": {"act": "act1", "moon": "none", "tension": 15.0, "is_night": True, "paused": False, "chase_active": False},
                            "players": [{
                                "uuid": "22222222-2222-2222-2222-222222222222",
                                "username": "Alex",
                                "real_name": "Alex",
                                "nicknames": [],
                                "paranoia": 10,
                                "dares": 0,
                                "jumpscared": False,
                                "exempt": False,
                                "underground": True,
                                "alone": True,
                                "y": -20,
                                "local_time": "23:45",
                                "battery_pct": 25,
                                "notes": [],
                            }],
                        }))

                        dec_msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                        self.assertEqual(dec_msg["type"], "director_decision")
                        self.assertEqual(dec_msg["decision"]["action"], "voice_mimicry")
                        self.assertEqual(validate_director_decision(dec_msg["decision"], SCHEMA_PATH), [])
                finally:
                    after_files = set(os.listdir(tmpdir))
                    self.assertEqual(before_files, after_files)
                    await server.stop()

        asyncio.run(_scenario())


if __name__ == "__main__":
    unittest.main()
