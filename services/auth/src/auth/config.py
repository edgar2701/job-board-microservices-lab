from collections.abc import Mapping
from pathlib import Path

from cryptography.exceptions import UnsupportedAlgorithm
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from pydantic import BaseModel

MIN_RSA_BITS = 2048
_KEY_MESSAGE = "JWT private key must be an RSA PKCS#8 PEM of at least 2048 bits"
_KEY_READ_MESSAGE = "JWT private key file cannot be read"
_PKCS8_HEADER = b"-----BEGIN PRIVATE KEY-----"


class ConfigError(ValueError):
    pass


class Settings(BaseModel):
    port: int = 8081
    database_url: str
    valkey_url: str | None = None
    jwt_private_key_file: Path
    token_ttl_seconds: int = 3600


def load_settings(env: Mapping[str, str]) -> Settings:
    for name in ("DATABASE_URL", "JWT_PRIVATE_KEY_FILE"):
        if not env.get(name):
            raise ConfigError(f"{name} is required")
    try:
        port = int(env.get("PORT", "8081"))
        ttl = int(env.get("TOKEN_TTL_SECONDS", "3600"))
    except ValueError:
        raise ConfigError("PORT and TOKEN_TTL_SECONDS must be integers") from None
    if not 1 <= port <= 65535:
        raise ConfigError("PORT must be between 1 and 65535")
    if ttl <= 0:
        raise ConfigError("TOKEN_TTL_SECONDS must be positive")
    return Settings(
        port=port,
        database_url=env["DATABASE_URL"],
        valkey_url=env.get("VALKEY_URL") or None,
        jwt_private_key_file=Path(env["JWT_PRIVATE_KEY_FILE"]),
        token_ttl_seconds=ttl,
    )


def load_private_key(path: Path) -> rsa.RSAPrivateKey:
    try:
        data = Path(path).read_bytes()
    except OSError:
        raise ValueError(_KEY_READ_MESSAGE) from None
    if not data.lstrip().startswith(_PKCS8_HEADER):
        raise ValueError(_KEY_MESSAGE)
    try:
        key = serialization.load_pem_private_key(data, password=None)
    except (ValueError, TypeError, UnsupportedAlgorithm):
        raise ValueError(_KEY_MESSAGE) from None
    if not isinstance(key, rsa.RSAPrivateKey) or key.key_size < MIN_RSA_BITS:
        raise ValueError(_KEY_MESSAGE)
    return key
