from __future__ import annotations

import json
import math
import struct
import tempfile
import unittest
from pathlib import Path

from sigma_director import smoke_agy, smoke_stt

ROOT_DIR = Path(__file__).resolve().parents[1]
SCHEMA_PATH = ROOT_DIR / "schemas" / "director_decision.schema.json"


class Phase0OfflineTests(unittest.TestCase):
    def test_director_decision_schema_is_valid_strict_json(self) -> None:
        schema = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
        self.assertEqual(schema["type"], "object")
        self.assertFalse(schema["additionalProperties"])
        for field in (
            "action",
            "target_player",
            "whisper_text",
            "mimicry_source_player",
            "intensity_delta",
            "cooldown_seconds",
            "dossier_updates",
            "reasoning_summary",
        ):
            self.assertIn(field, schema["required"])

    def test_parse_agy_json_envelope_and_validate_decision(self) -> None:
        decision = {
            "action": "ambient_whisper",
            "target_player": "Alex",
            "whisper_text": "Behind you.",
            "mimicry_source_player": None,
            "intensity_delta": 0.15,
            "cooldown_seconds": 180,
            "dossier_updates": [{"player": "Alex", "note": "Isolated deep underground."}],
            "reasoning_summary": "Routine low-intensity Act 1 whisper.",
        }
        envelope = json.dumps({
            "conversation_id": "abc-123",
            "status": "SUCCESS",
            "response": json.dumps(decision),
            "duration_seconds": 3.41,
            "structured_output": decision,
            "usage": {"total_tokens": 1200},
        })
        parsed = smoke_agy.parse_agy_json_envelope(envelope)
        self.assertEqual(parsed["structured_output"]["action"], "ambient_whisper")
        self.assertEqual(smoke_agy.validate_director_decision(parsed["structured_output"], SCHEMA_PATH), [])

    def test_parse_agy_error_envelope_raises(self) -> None:
        err_env = json.dumps({
            "conversation_id": "",
            "status": "ERROR",
            "response": "",
            "error": "Quota exhausted for gemini-4-hydrogen-medium",
        })
        with self.assertRaises(ValueError):
            smoke_agy.parse_agy_json_envelope(err_env)

    def test_validate_director_decision_rejects_bad_payloads(self) -> None:
        bad = {
            "action": "unknown_action",
            "target_player": 123,
            "whisper_text": None,
            "mimicry_source_player": None,
            "intensity_delta": 2.5,
            "cooldown_seconds": True,
            "dossier_updates": [{"player": "Alex"}],
            "reasoning_summary": "bad",
            "extra_field": "forbidden",
        }
        errors = smoke_agy.validate_director_decision(bad)
        self.assertGreaterEqual(len(errors), 5)

    def test_select_fallback_model_picks_third_party_model(self) -> None:
        models_out = (
            "gemini-4-neon-high       Gemini 4 Neon (High)\n"
            "gemini-4-hydrogen-medium Gemini 4 Hydrogen (Medium)\n"
            "claude-haiku-4.5         Claude Haiku 4.5\n"
            "claude-sonnet-4.5        Claude Sonnet 4.5\n"
        )
        chosen = smoke_agy.select_fallback_model(models_out, "gemini-4-hydrogen-medium")
        self.assertEqual(chosen, "claude-haiku-4.5")

    def test_resample_48k_to_16k_preserves_length_and_amplitude(self) -> None:
        # 480 samples at 48 kHz (10 ms) of a 440 Hz half-scale sine -> 160 samples at 16 kHz
        raw = bytearray()
        for i in range(480):
            s = int(round(0.5 * 32767.0 * math.sin(2.0 * math.pi * 440.0 * i / 48_000.0)))
            raw.extend(struct.pack("<h", s))
        out = smoke_stt.resample_pcm16_48k_to_16k(bytes(raw))
        self.assertEqual(len(out), 160)
        peak = max(abs(x) for x in out)
        self.assertGreater(peak, 0.45)
        self.assertLessEqual(peak, 0.55)

    def test_phonetic_gate_accepts_clean_and_near_phonetic_and_rejects_noise(self) -> None:
        ok = smoke_stt.evaluate_phonetic_gate(
            "Wait, did you see that Dank Sheep?",
            avg_logprob=-0.25,
            no_speech_prob=0.04,
            target_phrases=smoke_stt.DEFAULT_TARGET_PHRASES,
        )
        self.assertTrue(ok["passed"])
        self.assertIn("dank sheep", ok["matched_phrases"])

        near = smoke_stt.evaluate_phonetic_gate(
            "wait hero brine is behind us",
            avg_logprob=-0.42,
            no_speech_prob=0.12,
            target_phrases=smoke_stt.DEFAULT_TARGET_PHRASES,
        )
        self.assertTrue(near["passed"])
        self.assertIn("herobrine", near["matched_phrases"])

        low_conf = smoke_stt.evaluate_phonetic_gate(
            "dank sheep",
            avg_logprob=-1.35,
            no_speech_prob=0.10,
            target_phrases=smoke_stt.DEFAULT_TARGET_PHRASES,
        )
        self.assertFalse(low_conf["passed"])

        high_nospeech = smoke_stt.evaluate_phonetic_gate(
            "dank sheep",
            avg_logprob=-0.20,
            no_speech_prob=0.82,
            target_phrases=smoke_stt.DEFAULT_TARGET_PHRASES,
        )
        self.assertFalse(high_nospeech["passed"])

        false_word = smoke_stt.evaluate_phonetic_gate(
            "this heroine story is totally fine",
            avg_logprob=-0.15,
            no_speech_prob=0.05,
            target_phrases=smoke_stt.DEFAULT_TARGET_PHRASES,
        )
        self.assertFalse(false_word["passed"])

    def test_discover_nvidia_lib_dirs_finds_cuda_wheel_libs_and_skips_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            site_dir = Path(tmpdir) / "site-packages"
            cublas_lib = site_dir / "nvidia" / "cublas" / "lib"
            cudnn_lib = site_dir / "nvidia" / "cudnn" / "lib"
            not_a_dir = site_dir / "nvidia" / "bogus" / "lib"
            cublas_lib.mkdir(parents=True)
            cudnn_lib.mkdir(parents=True)
            not_a_dir.parent.mkdir(parents=True)
            not_a_dir.write_text("not a directory", encoding="utf-8")

            found = smoke_stt.discover_nvidia_lib_dirs([site_dir])
            self.assertEqual(found, sorted([cublas_lib, cudnn_lib], key=lambda p: str(p)))

    def test_compute_cuda_vram_delta_mb(self) -> None:
        mib = 1024 * 1024
        total = 4096 * mib
        stats = smoke_stt.compute_cuda_vram_delta_mb(
            free_before_bytes=3900 * mib,
            free_after_bytes=3200 * mib,
            total_bytes=total,
        )
        self.assertAlmostEqual(stats["total_mb"], 4096.0)
        self.assertAlmostEqual(stats["used_before_mb"], 196.0)
        self.assertAlmostEqual(stats["used_after_mb"], 896.0)
        self.assertAlmostEqual(stats["delta_mb"], 700.0)


if __name__ == "__main__":
    unittest.main()
