from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa

from auth.config import load_private_key, load_settings

DB = "postgresql://auth_svc:not-a-real-secret@127.0.0.1:5432/auth"


def test_missing_database_url_names_only_the_variable(key_file):
    with pytest.raises(ValueError) as exc:
        load_settings({"JWT_PRIVATE_KEY_FILE": str(key_file)})
    assert "DATABASE_URL" in str(exc.value)


def test_missing_key_file_names_only_the_variable():
    with pytest.raises(ValueError) as exc:
        load_settings({"DATABASE_URL": DB})
    assert "JWT_PRIVATE_KEY_FILE" in str(exc.value)
    assert DB not in str(exc.value)


def test_defaults(key_file):
    settings = load_settings({"DATABASE_URL": DB, "JWT_PRIVATE_KEY_FILE": str(key_file)})
    assert settings.port == 8081
    assert settings.database_url == DB
    assert settings.valkey_url is None
    assert settings.jwt_private_key_file == key_file
    assert settings.token_ttl_seconds == 3600


def test_explicit_values_are_read(key_file):
    settings = load_settings(
        {
            "DATABASE_URL": DB,
            "JWT_PRIVATE_KEY_FILE": str(key_file),
            "PORT": "9100",
            "VALKEY_URL": "redis://:x@127.0.0.1:6379/0",
            "TOKEN_TTL_SECONDS": "600",
        }
    )
    assert settings.port == 9100
    assert settings.valkey_url == "redis://:x@127.0.0.1:6379/0"
    assert settings.token_ttl_seconds == 600


def test_valid_rsa_2048_key_loads(key_file):
    key = load_private_key(key_file)
    assert key.key_size == 2048


def _body_lines(pem: bytes) -> list[str]:
    return [
        line
        for line in pem.decode().splitlines()
        if line and not line.startswith("-----")
    ]


def _assert_rejected(path: Path, pem_for_leak_check: bytes) -> str:
    with pytest.raises(ValueError) as exc:
        load_private_key(path)
    message = str(exc.value)
    for line in _body_lines(pem_for_leak_check):
        assert line not in message
    return message


def test_rsa_1024_is_rejected(tmp_path, pem_factory):
    pem = pem_factory(1024)
    path = tmp_path / "small.pem"
    path.write_bytes(pem)
    _assert_rejected(path, pem)


def test_ec_key_is_rejected(tmp_path):
    key = ec.generate_private_key(ec.SECP256R1())
    pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    )
    path = tmp_path / "ec.pem"
    path.write_bytes(pem)
    _assert_rejected(path, pem)


def test_traditional_rsa_format_is_rejected(tmp_path):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pem = key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.TraditionalOpenSSL,
        encryption_algorithm=serialization.NoEncryption(),
    )
    path = tmp_path / "traditional.pem"
    path.write_bytes(pem)
    _assert_rejected(path, pem)


def test_garbage_is_rejected(tmp_path):
    path = tmp_path / "garbage.pem"
    path.write_bytes(b"not a key at all\nZZZZ\n")
    _assert_rejected(path, b"not a key at all\nZZZZ\n")


def test_public_key_is_rejected(tmp_path):
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pub = key.public_key().public_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    path = tmp_path / "public.pem"
    path.write_bytes(pub)
    _assert_rejected(path, pub)


def test_missing_file_is_rejected(tmp_path):
    with pytest.raises(ValueError):
        load_private_key(tmp_path / "does-not-exist.pem")
