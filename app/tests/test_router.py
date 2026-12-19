"""TDD test suite for Provider-Agnostic LLMGateway, and meeting model routing."""

from __future__ import annotations

import logging
from unittest.mock import AsyncMock

import httpx
import pytest

from backend.config import UNIT_ECONOMICS_ASSUMPTIONS, Settings
from backend.errors import AppError, UpstreamRateLimitError
from backend.router import (
    LLMGateway,
    LLMResult,
    ModelRouter,
)
from backend.schemas import HardwareTelemetry, TurnRequest


def _make_settings(**overrides: object) -> Settings:
    defaults: dict[str, object] = {
        "_env_file": None,
        "FIREWORKS_API_KEY": "",
        "MISTRAL_API_KEY": "",
        "GEMINI_API_KEY": "",
        "OPENAI_API_KEY": "",
        "ANTHROPIC_API_KEY": "",
        "MAX_TOKENS_PER_TURN": 1200,
        "MAX_RETRIES": 1,
        "USD_TO_INR": 86.0,
    }
    defaults.update(overrides)
    return Settings(**defaults)  # type: ignore[arg-type]


class TestLLMGatewayProviders:
    async def test_gemini_request_shape_header_auth_and_token_cap(self) -> None:
        captured: dict[str, object] = {}

        def handler(request: httpx.Request) -> httpx.Response:
            captured["url"] = str(request.url)
            captured["headers"] = dict(request.headers)
            captured["json"] = request.read().decode("utf-8")
            return httpx.Response(
                200,
                json={
                    "candidates": [{"content": {"parts": [{"text": "This is a cold brew bottle."}]}}],
                    "usageMetadata": {
                        "promptTokenCount": 120,
                        "candidatesTokenCount": 24,
                    },
                },
            )

        settings = _make_settings(GEMINI_API_KEY="gem-secret-key-123", MAX_TOKENS_PER_TURN=300)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        result = await gateway.complete(
            "What am I holding?",
            model_id="gemini-3.5-flash-lite",
            provider="gemini",
            max_tokens=9999,
        )

        assert isinstance(result, LLMResult)
        assert result.text == "This is a cold brew bottle."
        assert result.model_id == "gemini-3.5-flash-lite"
        assert result.provider == "gemini"
        assert result.tokens_in == 120
        assert result.tokens_out == 24
        assert result.cost_inr == settings.estimate_cost_inr("gemini-3.5-flash-lite", 120, 24)
        assert result.degraded is False
        assert result.latency_ms >= 0.0

        url = str(captured["url"])
        assert url == (
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"
        )
        assert "key=" not in url
        assert "gem-secret-key-123" not in url

        headers = captured["headers"]
        assert isinstance(headers, dict)
        assert headers.get("x-goog-api-key") == "gem-secret-key-123"

        import json

        body = json.loads(str(captured["json"]))
        assert body["generationConfig"]["maxOutputTokens"] == 300

    async def test_openai_request_shape_and_token_cap(self) -> None:
        captured: dict[str, object] = {}

        def handler(request: httpx.Request) -> httpx.Response:
            captured["url"] = str(request.url)
            captured["headers"] = dict(request.headers)
            captured["json"] = request.read().decode("utf-8")
            return httpx.Response(
                200,
                json={
                    "choices": [{"message": {"content": "Meeting notes saved."}}],
                    "usage": {"prompt_tokens": 200, "completion_tokens": 40},
                },
            )

        settings = _make_settings(OPENAI_API_KEY="oai-secret-key-456", MAX_TOKENS_PER_TURN=450)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        result = await gateway.complete(
            "Take meeting notes",
            model_id="gpt-5.6-luna",
            provider="openai",
            max_tokens=1500,
        )

        assert result.text == "Meeting notes saved."
        assert result.provider == "openai"
        assert result.model_id == "gpt-5.6-luna"
        assert result.tokens_in == 200
        assert result.tokens_out == 40
        assert result.cost_inr == settings.estimate_cost_inr("gpt-5.6-luna", 200, 40)

        assert captured["url"] == "https://api.openai.com/v1/chat/completions"
        headers = captured["headers"]
        assert isinstance(headers, dict)
        assert headers.get("authorization") == "Bearer oai-secret-key-456"

        import json

        body = json.loads(str(captured["json"]))
        assert body["max_tokens"] == 450
        assert body["model"] == "gpt-5.6-luna"

    async def test_anthropic_request_shape_and_headers(self) -> None:
        captured: dict[str, object] = {}

        def handler(request: httpx.Request) -> httpx.Response:
            captured["url"] = str(request.url)
            captured["headers"] = dict(request.headers)
            captured["json"] = request.read().decode("utf-8")
            return httpx.Response(
                200,
                json={
                    "content": [{"type": "text", "text": "Meeting summary saved."}],
                    "usage": {"input_tokens": 310, "output_tokens": 55},
                },
            )

        settings = _make_settings(ANTHROPIC_API_KEY="ant-secret-key-789", MAX_TOKENS_PER_TURN=600)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        result = await gateway.complete(
            "Summarize this meeting",
            model_id="claude-haiku-5-5",
            provider="anthropic",
            max_tokens=800,
        )

        assert result.text == "Meeting summary saved."
        assert result.provider == "anthropic"
        assert result.tokens_in == 310
        assert result.tokens_out == 55

        assert captured["url"] == "https://api.anthropic.com/v1/messages"
        headers = captured["headers"]
        assert isinstance(headers, dict)
        assert headers.get("x-api-key") == "ant-secret-key-789"
        assert headers.get("anthropic-version") == "2023-06-01"

        import json

        body = json.loads(str(captured["json"]))
        assert body["max_tokens"] == 600
        assert body["model"] == "claude-haiku-5-5"

    async def test_fireworks_nexus_reasoning_effort_and_measured_cost(self) -> None:
        import json

        captured_requests: list[dict[str, object]] = []

        def handler(request: httpx.Request) -> httpx.Response:
            captured_requests.append(
                {
                    "url": str(request.url),
                    "headers": dict(request.headers),
                    "body": json.loads(request.read().decode("utf-8")),
                }
            )
            return httpx.Response(
                200,
                json={
                    "model": "deepseek-v4p1-flash-1214-ultrafast",
                    "choices": [{"message": {"content": "Launch plan"}}],
                    "usage": {
                        "prompt_tokens": 180,
                        "completion_tokens": 12,
                        "cost": 0.00025,
                    },
                },
            )

        settings = _make_settings(
            FIREWORKS_API_KEY="fw_FakeDemoSecretKey1234567890abcdef",
            MAX_TOKENS_PER_TURN=1200,
            USD_TO_INR=86.0,
        )
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        # Fast path: reasoning_effort defaults to "none"
        result = await gateway.complete(
            "Summarize the meeting",
            model_id="auto",
            provider="fireworks",
            max_tokens=60,
        )

        assert result.text == "Launch plan"
        assert result.provider == "fireworks"
        assert result.model_id == "auto"
        assert result.served_model == "deepseek-v4p1-flash-1214-ultrafast"
        assert result.cost_source == "provider_measured"
        assert result.cost_inr == pytest.approx(round(0.00025 * 86.0, 6))
        assert result.tokens_in == 180
        assert result.tokens_out == 12

        req0 = captured_requests[0]
        assert req0["url"] == "https://api.fireworks.ai/inference/v1/chat/completions"
        headers0 = req0["headers"]
        assert isinstance(headers0, dict)
        assert headers0.get("authorization") == "Bearer fw_FakeDemoSecretKey1234567890abcdef"
        body0 = req0["body"]
        assert isinstance(body0, dict)
        assert body0["model"] == "auto"
        assert body0["reasoning_effort"] == "none"
        assert body0["max_tokens"] == 60
        user_content = body0["messages"][-1]["content"]
        assert user_content == "Summarize the meeting"

        await gateway.complete(
            "Summarize the transcript",
            model_id="auto",
            provider="fireworks",
            max_tokens=40,
            reasoning_effort="low",
        )
        body1 = captured_requests[1]["body"]
        assert isinstance(body1, dict)
        assert body1["reasoning_effort"] == "low"
        assert body1["max_tokens"] == 160

    async def test_fireworks_cost_falls_back_to_estimated_when_usage_cost_missing(self) -> None:
        def handler(_request: httpx.Request) -> httpx.Response:
            return httpx.Response(
                200,
                json={
                    "model": "deepseek-v4p1-flash-1214-ultrafast",
                    "choices": [{"message": {"content": "Hi"}}],
                    "usage": {"prompt_tokens": 100, "completion_tokens": 20},
                },
            )

        settings = _make_settings(FIREWORKS_API_KEY="fw_FakeDemoSecretKey1234567890abcdef")
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))
        result = await gateway.complete("Say hi", model_id="auto", provider="fireworks")
        assert result.cost_source == "estimated"
        assert result.served_model == "deepseek-v4p1-flash-1214-ultrafast"
        assert result.cost_inr == settings.estimate_cost_inr("auto", 100, 20)

    async def test_mistral_request_shape_and_headers(self) -> None:
        import json

        captured: dict[str, object] = {}

        def handler(request: httpx.Request) -> httpx.Response:
            captured["url"] = str(request.url)
            captured["headers"] = dict(request.headers)
            captured["body"] = json.loads(request.read().decode("utf-8"))
            return httpx.Response(
                200,
                json={
                    "model": "mistral-small-latest",
                    "choices": [{"message": {"content": "Noted in Mistral."}}],
                    "usage": {"prompt_tokens": 90, "completion_tokens": 18},
                },
            )

        settings = _make_settings(MISTRAL_API_KEY="mistral-fake-key-123")
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))
        result = await gateway.complete(
            "Summarize transcript",
            model_id="mistral-small-latest",
            provider="mistral",
            max_tokens=200,
        )
        assert result.text == "Noted in Mistral."
        assert result.provider == "mistral"
        assert result.served_model == "mistral-small-latest"
        assert result.cost_source == "estimated"
        assert captured["url"] == "https://api.mistral.ai/v1/chat/completions"
        headers = captured["headers"]
        assert isinstance(headers, dict)
        assert headers.get("authorization") == "Bearer mistral-fake-key-123"
        body = captured["body"]
        assert isinstance(body, dict)
        assert body["model"] == "mistral-small-latest"
        assert body["max_tokens"] == 200


class TestLLMGatewayRetriesAndCircuitBreaker:
    @pytest.mark.parametrize("status_code", [429, 500, 502, 503, 504])
    async def test_retries_transient_http_errors_and_succeeds(
        self, status_code: int, monkeypatch: pytest.MonkeyPatch
    ) -> None:
        sleep_calls: list[float] = []

        async def fake_sleep(delay: float) -> None:
            sleep_calls.append(delay)

        monkeypatch.setattr("backend.router.llm_gateway.asyncio.sleep", fake_sleep)

        attempts = 0

        def handler(_request: httpx.Request) -> httpx.Response:
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                return httpx.Response(status_code, json={"error": "transient"})
            return httpx.Response(
                200,
                json={
                    "candidates": [{"content": {"parts": [{"text": "Recovered"}]}}],
                    "usageMetadata": {"promptTokenCount": 10, "candidatesTokenCount": 5},
                },
            )

        settings = _make_settings(GEMINI_API_KEY="gem-key", MAX_RETRIES=1)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        result = await gateway.complete("hello")
        assert result.text == "Recovered"
        assert attempts == 2
        assert len(sleep_calls) == 1
        assert 0.0 < sleep_calls[0] <= 2.0

    async def test_retries_timeout_and_connect_errors(self, monkeypatch: pytest.MonkeyPatch) -> None:
        sleep_mock = AsyncMock()
        monkeypatch.setattr("backend.router.llm_gateway.asyncio.sleep", sleep_mock)

        attempts = 0

        def handler(request: httpx.Request) -> httpx.Response:
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise httpx.ReadTimeout("timeout", request=request)
            if attempts == 2:
                raise httpx.ConnectError("connect error", request=request)
            return httpx.Response(
                200,
                json={
                    "candidates": [{"content": {"parts": [{"text": "OK after network"}]}}],
                    "usageMetadata": {"promptTokenCount": 10, "candidatesTokenCount": 5},
                },
            )

        settings = _make_settings(GEMINI_API_KEY="gem-key", MAX_RETRIES=2)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        result = await gateway.complete("hello")
        assert result.text == "OK after network"
        assert attempts == 3
        assert sleep_mock.await_count == 2

    @pytest.mark.parametrize("status_code", [400, 401, 403, 404])
    async def test_never_retries_non_transient_4xx(self, status_code: int) -> None:
        attempts = 0

        def handler(_request: httpx.Request) -> httpx.Response:
            nonlocal attempts
            attempts += 1
            return httpx.Response(status_code, json={"error": "client error"})

        settings = _make_settings(GEMINI_API_KEY="gem-key", MAX_RETRIES=3)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        with pytest.raises(AppError):
            await gateway.complete("hello")

        assert attempts == 1

    async def test_circuit_breaker_opens_after_3_failures_and_resets_after_30s_or_success(
        self, monkeypatch: pytest.MonkeyPatch
    ) -> None:
        monkeypatch.setattr("backend.router.llm_gateway.asyncio.sleep", AsyncMock())

        now = [1000.0]
        monkeypatch.setattr("backend.router.llm_gateway.time.monotonic", lambda: now[0])

        should_fail = [True]
        http_calls = 0

        def handler(_request: httpx.Request) -> httpx.Response:
            nonlocal http_calls
            http_calls += 1
            if should_fail[0]:
                return httpx.Response(503, json={"error": "unavailable"})
            return httpx.Response(
                200,
                json={
                    "candidates": [{"content": {"parts": [{"text": "Healthy again"}]}}],
                    "usageMetadata": {"promptTokenCount": 12, "candidatesTokenCount": 4},
                },
            )

        settings = _make_settings(GEMINI_API_KEY="gem-key", MAX_RETRIES=0)
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        assert gateway.is_circuit_open() is False

        # 3 consecutive failures open the circuit
        for _ in range(3):
            with pytest.raises(UpstreamRateLimitError):
                await gateway.complete("ping")

        assert http_calls == 3
        assert gateway.is_circuit_open() is True

        # While open, complete fails fast without hitting network
        with pytest.raises(UpstreamRateLimitError):
            await gateway.complete("ping while open")
        assert http_calls == 3

        # Advance time 30s -> circuit closes/half-opens and allows retry
        now[0] += 30.1
        assert gateway.is_circuit_open() is False
        should_fail[0] = False

        res = await gateway.complete("ping after cooldown")
        assert res.text == "Healthy again"
        assert http_calls == 4
        assert gateway.is_circuit_open() is False

    async def test_simulate_429_offline_and_local_fallback_and_secret_safety(
        self, caplog: pytest.LogCaptureFixture
    ) -> None:
        caplog.set_level(logging.DEBUG)
        called = False

        def handler(_request: httpx.Request) -> httpx.Response:
            nonlocal called
            called = True
            return httpx.Response(200, json={})

        settings = _make_settings(GEMINI_API_KEY="super-secret-gemini-xyz")
        gateway = LLMGateway(settings=settings, transport=httpx.MockTransport(handler))

        with pytest.raises(UpstreamRateLimitError):
            await gateway.complete("hello", simulate_429_offline=True)
        assert called is False

        # Local provider (no API keys configured)
        local_settings = _make_settings()
        assert local_settings.active_provider() == "local"
        local_gateway = LLMGateway(settings=local_settings, transport=httpx.MockTransport(handler))

        with pytest.raises(UpstreamRateLimitError, match="No cloud API key configured"):
            await local_gateway.complete("hello")

        # Caller fallback option returns degraded local result cleanly
        fallback_res = await local_gateway.complete(
            "hello", allow_fallback=True, fallback_text="Local edge response"
        )
        assert fallback_res.degraded is True
        assert fallback_res.provider == "local"
        assert fallback_res.model_id == "local-edge-fallback"
        assert fallback_res.cost_inr == 0.0
        assert fallback_res.text == "Local edge response"

        assert "super-secret-gemini-xyz" not in caplog.text


class TestMeetingRouter:
    @pytest.mark.parametrize(
        "provider_key,expected_provider,expected_model",
        [
            ("FIREWORKS_API_KEY", "fireworks", "auto"),
            ("MISTRAL_API_KEY", "mistral", "mistral-small-latest"),
            ("GEMINI_API_KEY", "gemini", "gemini-3.5-flash-lite"),
            ("OPENAI_API_KEY", "openai", "gpt-5.6-luna"),
            ("ANTHROPIC_API_KEY", "anthropic", "claude-haiku-5-5"),
        ],
    )
    def test_tier1_fast_model_matches_active_provider(
        self, provider_key: str, expected_provider: str, expected_model: str
    ) -> None:
        settings = _make_settings(**{provider_key: "valid-key"})
        router = ModelRouter(settings=settings, gateway=LLMGateway(settings=settings))
        req = TurnRequest(session_id="s1", transcript="Ravi will send notes.")

        decision = router.select_route(req)
        assert decision.model_tier == "tier1_fast"
        assert decision.provider == expected_provider
        assert decision.model_id == expected_model

    @pytest.mark.parametrize(
        "provider_key,expected_provider,expected_tier2",
        [
            ("FIREWORKS_API_KEY", "fireworks", "auto"),
            ("MISTRAL_API_KEY", "mistral", "mistral-large-latest"),
            ("GEMINI_API_KEY", "gemini", "gemini-3.8-flash"),
        ],
    )
    def test_tier2_frontier_model_matches_active_provider(
        self, provider_key: str, expected_provider: str, expected_tier2: str
    ) -> None:
        settings = _make_settings(**{provider_key: "valid-key"})
        router = ModelRouter(settings=settings, gateway=LLMGateway(settings=settings))
        decision = router.select_route(
            TurnRequest(session_id="s1", transcript="Meeting transcript. " * 40),
        )
        assert decision.model_tier == "tier2_frontier"
        assert decision.provider == expected_provider
        assert decision.model_id == expected_tier2

    def test_degraded_local_routing_conditions(self, monkeypatch: pytest.MonkeyPatch) -> None:
        settings = _make_settings(GEMINI_API_KEY="gem-key")
        gateway = LLMGateway(settings=settings)
        router = ModelRouter(settings=settings, gateway=gateway)
        req = TurnRequest(session_id="s1", transcript="Hello")

        # 1. hardware offline_mode
        offline_req = TurnRequest(
            session_id="s1",
            transcript="Hello",
            hardware_state=HardwareTelemetry(offline_mode=True),
        )
        d_off = router.select_route(offline_req)
        assert d_off.model_tier == "degraded_local"
        assert d_off.model_id == "local-edge-fallback"
        assert d_off.provider == "local"
        assert d_off.cost_inr == 0.0

        # 2. simulate_429_offline
        d_sim = router.select_route(req, simulate_429_offline=True)
        assert d_sim.model_tier == "degraded_local"
        assert d_sim.model_id == "local-edge-fallback"
        assert d_sim.provider == "local"
        assert d_sim.cost_inr == 0.0

        # 3. gateway.is_circuit_open()
        monkeypatch.setattr(gateway, "is_circuit_open", lambda: True)
        d_cb = router.select_route(req)
        assert d_cb.model_tier == "degraded_local"
        assert d_cb.model_id == "local-edge-fallback"
        assert d_cb.provider == "local"
        assert d_cb.cost_inr == 0.0

        # 4. no keys -> active_provider() == "local"
        local_settings = _make_settings()
        local_router = ModelRouter(settings=local_settings, gateway=LLMGateway(settings=local_settings))
        d_loc = local_router.select_route(req)
        assert d_loc.model_tier == "degraded_local"
        assert d_loc.model_id == "local-edge-fallback"
        assert d_loc.provider == "local"
        assert d_loc.cost_inr == 0.0

    def test_compute_unit_economics_and_assumptions(self) -> None:
        settings = _make_settings(GEMINI_API_KEY="gem-key")
        router = ModelRouter(settings=settings, gateway=LLMGateway(settings=settings))

        econ = router.compute_unit_economics()
        baseline = settings.brute_force_baseline_inr()

        assert econ["brute_force_baseline_inr"] == baseline
        assert 0.0 < econ["routed_cost_inr"] < baseline
        assert econ["savings_pct"] > 70.0
        assert econ["daily_tasks"] == UNIT_ECONOMICS_ASSUMPTIONS["daily_tasks"]
        assert econ["routed_daily_cost_inr"] > 0.0
        assert econ["routed_daily_cost_usd"] > 0.0
        assert econ["baseline_daily_cost_inr"] > econ["routed_daily_cost_inr"]
        assert econ["baseline_daily_cost_usd"] > econ["routed_daily_cost_usd"]
        assert econ["monthly_savings_inr"] > 0.0
        assert econ["monthly_savings_usd"] > 0.0

        assumptions = econ["assumptions"]
        joined = " ".join(assumptions)
        assert "[ASSUMPTION]" in joined
        assert UNIT_ECONOMICS_ASSUMPTIONS["brute_force_baseline_note"] in assumptions
        assert UNIT_ECONOMICS_ASSUMPTIONS["routing_mix_note"] in assumptions

        # Explicit avg_routed_cost_inr override
        econ_custom = router.compute_unit_economics(avg_routed_cost_inr=0.05)
        assert econ_custom["routed_cost_inr"] == 0.05
        assert econ_custom["routed_daily_cost_inr"] == pytest.approx(50_000.0)
