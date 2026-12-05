import time
from base64 import urlsafe_b64encode
import json

import pytest
from cryptography.hazmat.primitives import serialization

from notifications.auth import InvalidToken, load_public_key, verify_token

PROBLEM = "application/problem+json"


def _probe(client, token=None):
    headers = {} if token is None else {"Authorization": f"Bearer {token}"}
    return client.get("/_probe", headers=headers)


def test_valid_token_is_accepted(client, mint, signing_key):
    token = mint(set={"role": "recruiter"})
    response = _probe(client, token)
    assert response.status_code == 200
    assert response.json()["sub"]


def test_verify_token_returns_claims(signing_key, mint):
    token = mint(set={"role": "recruiter"})
    claims = verify_token(token, signing_key.public_key())
    assert claims.role == "recruiter"
    assert claims.token == token
    assert claims.exp > time.time()


def test_expiry_within_leeway_is_accepted(client, mint):
    token = mint(set={"exp": int(time.time()) - 10})
    assert _probe(client, token).status_code == 200


def _hs256_with_public_key(public_pem: bytes) -> str:
    # The classic confusion attack: an HMAC signature keyed with the public PEM. PyJWT refuses to
    # sign that way, so the token is built by hand.
    import hashlib
    import hmac

    def enc(obj):
        return urlsafe_b64encode(json.dumps(obj).encode()).rstrip(b"=").decode()

    claims = {
        "iss": "job-board-auth",
        "aud": "job-board",
        "sub": "6f1c2a3e-1111-4222-8333-444455556666",
        "role": "candidate",
        "exp": int(time.time()) + 600,
    }
    signing_input = f"{enc({'alg': 'HS256', 'typ': 'JWT'})}.{enc(claims)}"
    signature = hmac.new(public_pem, signing_input.encode(), hashlib.sha256).digest()
    return f"{signing_input}.{urlsafe_b64encode(signature).rstrip(b'=').decode()}"


def _unsigned_none_token() -> str:
    def enc(obj):
        return urlsafe_b64encode(json.dumps(obj).encode()).rstrip(b"=").decode()

    return f"{enc({'alg': 'none', 'typ': 'JWT'})}.{enc({'iss': 'job-board-auth', 'aud': 'job-board', 'sub': '6f1c2a3e-1111-4222-8333-444455556666', 'role': 'candidate', 'exp': int(time.time()) + 600})}."


@pytest.fixture
def abuse_tokens(mint, other_key, public_pem_file):
    public_pem = public_pem_file.read_bytes()
    now = int(time.time())
    return {
        "expired": lambda: mint(set={"exp": now - 120}),
        "wrong issuer": lambda: mint(set={"iss": "someone-else"}),
        "wrong audience": lambda: mint(set={"aud": "other-api"}),
        "other key": lambda: mint(key=other_key),
        "alg none": _unsigned_none_token,
        "HS256 with the public key as secret": lambda: _hs256_with_public_key(public_pem),
        "missing exp": lambda: mint(drop=("exp",)),
        "future nbf": lambda: mint(set={"nbf": now + 3600}),
        "uppercase sub": lambda: mint(set={"sub": "6F1C2A3E-1111-4222-8333-444455556666"}),
        "non-uuid sub": lambda: mint(set={"sub": "1-1-1-1-1"}),
        "numeric sub": lambda: mint(set={"sub": 12345}),
        "missing role": lambda: mint(drop=("role",)),
        "numeric role": lambda: mint(set={"role": 1}),
        "unknown role": lambda: mint(set={"role": "admin"}),
        "garbage": lambda: "not.a.token",
    }


@pytest.mark.parametrize(
    "name",
    [
        "expired",
        "wrong issuer",
        "wrong audience",
        "other key",
        "alg none",
        "HS256 with the public key as secret",
        "missing exp",
        "future nbf",
        "uppercase sub",
        "non-uuid sub",
        "numeric sub",
        "missing role",
        "numeric role",
        "unknown role",
        "garbage",
    ],
)
def test_abused_token_is_401_problem_json(client, abuse_tokens, name):
    token = abuse_tokens[name]()
    response = _probe(client, token)
    assert response.status_code == 401, name
    assert response.headers["content-type"].startswith(PROBLEM)
    assert response.headers["www-authenticate"] == "Bearer"
    assert response.json()["status"] == 401
    assert token not in response.text


def test_missing_header_is_401(client):
    response = _probe(client)
    assert response.status_code == 401
    assert response.headers["www-authenticate"] == "Bearer"
    assert response.headers["content-type"].startswith(PROBLEM)


@pytest.mark.parametrize(
    "header",
    ["Basic dXNlcjpwYXNz", "Bearer", "Bearer ", "Bearer a b", "Token abc"],
)
def test_malformed_authorization_header_is_401(client, header):
    response = client.get("/_probe", headers={"Authorization": header})
    assert response.status_code == 401
    assert response.headers["www-authenticate"] == "Bearer"


def test_verify_token_raises_invalid_token_for_other_key(mint, other_key, signing_key):
    token = mint(key=other_key)
    with pytest.raises(InvalidToken):
        verify_token(token, signing_key.public_key())


def test_load_public_key_accepts_spki_rsa_2048(public_pem_file):
    key = load_public_key(public_pem_file)
    assert key.key_size == 2048


def test_load_public_key_rejects_a_private_key(tmp_path, signing_key):
    path = tmp_path / "private.pem"
    path.write_bytes(
        signing_key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    with pytest.raises(ValueError) as exc:
        load_public_key(path)
    assert "PRIVATE KEY" not in str(exc.value)


def test_load_public_key_rejects_rsa_1024(tmp_path):
    from cryptography.hazmat.primitives.asymmetric import rsa

    small = rsa.generate_private_key(public_exponent=65537, key_size=1024)
    path = tmp_path / "small.pem"
    path.write_bytes(
        small.public_key().public_bytes(
            serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo
        )
    )
    with pytest.raises(ValueError):
        load_public_key(path)


def test_load_public_key_missing_file(tmp_path):
    with pytest.raises(ValueError):
        load_public_key(tmp_path / "nope.pem")


def test_pkcs1_rsa_public_key_pem_is_refused(tmp_path, signing_key):
    # The contract is SPKI only: PKCS#1 "BEGIN RSA PUBLIC KEY" is accepted by the loader but not by us.
    from cryptography.hazmat.primitives.serialization import PublicFormat

    path = tmp_path / "pkcs1.pem"
    path.write_bytes(
        signing_key.public_key().public_bytes(serialization.Encoding.PEM, PublicFormat.PKCS1)
    )
    with pytest.raises(ValueError) as exc:
        load_public_key(path)
    assert "SPKI" in str(exc.value)


def test_ec_public_key_is_refused(tmp_path):
    from cryptography.hazmat.primitives.asymmetric import ec

    key = ec.generate_private_key(ec.SECP256R1())
    path = tmp_path / "ec.pem"
    path.write_bytes(
        key.public_key().public_bytes(serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo)
    )
    with pytest.raises(ValueError):
        load_public_key(path)


def test_garbage_bytes_are_refused_without_echo(tmp_path):
    path = tmp_path / "junk.pem"
    path.write_bytes(b"not a key at all \x00\xff")
    with pytest.raises(ValueError) as exc:
        load_public_key(path)
    assert "not a key" not in str(exc.value)
