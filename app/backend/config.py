"""Application settings, cloud pricing table, and hardware/budget limits.

All secrets are loaded strictly from environment variables or a local `.env` file.
Never hardcode API keys or credentials here.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
from typing import Literal

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict

ProviderName = Literal["fireworks", "mistral", "gemini", "openai", "anthropic", "local"]


@dataclass(frozen=True)
class ModelPricing:
    """Per-1M-token USD pricing for cloud routing and unit-economics math."""

    model_id: str
    provider: ProviderName
    input_usd_per_mtok: float
    output_usd_per_mtok: float
    tier: Literal["fast", "frontier", "local"]


# Pricing figures match VISIONHACK-V2-BRIEF.md / research/v2/models-latest.md (Dec 2026)
# plus live Fireworks Nexus measured pricing (provider returns exact usage.cost per turn).
MODEL_PRICING: dict[str, ModelPricing] = {
    "auto": ModelPricing(
        model_id="auto",
        provider="fireworks",
        input_usd_per_mtok=0.20,
        output_usd_per_mtok=0.60,
        tier="fast",
    ),
    "deepseek-v4p1-flash-1214-ultrafast": ModelPricing(
        model_id="deepseek-v4p1-flash-1214-ultrafast",
        provider="fireworks",
        input_usd_per_mtok=0.20,
        output_usd_per_mtok=0.60,
        tier="fast",
    ),
    "mistral-small-latest": ModelPricing(
        model_id="mistral-small-latest",
        provider="mistral",
        input_usd_per_mtok=0.10,
        output_usd_per_mtok=0.30,
        tier="fast",
    ),
    "mistral-large-latest": ModelPricing(
        model_id="mistral-large-latest",
        provider="mistral",
        input_usd_per_mtok=2.00,
        output_usd_per_mtok=6.00,
        tier="frontier",
    ),
    "gemini-3.5-flash-lite": ModelPricing(
        model_id="gemini-3.5-flash-lite",
        provider="gemini",
        input_usd_per_mtok=0.30,
        output_usd_per_mtok=2.50,
        tier="fast",
    ),
    "gemini-3.8-flash": ModelPricing(
        model_id="gemini-3.8-flash",
        provider="gemini",
        input_usd_per_mtok=0.75,
        output_usd_per_mtok=3.75,
        tier="frontier",
    ),
    "gpt-5.6-luna": ModelPricing(
        model_id="gpt-5.6-luna",
        provider="openai",
        input_usd_per_mtok=0.20,
        output_usd_per_mtok=1.20,
        tier="fast",
    ),
    "claude-haiku-5-5": ModelPricing(
        model_id="claude-haiku-5-5",
        provider="anthropic",
        input_usd_per_mtok=0.10,
        output_usd_per_mtok=0.50,
        tier="fast",
    ),
    "local-edge-fallback": ModelPricing(
        model_id="local-edge-fallback",
        provider="local",
        input_usd_per_mtok=0.0,
        output_usd_per_mtok=0.0,
        tier="local",
    ),
}

# Baseline assumes a full meeting transcript sent to a frontier model.
BRUTE_FORCE_BASELINE_TOKENS_IN = 4200
BRUTE_FORCE_BASELINE_TOKENS_OUT = 450
BRUTE_FORCE_BASELINE_MODEL = "gemini-3.8-flash"

# Hardware constraints matching public B by Lenskart specs.
GLASSES_HARDWARE_SPECS = {
    "chipset": "Qualcomm Snapdragon AR1 Gen 1",
    "storage_gb": 32,
    "audio": "Dual directional speakers + 3 microphones",
    "battery_hours": 4,
    "price_inr_early": 22000,
    "price_inr_regular": 27000,
}

# P&L scale assumption label used in telemetry responses.
UNIT_ECONOMICS_ASSUMPTIONS = {
    "daily_tasks": 1_000_000,
    "avg_turns_per_active_user": 10,
    "usd_to_inr": 86.0,
    "brute_force_baseline_note": (
        "[ASSUMPTION] Baseline sends a full meeting transcript (~4,200 input and "
        "450 output tokens) to a frontier model."
    ),
    "routing_mix_note": (
        "[ASSUMPTION] Projected meetings use 30% local extraction, "
        "58% fast summaries and 12% long-transcript summaries."
    ),
}


APP_ROOT = Path(__file__).resolve().parent.parent


class Settings(BaseSettings):
    """Runtime settings loaded from environment variables / `.env`."""

    model_config = SettingsConfigDict(
        env_file=str(APP_ROOT / ".env"),
        env_file_encoding="utf-8",
        extra="ignore",
    )

    fireworks_api_key: str = Field(default="", alias="FIREWORKS_API_KEY")
    fireworks_base_url: str = Field(
        default="https://api.fireworks.ai/inference/v1",
        alias="FIREWORKS_BASE_URL",
    )
    fireworks_model_fast: str = Field(default="auto", alias="FIREWORKS_MODEL_FAST")
    fireworks_model_frontier: str = Field(default="auto", alias="FIREWORKS_MODEL_FRONTIER")

    mistral_api_key: str = Field(default="", alias="MISTRAL_API_KEY")
    mistral_base_url: str = Field(default="https://api.mistral.ai/v1", alias="MISTRAL_BASE_URL")

    gemini_api_key: str = Field(default="", alias="GEMINI_API_KEY")
    openai_api_key: str = Field(default="", alias="OPENAI_API_KEY")
    anthropic_api_key: str = Field(default="", alias="ANTHROPIC_API_KEY")

    cors_allowed_origins: str = Field(
        default="http://localhost:5173,http://127.0.0.1:5173",
        alias="CORS_ALLOWED_ORIGINS",
    )

    # Track limits (can be overridden at 10:30 AM kickoff via env)
    track_max_latency_ms: float = Field(default=3500.0, alias="TRACK_MAX_LATENCY_MS")
    track_max_cost_inr: float = Field(default=0.50, alias="TRACK_MAX_COST_INR")
    track_min_accuracy: float = Field(default=0.85, alias="TRACK_MIN_ACCURACY")

    # Hard router / token / retry budgets
    max_tokens_per_turn: int = Field(default=1200, alias="MAX_TOKENS_PER_TURN")
    max_retries: int = Field(default=1, alias="MAX_RETRIES")
    usd_to_inr: float = Field(default=86.0, alias="USD_TO_INR")

    # Operational safety & rate limiting
    rate_limit_rpm: int = Field(default=120, alias="RATE_LIMIT_RPM")
    drift_error_threshold: float = Field(default=0.35, alias="DRIFT_ERROR_THRESHOLD")
    drift_window_size: int = Field(default=10, alias="DRIFT_WINDOW_SIZE")

    # Paths
    data_dir: Path = Field(default=APP_ROOT / "data")
    eval_cases_path: Path = Field(default=APP_ROOT / "evals" / "cases.jsonl")

    @property
    def cors_origins_list(self) -> list[str]:
        return [origin.strip() for origin in self.cors_allowed_origins.split(",") if origin.strip()]

    def active_provider(self) -> ProviderName:
        """Select highest-priority configured cloud provider, else local fallback."""
        if self.fireworks_api_key.strip():
            return "fireworks"
        if self.mistral_api_key.strip():
            return "mistral"
        if self.gemini_api_key.strip():
            return "gemini"
        if self.openai_api_key.strip():
            return "openai"
        if self.anthropic_api_key.strip():
            return "anthropic"
        return "local"

    def estimate_cost_inr(self, model_id: str, tokens_in: int, tokens_out: int) -> float:
        pricing = MODEL_PRICING.get(model_id, MODEL_PRICING["local-edge-fallback"])
        usd = (max(tokens_in, 0) / 1_000_000.0) * pricing.input_usd_per_mtok + (
            max(tokens_out, 0) / 1_000_000.0
        ) * pricing.output_usd_per_mtok
        return round(usd * self.usd_to_inr, 6)

    def brute_force_baseline_inr(self) -> float:
        return self.estimate_cost_inr(
            BRUTE_FORCE_BASELINE_MODEL,
            BRUTE_FORCE_BASELINE_TOKENS_IN,
            BRUTE_FORCE_BASELINE_TOKENS_OUT,
        )


def get_settings() -> Settings:
    """Return a fresh Settings instance bound to current environment."""
    return Settings()
