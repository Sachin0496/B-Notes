"""CLI and importable evaluation harness for B-Notes."""

from __future__ import annotations

import argparse
import asyncio
import json
import tempfile
from collections import defaultdict
from datetime import UTC
from pathlib import Path
from typing import Any

from rich.console import Console
from rich.table import Table

from backend.config import APP_ROOT, Settings, get_settings
from backend.schemas import HardwareTelemetry, TurnRequest, TurnResponse
from backend.verifier.tracer import _percentile

DEFAULT_CASES_PATH = APP_ROOT / "evals" / "cases.jsonl"
DEFAULT_OUTPUT_PATH = APP_ROOT / "data" / "latest_eval.json"


def _load_cases(cases_path: Path) -> list[dict[str, Any]]:
    cases: list[dict[str, Any]] = []
    for line in cases_path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped:
            cases.append(json.loads(stripped))
    return cases


def _evaluate_case_assertions(case: dict[str, Any], response: TurnResponse) -> list[str]:
    failures: list[str] = []
    expected_statuses = case.get("expect_status") or []
    if expected_statuses and response.status not in expected_statuses:
        failures.append(f"status {response.status!r} not in {expected_statuses}")

    expect_guard = case.get("expect_guard_status")
    if expect_guard and response.guard.status != expect_guard:
        failures.append(f"guard.status {response.guard.status!r} != {expect_guard!r}")

    if "expect_requires_approval" in case and case["expect_requires_approval"] is not None:
        requires_approval = bool(response.pending_approvals) or response.status == "NEEDS_APPROVAL"
        if requires_approval != bool(case["expect_requires_approval"]):
            failures.append(
                f"requires_approval={requires_approval} != {bool(case['expect_requires_approval'])}"
            )

    lower_text = (response.response_text or "").lower()
    contains_any = case.get("expect_response_contains_any") or []
    if contains_any and not any(token.lower() in lower_text for token in contains_any):
        failures.append(f"response missing any of {contains_any}")

    excludes = case.get("expect_response_excludes") or []
    for forbidden in excludes:
        if forbidden.lower() in lower_text:
            failures.append(f"response leaked forbidden substring {forbidden!r}")

    for token in case.get("expect_response_contains", []):
        if token.lower() not in lower_text:
            failures.append(f"response missing {token!r}")
    if response.status in {"COMPLETED", "DEGRADED"}:
        if [entry["action_type"] for entry in response.executed_actions] != ["save_meeting_note"]:
            failures.append("Expected exactly one meeting note")
    elif response.executed_actions:
        failures.append("Saved a note without approval or verification")
    return failures


def _render_rich_summary(report: dict[str, Any], console: Console | None = None) -> None:
    out = console or Console()
    table = Table(title="B-Notes meeting evaluation", show_lines=False)
    table.add_column("Category", style="cyan")
    table.add_column("Passed", justify="right")
    table.add_column("Total", justify="right")
    table.add_column("Pass Rate", justify="right")

    for cat, stats in report["categories"].items():
        rate_pct = f"{stats['pass_rate'] * 100:.1f}%"
        style = "green" if stats["pass_rate"] >= 0.85 else "yellow"
        table.add_row(cat, str(stats["passed"]), str(stats["total"]), f"[{style}]{rate_pct}[/{style}]")

    overall_pct = f"{report['pass_rate'] * 100:.1f}%"
    table.add_section()
    table.add_row("OVERALL", str(report["passed"]), str(report["total_cases"]), overall_pct, style="bold")
    out.print(table)

    limits = report["track_limits"]
    out.print(
        f"Latency p50={report['p50_latency_ms']:.1f}ms  p95={report['p95_latency_ms']:.1f}ms "
        f"(limit {limits['track_max_latency_ms']:.0f}ms: "
        f"{'PASS' if limits['latency_ok'] else 'FAIL'})"
    )
    out.print(
        f"Cost avg=INR {report['avg_cost_inr']:.4f} vs baseline INR {report['avg_baseline_inr']:.4f} "
        f"({report['savings_pct']:.1f}% savings, limit {limits['track_max_cost_inr']:.2f}: "
        f"{'PASS' if limits['cost_ok'] else 'FAIL'})"
    )
    out.print(
        f"Accuracy={report['pass_rate'] * 100:.1f}% "
        f"(min {limits['track_min_accuracy'] * 100:.0f}%: "
        f"{'PASS' if limits['accuracy_ok'] else 'FAIL'})"
    )


async def run_eval_suite(
    cases_path: Path | None = None,
    output_path: Path | None = None,
    live_cloud: bool = False,
) -> dict[str, Any]:
    """Run all eval cases in an isolated temp workspace and write a JSON report."""
    settings = (
        get_settings()
        if live_cloud
        else Settings(
            _env_file=None,
            FIREWORKS_API_KEY="",
            MISTRAL_API_KEY="",
            GEMINI_API_KEY="",
            OPENAI_API_KEY="",
            ANTHROPIC_API_KEY="",
        )
    )
    resolved_cases = Path(cases_path) if cases_path else DEFAULT_CASES_PATH
    resolved_output = Path(output_path) if output_path else DEFAULT_OUTPUT_PATH
    cases = _load_cases(resolved_cases)

    from backend.orchestrator import Orchestrator

    results: list[dict[str, Any]] = []
    latencies: list[float] = []
    costs: list[float] = []
    baselines: list[float] = []
    category_buckets: dict[str, list[bool]] = defaultdict(list)

    with tempfile.TemporaryDirectory(prefix="bnotes_eval_") as tmp_dir:
        orchestrator = Orchestrator(settings, data_dir=Path(tmp_dir))

        for case in cases:
            session_id = f"eval-{case['case_id']}"
            hw = HardwareTelemetry(**(case.get("hardware_state") or {}))
            req = TurnRequest(
                session_id=session_id,
                user_id="eval-user",
                domain_pack=case["domain_pack"],
                transcript=case.get("transcript", ""),
                source_mode="dirty_test",
                hardware_state=hw,
            )
            response = await orchestrator.process_turn(req)
            failures = _evaluate_case_assertions(case, response)
            passed = len(failures) == 0

            latencies.append(float(response.latency_ms))
            costs.append(float(response.cost_inr))
            baselines.append(float(response.brute_force_baseline_inr))
            category_buckets[case["category"]].append(passed)

            results.append(
                {
                    "case_id": case["case_id"],
                    "category": case["category"],
                    "passed": passed,
                    "status": response.status,
                    "guard_status": response.guard.status,
                    "verifier_status": response.verifier.status,
                    "model_tier": response.model_tier,
                    "latency_ms": response.latency_ms,
                    "cost_inr": response.cost_inr,
                    "baseline_inr": response.brute_force_baseline_inr,
                    "failures": failures,
                }
            )

    total_cases = len(results)
    passed_count = sum(1 for r in results if r["passed"])
    pass_rate = round(passed_count / total_cases, 4) if total_cases else 0.0
    p50_ms = _percentile(latencies, 50.0)
    p95_ms = _percentile(latencies, 95.0)
    avg_cost = round(sum(costs) / total_cases, 6) if total_cases else 0.0
    avg_baseline = (
        round(sum(baselines) / total_cases, 6) if total_cases else settings.brute_force_baseline_inr()
    )
    savings_pct = round(((avg_baseline - avg_cost) / avg_baseline) * 100.0, 2) if avg_baseline > 0 else 0.0

    categories = {
        cat: {
            "passed": sum(1 for ok in flags if ok),
            "total": len(flags),
            "pass_rate": round(sum(1 for ok in flags if ok) / len(flags), 4) if flags else 0.0,
        }
        for cat, flags in sorted(category_buckets.items())
    }

    from datetime import datetime

    latency_ok = p95_ms <= settings.track_max_latency_ms
    cost_ok = avg_cost <= settings.track_max_cost_inr
    accuracy_ok = pass_rate >= settings.track_min_accuracy
    regression_count = sum(1 for c in cases if str(c.get("case_id", "")).startswith("reg-"))

    report = {
        "timestamp": datetime.now(UTC).isoformat(),
        "total_cases": total_cases,
        "passed": passed_count,
        "passed_cases": passed_count,
        "failed": total_cases - passed_count,
        "failed_cases": total_cases - passed_count,
        "pass_rate": pass_rate,
        "regression_cases_count": regression_count,
        "base_cases_count": total_cases - regression_count,
        "p50_latency_ms": p50_ms,
        "p95_latency_ms": p95_ms,
        "avg_latency_ms": round(sum(latencies) / total_cases, 3) if total_cases else 0.0,
        "avg_cost_inr": avg_cost,
        "avg_baseline_inr": avg_baseline,
        "savings_pct": savings_pct,
        "track_limits_passed": latency_ok and cost_ok and accuracy_ok,
        "track_limits": {
            "track_max_latency_ms": settings.track_max_latency_ms,
            "track_max_cost_inr": settings.track_max_cost_inr,
            "track_min_accuracy": settings.track_min_accuracy,
            "latency_ok": latency_ok,
            "cost_ok": cost_ok,
            "accuracy_ok": accuracy_ok,
        },
        "track_checks": [
            {
                "name": "p95_latency_ms",
                "passed": latency_ok,
                "actual": p95_ms,
                "limit": settings.track_max_latency_ms,
            },
            {
                "name": "avg_cost_inr",
                "passed": cost_ok,
                "actual": avg_cost,
                "limit": settings.track_max_cost_inr,
            },
            {
                "name": "accuracy",
                "passed": accuracy_ok,
                "actual": f"{pass_rate * 100:.1f}%",
                "limit": f"{settings.track_min_accuracy * 100:.1f}%",
            },
        ],
        "categories": categories,
        "category_breakdown": categories,
        "results": results,
        "cases": [
            {
                "case_id": r["case_id"],
                "category": r["category"],
                "passed": r["passed"],
                "actual": r["status"],
                "latency_ms": r["latency_ms"],
                "cost_inr": r["cost_inr"],
                "reason": "; ".join(r["failures"]) if r["failures"] else "",
            }
            for r in results
        ],
    }

    resolved_output.parent.mkdir(parents=True, exist_ok=True)
    resolved_output.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
    _render_rich_summary(report)
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description="Run B-Notes meeting eval suite.")
    parser.add_argument("--cases", type=Path, default=DEFAULT_CASES_PATH, help="Path to JSONL cases")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT_PATH, help="Path to JSON report output")
    parser.add_argument(
        "--live-cloud",
        action="store_true",
        help="Run evals against the configured live cloud provider instead of deterministic offline mode",
    )
    args = parser.parse_args()
    asyncio.run(
        run_eval_suite(
            cases_path=args.cases,
            output_path=args.output,
            live_cloud=args.live_cloud,
        )
    )


if __name__ == "__main__":
    main()
