import logging
from http import HTTPStatus
from typing import Any

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from auth.db import DuplicateEmail
from auth.throttle import Throttled

PROBLEM_MEDIA_TYPE = "application/problem+json"
logger = logging.getLogger("auth")


def problem(
    status: int,
    title: str,
    detail: str | None = None,
    errors: list[dict[str, str]] | None = None,
    headers: dict[str, str] | None = None,
) -> JSONResponse:
    body: dict[str, Any] = {"type": "about:blank", "title": title, "status": status}
    if detail is not None:
        body["detail"] = detail
    if errors is not None:
        body["errors"] = errors
    return JSONResponse(body, status_code=status, media_type=PROBLEM_MEDIA_TYPE, headers=headers)


def invalid_login() -> JSONResponse:
    # The one answer for every refused login: unknown email, wrong password or unusable email.
    return problem(
        401,
        "Unauthorized",
        detail="invalid email or password",
        headers={"WWW-Authenticate": "Bearer"},
    )


def _only_login_email_too_long(request: Request, exc: RequestValidationError) -> bool:
    errors = exc.errors()
    return (
        request.url.path == "/login"
        and bool(errors)
        and all(
            err["type"] == "email_too_long" and tuple(err["loc"]) == ("body", "email")
            for err in errors
        )
    )


def _field_errors(exc: RequestValidationError) -> list[dict[str, str]]:
    # Only the field name and the message: pydantic's "input" would echo passwords back.
    return [
        {"field": str(err["loc"][-1]) if err["loc"] else "body", "message": str(err["msg"])}
        for err in exc.errors()
    ]


def install_problem_handlers(app: FastAPI) -> None:
    @app.exception_handler(RequestValidationError)
    def validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
        if _only_login_email_too_long(request, exc):
            return invalid_login()  # an over-long email is an unknown email, not a shape error
        return problem(400, "Bad Request", errors=_field_errors(exc))

    @app.exception_handler(DuplicateEmail)
    def duplicate_email(request: Request, exc: DuplicateEmail) -> JSONResponse:
        return problem(409, "Conflict", detail="email is already registered")

    @app.exception_handler(Throttled)
    def throttled(request: Request, exc: Throttled) -> JSONResponse:
        return problem(
            429,
            "Too Many Requests",
            detail="too many failed logins; try again later",
            headers={"Retry-After": str(exc.retry_after)},
        )

    @app.exception_handler(StarletteHTTPException)
    def http_error(request: Request, exc: StarletteHTTPException) -> JSONResponse:
        # Routing errors (404, 405) and any other HTTPException: the status phrase only, no input echoed.
        try:
            title = HTTPStatus(exc.status_code).phrase
        except ValueError:
            title = "Error"
        return problem(exc.status_code, title, headers=exc.headers)

    @app.exception_handler(Exception)
    def unexpected(request: Request, exc: Exception) -> JSONResponse:
        logger.error("unhandled error: %s", type(exc).__name__)
        return problem(500, "Internal Server Error")
