from __future__ import annotations

import asyncio
import json
import os
import re
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from sigma_director.smoke_agy import (
    _run_cli,
    parse_agy_json_envelope,
    parse_usage_buckets,
    select_fallback_model,
    validate_director_decision,
)

DEFAULT_SCHEMA_PATH = Path(__file__).resolve().parents[2] / "schemas" / "director_decision.schema.json"

_QUOTA_RE = re.compile(
    r"(quota|exhausted|429|rate[_\s-]*limit|limit[_\s-]*reached|capacity|insufficient|credit|\b0%)",
    re.IGNORECASE,
)

CliRunner = Callable[[list[str], float], Awaitable[tuple[int, str, str, float]]]
FallbackCallback = Callable[[str, str, str, str], Awaitable[None]]


@dataclass
class AgyConfig:
    schema_path: Path = DEFAULT_SCHEMA_PATH
    tier_a_model: str = os.environ.get("SIGMA_TIER_A_MODEL", "gemini-4-hydrogen-medium")
    tier_a_heavy_model: str = os.environ.get("SIGMA_TIER_A_HEAVY_MODEL", "gemini-4-carbon-medium")
    tier_b_model: str = os.environ.get("SIGMA_TIER_B_MODEL", "")
    timeout_s: int = 45
    mode: str = "auto"  # auto | stream | oneshot | mock
    quota_retry_cooldown_s: float = 900.0
    simulate_quota_exhaustion: str = "none"  # none | tier_a | all


@dataclass(frozen=True)
class OrchestratorResult:
    tier: str  # tier_a | tier_b | tier_c
    model: str
    decision: dict[str, Any] | None
    fallback_to_java: bool
    wall_seconds: float
    error: str
    reason: str


class QuotaExhaustedError(RuntimeError):
    """Raised when an AI bucket reports zero remaining quota."""


def is_quota_exhausted_error(text: str) -> bool:
    if not text:
        return False
    return bool(_QUOTA_RE.search(text))


def _extract_percent(bucket: dict[str, Any]) -> float | None:
    for key in (
        "remaining_percent",
        "remainingPercent",
        "percent_remaining",
        "percentRemaining",
        "remaining",
        "quota_remaining_percent",
    ):
        val = bucket.get(key)
        if isinstance(val, (int, float)) and not isinstance(val, bool):
            return float(val)
        if isinstance(val, str):
            cleaned = val.strip().rstrip("%")
            try:
                return float(cleaned)
            except ValueError:
                continue
    return None


def inspect_bucket_exhaustion(buckets: list[dict[str, Any]]) -> dict[str, bool | None]:
    """
    Examines `agy usage --json` buckets and returns whether Tier A (Gemini)
    or Tier B (third-party Pro) buckets are visibly exhausted (True <= 0%,
    False > 0%, None when no matching bucket entry was observed).
    """
    tier_a_exhausted: bool | None = None
    tier_b_exhausted: bool | None = None
    for b in buckets:
        pct = _extract_percent(b)
        if pct is None:
            continue
        ident = " ".join(
            str(b.get(k, ""))
            for k in ("bucket", "name", "provider", "model", "id", "tier", "label")
        ).lower()
        is_exhausted = pct <= 0.0
        if any(tok in ident for tok in ("gemini", "google", "hydrogen", "carbon", "neon", "tier_a")):
            tier_a_exhausted = True if (tier_a_exhausted is True or is_exhausted) else False
        elif any(tok in ident for tok in ("claude", "anthropic", "gpt", "openai", "third", "partner", "tier_b")):
            tier_b_exhausted = True if (tier_b_exhausted is True or is_exhausted) else False
    return {"tier_a": tier_a_exhausted, "tier_b": tier_b_exhausted}


def build_director_prompt(
    wake_payload: dict[str, Any],
    recent_transcripts: list[dict[str, Any]],
    mimicry_speakers: list[str],
) -> str:
    world = wake_payload.get("world") or {}
    players = wake_payload.get("players") or []
    reason = str(wake_payload.get("reason") or "routine_cadence")
    trigger_context = str(wake_payload.get("context") or "")

    compact_players = []
    for p in players[:12]:
        compact_players.append(
            {
                "username": p.get("username", ""),
                "real_name": p.get("real_name", ""),
                "nicknames": (p.get("nicknames") or [])[:4],
                "paranoia": p.get("paranoia", 0),
                "dares": p.get("dares", 0),
                "jumpscared": p.get("jumpscared", False),
                "exempt": p.get("exempt", False),
                "underground": p.get("underground", False),
                "alone": p.get("alone", False),
                "y": p.get("y", 64),
                "local_time": p.get("local_time", ""),
                "battery_pct": p.get("battery_pct", -1),
                "notes": (p.get("notes") or [])[-3:],
            }
        )

    compact_transcripts = [
        {
            "speaker": t.get("speaker", ""),
            "text": str(t.get("text", ""))[:180],
            "source": t.get("source", "voice"),
        }
        for t in recent_transcripts[-10:]
    ]

    context_doc = {
        "wake_reason": reason,
        "trigger_context": trigger_context,
        "world": {
            "act": world.get("act", "act1"),
            "moon": world.get("moon", "none"),
            "tension": world.get("tension", 0.0),
            "is_night": world.get("is_night", False),
            "paused": world.get("paused", False),
            "chase_active": world.get("chase_active", False),
        },
        "online_players": compact_players,
        "recent_transcripts": compact_transcripts,
        "available_mimicry_speakers": mimicry_speakers[:10],
    }

    return (
        "You are the unseen AI Horror Director for Sigma Optimisation (Minecraft SMP). "
        "Decide the next subtle, escalating psychological horror beat based strictly on the state below. "
        "Respect pacing: never pick exempt players, avoid spamming chases when chase_active is true, "
        "use voice_mimicry only if available_mimicry_speakers is non-empty, use punish_dare only on real "
        "provocations/dares, and use act_transition only when progression warrants it.\n"
        "Return ONLY valid JSON matching the enforced schema.\n"
        f"STATE:\n{json.dumps(context_doc, separators=(',', ':'))}"
    )


class AgyStreamSession:
    """Persistent warm `agy --input-format stream-json --output-format stream-json` worker."""

    def __init__(self, model: str, schema_path: Path, max_turns: int = 12) -> None:
        self.model = model
        self.schema_path = schema_path
        self.max_turns = max_turns
        self._proc: asyncio.subprocess.Process | None = None
        self._turns = 0

    @property
    def is_alive(self) -> bool:
        return (
            self._proc is not None
            and self._proc.returncode is None
            and self._proc.stdin is not None
            and not self._proc.stdin.is_closing()
            and self._turns < self.max_turns
        )

    async def start(self) -> None:
        await self.close()
        cmd = [
            "agy",
            "--input-format",
            "stream-json",
            "--output-format",
            "stream-json",
            "--model",
            self.model,
            "--json-schema",
            str(self.schema_path),
        ]
        self._proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        self._turns = 0

    async def send_turn(self, prompt: str, timeout_s: float) -> tuple[dict[str, Any], float]:
        if not self.is_alive:
            await self.start()
        assert self._proc is not None and self._proc.stdin is not None and self._proc.stdout is not None

        msg = json.dumps({"event": "user", "message": {"content": prompt}}) + "\n"
        t0 = time.monotonic()
        self._proc.stdin.write(msg.encode("utf-8"))
        await self._proc.stdin.drain()

        turn_result: dict[str, Any] | None = None
        while True:
            line_b = await asyncio.wait_for(self._proc.stdout.readline(), timeout=timeout_s)
            if not line_b:
                err_txt = ""
                if self._proc.stderr is not None:
                    try:
                        err_txt = (await asyncio.wait_for(self._proc.stderr.read(), timeout=0.5)).decode("utf-8", errors="replace")
                    except Exception:
                        pass
                raise EOFError(f"agy stream-json closed stdout before emitting result: {err_txt[:240]}")
            line = line_b.decode("utf-8", errors="replace").strip()
            if not line:
                continue
            ev = json.loads(line)
            if ev.get("event") == "result":
                turn_result = ev.get("result", {})
                break

        wall_s = time.monotonic() - t0
        self._turns += 1
        if turn_result is None or turn_result.get("status") != "SUCCESS":
            err = str((turn_result or {}).get("error") or (turn_result or {}).get("status") or "stream error")
            if is_quota_exhausted_error(err):
                raise QuotaExhaustedError(err)
            raise RuntimeError(f"agy stream-json turn failed: {err}")

        structured = turn_result.get("structured_output")
        if structured is None and isinstance(turn_result.get("response"), str):
            structured = json.loads(turn_result["response"])
        if not isinstance(structured, dict):
            raise ValueError("Missing structured_output object in stream-json result")
        return structured, wall_s

    async def close(self) -> None:
        proc = self._proc
        self._proc = None
        self._turns = 0
        if proc is None:
            return
        try:
            if proc.stdin and not proc.stdin.is_closing():
                proc.stdin.close()
        except Exception:
            pass
        try:
            await asyncio.wait_for(proc.wait(), timeout=2.5)
        except Exception:
            try:
                proc.kill()
                await proc.wait()
            except Exception:
                pass


class AgyOrchestrator:
    """
    Event-driven headless `agy` CLI orchestrator enforcing 3-tier quota fallback:
      Tier A (Google AI Pro Gemini: Hydrogen / Carbon)
        -> Tier B (Third-party Google AI Pro bucket via `agy models`)
        -> Tier C (Deterministic Java Director fallback)
    """

    def __init__(
        self,
        config: AgyConfig | None = None,
        *,
        cli_runner: CliRunner | None = None,
        stream_factory: Callable[[str, Path], AgyStreamSession] | None = None,
    ) -> None:
        self.config = config or AgyConfig()
        self._cli_runner = cli_runner or _run_cli
        self._stream_factory = stream_factory or (lambda m, s: AgyStreamSession(m, s))
        self._call_lock = asyncio.Lock()
        self._stream_sessions: dict[str, AgyStreamSession] = {}
        self._discovered_tier_b: str | None = self.config.tier_b_model.strip() or None
        self._available_models_cache: set[str] | None = None
        self._tier_a_exhausted_until = 0.0
        self._tier_b_exhausted_until = 0.0
        self._last_usage_check_mono = 0.0
        self.active_tier = "tier_a"
        self.active_model = self.config.tier_a_model
        self.last_wall_seconds = 0.0

    async def close(self) -> None:
        for sess in list(self._stream_sessions.values()):
            await sess.close()
        self._stream_sessions.clear()

    async def decide(
        self,
        wake_payload: dict[str, Any],
        recent_transcripts: list[dict[str, Any]],
        mimicry_speakers: list[str],
        *,
        on_fallback: FallbackCallback | None = None,
    ) -> OrchestratorResult:
        async with self._call_lock:
            return await self._decide_locked(
                wake_payload,
                recent_transcripts,
                mimicry_speakers,
                on_fallback=on_fallback,
            )

    async def _decide_locked(
        self,
        wake_payload: dict[str, Any],
        recent_transcripts: list[dict[str, Any]],
        mimicry_speakers: list[str],
        *,
        on_fallback: FallbackCallback | None,
    ) -> OrchestratorResult:
        sim = (self.config.simulate_quota_exhaustion or "none").lower()
        prompt = build_director_prompt(wake_payload, recent_transcripts, mimicry_speakers)
        reason = str(wake_payload.get("reason") or "routine_cadence")
        require_heavy = bool(wake_payload.get("require_heavy_model")) or reason in ("dare_candidate", "act_transition")

        if self.config.mode == "mock":
            return await self._decide_mock(wake_payload, mimicry_speakers, sim, on_fallback)

        await self._refresh_usage_if_due()
        now_mono = time.monotonic()

        # 1. Try Tier A (unless exhausted or simulated exhausted)
        tier_a_blocked = sim in ("tier_a", "all") or now_mono < self._tier_a_exhausted_until
        tier_a_model = await self._select_tier_a_model(require_heavy)

        if not tier_a_blocked:
            try:
                decision, wall_s = await self._invoke_model(tier_a_model, prompt)
                self.active_tier = "tier_a"
                self.active_model = tier_a_model
                self.last_wall_seconds = wall_s
                return OrchestratorResult(
                    tier="tier_a",
                    model=tier_a_model,
                    decision=decision,
                    fallback_to_java=False,
                    wall_seconds=round(wall_s, 3),
                    error="",
                    reason="ok",
                )
            except QuotaExhaustedError as exc:
                self._tier_a_exhausted_until = now_mono + self.config.quota_retry_cooldown_s
                tier_b_cand = await self._resolve_tier_b_model(tier_a_model)
                if on_fallback:
                    await on_fallback("tier_a", "tier_b" if tier_b_cand else "tier_c", tier_b_cand or "deterministic-java", str(exc))
            except Exception as exc:
                # Non-quota CLI failure (missing binary / transient timeout) -> safe Tier C fallback
                self.active_tier = "tier_c"
                self.active_model = "deterministic-java"
                if on_fallback:
                    await on_fallback("tier_a", "tier_c", "deterministic-java", str(exc))
                return OrchestratorResult(
                    tier="tier_c",
                    model="deterministic-java",
                    decision=None,
                    fallback_to_java=True,
                    wall_seconds=0.0,
                    error=str(exc),
                    reason="tier_a_error_fallback_java",
                )
        elif sim in ("tier_a", "all"):
            tier_b_cand = await self._resolve_tier_b_model(tier_a_model)
            if on_fallback:
                await on_fallback(
                    "tier_a",
                    "tier_b" if (tier_b_cand and sim != "all") else "tier_c",
                    tier_b_cand if (tier_b_cand and sim != "all") else "deterministic-java",
                    "Simulated Tier A quota exhaustion (0%)",
                )

        # 2. Try Tier B (third-party Pro quota bucket)
        tier_b_model = await self._resolve_tier_b_model(tier_a_model)
        tier_b_blocked = sim == "all" or now_mono < self._tier_b_exhausted_until or not tier_b_model

        if not tier_b_blocked and tier_b_model:
            try:
                decision, wall_s = await self._invoke_model(tier_b_model, prompt)
                self.active_tier = "tier_b"
                self.active_model = tier_b_model
                self.last_wall_seconds = wall_s
                return OrchestratorResult(
                    tier="tier_b",
                    model=tier_b_model,
                    decision=decision,
                    fallback_to_java=False,
                    wall_seconds=round(wall_s, 3),
                    error="",
                    reason="tier_b_fallback_ok",
                )
            except QuotaExhaustedError as exc:
                self._tier_b_exhausted_until = now_mono + self.config.quota_retry_cooldown_s
                if on_fallback:
                    await on_fallback("tier_b", "tier_c", "deterministic-java", str(exc))
            except Exception as exc:
                self.active_tier = "tier_c"
                self.active_model = "deterministic-java"
                if on_fallback:
                    await on_fallback("tier_b", "tier_c", "deterministic-java", str(exc))
                return OrchestratorResult(
                    tier="tier_c",
                    model="deterministic-java",
                    decision=None,
                    fallback_to_java=True,
                    wall_seconds=0.0,
                    error=str(exc),
                    reason="tier_b_error_fallback_java",
                )
        elif sim == "all":
            if on_fallback:
                await on_fallback("tier_b", "tier_c", "deterministic-java", "Simulated all-bucket quota exhaustion (0%)")

        # 3. Tier C: Offline / Deterministic Java Director fallback
        self.active_tier = "tier_c"
        self.active_model = "deterministic-java"
        return OrchestratorResult(
            tier="tier_c",
            model="deterministic-java",
            decision=None,
            fallback_to_java=True,
            wall_seconds=0.0,
            error="All AI quota buckets exhausted or unavailable",
            reason="tier_c_deterministic_fallback",
        )

    async def _decide_mock(
        self,
        wake_payload: dict[str, Any],
        mimicry_speakers: list[str],
        sim: str,
        on_fallback: FallbackCallback | None,
    ) -> OrchestratorResult:
        if sim == "all":
            if on_fallback:
                await on_fallback("tier_a", "tier_b", self.config.tier_b_model or "claude-haiku-4.5", "Simulated Tier A quota 0%")
                await on_fallback("tier_b", "tier_c", "deterministic-java", "Simulated Tier B quota 0%")
            self.active_tier = "tier_c"
            self.active_model = "deterministic-java"
            return OrchestratorResult(
                tier="tier_c",
                model="deterministic-java",
                decision=None,
                fallback_to_java=True,
                wall_seconds=0.002,
                error="Simulated all-bucket quota exhaustion",
                reason="simulated_tier_c",
            )

        tier = "tier_a"
        model = self.config.tier_a_model
        if sim == "tier_a":
            tier = "tier_b"
            model = self.config.tier_b_model.strip() or "claude-haiku-4.5"
            if on_fallback:
                await on_fallback("tier_a", "tier_b", model, "Simulated Tier A quota 0%")

        players = [p for p in (wake_payload.get("players") or []) if not p.get("exempt")]
        target = players[0] if players else None
        target_name = str(target.get("username")) if target else None
        reason = str(wake_payload.get("reason") or "routine_cadence")

        if reason == "dare_candidate" and target_name:
            action = "punish_dare"
            whisper = None
            mimicry_src = None
            delta = 0.25
        elif mimicry_speakers and reason in ("lone_underground", "post_chase"):
            action = "voice_mimicry"
            whisper = None
            mimicry_src = mimicry_speakers[0]
            delta = 0.20
        elif target_name:
            action = "ambient_whisper"
            personal = str(target.get("real_name") or target_name)
            whisper = f"Did you hear that, {personal}?"
            mimicry_src = None
            delta = 0.12
        else:
            action = "none"
            whisper = None
            mimicry_src = None
            delta = 0.0

        decision = {
            "action": action,
            "target_player": target_name,
            "whisper_text": whisper,
            "mimicry_source_player": mimicry_src,
            "intensity_delta": delta,
            "cooldown_seconds": 120,
            "dossier_updates": (
                [{"player": target_name, "note": f"AI Director observed wake ({reason})."}]
                if target_name
                else []
            ),
            "reasoning_summary": f"Mock {tier} director decision for wake={reason}.",
        }
        errs = validate_director_decision(decision, schema_path=self.config.schema_path)
        if errs:
            raise ValueError(f"Mock decision failed schema validation: {errs}")

        self.active_tier = tier
        self.active_model = model
        self.last_wall_seconds = 0.005
        return OrchestratorResult(
            tier=tier,
            model=model,
            decision=decision,
            fallback_to_java=False,
            wall_seconds=0.005,
            error="",
            reason=f"mock_{tier}",
        )

    async def _invoke_model(self, model: str, prompt: str) -> tuple[dict[str, Any], float]:
        mode = (self.config.mode or "auto").lower()
        if mode in ("auto", "stream"):
            try:
                sess = self._stream_sessions.get(model)
                if sess is None:
                    sess = self._stream_factory(model, self.config.schema_path)
                    self._stream_sessions[model] = sess
                structured, wall_s = await sess.send_turn(prompt, float(self.config.timeout_s))
                errors = validate_director_decision(structured, schema_path=self.config.schema_path)
                if errors:
                    raise ValueError(f"Schema validation errors: {errors}")
                return structured, wall_s
            except QuotaExhaustedError:
                raise
            except Exception:
                old = self._stream_sessions.pop(model, None)
                if old is not None:
                    await old.close()
                if mode == "stream":
                    raise

        # Single-shot `agy -p ... --output-format json --json-schema ...`
        cmd = [
            "agy",
            "-p",
            prompt,
            "--model",
            model,
            "--output-format",
            "json",
            "--json-schema",
            str(self.config.schema_path),
            "--print-timeout",
            f"{int(self.config.timeout_s)}s",
        ]
        code, stdout, stderr, wall_s = await self._cli_runner(cmd, float(self.config.timeout_s) + 5.0)
        combined = f"{stderr}\n{stdout}"
        if code != 0:
            if is_quota_exhausted_error(combined):
                raise QuotaExhaustedError(combined.strip()[:300])
            raise RuntimeError(f"agy exit={code}: {combined.strip()[:300]}")

        try:
            envelope = parse_agy_json_envelope(stdout)
        except ValueError as exc:
            if is_quota_exhausted_error(str(exc)) or is_quota_exhausted_error(combined):
                raise QuotaExhaustedError(str(exc)) from exc
            raise

        structured = envelope["structured_output"]
        errors = validate_director_decision(structured, schema_path=self.config.schema_path)
        if errors:
            raise ValueError(f"Schema validation errors for {model}: {errors}")
        return structured, wall_s

    async def _select_tier_a_model(self, require_heavy: bool) -> str:
        if not require_heavy:
            return self.config.tier_a_model
        available = await self._discover_available_models()
        if available is None or self.config.tier_a_heavy_model in available:
            return self.config.tier_a_heavy_model
        for alt in ("gemini-4-neon-high", "gemini-4-carbon-high", self.config.tier_a_model):
            if alt in available:
                return alt
        return self.config.tier_a_model

    async def _resolve_tier_b_model(self, primary_model: str) -> str | None:
        if self._discovered_tier_b:
            return self._discovered_tier_b
        try:
            code, out, _, _ = await self._cli_runner(["agy", "models"], 10.0)
            if code == 0 and out.strip():
                self._cache_models_output(out)
                picked = select_fallback_model(out, primary_model)
                if picked:
                    self._discovered_tier_b = picked
                    return picked
        except Exception:
            pass
        return None

    async def _discover_available_models(self) -> set[str] | None:
        if self._available_models_cache is not None:
            return self._available_models_cache
        try:
            code, out, _, _ = await self._cli_runner(["agy", "models"], 10.0)
            if code == 0 and out.strip():
                self._cache_models_output(out)
                return self._available_models_cache
        except Exception:
            pass
        return None

    def _cache_models_output(self, models_output: str) -> None:
        slugs: set[str] = set()
        for line in models_output.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            slug = stripped.split()[0].strip()
            if re.fullmatch(r"[a-z0-9][a-z0-9._-]+", slug):
                slugs.add(slug)
        if slugs:
            self._available_models_cache = slugs

    async def _refresh_usage_if_due(self) -> None:
        now_mono = time.monotonic()
        if (now_mono - self._last_usage_check_mono) < 60.0:
            return
        self._last_usage_check_mono = now_mono
        try:
            code, out, _, _ = await self._cli_runner(["agy", "usage", "--json"], 10.0)
            if code == 0 and out.strip():
                buckets = parse_usage_buckets(out)
                status = inspect_bucket_exhaustion(buckets)
                if status["tier_a"] is True:
                    self._tier_a_exhausted_until = max(self._tier_a_exhausted_until, now_mono + 120.0)
                elif status["tier_a"] is False:
                    # Quota reset detected -> clear early cooldown
                    if self._tier_a_exhausted_until > now_mono:
                        self._tier_a_exhausted_until = 0.0
                if status["tier_b"] is True:
                    self._tier_b_exhausted_until = max(self._tier_b_exhausted_until, now_mono + 120.0)
                elif status["tier_b"] is False:
                    if self._tier_b_exhausted_until > now_mono:
                        self._tier_b_exhausted_until = 0.0
        except Exception:
            pass
