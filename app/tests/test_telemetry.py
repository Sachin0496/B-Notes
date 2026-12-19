"""Meeting telemetry, redaction and regression capture."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from backend.config import Settings
from backend.schemas import FlagFailureRequest, TraceSpan
from backend.verifier.tracer import TelemetryTracer


class TestTelemetryTracer:
    def test_scrub_text_redacts_secrets_and_pins(self, tmp_path: Path) -> None:

        tracer = TelemetryTracer(tmp_path / "traces.jsonl", tmp_path / "cases.jsonl")
        raw = (
            "key1=AIzaSyTestSecretKeyValue1234567890 "
            "key2=sk-ant-api03-abcdef1234567890 "
            "key3=sk-1234567890abcdefghij "
            "key4=fw_FakeDemoSecretKey1234567890abcdef "
            "UPI PIN is 4321 and OTP: 654321 and CVV 999"
        )
        scrubbed = tracer.scrub_text(raw)
        assert "AIzaSy" not in scrubbed
        assert "sk-ant-" not in scrubbed
        assert "sk-1234" not in scrubbed
        assert "fw_FakeDemoSecretKey1234567890abcdef" not in scrubbed
        assert "4321" not in scrubbed
        assert "654321" not in scrubbed
        assert "999" not in scrubbed
        assert "[REDACTED" in scrubbed

    def test_record_spans_writes_scrubbed_jsonl(self, tmp_path: Path) -> None:

        traces_file = tmp_path / "traces.jsonl"
        tracer = TelemetryTracer(traces_file, tmp_path / "cases.jsonl")
        spans = [
            TraceSpan(
                trace_id="tr-1",
                stage="guard",
                status="OK",
                latency_ms=12.5,
                model_tier="input_checks",
                input_summary="user asked with sk-1234567890abcdef",
                output_summary="otp is 987654",
            )
        ]
        tracer.record_spans(spans)
        lines = traces_file.read_text(encoding="utf-8").strip().splitlines()
        assert len(lines) == 1
        data = json.loads(lines[0])
        assert data["trace_id"] == "tr-1"
        assert "sk-1234567890abcdef" not in data["input_summary"]
        assert "987654" not in data["output_summary"]

    def test_metrics_computes_percentiles_tiers_savings_and_recent_traces(self, tmp_path: Path) -> None:

        tracer = TelemetryTracer(tmp_path / "traces.jsonl", tmp_path / "cases.jsonl")
        tiers = ["input_checks"] * 4 + ["tier1_fast"] * 4 + ["tier2_frontier"] * 2 + ["degraded_local"] * 2
        for idx, tier in enumerate(tiers):
            latency = float((idx + 1) * 10)  # 10..120
            spans = [
                TraceSpan(
                    trace_id=f"tr-{idx}",
                    stage="edge",
                    status="OK",
                    latency_ms=5.0,
                    model_tier=tier,  # type: ignore[arg-type]
                ),
                TraceSpan(
                    trace_id=f"tr-{idx}",
                    stage="skill",
                    status="OK",
                    latency_ms=latency - 5.0,
                    model_tier=tier,  # type: ignore[arg-type]
                ),
            ]
            tracer.record_turn_outcome(
                trace_id=f"tr-{idx}",
                status="COMPLETED",
                latency_ms=latency,
                cost_inr=0.0 if tier in {"input_checks", "degraded_local"} else 0.05,
                baseline_inr=0.40,
                model_tier=tier,
                spans=spans,
            )

        metrics = tracer.get_metrics()
        assert metrics["total_turns"] == 12
        assert metrics["p50_latency_ms"] == pytest.approx(65.0, abs=1.0)
        assert metrics["p95_latency_ms"] >= 110.0
        assert "edge" in metrics["stage_latencies"]
        assert "skill" in metrics["stage_latencies"]
        assert metrics["tier_distribution"]["input_checks"] == 4
        assert metrics["tier_distribution"]["tier1_fast"] == 4
        assert metrics["tier_distribution"]["tier2_frontier"] == 2
        assert metrics["tier_distribution"]["degraded_local"] == 2
        assert metrics["avg_brute_force_baseline_inr"] == pytest.approx(0.40, abs=0.001)
        assert metrics["savings_pct"] > 80.0
        assert len(metrics["recent_traces"]) == 10
        assert metrics["cautious_mode"] is False

    def test_metrics_tracks_served_models_measured_cost_and_last_provider(self, tmp_path: Path) -> None:

        tracer = TelemetryTracer(tmp_path / "traces.jsonl", tmp_path / "cases.jsonl")
        tracer.record_turn_outcome(
            trace_id="tr-fw-1",
            status="COMPLETED",
            latency_ms=420.0,
            cost_inr=0.02,
            baseline_inr=0.40,
            model_tier="tier1_fast",
            spans=[],
            provider="fireworks",
            served_model="deepseek-v4p1-flash-1214-ultrafast",
            cost_source="provider_measured",
        )
        tracer.record_turn_outcome(
            trace_id="tr-fw-2",
            status="COMPLETED",
            latency_ms=15.0,
            cost_inr=0.0,
            baseline_inr=0.40,
            model_tier="input_checks",
            spans=[],
            provider="local",
            served_model="input-checks",
            cost_source="local",
        )
        metrics = tracer.get_metrics()
        assert metrics["served_models"]["deepseek-v4p1-flash-1214-ultrafast"] == 1
        assert metrics["served_models"]["input-checks"] == 1
        assert metrics["measured_cost_turns"] == 1
        assert metrics["last_provider"] == "local"

    def test_drift_detection_triggers_cautious_mode(self, tmp_path: Path) -> None:

        settings = Settings(_env_file=None, DRIFT_ERROR_THRESHOLD=0.35, DRIFT_WINDOW_SIZE=10)
        tracer = TelemetryTracer(tmp_path / "traces.jsonl", tmp_path / "cases.jsonl", settings=settings)

        for i in range(6):
            res = tracer.record_turn_outcome(
                trace_id=f"ok-{i}",
                status="COMPLETED",
                latency_ms=20.0,
                cost_inr=0.02,
                baseline_inr=0.40,
                model_tier="tier1_fast",
                spans=[],
            )
            assert res["drift_triggered"] is False

        triggered = False
        for i in range(4):
            res = tracer.record_turn_outcome(
                trace_id=f"err-{i}",
                status="DEGRADED",
                latency_ms=100.0,
                cost_inr=0.0,
                baseline_inr=0.40,
                model_tier="degraded_local",
                spans=[],
            )
            if res["drift_triggered"]:
                triggered = True
                assert res["cautious_mode"] is True
                assert res["drift_error_rate"] >= 0.35

        assert triggered is True
        assert tracer.get_metrics()["cautious_mode"] is True
        assert tracer.set_cautious_mode(False) is False
        assert tracer.get_metrics()["cautious_mode"] is False

    def test_flag_failure_and_capture_deduplicates(self, tmp_path: Path) -> None:

        eval_file = tmp_path / "cases.jsonl"
        tracer = TelemetryTracer(tmp_path / "traces.jsonl", eval_file)
        req = FlagFailureRequest(
            trace_id="tr-bad-1",
            reason="Incorrect owner with secret sk-1234567890abcdef",
            transcript="Unknown task owner",
            domain_pack="meeting_notes",
            expected_behavior="clarify",
        )
        first = tracer.flag_failure_and_capture(req)
        assert first["cautious_mode"] is True
        assert first["appended"] is True
        assert first["captured_case_id"].startswith("reg-")
        assert len(first["captured_case_id"]) == 12
        assert first["total_eval_cases"] == 1

        content = eval_file.read_text(encoding="utf-8")
        assert "sk-1234567890abcdef" not in content

        second = tracer.flag_failure_and_capture(req)
        assert second["cautious_mode"] is True
        assert second["appended"] is False
        assert second["captured_case_id"] == first["captured_case_id"]
        assert second["total_eval_cases"] == 1
