"""Provider-agnostic cloud LLM gateway with retry, backoff, and circuit breaker."""

from __future__ import annotations

import asyncio
import logging
import math
import random
import re
import time
from typing import Any, Literal

import httpx
from pydantic import BaseModel, Field

from backend.config import ProviderName, Settings, get_settings
from backend.errors import AppError, UpstreamRateLimitError

logger = logging.getLogger(__name__)

TRANSIENT_STATUS_CODES: frozenset[int] = frozenset({429, 500, 502, 503, 504})
ANTHROPIC_VERSION = "2023-06-01"
DEFAULT_CIRCUIT_FAILURE_THRESHOLD = 3
DEFAULT_CIRCUIT_COOLDOWN_SECONDS = 30.0
DEFAULT_BACKOFF_BASE_SECONDS = 0.25
DEFAULT_BACKOFF_MAX_SECONDS = 2.0
DEFAULT_TIMEOUT_SECONDS = 15.0

DEFAULT_MODELS_BY_PROVIDER: dict[ProviderName, str] = {
    "fireworks": "auto",
    "mistral": "mistral-small-latest",
    "gemini": "gemini-3.5-flash-lite",
    "openai": "gpt-5.6-luna",
    "anthropic": "claude-haiku-5-5",
    "local": "local-edge-fallback",
}

_SAFE_MODEL_ID_RE = re.compile(r"^[A-Za-z0-9._-]+$")
_FIREWORKS_NEXUS_MODELS: frozenset[str] = frozenset({"auto", "nexus"})
_FIREWORKS_MIN_LOW_EFFORT_TOKENS = 160


class LLMResult(BaseModel):
    """Normalized result returned by LLMGateway across cloud and local providers."""

    text: str
    model_id: str
    provider: ProviderName
    served_model: str = ""
    cost_source: Literal["provider_measured", "estimated", "local"] = "estimated"
    tokens_in: int = Field(default=0, ge=0)
    tokens_out: int = Field(default=0, ge=0)
    latency_ms: float = Field(default=0.0, ge=0.0)
    cost_inr: float = Field(default=0.0, ge=0.0)
    degraded: bool = False


class LLMGateway:
    """Async multi-provider LLM client with token caps, retries, and circuit breaker.

    Supports Gemini, OpenAI, and Anthropic strictly using environment-configured keys
    from ``Settings``. Never logs API keys, authorization headers, or raw secrets.
    """

    def __init__(
        self,
        settings: Settings | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
        *,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
        circuit_failure_threshold: int = DEFAULT_CIRCUIT_FAILURE_THRESHOLD,
        circuit_cooldown_seconds: float = DEFAULT_CIRCUIT_COOLDOWN_SECONDS,
    ) -> None:
        self.settings = settings or get_settings()
        self._transport = transport
        self._timeout_seconds = timeout_seconds
        self._circuit_failure_threshold = max(1, circuit_failure_threshold)
        self._circuit_cooldown_seconds = max(0.0, circuit_cooldown_seconds)
        self._consecutive_failures = 0
        self._circuit_opened_at: float | None = None

    def is_circuit_open(self) -> bool:
        """Return True when the upstream circuit breaker is open within cooldown."""
        if self._circuit_opened_at is None:
            return False
        elapsed = time.monotonic() - self._circuit_opened_at
        if elapsed >= self._circuit_cooldown_seconds:
            # Cooldown expired: allow a half-open probe request while preserving failure count
            # so an immediate probe failure re-opens the circuit.
            self._circuit_opened_at = None
            return False
        return True

    def _record_success(self) -> None:
        self._consecutive_failures = 0
        self._circuit_opened_at = None

    def _record_failure(self) -> None:
        self._consecutive_failures += 1
        if self._consecutive_failures >= self._circuit_failure_threshold:
            self._circuit_opened_at = time.monotonic()
            logger.warning(
                "LLM circuit breaker opened after %d consecutive upstream failures (cooldown=%.1fs)",
                self._consecutive_failures,
                self._circuit_cooldown_seconds,
            )

    def _resolve_provider_and_key(self, provider: ProviderName | None) -> tuple[ProviderName, str]:
        selected = provider or self.settings.active_provider()
        if selected == "fireworks":
            return selected, self.settings.fireworks_api_key.strip()
        if selected == "mistral":
            return selected, self.settings.mistral_api_key.strip()
        if selected == "gemini":
            return selected, self.settings.gemini_api_key.strip()
        if selected == "openai":
            return selected, self.settings.openai_api_key.strip()
        if selected == "anthropic":
            return selected, self.settings.anthropic_api_key.strip()
        return "local", ""

    def _build_local_fallback(
        self,
        fallback_text: str,
        latency_ms: float = 0.0,
    ) -> LLMResult:
        return LLMResult(
            text=fallback_text,
            model_id="local-edge-fallback",
            provider="local",
            served_model="local-edge-fallback",
            cost_source="local",
            tokens_in=0,
            tokens_out=0,
            latency_ms=round(max(latency_ms, 0.0), 3),
            cost_inr=0.0,
            degraded=True,
        )

    def _build_request(
        self,
        *,
        provider: ProviderName,
        model_id: str,
        api_key: str,
        prompt: str,
        system_prompt: str | None,
        max_tokens: int,
        reasoning_effort: Literal["none", "low"] | None = None,
    ) -> tuple[str, dict[str, str], dict[str, Any]]:
        if not _SAFE_MODEL_ID_RE.match(model_id):
            raise AppError(
                "Invalid model identifier",
                code="invalid_model_id",
                status_code=400,
            )

        if provider == "gemini":
            url = f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:generateContent"
            headers = {
                "x-goog-api-key": api_key,
                "Content-Type": "application/json",
            }
            payload: dict[str, Any] = {
                "contents": [{"role": "user", "parts": [{"text": prompt}]}],
                "generationConfig": {"maxOutputTokens": max_tokens},
            }
            if system_prompt:
                payload["systemInstruction"] = {"parts": [{"text": system_prompt}]}
            return url, headers, payload

        if provider in ("fireworks", "mistral", "openai"):
            if provider == "fireworks":
                url = f"{self.settings.fireworks_base_url.rstrip('/')}/chat/completions"
            elif provider == "mistral":
                url = f"{self.settings.mistral_base_url.rstrip('/')}/chat/completions"
            else:
                url = "https://api.openai.com/v1/chat/completions"
            headers = {
                "Authorization": f"Bearer {api_key}",
                "Content-Type": "application/json",
            }
            messages: list[dict[str, Any]] = []
            if system_prompt:
                messages.append({"role": "system", "content": system_prompt})
            messages.append({"role": "user", "content": prompt})
            payload = {
                "model": model_id,
                "messages": messages,
                "max_tokens": max_tokens,
            }
            if provider == "fireworks" and model_id in _FIREWORKS_NEXUS_MODELS:
                payload["reasoning_effort"] = reasoning_effort or "none"
            return url, headers, payload

        if provider == "anthropic":
            url = "https://api.anthropic.com/v1/messages"
            headers = {
                "x-api-key": api_key,
                "anthropic-version": ANTHROPIC_VERSION,
                "Content-Type": "application/json",
            }
            payload = {
                "model": model_id,
                "max_tokens": max_tokens,
                "messages": [{"role": "user", "content": prompt}],
            }
            if system_prompt:
                payload["system"] = system_prompt
            return url, headers, payload

        raise UpstreamRateLimitError("No cloud API key configured; using local fallback")

    def _parse_response(
        self,
        provider: ProviderName,
        data: dict[str, Any],
        requested_model: str,
    ) -> tuple[str, int, int, str, float | None]:
        raw_model = data.get("model")
        served_model = (
            raw_model.strip() if isinstance(raw_model, str) and raw_model.strip() else requested_model
        )

        if provider == "gemini":
            candidates = data.get("candidates") or []
            parts: list[str] = []
            if candidates and isinstance(candidates[0], dict):
                content = candidates[0].get("content") or {}
                for part in content.get("parts") or []:
                    if isinstance(part, dict) and isinstance(part.get("text"), str):
                        parts.append(part["text"])
            usage = data.get("usageMetadata") or {}
            tokens_in = int(usage.get("promptTokenCount") or 0)
            tokens_out = int(usage.get("candidatesTokenCount") or 0)
            return "".join(parts), max(tokens_in, 0), max(tokens_out, 0), served_model, None

        if provider in ("fireworks", "mistral", "openai"):
            choices = data.get("choices") or []
            text = ""
            if choices and isinstance(choices[0], dict):
                message = choices[0].get("message") or {}
                content = message.get("content")
                if isinstance(content, str):
                    text = content
                elif isinstance(content, list):
                    text = "".join(
                        block.get("text", "")
                        for block in content
                        if isinstance(block, dict) and isinstance(block.get("text"), str)
                    )
            usage = data.get("usage") or {}
            tokens_in = int(usage.get("prompt_tokens") or 0)
            tokens_out = int(usage.get("completion_tokens") or 0)
            raw_cost = usage.get("cost")
            measured_cost_usd: float | None = None
            if (
                isinstance(raw_cost, (int, float))
                and not isinstance(raw_cost, bool)
                and math.isfinite(float(raw_cost))
                and float(raw_cost) >= 0.0
            ):
                measured_cost_usd = float(raw_cost)
            return text, max(tokens_in, 0), max(tokens_out, 0), served_model, measured_cost_usd

        if provider == "anthropic":
            blocks = data.get("content") or []
            parts = []
            for block in blocks:
                if (
                    isinstance(block, dict)
                    and block.get("type") == "text"
                    and isinstance(block.get("text"), str)
                ):
                    parts.append(block["text"])
            usage = data.get("usage") or {}
            tokens_in = int(usage.get("input_tokens") or 0)
            tokens_out = int(usage.get("output_tokens") or 0)
            return "".join(parts), max(tokens_in, 0), max(tokens_out, 0), served_model, None

        return "", 0, 0, served_model, None

    def _compute_backoff_seconds(self, attempt: int) -> float:
        base = DEFAULT_BACKOFF_BASE_SECONDS * (2**attempt)
        jitter = random.uniform(0.0, 0.25)
        return min(DEFAULT_BACKOFF_MAX_SECONDS, max(0.01, base + jitter))

    async def complete(
        self,
        prompt: str,
        *,
        model_id: str | None = None,
        provider: ProviderName | None = None,
        system_prompt: str | None = None,
        max_tokens: int | None = None,
        reasoning_effort: Literal["none", "low"] | None = None,
        simulate_429_offline: bool = False,
        allow_fallback: bool = False,
        fallback_text: str = "Operating in degraded local mode; please try again when online.",
    ) -> LLMResult:
        """Execute a completion against the configured cloud provider with retries."""
        start = time.monotonic()

        if simulate_429_offline:
            logger.info("LLM request short-circuited by simulate_429_offline toggle")
            if allow_fallback:
                return self._build_local_fallback(fallback_text, (time.monotonic() - start) * 1000.0)
            raise UpstreamRateLimitError("Simulated 429/offline mode active; using local fallback")

        selected_provider, api_key = self._resolve_provider_and_key(provider)
        if selected_provider == "local" or not api_key:
            if allow_fallback:
                return self._build_local_fallback(fallback_text, (time.monotonic() - start) * 1000.0)
            raise UpstreamRateLimitError("No cloud API key configured; using local fallback")

        if self.is_circuit_open():
            logger.warning(
                "LLM request rejected because circuit breaker is open (provider=%s)", selected_provider
            )
            if allow_fallback:
                return self._build_local_fallback(fallback_text, (time.monotonic() - start) * 1000.0)
            raise UpstreamRateLimitError(
                f"Upstream circuit breaker open for {selected_provider}",
                details={"provider": selected_provider},
            )

        if model_id:
            resolved_model = model_id
        elif selected_provider == "fireworks":
            resolved_model = self.settings.fireworks_model_fast
        else:
            resolved_model = DEFAULT_MODELS_BY_PROVIDER[selected_provider]

        requested_tokens = self.settings.max_tokens_per_turn if max_tokens is None else max_tokens
        effective_effort: Literal["none", "low"] | None = None
        if selected_provider == "fireworks" and resolved_model in _FIREWORKS_NEXUS_MODELS:
            effective_effort = reasoning_effort or "none"
            if effective_effort == "low":
                requested_tokens = max(requested_tokens, _FIREWORKS_MIN_LOW_EFFORT_TOKENS)
        capped_tokens = max(1, min(requested_tokens, self.settings.max_tokens_per_turn))

        url, headers, payload = self._build_request(
            provider=selected_provider,
            model_id=resolved_model,
            api_key=api_key,
            prompt=prompt,
            system_prompt=system_prompt,
            max_tokens=capped_tokens,
            reasoning_effort=effective_effort,
        )

        max_attempts = 1 + max(0, self.settings.max_retries)
        last_error_reason = "unknown"

        async with httpx.AsyncClient(
            transport=self._transport,
            timeout=self._timeout_seconds,
        ) as client:
            for attempt in range(max_attempts):
                try:
                    response = await client.post(url, headers=headers, json=payload)
                except (httpx.TimeoutException, httpx.ConnectError) as exc:
                    last_error_reason = type(exc).__name__
                    logger.warning(
                        "LLM transient network error (provider=%s, model=%s, attempt=%d/%d, error=%s)",
                        selected_provider,
                        resolved_model,
                        attempt + 1,
                        max_attempts,
                        last_error_reason,
                    )
                    if attempt + 1 < max_attempts:
                        await asyncio.sleep(self._compute_backoff_seconds(attempt))
                        continue
                    self._record_failure()
                    if allow_fallback:
                        return self._build_local_fallback(fallback_text, (time.monotonic() - start) * 1000.0)
                    raise UpstreamRateLimitError(
                        f"Upstream {selected_provider} unavailable ({last_error_reason})",
                        details={"provider": selected_provider, "reason": last_error_reason},
                    ) from exc

                status_code = response.status_code
                if 200 <= status_code < 300:
                    try:
                        data = response.json()
                    except ValueError as exc:
                        self._record_failure()
                        raise AppError(
                            f"Upstream {selected_provider} returned invalid JSON",
                            code="upstream_invalid_response",
                            status_code=502,
                            details={"provider": selected_provider},
                        ) from exc
                    if not isinstance(data, dict):
                        self._record_failure()
                        raise AppError(
                            f"Upstream {selected_provider} returned unexpected payload format",
                            code="upstream_invalid_response",
                            status_code=502,
                            details={"provider": selected_provider},
                        )

                    text, tokens_in, tokens_out, served_model, measured_cost_usd = self._parse_response(
                        selected_provider, data, resolved_model
                    )
                    latency_ms = round((time.monotonic() - start) * 1000.0, 3)
                    if measured_cost_usd is not None:
                        cost_inr = round(measured_cost_usd * self.settings.usd_to_inr, 6)
                        cost_source: Literal["provider_measured", "estimated", "local"] = "provider_measured"
                    else:
                        cost_inr = self.settings.estimate_cost_inr(resolved_model, tokens_in, tokens_out)
                        cost_source = "estimated"
                    self._record_success()
                    logger.info(
                        "LLM completion succeeded (provider=%s, model=%s, served=%s, tokens_in=%d, tokens_out=%d, cost_source=%s, latency_ms=%.2f)",
                        selected_provider,
                        resolved_model,
                        served_model,
                        tokens_in,
                        tokens_out,
                        cost_source,
                        latency_ms,
                    )
                    return LLMResult(
                        text=text,
                        model_id=resolved_model,
                        provider=selected_provider,
                        served_model=served_model,
                        cost_source=cost_source,
                        tokens_in=tokens_in,
                        tokens_out=tokens_out,
                        latency_ms=latency_ms,
                        cost_inr=cost_inr,
                        degraded=False,
                    )

                if status_code in TRANSIENT_STATUS_CODES:
                    last_error_reason = f"http_{status_code}"
                    logger.warning(
                        "LLM transient HTTP error (provider=%s, model=%s, status=%d, attempt=%d/%d)",
                        selected_provider,
                        resolved_model,
                        status_code,
                        attempt + 1,
                        max_attempts,
                    )
                    if attempt + 1 < max_attempts:
                        await asyncio.sleep(self._compute_backoff_seconds(attempt))
                        continue
                    self._record_failure()
                    if allow_fallback:
                        return self._build_local_fallback(fallback_text, (time.monotonic() - start) * 1000.0)
                    raise UpstreamRateLimitError(
                        f"Upstream {selected_provider} rate-limited or unavailable (HTTP {status_code})",
                        details={"provider": selected_provider, "status_code": status_code},
                    )

                # Non-transient client/other errors: never retry.
                logger.error(
                    "LLM non-retryable HTTP error (provider=%s, model=%s, status=%d)",
                    selected_provider,
                    resolved_model,
                    status_code,
                )
                raise AppError(
                    f"Upstream {selected_provider} request failed with HTTP {status_code}",
                    code="upstream_client_error",
                    status_code=status_code,
                    details={"provider": selected_provider, "status_code": status_code},
                )

        # Unreachable under normal loop termination, kept for static exhaustiveness.
        self._record_failure()
        raise UpstreamRateLimitError(
            f"Upstream {selected_provider} failed ({last_error_reason})",
            details={"provider": selected_provider, "reason": last_error_reason},
        )
