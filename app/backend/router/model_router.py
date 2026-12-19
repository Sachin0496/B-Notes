"""Select local extraction or a cloud model for the transcript length."""

from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field

from backend.config import (
    BRUTE_FORCE_BASELINE_MODEL,
    UNIT_ECONOMICS_ASSUMPTIONS,
    ProviderName,
    Settings,
    get_settings,
)
from backend.router.llm_gateway import DEFAULT_MODELS_BY_PROVIDER, LLMGateway
from backend.schemas import ModelTier, TurnRequest

TIER2_MODELS_BY_PROVIDER: dict[ProviderName, str] = {
    **DEFAULT_MODELS_BY_PROVIDER,
    "mistral": "mistral-large-latest",
    "gemini": "gemini-3.8-flash",
}
TIER2_FRONTIER_MODEL = "gemini-3.8-flash"

# Representative per-turn token footprints for pre-call route cost estimates.
TIER1_EST_TOKENS_IN = 800
TIER1_EST_TOKENS_OUT = 150
TIER2_EST_TOKENS_IN = 1200
TIER2_EST_TOKENS_OUT = 280

# Steady-state routing mix matching UNIT_ECONOMICS_ASSUMPTIONS.
STEADY_STATE_TIER_MIX = {
    "degraded_local": 0.30,
    "tier1_fast": 0.58,
    "tier2_frontier": 0.12,
}

LONG_MEETING_TRANSCRIPT_CHARS = 500
DAYS_PER_MONTH = 30


class RouteDecision(BaseModel):
    """Structured decision produced by ModelRouter for each turn."""

    model_tier: ModelTier
    model_id: str
    provider: ProviderName
    reason: str
    cost_inr: float = Field(default=0.0, ge=0.0)
    brute_force_baseline_inr: float = Field(default=0.0, ge=0.0)


class ModelRouter:
    def __init__(self, settings: Settings | None = None, gateway: LLMGateway | None = None):
        self.settings = settings or get_settings()
        self.gateway = gateway or LLMGateway(settings=self.settings)

    def fast_model(self, provider: ProviderName) -> str:
        if provider == "fireworks":
            return self.settings.fireworks_model_fast
        return DEFAULT_MODELS_BY_PROVIDER[provider]

    def _tier2_model(self, provider: ProviderName) -> str:
        if provider == "fireworks":
            return self.settings.fireworks_model_frontier
        return TIER2_MODELS_BY_PROVIDER.get(provider, TIER2_FRONTIER_MODEL)

    def select_route(self, request: TurnRequest, *, simulate_429_offline: bool = False) -> RouteDecision:
        provider = self.settings.active_provider()
        baseline = self.settings.brute_force_baseline_inr()
        local_reason = None
        if request.hardware_state.offline_mode:
            local_reason = "hardware_offline_mode"
        elif simulate_429_offline:
            local_reason = "simulate_429_offline"
        elif self.gateway.is_circuit_open():
            local_reason = "circuit_breaker_open"
        elif provider == "local":
            local_reason = "no_cloud_api_key_configured"
        if local_reason:
            return RouteDecision(
                model_tier="degraded_local",
                model_id="local-edge-fallback",
                provider="local",
                reason=local_reason,
                brute_force_baseline_inr=baseline,
            )

        long_meeting = len(request.transcript) > LONG_MEETING_TRANSCRIPT_CHARS
        model = self._tier2_model(provider) if long_meeting else self.fast_model(provider)
        tokens = (
            (TIER2_EST_TOKENS_IN, TIER2_EST_TOKENS_OUT)
            if long_meeting
            else (TIER1_EST_TOKENS_IN, TIER1_EST_TOKENS_OUT)
        )
        return RouteDecision(
            model_tier="tier2_frontier" if long_meeting else "tier1_fast",
            model_id=model,
            provider=provider,
            reason="long_meeting_transcript" if long_meeting else "default_tier1_fast",
            cost_inr=self.settings.estimate_cost_inr(model, *tokens),
            brute_force_baseline_inr=baseline,
        )

    def compute_unit_economics(
        self,
        avg_routed_cost_inr: float | None = None,
    ) -> dict[str, Any]:
        """Compute per-task and 1M daily-task P&L unit economics with explicit assumptions."""
        baseline_inr = self.settings.brute_force_baseline_inr()
        daily_tasks = int(UNIT_ECONOMICS_ASSUMPTIONS["daily_tasks"])
        usd_to_inr = (
            self.settings.usd_to_inr
            if self.settings.usd_to_inr > 0
            else float(UNIT_ECONOMICS_ASSUMPTIONS["usd_to_inr"])
        )

        active_provider = self.settings.active_provider()
        tier1_model = (
            self.fast_model(active_provider)
            if active_provider != "local"
            else DEFAULT_MODELS_BY_PROVIDER["gemini"]
        )
        tier2_model = (
            self._tier2_model(active_provider) if active_provider != "local" else TIER2_FRONTIER_MODEL
        )

        if avg_routed_cost_inr is not None:
            routed_cost_inr = max(0.0, float(avg_routed_cost_inr))
        else:
            tier1_cost = self.settings.estimate_cost_inr(
                tier1_model,
                TIER1_EST_TOKENS_IN,
                TIER1_EST_TOKENS_OUT,
            )
            tier2_cost = self.settings.estimate_cost_inr(
                tier2_model,
                TIER2_EST_TOKENS_IN,
                TIER2_EST_TOKENS_OUT,
            )
            routed_cost_inr = round(
                STEADY_STATE_TIER_MIX["degraded_local"] * 0.0
                + STEADY_STATE_TIER_MIX["tier1_fast"] * tier1_cost
                + STEADY_STATE_TIER_MIX["tier2_frontier"] * tier2_cost,
                6,
            )

        per_task_savings_inr = round(baseline_inr - routed_cost_inr, 6)
        savings_pct = round((per_task_savings_inr / baseline_inr) * 100.0, 2) if baseline_inr > 0.0 else 0.0

        routed_daily_cost_inr = round(routed_cost_inr * daily_tasks, 2)
        baseline_daily_cost_inr = round(baseline_inr * daily_tasks, 2)
        routed_daily_cost_usd = round(routed_daily_cost_inr / usd_to_inr, 2)
        baseline_daily_cost_usd = round(baseline_daily_cost_inr / usd_to_inr, 2)

        monthly_savings_inr = round(
            (baseline_daily_cost_inr - routed_daily_cost_inr) * DAYS_PER_MONTH,
            2,
        )
        monthly_savings_usd = round(monthly_savings_inr / usd_to_inr, 2)

        assumptions = [
            str(UNIT_ECONOMICS_ASSUMPTIONS["brute_force_baseline_note"]),
            str(UNIT_ECONOMICS_ASSUMPTIONS["routing_mix_note"]),
            (
                f"[ASSUMPTION] FX conversion uses {usd_to_inr:.2f} INR/USD and "
                f"{daily_tasks:,} daily tasks ({DAYS_PER_MONTH} days/month)."
            ),
        ]

        return {
            "routed_cost_inr": routed_cost_inr,
            "brute_force_baseline_inr": baseline_inr,
            "per_task_savings_inr": per_task_savings_inr,
            "savings_pct": savings_pct,
            "daily_tasks": daily_tasks,
            "usd_to_inr": usd_to_inr,
            "routed_daily_cost_inr": routed_daily_cost_inr,
            "routed_daily_cost_usd": routed_daily_cost_usd,
            "baseline_daily_cost_inr": baseline_daily_cost_inr,
            "baseline_daily_cost_usd": baseline_daily_cost_usd,
            "monthly_savings_inr": monthly_savings_inr,
            "monthly_savings_usd": monthly_savings_usd,
            "tier_mix": dict(STEADY_STATE_TIER_MIX),
            "tier1_model": tier1_model,
            "tier2_model": tier2_model,
            "baseline_model": BRUTE_FORCE_BASELINE_MODEL,
            "assumptions": assumptions,
        }
