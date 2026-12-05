import threading
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any

import jwt
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi import Depends, FastAPI, Request
from fastapi.testclient import TestClient

from notifications.auth import Claims, current_user
from notifications.config import Settings
from notifications.main import Deps, create_app

ISSUER = "job-board-auth"
AUDIENCE = "job-board"
VALKEY_SECRET = "valkey-secret-7f3a"


def make_rsa(bits: int = 2048) -> rsa.RSAPrivateKey:
    return rsa.generate_private_key(public_exponent=65537, key_size=bits)


def spki_pem(key: rsa.RSAPrivateKey) -> bytes:
    return key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )


@pytest.fixture(scope="session")
def signing_key() -> rsa.RSAPrivateKey:
    return make_rsa(2048)


@pytest.fixture(scope="session")
def other_key() -> rsa.RSAPrivateKey:
    return make_rsa(2048)


@pytest.fixture
def public_pem_file(tmp_path: Path, signing_key) -> Path:
    path = tmp_path / "public.pem"
    path.write_bytes(spki_pem(signing_key))
    return path


@pytest.fixture
def make_settings(public_pem_file: Path) -> Callable[..., Settings]:
    def build(**overrides: Any) -> Settings:
        values: dict[str, Any] = {
            "jwt_public_key_file": public_pem_file,
            "valkey_url": f"redis://:{VALKEY_SECRET}@127.0.0.1:6379/0",
        }
        values.update(overrides)
        return Settings(**values)

    return build


@pytest.fixture
def settings(make_settings) -> Settings:
    return make_settings()


@pytest.fixture
def mint(signing_key):
    """Build a token. `drop` removes claims, `set` overrides them, `key`/`alg`/`header` change the envelope."""

    def build(
        *,
        set: dict[str, Any] | None = None,
        drop: tuple[str, ...] = (),
        key: Any = None,
        alg: str = "RS256",
        secret: Any = None,
    ) -> str:
        now = int(time.time())
        claims: dict[str, Any] = {
            "iss": ISSUER,
            "aud": AUDIENCE,
            "sub": str(uuid.uuid4()),
            "role": "candidate",
            "iat": now,
            "exp": now + 3600,
            "jti": str(uuid.uuid4()),
        }
        claims.update(set or {})
        for name in drop:
            claims.pop(name, None)
        if alg == "RS256":
            return jwt.encode(claims, key or signing_key, algorithm="RS256", headers={"typ": "JWT"})
        return jwt.encode(claims, secret, algorithm=alg)

    return build


@pytest.fixture
def make_app(settings, signing_key):
    """create_app with the public key, plus a protected probe route used only by tests."""

    def build(
        *,
        ping: Callable[[], bool] = lambda: True,
        consumer: Any = None,
        worker: Any = None,
        settings_override: Settings | None = None,
        hub: Any = None,
        inbox: Any = None,
        users_client: Any = None,
    ) -> FastAPI:
        cfg = settings_override or settings
        deps = Deps(
            key=signing_key.public_key(),
            settings=cfg,
            ping=ping,
            consumer=consumer,
            worker=worker,
            hub=hub,
            inbox=inbox,
            users_client=users_client,
            stop_event=threading.Event(),
        )
        app = create_app(deps)

        @app.get("/_probe", dependencies=[Depends(current_user)])
        def probe(claims: Claims = Depends(current_user)) -> dict[str, str]:
            return {"sub": str(claims.user_id)}

        @app.post("/_probe", dependencies=[Depends(current_user)])
        def probe_post() -> dict[str, str]:
            return {"ok": "yes"}

        @app.post("/probe/echo")
        async def echo(request: Request) -> dict[str, int]:
            # Test-only: proves the buffered body is replayed in full to the handler.
            return {"bytes": len(await request.body())}

        @app.get("/_boom")
        def boom() -> None:
            raise RuntimeError("internal secret detail")

        return app

    return build


@pytest.fixture
def client(make_app) -> TestClient:
    return TestClient(make_app(), raise_server_exceptions=False)
