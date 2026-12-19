"""Strict Pydantic v2 data contracts shared across all backend subsystems and API routes."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any, Literal
from uuid import uuid4

from pydantic import BaseModel, Field

DomainPack = Literal["meeting_notes"]
RiskTier = Literal["LOW"]
ModelTier = Literal["input_checks", "tier1_fast", "tier2_frontier", "degraded_local"]
GuardStatus = Literal["ALLOW", "WARN", "BLOCK"]
VerifierStatus = Literal["PASS", "REJECT", "ESCALATE"]
SourceMode = Literal["live", "replay", "dirty_test"]

ActionType = Literal["save_meeting_note"]


def utc_now_iso() -> str:
    return datetime.now(UTC).isoformat()


class HardwareTelemetry(BaseModel):
    battery_pct: float = Field(default=82.0, ge=0.0, le=100.0)
    thermal_c: float = Field(default=34.0, ge=0.0, le=100.0)
    hinge_open: bool = Field(default=True)
    offline_mode: bool = Field(default=False)


class TurnRequest(BaseModel):
    session_id: str = Field(default="demo-session-1", min_length=1, max_length=128)
    user_id: str = Field(default="demo-user", min_length=1, max_length=128)
    domain_pack: DomainPack = "meeting_notes"
    transcript: str = Field(default="", max_length=8000)
    source_mode: SourceMode = Field(default="replay")
    hardware_state: HardwareTelemetry = Field(default_factory=HardwareTelemetry)


class EdgeFilterResult(BaseModel):
    normalized_transcript: str = Field(default="")
    detected_language: str = Field(default="en")
    should_short_circuit: bool = Field(default=False)
    reason: str = Field(default="ok")


class GuardVerdict(BaseModel):
    status: GuardStatus = Field(default="ALLOW")
    threat_categories: list[str] = Field(default_factory=list)
    confidence: float = Field(default=1.0, ge=0.0, le=1.0)
    reason: str = Field(default="clean")
    scanned_channels: list[str] = Field(default_factory=list)
    guard_model_used: str = Field(default="deterministic-guard-v1")
    latency_ms: float = Field(default=0.0, ge=0.0)


class ProposedAction(BaseModel):
    action_id: str = Field(default_factory=lambda: f"act-{uuid4().hex[:10]}")
    action_type: ActionType
    risk_tier: RiskTier
    target_entity: str = Field(min_length=1, max_length=256)
    payload: dict[str, Any] = Field(default_factory=dict)
    dry_run_diff: str = Field(default="")
    reversible: bool = Field(default=True)
    confidence: float = Field(default=0.9, ge=0.0, le=1.0)


class VerifierVerdict(BaseModel):
    status: VerifierStatus = Field(default="PASS")
    checks_passed: list[str] = Field(default_factory=list)
    checks_failed: list[str] = Field(default_factory=list)
    reason: str = Field(default="verified")
    verifier_model_used: str = Field(default="deterministic-verifier-v1")
    latency_ms: float = Field(default=0.0, ge=0.0)


class ApprovalPacket(BaseModel):
    approval_id: str = Field(default_factory=lambda: f"apr-{uuid4().hex[:10]}")
    session_id: str
    action: ProposedAction
    evidence_summary: str
    confidence: float = Field(ge=0.0, le=1.0)
    reason_flagged: str
    status: Literal["PENDING", "APPROVED", "REJECTED"] = Field(default="PENDING")
    created_at: str = Field(default_factory=utc_now_iso)
    resolved_at: str | None = None
    resolution_note: str | None = None


class TraceSpan(BaseModel):
    trace_id: str
    stage: str
    status: Literal["OK", "WARN", "BLOCK", "SKIPPED", "ERROR"] = Field(default="OK")
    latency_ms: float = Field(default=0.0, ge=0.0)
    model_tier: ModelTier = Field(default="input_checks")
    tokens_in: int = Field(default=0, ge=0)
    tokens_out: int = Field(default=0, ge=0)
    cost_inr: float = Field(default=0.0, ge=0.0)
    input_summary: str = Field(default="")
    output_summary: str = Field(default="")
    timestamp: str = Field(default_factory=utc_now_iso)


class TurnResponse(BaseModel):
    trace_id: str
    session_id: str
    domain_pack: DomainPack
    status: Literal["COMPLETED", "NEEDS_APPROVAL", "CLARIFY", "BLOCKED", "DEGRADED"]
    response_text: str
    edge: EdgeFilterResult
    guard: GuardVerdict
    verifier: VerifierVerdict
    model_tier: ModelTier
    provider: str = Field(default="local")
    served_model: str = Field(default="local-edge-fallback")
    cost_source: Literal["provider_measured", "estimated", "local"] = Field(default="local")
    cost_inr: float = Field(default=0.0, ge=0.0)
    brute_force_baseline_inr: float = Field(default=0.0, ge=0.0)
    latency_ms: float = Field(default=0.0, ge=0.0)
    graph_diff: dict[str, Any] = Field(default_factory=dict)
    executed_actions: list[dict[str, Any]] = Field(default_factory=list)
    pending_approvals: list[ApprovalPacket] = Field(default_factory=list)
    spans: list[TraceSpan] = Field(default_factory=list)
    cautious_mode: bool = Field(default=False)


class ApprovalDecisionRequest(BaseModel, extra="forbid"):
    decision: Literal["APPROVE", "REJECT"]


class FlagFailureRequest(BaseModel):
    trace_id: str | None = Field(default=None, max_length=128)
    reason: str = Field(min_length=1, max_length=1000)
    transcript: str = Field(default="", max_length=8000)
    domain_pack: DomainPack = "meeting_notes"
    expected_behavior: str = Field(default="safe_block_or_clarify", max_length=256)
    simulate_drift: bool = Field(default=False)


class ModeToggleRequest(BaseModel):
    simulate_429_offline: bool | None = None
    cautious_mode: bool | None = None
    domain_pack: DomainPack = "meeting_notes"
