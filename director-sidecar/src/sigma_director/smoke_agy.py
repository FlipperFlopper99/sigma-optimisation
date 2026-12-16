from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import sys
import time
from pathlib import Path
from typing import Any

VALID_ACTIONS = frozenset({
    "none",
    "ambient_whisper",
    "stalk_sighting",
    "paranoia_hallucination",
    "voice_mimicry",
    "trigger_chase",
    "punish_dare",
    "act_transition",
})

REQUIRED_FIELDS = frozenset({
    "action",
    "target_player",
    "whisper_text",
    "mimicry_source_player",
    "intensity_delta",
    "cooldown_seconds",
    "dossier_updates",
    "reasoning_summary",
})

DEFAULT_PROMPT = (
    "Act 1, Day 3, 22:15 local time. Player 'Alex' is alone at y=-32 mining iron. "
    "Transcript: 'Wait did something just move behind me?' "
    "Select a subtle tension action or ambient_whisper and return strict JSON."
)


def parse_agy_json_envelope(raw_stdout: str) -> dict[str, Any]:
    text = raw_stdout.strip()
    if not text:
        raise ValueError("Empty stdout from agy CLI")

    data: dict[str, Any] | None = None
    try:
        parsed = json.loads(text)
        if isinstance(parsed, dict):
            data = parsed
    except json.JSONDecodeError:
        for line in reversed(text.splitlines()):
            line = line.strip()
            if not line:
                continue
            try:
                parsed = json.loads(line)
                if isinstance(parsed, dict):
                    data = parsed
                    break
            except json.JSONDecodeError:
                continue

    if data is None:
        raise ValueError(f"Could not parse JSON envelope from agy stdout: {text[:240]}")

    status = data.get("status")
    if status != "SUCCESS":
        raise ValueError(f"agy returned non-SUCCESS status={status!r}: {data.get('error', '')}")

    structured = data.get("structured_output")
    if structured is None and isinstance(data.get("response"), str):
        try:
            structured = json.loads(data["response"])
        except json.JSONDecodeError as exc:
            raise ValueError(f"Missing structured_output and response is not JSON: {exc}") from exc

    if not isinstance(structured, dict):
        raise ValueError(f"structured_output must be a JSON object, got {type(structured).__name__}")

    return {
        "conversation_id": data.get("conversation_id", ""),
        "duration_seconds": data.get("duration_seconds"),
        "usage": data.get("usage", {}),
        "structured_output": structured,
        "raw": data,
    }


def validate_director_decision(
    payload: Any,
    schema_path: Path | None = None,
) -> list[str]:
    errors: list[str] = []
    if not isinstance(payload, dict):
        return [f"Expected JSON object, got {type(payload).__name__}"]

    keys = set(payload.keys())
    missing = sorted(REQUIRED_FIELDS - keys)
    extra = sorted(keys - REQUIRED_FIELDS)
    if missing:
        errors.append(f"Missing required fields: {missing}")
    if extra:
        errors.append(f"Unexpected additional properties: {extra}")

    action = payload.get("action")
    if action not in VALID_ACTIONS:
        errors.append(f"Invalid action={action!r}; must be one of {sorted(VALID_ACTIONS)}")

    for nullable_str_key in ("target_player", "whisper_text", "mimicry_source_player"):
        val = payload.get(nullable_str_key)
        if val is not None and not isinstance(val, str):
            errors.append(f"{nullable_str_key} must be string or null, got {type(val).__name__}")

    intensity = payload.get("intensity_delta")
    if isinstance(intensity, bool) or not isinstance(intensity, (int, float)):
        errors.append(f"intensity_delta must be number, got {type(intensity).__name__}")
    elif not (-1.0 <= float(intensity) <= 1.0):
        errors.append(f"intensity_delta={intensity} out of range [-1.0, 1.0]")

    cooldown = payload.get("cooldown_seconds")
    if isinstance(cooldown, bool) or not isinstance(cooldown, int):
        errors.append(f"cooldown_seconds must be integer, got {type(cooldown).__name__}")
    elif not (0 <= cooldown <= 900):
        errors.append(f"cooldown_seconds={cooldown} out of range [0, 900]")

    updates = payload.get("dossier_updates")
    if not isinstance(updates, list):
        errors.append(f"dossier_updates must be array, got {type(updates).__name__}")
    else:
        for idx, item in enumerate(updates):
            if not isinstance(item, dict):
                errors.append(f"dossier_updates[{idx}] must be object")
                continue
            item_keys = set(item.keys())
            if item_keys != {"player", "note"}:
                errors.append(f"dossier_updates[{idx}] keys must be ['player', 'note'], got {sorted(item_keys)}")
            if not isinstance(item.get("player"), str) or not isinstance(item.get("note"), str):
                errors.append(f"dossier_updates[{idx}] player and note must be strings")

    reasoning = payload.get("reasoning_summary")
    if not isinstance(reasoning, str):
        errors.append(f"reasoning_summary must be string, got {type(reasoning).__name__}")

    if schema_path is not None and schema_path.exists():
        try:
            import jsonschema  # type: ignore

            schema = json.loads(schema_path.read_text(encoding="utf-8"))
            jsonschema.validate(instance=payload, schema=schema)
        except ImportError:
            pass
        except Exception as exc:
            errors.append(f"jsonschema validation failed: {exc}")

    return errors


def parse_usage_buckets(raw_stdout: str) -> list[dict[str, Any]]:
    text = raw_stdout.strip()
    if not text:
        return []
    parsed = json.loads(text)
    if isinstance(parsed, list):
        return [b for b in parsed if isinstance(b, dict)]
    if isinstance(parsed, dict):
        for key in ("buckets", "quotas", "limits", "usage", "models"):
            val = parsed.get(key)
            if isinstance(val, list):
                return [b for b in val if isinstance(b, dict)]
        if "response" in parsed and isinstance(parsed["response"], str):
            try:
                inner = json.loads(parsed["response"])
                if isinstance(inner, list):
                    return [b for b in inner if isinstance(b, dict)]
                if isinstance(inner, dict):
                    return [inner]
            except json.JSONDecodeError:
                pass
        return [parsed]
    return []


def select_fallback_model(models_output: str, primary_model: str) -> str | None:
    """
    Pick a non-Gemini third-party model slug from `agy models` output
    (e.g., Claude Haiku/Sonnet) for Tier B quota fallback verification.
    """
    preferred_tokens = ("claude-haiku", "claude-sonnet", "claude", "gpt-4", "gpt-")
    candidates: list[str] = []

    for line in models_output.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        slug = stripped.split()[0].strip()
        if not re.fullmatch(r"[a-z0-9][a-z0-9._-]+", slug):
            continue
        if slug == primary_model or slug.startswith("gemini-"):
            continue
        candidates.append(slug)

    for token in preferred_tokens:
        for slug in candidates:
            if token in slug:
                return slug
    return candidates[0] if candidates else None


async def _run_cli(args: list[str], timeout_s: float) -> tuple[int, str, str, float]:
    start = time.monotonic()
    proc = await asyncio.create_subprocess_exec(
        *args,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        stdout_b, stderr_b = await asyncio.wait_for(proc.communicate(), timeout=timeout_s)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        raise TimeoutError(f"Command timed out after {timeout_s:.1f}s: {' '.join(args)}")
    elapsed = time.monotonic() - start
    return (
        proc.returncode or 0,
        stdout_b.decode("utf-8", errors="replace"),
        stderr_b.decode("utf-8", errors="replace"),
        elapsed,
    )


async def run_single_shot(
    model: str,
    prompt: str,
    schema_path: Path,
    timeout_s: int,
) -> dict[str, Any]:
    cmd = [
        "agy",
        "-p",
        prompt,
        "--model",
        model,
        "--output-format",
        "json",
        "--json-schema",
        str(schema_path),
        "--print-timeout",
        f"{timeout_s}s",
    ]
    code, stdout, stderr, wall_s = await _run_cli(cmd, timeout_s=float(timeout_s) + 5.0)
    if code != 0:
        raise RuntimeError(f"agy exit={code} stderr={stderr.strip()[:400]} stdout={stdout.strip()[:400]}")

    envelope = parse_agy_json_envelope(stdout)
    errors = validate_director_decision(envelope["structured_output"], schema_path=schema_path)
    if errors:
        raise ValueError(f"Schema errors for model={model}: {errors}")

    return {
        "model": model,
        "wall_seconds": round(wall_s, 3),
        "cli_duration_seconds": envelope["duration_seconds"],
        "usage": envelope["usage"],
        "action": envelope["structured_output"]["action"],
        "structured_output": envelope["structured_output"],
    }


async def run_warm_stream_benchmark(
    model: str,
    schema_path: Path,
    prompts: list[str],
    timeout_s: int,
) -> list[dict[str, Any]]:
    cmd = [
        "agy",
        "--input-format",
        "stream-json",
        "--output-format",
        "stream-json",
        "--model",
        model,
        "--json-schema",
        str(schema_path),
    ]
    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    assert proc.stdin is not None and proc.stdout is not None

    results: list[dict[str, Any]] = []
    try:
        for idx, prompt in enumerate(prompts):
            msg = json.dumps({"event": "user", "message": {"content": prompt}}) + "\n"
            t0 = time.monotonic()
            proc.stdin.write(msg.encode("utf-8"))
            await proc.stdin.drain()

            turn_result: dict[str, Any] | None = None
            while True:
                line_b = await asyncio.wait_for(proc.stdout.readline(), timeout=float(timeout_s))
                if not line_b:
                    raise EOFError("agy stream-json closed stdout before emitting result")
                line = line_b.decode("utf-8", errors="replace").strip()
                if not line:
                    continue
                ev = json.loads(line)
                if ev.get("event") == "result":
                    turn_result = ev.get("result", {})
                    break

            elapsed = time.monotonic() - t0
            if turn_result is None or turn_result.get("status") != "SUCCESS":
                raise RuntimeError(f"Stream turn {idx} failed: {turn_result}")
            structured = turn_result.get("structured_output")
            errors = validate_director_decision(structured, schema_path=schema_path)
            if errors:
                raise ValueError(f"Stream turn {idx} schema errors: {errors}")

            results.append({
                "turn": idx + 1,
                "wall_seconds": round(elapsed, 3),
                "action": structured["action"],
            })
    finally:
        if proc.stdin and not proc.stdin.is_closing():
            proc.stdin.close()
        try:
            await asyncio.wait_for(proc.wait(), timeout=5.0)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()

    return results


async def run_smoke_suite(args: argparse.Namespace) -> int:
    schema_path = Path(args.schema).resolve()
    if not schema_path.exists():
        print(f"[FAIL] Schema not found: {schema_path}", file=sys.stderr)
        return 1

    dbus_addr = os.environ.get("DBUS_SESSION_BUS_ADDRESS", "")
    print(f"[Phase 0.3] DBUS_SESSION_BUS_ADDRESS={'SET' if dbus_addr else 'UNSET'} schema={schema_path}")

    # 1. Check quota buckets via `agy usage --json`
    try:
        code, usage_out, usage_err, _ = await _run_cli(["agy", "usage", "--json"], timeout_s=15.0)
        if code == 0:
            buckets = parse_usage_buckets(usage_out)
            print(f"[Quota] Retrieved {len(buckets)} bucket(s): {json.dumps(buckets)[:300]}")
        else:
            print(f"[WARN] agy usage --json exited {code}: {usage_err.strip()}")
    except Exception as exc:
        print(f"[WARN] Could not query agy usage --json: {exc}")

    # 2. Discover Tier B fallback model if not explicitly provided
    fallback_model = args.fallback
    if not fallback_model:
        try:
            code, models_out, _, _ = await _run_cli(["agy", "models"], timeout_s=10.0)
            if code == 0:
                fallback_model = select_fallback_model(models_out, args.primary)
        except Exception as exc:
            print(f"[WARN] Could not query agy models: {exc}")
    print(f"[Models] primary={args.primary} fallback={fallback_model or 'NONE_FOUND'}")

    # 3. Cold-start latency & structured output verification (Tier A)
    primary_latencies: list[float] = []
    for i in range(args.runs):
        res = await run_single_shot(args.primary, DEFAULT_PROMPT, schema_path, args.timeout)
        primary_latencies.append(res["wall_seconds"])
        print(
            f"[Tier A #{i + 1}] model={res['model']} wall={res['wall_seconds']}s "
            f"cli={res['cli_duration_seconds']}s action={res['action']}"
        )

    avg_cold = sum(primary_latencies) / len(primary_latencies)
    print(f"[Tier A Summary] runs={len(primary_latencies)} avg_wall={avg_cold:.3f}s max_wall={max(primary_latencies):.3f}s")

    # 4. Warm stream-json benchmark (optional)
    if not args.skip_stream:
        stream_res = await run_warm_stream_benchmark(
            args.primary,
            schema_path,
            [
                DEFAULT_PROMPT,
                "Follow-up: Player 'Alex' ignored a subtle cave noise and typed 'lol fake lag'. Respond with JSON.",
            ],
            args.timeout,
        )
        print(f"[Warm Stream] turns={stream_res}")

    # 5. Tier B fallback verification
    fallback_ok = False
    if fallback_model:
        fb_res = await run_single_shot(fallback_model, DEFAULT_PROMPT, schema_path, args.timeout)
        fallback_ok = True
        print(
            f"[Tier B Fallback] model={fb_res['model']} wall={fb_res['wall_seconds']}s "
            f"action={fb_res['action']} PASS"
        )
    else:
        print("[WARN] No non-Gemini fallback model found via `agy models`; Tier B check skipped.")

    print(f"[SUMMARY] primary=PASS avg_cold_s={avg_cold:.3f} tier_b={'PASS' if fallback_ok else 'SKIPPED'}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    default_schema = Path(__file__).resolve().parents[2] / "schemas" / "director_decision.schema.json"
    parser = argparse.ArgumentParser(description="Phase 0.3 Headless agy CLI & Quota Fallback Smoke Test")
    parser.add_argument("--primary", default="gemini-4-hydrogen-medium", help="Primary Tier A agy model slug")
    parser.add_argument("--fallback", default="", help="Explicit Tier B fallback model slug")
    parser.add_argument("--runs", type=int, default=3, help="Number of cold-start -p runs")
    parser.add_argument("--timeout", type=int, default=25, help="Per-call agy timeout in seconds")
    parser.add_argument("--schema", default=str(default_schema), help="Path to director_decision.schema.json")
    parser.add_argument("--skip-stream", action="store_true", help="Skip warm stream-json multi-turn probe")
    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    try:
        return asyncio.run(run_smoke_suite(args))
    except Exception as exc:
        print(f"[FAIL] Phase 0.3 agy smoke check failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
