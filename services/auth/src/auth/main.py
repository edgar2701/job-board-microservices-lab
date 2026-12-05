import logging
import os
import re
import time
import unicodedata
import uuid
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Any, Literal

from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from psycopg_pool import ConnectionPool
from pydantic import BaseModel, EmailStr, Field, field_validator
from pydantic_core import PydanticCustomError

from auth import logs, security
from auth.config import Settings, load_private_key, load_settings
from auth.db import CredentialRepo, migrate, ping
from auth.problems import install_problem_handlers, invalid_login, problem
from auth.throttle import LoginThrottle, make_valkey

PING_TIMEOUT_SECONDS = 2.0
MAX_BODY_BYTES = 64 * 1024
MAX_EMAIL_CHARS = 254  # RFC 5321: a longer address can never be stored, so it is never looked up
MAX_LOGIN_EMAIL_CHARS = 1024  # above this, the login is refused as unknown, before any lookup
REQUEST_ID_PATTERN = re.compile(r"[A-Za-z0-9._-]{1,128}")
logger = logging.getLogger("auth.http")


@dataclass
class Deps:
    key: rsa.RSAPrivateKey
    ping: Callable[[], bool]
    pool: ConnectionPool | None = None
    throttle: LoginThrottle | None = None


class RegisterIn(BaseModel):
    email: EmailStr
    password: str = Field(min_length=8, max_length=128)
    role: Literal["candidate", "recruiter"]

    @field_validator("password")
    @classmethod
    def no_control_characters(cls, value: str) -> str:
        if any(unicodedata.category(ch) == "Cc" for ch in value):
            raise ValueError("must not contain control characters")
        return value


class LoginIn(BaseModel):
    email: str
    password: str = Field(max_length=128)

    @field_validator("email")
    @classmethod
    def bounded_length(cls, value: str) -> str:
        # A validator, not max_length: max_length makes pydantic reject lone surrogates (string_unicode)
        # before the unusable-email branch sees them. The refusal is the same 401 (problems.py).
        if len(value) > MAX_LOGIN_EMAIL_CHARS:
            raise PydanticCustomError("email_too_long", "email is too long")
        return value


def _unusable_email(email: str) -> bool:
    # Control characters, lone surrogates and over-long addresses never reach Postgres (DataError)
    # and never match a stored email, so they skip the lookup and fail like an unknown email.
    if len(email) > MAX_EMAIL_CHARS:
        return True
    return any(unicodedata.category(ch) in ("Cc", "Cs") for ch in email)


def _client_ip(request: Request) -> str:
    # Only the socket peer: X-Forwarded-For is client-controlled.
    return request.client.host if request.client else "unknown"


def _request_id(scope: dict) -> str:
    for name, value in scope.get("headers", []):
        if name == b"x-request-id":
            candidate = value.decode("latin-1")
            if REQUEST_ID_PATTERN.fullmatch(candidate):
                return candidate
            break
    return uuid.uuid4().hex


def _declared_length(scope: dict) -> int | None:
    for name, value in scope.get("headers", []):
        if name == b"content-length":
            try:
                return int(value)
            except ValueError:
                return None
    return None


async def _buffer_body(scope: dict, receive: Callable[[], Any]) -> bytes | None:
    """The whole body, or None when it exceeds MAX_BODY_BYTES (declared or streamed)."""
    declared = _declared_length(scope)
    if declared is not None and declared > MAX_BODY_BYTES:
        return None
    chunks: list[bytes] = []
    total = 0
    while True:
        message = await receive()
        if message["type"] != "http.request":
            break
        chunk = message.get("body", b"")
        total += len(chunk)
        if total > MAX_BODY_BYTES:
            return None
        chunks.append(chunk)
        if not message.get("more_body", False):
            break
    return b"".join(chunks)


def _replaying(body: bytes, receive: Callable[[], Any]) -> Callable[[], Any]:
    pending = [{"type": "http.request", "body": body, "more_body": False}]

    async def replay() -> Any:
        if pending:
            return pending.pop()
        return await receive()

    return replay


class HttpConventions:
    """X-Request-Id, the 64 KB body cap, a 500 for unexpected errors and the JSON access log."""

    def __init__(self, app: Any):
        self.app = app

    async def __call__(self, scope: dict, receive: Callable[[], Any], send: Callable[[Any], Any]):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        started = time.perf_counter()
        request_id = _request_id(scope)
        seen: dict[str, Any] = {"status": 0, "trace_id": "", "span_id": ""}

        async def send_with_id(message: dict) -> None:
            if message["type"] == "http.response.start":
                if not seen["status"]:
                    seen["status"] = message["status"]
                    seen["trace_id"], seen["span_id"] = logs.span_ids()
                headers = list(message.get("headers", []))
                headers.append((b"x-request-id", request_id.encode("ascii")))
                message = {**message, "headers": headers}
            await send(message)

        try:
            body = await _buffer_body(scope, receive)
            if body is None:
                await problem(413, "Content Too Large", detail="request body is over 64 KB")(
                    scope, receive, send_with_id
                )
            else:
                await self.app(scope, _replaying(body, receive), send_with_id)
        except Exception as exc:
            logger.error("unhandled error: %s", type(exc).__name__)
            if not seen["status"]:
                seen["trace_id"], seen["span_id"] = logs.span_ids()
                await problem(500, "Internal Server Error")(scope, receive, send_with_id)
        finally:
            logs.access_logger.info(
                "request",
                extra={
                    "method": scope["method"],
                    "path": scope["path"],
                    "status": seen["status"],
                    "duration_ms": round((time.perf_counter() - started) * 1000, 3),
                    "request_id": request_id,
                    "trace_id": seen["trace_id"],
                    "span_id": seen["span_id"],
                },
            )


def _ping_bounded(executor: ThreadPoolExecutor, ping: Callable[[], bool]) -> bool:
    # One worker per app: a hung ping occupies it, later calls queue behind it and time out
    # without creating new threads.
    try:
        return bool(executor.submit(ping).result(timeout=PING_TIMEOUT_SECONDS))
    except Exception:
        return False


def create_app(settings: Settings, deps: Deps) -> FastAPI:
    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    app.state.settings = settings
    app.state.deps = deps
    install_problem_handlers(app)
    app.add_middleware(HttpConventions)
    ping_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="health-ping")
    repo = CredentialRepo(deps.pool)

    @app.get("/health")
    def health() -> JSONResponse:
        if _ping_bounded(ping_executor, deps.ping):
            return JSONResponse({"status": "up"}, status_code=200)
        return JSONResponse({"status": "down"}, status_code=503)

    @app.post("/register", status_code=201)
    def register(body: RegisterIn) -> dict[str, str]:
        credential = repo.create(
            str(body.email), security.hash_password(body.password), body.role
        )
        return {"id": str(credential.user_id), "email": credential.email, "role": credential.role}

    @app.post("/login")
    def login(body: LoginIn, request: Request) -> Any:
        throttle = deps.throttle
        ip = _client_ip(request)
        # Reserved before any DB or hash work; raises Throttled -> 429. Every attempt counts.
        reserved = throttle.reserve(body.email, ip) if throttle is not None else False
        credential = None if _unusable_email(body.email) else repo.find_by_email(body.email)
        stored_hash = credential.password_hash if credential else security.DUMMY_HASH
        verified = security.verify_password(stored_hash, body.password)
        if credential is None or not verified:
            return invalid_login()
        if reserved:
            throttle.clear(body.email, ip)
        token = security.issue_token(deps.key, settings, credential)
        return {
            "access_token": token,
            "token_type": "Bearer",
            "expires_in": settings.token_ttl_seconds,
        }

    return app


def build_app() -> FastAPI:
    logs.configure_logging()
    settings = load_settings(os.environ)
    key = load_private_key(settings.jwt_private_key_file)
    pool = ConnectionPool(settings.database_url, min_size=1, max_size=4, open=True)
    migrate(pool)
    throttle = LoginThrottle(make_valkey(settings.valkey_url)) if settings.valkey_url else None
    return create_app(
        settings,
        Deps(key=key, ping=lambda: ping(pool), pool=pool, throttle=throttle),
    )
