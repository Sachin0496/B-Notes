"""Typed application error hierarchy and FastAPI exception handlers.

Follows standard API error envelope:
    { "error": { "code": "...", "message": "...", "details": ... } }
Never leaks stack traces or secrets to clients.
"""

from __future__ import annotations

import logging
from typing import Any

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

logger = logging.getLogger(__name__)


class AppError(Exception):
    """Base structured error with HTTP status and machine-readable code."""

    def __init__(
        self,
        message: str,
        code: str = "internal_error",
        status_code: int = 500,
        details: Any = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.code = code
        self.status_code = status_code
        self.details = details


class GuardBlockedError(AppError):
    def __init__(self, message: str, details: Any = None) -> None:
        super().__init__(message, code="guard_blocked", status_code=403, details=details)


class UpstreamRateLimitError(AppError):
    def __init__(
        self,
        message: str = "Upstream LLM provider rate-limited or unavailable",
        details: Any = None,
    ) -> None:
        super().__init__(message, code="upstream_rate_limited", status_code=429, details=details)


class NotFoundError(AppError):
    def __init__(self, resource: str, resource_id: str) -> None:
        super().__init__(
            f"{resource} not found: {resource_id}",
            code="not_found",
            status_code=404,
            details={"resource": resource, "id": resource_id},
        )


class ConflictError(AppError):
    def __init__(self, message: str, details: Any = None) -> None:
        super().__init__(message, code="conflict", status_code=409, details=details)


def error_envelope(code: str, message: str, details: Any = None) -> dict[str, Any]:
    body: dict[str, Any] = {"code": code, "message": message}
    if details is not None:
        body["details"] = details
    return {"error": body}


def register_exception_handlers(app: FastAPI) -> None:
    """Attach global handlers producing consistent JSON error envelopes."""

    @app.exception_handler(AppError)
    async def handle_app_error(_request: Request, exc: AppError) -> JSONResponse:
        return JSONResponse(
            status_code=exc.status_code,
            content=error_envelope(exc.code, exc.message, exc.details),
        )

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(_request: Request, exc: RequestValidationError) -> JSONResponse:
        details = [
            {
                "field": ".".join(str(part) for part in err.get("loc", ())),
                "message": err.get("msg", "Invalid value"),
            }
            for err in exc.errors()
        ]
        return JSONResponse(
            status_code=422,
            content=error_envelope("validation_error", "Request validation failed", details),
        )

    @app.exception_handler(Exception)
    async def handle_unexpected_error(_request: Request, exc: Exception) -> JSONResponse:
        logger.exception("Unexpected server error", exc_info=exc)
        return JSONResponse(
            status_code=500,
            content=error_envelope("internal_error", "An unexpected error occurred"),
        )
