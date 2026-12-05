"""The issued token must pass the verifier Users runs (services/users Auth.kt): RS256 only, a public
key in SPKI PEM, exact iss and aud, required exp, a canonical lowercase UUID sub. The role claim
values are pinned here because Jobs and Applications check them."""

import re
import time
import uuid
from pathlib import Path
from types import SimpleNamespace
from typing import get_args

import jwt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa

from auth import security
from auth.config import Settings, load_private_key
from auth.main import RegisterIn

REPO_ROOT = Path(__file__).parents[3]
SHARED_PRIVATE = REPO_ROOT / ".state" / "jwt" / "private.pem"
SHARED_PUBLIC = REPO_ROOT / ".state" / "jwt" / "public.pem"
CANONICAL_UUID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")


def _key_pair():
    """The shared dev pair when it exists (what users-run reads), else a fresh pair for this test."""
    if SHARED_PRIVATE.exists() and SHARED_PUBLIC.exists():
        return load_private_key(SHARED_PRIVATE), SHARED_PUBLIC.read_bytes()
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    public = key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return key, public


def _issue(role: str, user_id: uuid.UUID | None = None) -> tuple[str, bytes]:
    key, public_pem = _key_pair()
    settings = Settings(database_url="postgresql://unused", jwt_private_key_file=Path("unused"))
    credential = SimpleNamespace(user_id=user_id or uuid.uuid4(), role=role)
    return security.issue_token(key, settings, credential), public_pem


def _verify_like_users(token: str, public_pem: bytes) -> dict:
    # Mirrors Auth.kt: RS256 only, iss and aud exact, exp required, 30 s leeway.
    return jwt.decode(
        token,
        public_pem,
        algorithms=["RS256"],
        audience="job-board",
        issuer="job-board-auth",
        leeway=30,
        options={"require": ["exp", "iss", "aud", "sub"]},
    )


def test_issued_token_passes_the_users_verifier_rules():
    token, public_pem = _issue("recruiter")
    header = jwt.get_unverified_header(token)
    assert header["alg"] == "RS256"
    assert header.get("typ") == "JWT"

    claims = _verify_like_users(token, public_pem)
    assert claims["iss"] == "job-board-auth"
    assert claims["aud"] == "job-board"
    assert claims["exp"] - claims["iat"] == 3600
    assert time.time() < claims["exp"]


def test_sub_is_a_canonical_lowercase_uuid_matching_the_credential():
    user_id = uuid.UUID("6F1C2A3E-1111-4222-8333-444455556666")
    token, public_pem = _issue("candidate", user_id)
    sub = _verify_like_users(token, public_pem)["sub"]
    assert CANONICAL_UUID.fullmatch(sub)
    assert len(sub) == 36
    assert sub == str(user_id)


def test_role_claim_values_are_pinned():
    assert get_args(RegisterIn.model_fields["role"].annotation) == ("candidate", "recruiter")
    for role in ("candidate", "recruiter"):
        token, public_pem = _issue(role)
        assert _verify_like_users(token, public_pem)["role"] == role


def test_a_token_signed_with_another_key_is_rejected():
    token, _ = _issue("candidate")
    other = rsa.generate_private_key(public_exponent=65537, key_size=2048).public_key()
    other_pem = other.public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    try:
        _verify_like_users(token, other_pem)
    except jwt.InvalidSignatureError:
        return
    raise AssertionError("token verified with a different public key")
