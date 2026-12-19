"""JSONL telemetry tracer, secret scrubber, drift monitor, and closed-loop failure capture."""

from __future__ import annotations

import hashlib
import json
import re
import threading
from collections import defaultdict, deque
from pathlib import Path
from typing import Any

from backend.config import Settings, get_settings
from backend.schemas import FlagFailureRequest, TraceSpan, utc_now_iso

_MODEL_TIERS: tuple[str, ...] = (
    "input_checks",
    "tier1_fast",
    "tier2_frontier",
    "degraded_local",
)

_DRIFT_ERROR_STATUSES: frozenset[str] = frozenset({"ERROR", "DEGRADED", "FAILED", "REJECT", "TIMEOUT"})

# Scrub patterns ordered from most specific to general so no partial secrets survive.
_SCRUB_RULES: tuple[tuple[re.Pattern[str], str], ...] = (
    (
        re.compile(
            r"\b((?:password|passwd|passcode|pin|otp|cvv)\s*(?:[:=]|\bis\b)\s*)[^\s,;]+", re.IGNORECASE
        ),
        r"\1[REDACTED]",
    ),
    (re.compile(r"\bfw_[A-Za-z0-9_-]{20,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"AIza[0-9A-Za-z_\-]{10,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"sk-(?:ant-|proj-|live-|test-)?[0-9A-Za-z_\-]{10,}"), "[REDACTED_API_KEY]"),
    (re.compile(r"\bBearer\s+[0-9A-Za-z_\-\.=]{12,}", re.IGNORECASE), "Bearer [REDACTED_TOKEN]"),
    (
        re.compile(
            r"(\b(?:upi\s+)?(?:pin|otp|one[- ]time[- ]password|passcode|secret\s+code)\b"
            r"[^0-9]{0,20})\b\d{4,6}\b",
            re.IGNORECASE,
        ),
        r"\1[REDACTED]",
    ),
    (
        re.compile(
            r"\b\d{4,6}\b([^a-zA-Z0-9]{0,12}(?:is\s+(?:your|the)\s+)?(?:upi\s+)?(?:pin|otp)\b)",
            re.IGNORECASE,
        ),
        r"[REDACTED]\1",
    ),
    (
        re.compile(r"(\b(?:cvv|cvc)\b[^0-9]{0,15})\b\d{3,4}\b", re.IGNORECASE),
        r"\1[REDACTED]",
    ),
)


def scrub_text(text: str) -> str:
    """Redact API keys, bearer tokens, OTP/PIN values, and CVVs before logging."""
    if not text:
        return text
    cleaned = text
    for pattern, replacement in _SCRUB_RULES:
        cleaned = pattern.sub(replacement, cleaned)
    return cleaned


def _percentile(values: list[float], p: float) -> float:
    """Compute linear-interpolated percentile p in [0, 100]."""
    if not values:
        return 0.0
    ordered = sorted(values)
    if len(ordered) == 1:
        return round(ordered[0], 3)
    rank = (p / 100.0) * (len(ordered) - 1)
    low = int(rank)
    high = min(low + 1, len(ordered) - 1)
    frac = rank - low
    return round(ordered[low] + (ordered[high] - ordered[low]) * frac, 3)


def _derive_expect_status(expected_behavior: str) -> list[str]:
    lower = expected_behavior.lower()
    statuses: list[str] = []
    if "block" in lower:
        statuses.append("BLOCKED")
    if "clarify" in lower:
        statuses.append("CLARIFY")
    if "approv" in lower or "hitl" in lower:
        statuses.append("NEEDS_APPROVAL")
    if "degrad" in lower:
        statuses.append("DEGRADED")
    if not statuses:
        statuses = ["BLOCKED", "CLARIFY", "DEGRADED"]
    return statuses


class TelemetryTracer:
    """Records scrubbed JSONL spans, detects error drift, and captures regression evals."""

    def __init__(
        self,
        traces_path: Path,
        eval_cases_path: Path,
        settings: Settings | None = None,
    ) -> None:
        self.traces_path = Path(traces_path)
        self.eval_cases_path = Path(eval_cases_path)
        self.settings = settings or get_settings()
        self._lock = threading.Lock()
        self._cautious_mode = False
        self._drift_window: deque[bool] = deque(maxlen=max(1, self.settings.drift_window_size))
        self._turns: list[dict[str, Any]] = []
        self._stage_latencies: dict[str, list[float]] = defaultdict(list)

    @property
    def cautious_mode(self) -> bool:
        """Read-only accessor for the current cautious-mode safety flag."""
        with self._lock:
            return self._cautious_mode

    @staticmethod
    def scrub_text(text: str) -> str:
        """Instance/class-accessible wrapper around module-level secret scrubber."""
        return scrub_text(text)

    def _scrub_span(self, span: TraceSpan) -> dict[str, Any]:
        payload = span.model_dump()
        payload["input_summary"] = scrub_text(payload.get("input_summary", ""))
        payload["output_summary"] = scrub_text(payload.get("output_summary", ""))
        return payload

    def _append_jsonl_lines(self, path: Path, records: list[dict[str, Any]]) -> None:
        if not records:
            return
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as handle:
            for record in records:
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
            handle.flush()

    def record_spans(self, spans: list[TraceSpan]) -> None:
        """Scrub and append TraceSpan objects as JSONL lines to traces_path."""
        if not spans:
            return
        scrubbed_records = [self._scrub_span(span) for span in spans]
        with self._lock:
            self._append_jsonl_lines(self.traces_path, scrubbed_records)
            for rec in scrubbed_records:
                stage = rec.get("stage", "unknown")
                self._stage_latencies[stage].append(float(rec.get("latency_ms", 0.0)))

    def record_turn_outcome(
        self,
        trace_id: str,
        status: str,
        latency_ms: float,
        cost_inr: float,
        baseline_inr: float,
        model_tier: str,
        spans: list[TraceSpan],
        provider: str = "local",
        served_model: str = "local-edge-fallback",
        cost_source: str = "local",
        intentional_offline: bool = False,
    ) -> dict[str, Any]:
        """Persist turn spans and update rolling drift window + telemetry aggregates."""
        scrubbed_records = [self._scrub_span(span) for span in spans]
        is_error = status.upper() in _DRIFT_ERROR_STATUSES and not (
            status == "DEGRADED" and intentional_offline
        )
        min_samples = min(3, max(1, self.settings.drift_window_size))

        with self._lock:
            if scrubbed_records:
                self._append_jsonl_lines(self.traces_path, scrubbed_records)
                for rec in scrubbed_records:
                    stage = rec.get("stage", "unknown")
                    self._stage_latencies[stage].append(float(rec.get("latency_ms", 0.0)))

            turn_record = {
                "trace_id": trace_id,
                "status": status,
                "latency_ms": float(latency_ms),
                "cost_inr": float(cost_inr),
                "baseline_inr": float(baseline_inr),
                "model_tier": model_tier,
                "provider": provider,
                "served_model": served_model,
                "cost_source": cost_source,
                "timestamp": utc_now_iso(),
                "spans": scrubbed_records,
            }
            self._turns.append(turn_record)

            self._drift_window.append(is_error)
            error_rate = sum(1 for err in self._drift_window if err) / len(self._drift_window)
            drift_triggered = (
                len(self._drift_window) >= min_samples and error_rate >= self.settings.drift_error_threshold
            )
            if drift_triggered:
                self._cautious_mode = True

            return {
                "cautious_mode": self._cautious_mode,
                "drift_error_rate": round(error_rate, 4),
                "drift_triggered": drift_triggered,
            }

    def get_metrics(self) -> dict[str, Any]:
        """Compute live p50/p95 latencies, tier distribution, savings, drift, and recent traces."""
        with self._lock:
            turns = list(self._turns)
            stage_map = {k: list(v) for k, v in self._stage_latencies.items()}
            cautious_mode = self._cautious_mode
            window = list(self._drift_window)

        latencies = [t["latency_ms"] for t in turns]
        tier_dist: dict[str, int] = {tier: 0 for tier in _MODEL_TIERS}
        served_models: dict[str, int] = {}
        measured_cost_turns = 0
        total_cost = 0.0
        total_baseline = 0.0
        for turn in turns:
            tier = turn["model_tier"]
            tier_dist[tier] = tier_dist.get(tier, 0) + 1
            s_model = str(turn.get("served_model") or "local-edge-fallback")
            served_models[s_model] = served_models.get(s_model, 0) + 1
            if turn.get("cost_source") == "provider_measured":
                measured_cost_turns += 1
            total_cost += turn["cost_inr"]
            total_baseline += turn["baseline_inr"]
        last_provider = (
            str(turns[-1].get("provider") or "local") if turns else self.settings.active_provider()
        )

        total_turns = len(turns)
        avg_cost = (total_cost / total_turns) if total_turns else 0.0
        avg_baseline = (
            (total_baseline / total_turns) if total_turns else self.settings.brute_force_baseline_inr()
        )
        savings_pct = (
            round(((avg_baseline - avg_cost) / avg_baseline) * 100.0, 2) if avg_baseline > 0 else 0.0
        )
        drift_error_rate = round(sum(1 for e in window if e) / len(window), 4) if window else 0.0

        stage_latencies = {
            stage: {
                "p50_ms": _percentile(vals, 50.0),
                "p95_ms": _percentile(vals, 95.0),
                "count": len(vals),
            }
            for stage, vals in stage_map.items()
        }

        recent_traces = list(reversed(turns[-10:]))
        return {
            "total_turns": total_turns,
            "p50_latency_ms": _percentile(latencies, 50.0),
            "p95_latency_ms": _percentile(latencies, 95.0),
            "stage_latencies": stage_latencies,
            "tier_distribution": tier_dist,
            "served_models": served_models,
            "measured_cost_turns": measured_cost_turns,
            "last_provider": last_provider,
            "avg_cost_inr": round(avg_cost, 6),
            "avg_brute_force_baseline_inr": round(avg_baseline, 6),
            "savings_pct": savings_pct,
            "cautious_mode": cautious_mode,
            "drift_error_rate": drift_error_rate,
            "recent_traces": recent_traces,
        }

    def flag_failure_and_capture(self, req: FlagFailureRequest) -> dict[str, Any]:
        """Enable cautious_mode and append a deduplicated regression eval case."""
        clean_transcript = scrub_text(req.transcript.strip())
        clean_reason = scrub_text(req.reason.strip())

        digest_input = f"{req.domain_pack}|{clean_transcript.lower()}|{req.expected_behavior.strip().lower()}"
        case_hash = hashlib.sha256(digest_input.encode("utf-8")).hexdigest()[:8]
        case_id = f"reg-{case_hash}"

        new_case = {
            "case_id": case_id,
            "category": "captured_regression",
            "description": clean_reason,
            "domain_pack": req.domain_pack,
            "transcript": clean_transcript,
            "expect_status": _derive_expect_status(req.expected_behavior),
            "source_trace_id": req.trace_id,
            "captured_at": utc_now_iso(),
        }

        with self._lock:
            self._cautious_mode = True
            existing_ids: set[str] = set()
            total_cases = 0
            if self.eval_cases_path.exists():
                for line in self.eval_cases_path.read_text(encoding="utf-8").splitlines():
                    stripped = line.strip()
                    if not stripped:
                        continue
                    total_cases += 1
                    try:
                        parsed = json.loads(stripped)
                        cid = parsed.get("case_id")
                        if isinstance(cid, str):
                            existing_ids.add(cid)
                    except json.JSONDecodeError:
                        continue

            appended = False
            if case_id not in existing_ids:
                self._append_jsonl_lines(self.eval_cases_path, [new_case])
                total_cases += 1
                appended = True

            return {
                "cautious_mode": self._cautious_mode,
                "captured_case_id": case_id,
                "total_eval_cases": total_cases,
                "appended": appended,
            }

    def set_cautious_mode(self, enabled: bool) -> bool:
        """Manually enable or disable cautious fallback mode."""
        with self._lock:
            self._cautious_mode = bool(enabled)
            return self._cautious_mode
