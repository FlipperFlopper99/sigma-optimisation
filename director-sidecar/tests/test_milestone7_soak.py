from __future__ import annotations

import asyncio
import json
import math
import struct
import unittest
from pathlib import Path

from sigma_director import ws_compat
from sigma_director.agy_orchestrator import AgyConfig, AgyOrchestrator
from sigma_director.main import SigmaDirectorServer
from sigma_director.mimicry_buffer import (
    MAX_ABS_PCM16_MINUS_6_DBFS,
    SAMPLE_RATE,
    MimicryRingBuffer,
    apply_mimicry_dsp,
    max_abs_pcm16,
)
from sigma_director.smoke_agy import validate_director_decision
from sigma_director.stt_pipeline import CudaSttEngine, SpeakerAudioAssembler

SCHEMA_PATH = Path(__file__).resolve().parents[1] / "schemas" / "director_decision.schema.json"


def _make_speech_pcm(duration_s: float, *, amp: float = 0.55, freq_hz: float = 190.0) -> bytes:
    total = int(round(duration_s * SAMPLE_RATE))
    raw = bytearray()
    for i in range(total):
        t = i / float(SAMPLE_RATE)
        env = 0.65 + 0.35 * math.sin(2.0 * math.pi * 3.0 * t)
        val = (0.65 * math.sin(2.0 * math.pi * freq_hz * t) + 0.35 * math.sin(2.0 * math.pi * 490.0 * t)) * env * amp
        s = max(-32767, min(32767, int(round(val * 32767.0))))
        raw.extend(struct.pack("<h", s))
    return bytes(raw)


def _make_silence_pcm(duration_s: float) -> bytes:
    return b"\x00\x00" * int(round(duration_s * SAMPLE_RATE))


class Milestone7SoakTests(unittest.TestCase):
    def test_multi_speaker_sustained_audio_and_mimicry_ring_buffer_soak(self) -> None:
        ring = MimicryRingBuffer(max_clips_per_speaker=8)
        assembler = SpeakerAudioAssembler()

        speakers = [
            ("u-1", "Alex", 170.0),
            ("u-2", "Sam", 210.0),
            ("u-3", "Jordan", 240.0),
            ("u-4", "Taylor", 155.0),
        ]

        chunk_bytes = int(0.1 * SAMPLE_RATE) * 2
        clock_ts = 1000.0
        assembled_total = 0

        for idx in range(15):
            for sp_uuid, sp_name, pitch in speakers:
                speech = _make_speech_pcm(2.3, amp=0.60, freq_hz=pitch + idx * 3.0)
                silence = _make_silence_pcm(0.7)
                for offset in range(0, len(speech), chunk_bytes):
                    emitted = assembler.push_chunk(sp_uuid, sp_name, speech[offset : offset + chunk_bytes])
                    assembled_total += len(emitted)
                for offset in range(0, len(silence), chunk_bytes):
                    emitted = assembler.push_chunk(sp_uuid, sp_name, silence[offset : offset + chunk_bytes])
                    for utt in emitted:
                        assembled_total += 1
                        ring.ingest_speech_segment(sp_uuid, sp_name, utt.pcm48k_bytes, now_ts=clock_ts)
                clock_ts += 1.0

        self.assertGreaterEqual(assembled_total, 60)
        stats = ring.stats()
        self.assertEqual(stats["buffered_speakers"], 4)
        self.assertEqual(stats["total_clips"], 32, "Ring buffer must stay capped at 8 clips per speaker")

        for sp_uuid, sp_name, _ in speakers:
            clip = ring.select_clip(preferred_source=sp_name, exclude_uuid=None)
            self.assertIsNotNone(clip)
            assert clip is not None
            processed, profile = apply_mimicry_dsp(clip.pcm16_bytes)
            self.assertIn("cap=-6.0dBFS", profile)
            self.assertLessEqual(max_abs_pcm16(processed), MAX_ABS_PCM16_MINUS_6_DBFS)

    def test_full_four_act_director_soak_and_quota_recovery(self) -> None:
        async def _scenario() -> None:
            valid_decision = {
                "action": "paranoia_hallucination",
                "target_player": "Alex",
                "whisper_text": None,
                "mimicry_source_player": None,
                "intensity_delta": 0.15,
                "cooldown_seconds": 90,
                "dossier_updates": [{"player": "Alex", "note": "Act progression soak note."}],
                "reasoning_summary": "Soak decision within bounds.",
            }
            quota = {"tier_a_empty": False, "tier_b_empty": False, "usage_pct": 85.0}
            fallbacks: list[tuple[str, str]] = []

            async def _on_fb(f: str, t: str, m: str, r: str) -> None:
                fallbacks.append((f, t))

            async def _fake_cli(args: list[str], timeout_s: float):
                if args[:2] == ["agy", "usage"]:
                    return 0, json.dumps({"buckets": [{"name": "gemini", "remaining_percent": quota["usage_pct"]}]}), "", 0.01
                if args[:2] == ["agy", "models"]:
                    return 0, "gemini-4-hydrogen-medium\nclaude-haiku-4.5\n", "", 0.01
                model = args[args.index("--model") + 1]
                if "gemini" in model and quota["tier_a_empty"]:
                    return 1, "", "HTTP 429 quota exhausted (0%)", 0.02
                if "claude" in model and quota["tier_b_empty"]:
                    return 1, "", "rate limit reached: quota exhausted", 0.02
                return 0, json.dumps({"status": "SUCCESS", "structured_output": valid_decision}), "", 0.05

            orch = AgyOrchestrator(AgyConfig(schema_path=SCHEMA_PATH, mode="oneshot"), cli_runner=_fake_cli)
            acts = ["act1", "act2", "act3", "act4", "epilogue"]

            for step in range(20):
                if step == 4:
                    quota["tier_a_empty"] = True
                    quota["usage_pct"] = 0.0
                elif step == 8:
                    quota["tier_b_empty"] = True
                elif step == 14:
                    quota["tier_a_empty"] = False
                    quota["tier_b_empty"] = False
                    quota["usage_pct"] = 65.0
                    orch._last_usage_check_mono = 0.0

                wake = {
                    "reason": "routine_cadence",
                    "world": {"act": acts[step % len(acts)], "moon": "none", "tension": float(step * 4)},
                    "players": [{"username": "Alex", "real_name": "Alex", "exempt": False}],
                }
                res = await orch.decide(wake, [], ["Sam"], on_fallback=_on_fb)
                if 4 <= step < 8:
                    self.assertEqual(res.tier, "tier_b")
                    self.assertFalse(res.fallback_to_java)
                    self.assertEqual(validate_director_decision(res.decision, SCHEMA_PATH), [])
                elif 8 <= step < 14:
                    self.assertEqual(res.tier, "tier_c")
                    self.assertTrue(res.fallback_to_java)
                    self.assertIsNone(res.decision)
                else:
                    self.assertEqual(res.tier, "tier_a")
                    self.assertFalse(res.fallback_to_java)
                    self.assertEqual(validate_director_decision(res.decision, SCHEMA_PATH), [])

            self.assertIn(("tier_a", "tier_b"), fallbacks)
            self.assertIn(("tier_b", "tier_c"), fallbacks)
            await orch.close()

            # Loopback WebSocket 20-wake 4-Act soak on mock server
            engine = CudaSttEngine(transcribe_fn=lambda utt, pcm16k: ("all clear", -0.1, 0.01, True))
            server = SigmaDirectorServer(
                host="127.0.0.1",
                port=0,
                agy_config=AgyConfig(schema_path=SCHEMA_PATH, mode="mock"),
                stt_engine=engine,
                prefer_stdlib_ws=True,
            )
            port = await server.start()
            try:
                async with await ws_compat.connect_ws(f"ws://127.0.0.1:{port}") as ws:
                    first = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                    self.assertEqual(first["type"], "sidecar_status")
                    for idx in range(20):
                        act_id = acts[idx % len(acts)]
                        await ws.send(json.dumps({
                            "type": "director_wake",
                            "request_id": f"m7-soak-{idx}",
                            "reason": "routine_cadence",
                            "context": f"act={act_id}",
                            "world": {"act": act_id, "moon": "none", "tension": float(idx * 4), "is_night": True, "paused": False, "chase_active": False},
                            "players": [{
                                "uuid": "11111111-1111-1111-1111-111111111111",
                                "username": "Alex",
                                "real_name": "Alex",
                                "nicknames": [],
                                "paranoia": 25,
                                "dares": 0,
                                "jumpscared": idx >= 8,
                                "exempt": False,
                                "underground": False,
                                "alone": True,
                                "y": 64,
                                "local_time": "23:15",
                                "battery_pct": 85,
                                "notes": [],
                            }],
                        }))
                        msg = None
                        for _ in range(5):
                            frame = json.loads(await asyncio.wait_for(ws.recv(), timeout=5.0))
                            if frame.get("type") == "director_decision":
                                msg = frame
                                break
                        self.assertIsNotNone(msg, f"Did not receive director_decision for wake {idx}")
                        assert msg is not None
                        self.assertEqual(msg["request_id"], f"m7-soak-{idx}")
                        self.assertFalse(msg["fallback_to_java"])
                        self.assertEqual(validate_director_decision(msg["decision"], SCHEMA_PATH), [])
            finally:
                await server.stop()

        asyncio.run(_scenario())


if __name__ == "__main__":
    unittest.main()
