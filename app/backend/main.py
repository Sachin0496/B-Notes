"""B-Notes meeting API."""

from __future__ import annotations

import json
import time
from collections import defaultdict, deque
from pathlib import Path
from typing import Any

from fastapi import FastAPI, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from backend.config import GLASSES_HARDWARE_SPECS, Settings, get_settings
from backend.errors import error_envelope, register_exception_handlers
from backend.meetings import get_demo_scenarios
from backend.orchestrator import Orchestrator
from backend.schemas import (
    ApprovalDecisionRequest,
    FlagFailureRequest,
    ModeToggleRequest,
    TurnRequest,
)
from evals.run_eval import run_eval_suite


class SlidingWindowRateLimiter:
    """Simple in-memory per-IP rate limiter (requests per minute)."""

    def __init__(self, rpm: int) -> None:
        self.rpm = max(rpm, 10)
        self._hits: dict[str, deque[float]] = defaultdict(deque)

    def allow(self, client_ip: str) -> bool:
        now = time.monotonic()
        cutoff = now - 60.0
        bucket = self._hits[client_ip]
        while bucket and bucket[0] < cutoff:
            bucket.popleft()
        if len(bucket) >= self.rpm:
            return False
        bucket.append(now)
        return True


def _count_eval_cases(eval_cases_path: Path) -> int:
    if not eval_cases_path.exists():
        return 0
    return sum(1 for line in eval_cases_path.read_text(encoding="utf-8").splitlines() if line.strip())


def create_app(
    settings: Settings | None = None,
    *,
    data_dir: Path | None = None,
    eval_cases_path: Path | None = None,
) -> FastAPI:
    cfg = settings or get_settings()
    orchestrator = Orchestrator(cfg, data_dir=data_dir, eval_cases_path=eval_cases_path)
    limiter = SlidingWindowRateLimiter(cfg.rate_limit_rpm)

    app = FastAPI(
        title="B-Notes",
        version="0.1.0",
    )
    app.state.orchestrator = orchestrator
    app.state.settings = cfg

    register_exception_handlers(app)

    app.add_middleware(
        CORSMiddleware,
        allow_origins=cfg.cors_origins_list,
        allow_credentials=False,
        allow_methods=["GET", "POST", "OPTIONS"],
        allow_headers=["Content-Type", "Authorization"],
    )

    @app.middleware("http")
    async def security_and_rate_limit(request: Request, call_next):
        client_ip = request.client.host if request.client else "unknown"
        if request.url.path.startswith("/api/") and request.method == "POST" and not limiter.allow(client_ip):
            return JSONResponse(
                status_code=429,
                content=error_envelope("rate_limited", "Rate limit exceeded; retry shortly."),
            )
        response = await call_next(request)
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["X-Frame-Options"] = "DENY"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.get("/api/v1/health")
    async def health() -> dict[str, Any]:
        return {
            "data": {
                "status": "ok",
                "active_provider": cfg.active_provider(),
                "model_configured": orchestrator.router.fast_model(cfg.active_provider()),
                "cautious_mode": orchestrator.tracer.cautious_mode,
                "simulate_429_offline": orchestrator.simulate_429_offline,
                "domain_pack": "meeting_notes",
                "skills": ["meeting_notes_domain_skill"],
                "hardware_specs": GLASSES_HARDWARE_SPECS,
                "track_limits": {
                    "max_latency_ms": cfg.track_max_latency_ms,
                    "max_cost_inr": cfg.track_max_cost_inr,
                    "min_accuracy": cfg.track_min_accuracy,
                },
                "total_eval_cases": _count_eval_cases(orchestrator.eval_cases_path),
            }
        }

    @app.get("/api/v1/scenarios")
    async def scenarios() -> dict[str, Any]:
        return {"data": get_demo_scenarios()}

    @app.post("/api/v1/turns")
    async def run_turn(payload: TurnRequest) -> dict[str, Any]:
        result = await orchestrator.process_turn(payload)
        return {"data": result.model_dump()}

    @app.get("/api/v1/graph")
    async def get_graph(session_id: str | None = Query(default=None, max_length=128)) -> dict[str, Any]:
        return {"data": orchestrator.ledger.snapshot(session_id=session_id)}

    @app.get("/api/v1/approvals")
    async def list_approvals(session_id: str | None = Query(default=None, max_length=128)) -> dict[str, Any]:
        pending = orchestrator.ledger.list_pending(session_id=session_id)
        return {"data": [p.model_dump() for p in pending]}

    @app.post("/api/v1/approvals/{approval_id}/decision")
    async def decide_approval(approval_id: str, payload: ApprovalDecisionRequest) -> dict[str, Any]:
        resolved = orchestrator.ledger.resolve_approval(
            approval_id=approval_id,
            decision=payload.decision,
        )
        return {"data": resolved}

    @app.get("/api/v1/ledger")
    async def get_ledger(
        session_id: str | None = Query(default=None, max_length=128),
        limit: int = Query(default=50, ge=1, le=200),
    ) -> dict[str, Any]:
        return {"data": orchestrator.ledger.list_ledger(session_id=session_id, limit=limit)}

    @app.get("/api/v1/telemetry")
    async def get_telemetry() -> dict[str, Any]:
        metrics = orchestrator.tracer.get_metrics()
        unit_econ = orchestrator.router.compute_unit_economics(
            avg_routed_cost_inr=metrics["avg_cost_inr"] if metrics["total_turns"] else None
        )
        metrics["tier_mix"] = metrics.get("tier_distribution", {})
        metrics["baseline_cost_inr"] = metrics.get("avg_brute_force_baseline_inr", 0.0)
        metrics["p50_ms"] = metrics.get("p50_latency_ms", 0.0)
        metrics["p95_ms"] = metrics.get("p95_latency_ms", 0.0)
        metrics["unit_economics"] = unit_econ
        return {"data": metrics}

    @app.get("/api/v1/evals/latest")
    async def get_latest_eval() -> dict[str, Any]:
        report_path = orchestrator.data_dir / "latest_eval.json"
        if not report_path.exists():
            return {"data": None}
        return {"data": json.loads(report_path.read_text(encoding="utf-8"))}

    @app.post("/api/v1/evals/run")
    async def run_eval() -> dict[str, Any]:
        report_path = orchestrator.data_dir / "latest_eval.json"
        report = await run_eval_suite(
            cases_path=orchestrator.eval_cases_path,
            output_path=report_path,
        )
        return {"data": report}

    @app.post("/api/v1/failures/flag")
    async def flag_failure(payload: FlagFailureRequest) -> dict[str, Any]:
        captured = orchestrator.tracer.flag_failure_and_capture(payload)
        return {"data": captured}

    @app.post("/api/v1/modes")
    async def toggle_modes(payload: ModeToggleRequest) -> dict[str, Any]:
        if payload.simulate_429_offline is not None:
            orchestrator.simulate_429_offline = payload.simulate_429_offline
        if payload.cautious_mode is not None:
            orchestrator.tracer.set_cautious_mode(payload.cautious_mode)
        return {
            "data": {
                "simulate_429_offline": orchestrator.simulate_429_offline,
                "cautious_mode": orchestrator.tracer.cautious_mode,
                "domain_pack": "meeting_notes",
            }
        }

    return app


app = create_app()
