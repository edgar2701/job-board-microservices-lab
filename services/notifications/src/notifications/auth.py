import re
import uuid
from dataclasses import dataclass
from pathlib import Path

import jwt
from cryptography.exceptions import UnsupportedAlgorithm
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi import HTTPException, Request

# Must match services/auth (security.py) and the Users verifier: RS256 only, exact iss and aud.
ISSUER = "job-board-auth"
AUDIENCE = "job-board"
LEEWAY_SECONDS = 30
ROLES = frozenset({"candidate", "recruiter"})
MIN_RSA_BITS = 2048
CANONICAL_SUB = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
_KEY_MESSAGE = "JWT public key must be an RSA SPKI PEM of at least 2048 bits"
_KEY_READ_MESSAGE = "JWT public key file cannot be read"


@dataclass(frozen=True)
class Claims:
    user_id: uuid.UUID
    role: str
    token: str
    exp: int


class InvalidToken(Exception):
    pass


def load_public_key(path: Path) -> rsa.RSAPublicKey:
    try:
        data = Path(path).read_bytes()
    except OSError:
        raise ValueError(_KEY_READ_MESSAGE) from None
    # SPKI only: PKCS#1 ("BEGIN RSA PUBLIC KEY") parses too, so the header is checked first.
    if not data.lstrip().startswith(b"-----BEGIN PUBLIC KEY-----"):
        raise ValueError(_KEY_MESSAGE)
    try:
        key = serialization.load_pem_public_key(data)
    except (ValueError, TypeError, UnsupportedAlgorithm):
        raise ValueError(_KEY_MESSAGE) from None
    if not isinstance(key, rsa.RSAPublicKey) or key.key_size < MIN_RSA_BITS:
        raise ValueError(_KEY_MESSAGE)
    return key


def verify_token(token: str, key: rsa.RSAPublicKey) -> Claims:
    try:
        claims = jwt.decode(
            token,
            key,
            algorithms=["RS256"],
            audience=AUDIENCE,
            issuer=ISSUER,
            leeway=LEEWAY_SECONDS,
            options={"require": ["exp", "iss", "aud", "sub"]},
        )
    except (jwt.PyJWTError, ValueError, TypeError):
        raise InvalidToken from None
    sub = claims.get("sub")
    role = claims.get("role")
    exp = claims.get("exp")
    if not isinstance(sub, str) or not CANONICAL_SUB.fullmatch(sub):
        raise InvalidToken
    if not isinstance(role, str) or role not in ROLES:
        raise InvalidToken
    if not isinstance(exp, int) or isinstance(exp, bool):
        raise InvalidToken
    return Claims(user_id=uuid.UUID(sub), role=role, token=token, exp=exp)


def _unauthorized() -> HTTPException:
    return HTTPException(status_code=401, headers={"WWW-Authenticate": "Bearer"})


def current_user(request: Request) -> Claims:
    scheme, _, token = request.headers.get("authorization", "").partition(" ")
    if scheme.lower() != "bearer" or not token or " " in token:
        raise _unauthorized()
    try:
        return verify_token(token, request.app.state.deps.key)
    except InvalidToken:
        raise _unauthorized() from None
