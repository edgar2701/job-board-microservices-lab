import json
import shutil
import subprocess
import time
from base64 import urlsafe_b64decode
from pathlib import Path

import jwt
import pytest

REPO_ROOT = Path(__file__).parents[3]
SUB = "6f1c2a3e-1111-4222-8333-444455556666"

pytestmark = pytest.mark.skipif(
    shutil.which("just") is None or shutil.which("openssl") is None,
    reason="needs just and openssl",
)


def _decode_header(token: str) -> dict:
    head = token.split(".")[0]
    head += "=" * (-len(head) % 4)
    return json.loads(urlsafe_b64decode(head))


def test_dev_token_verifies_against_shared_public_key():
    subprocess.run(["just", "jwt-dev-keys"], cwd=REPO_ROOT, check=True, capture_output=True)
    result = subprocess.run(
        ["just", "dev-token", SUB, "recruiter"],
        cwd=REPO_ROOT,
        check=True,
        capture_output=True,
        text=True,
    )
    token = result.stdout.strip()
    assert len(token.split(".")) == 3

    assert _decode_header(token) == {"alg": "RS256", "typ": "JWT"}

    public_pem = (REPO_ROOT / ".state" / "jwt" / "public.pem").read_bytes()
    claims = jwt.decode(
        token,
        public_pem,
        algorithms=["RS256"],
        audience="job-board",
        issuer="job-board-auth",
        options={"require": ["exp", "iat", "iss", "aud", "sub", "jti"]},
    )
    assert claims["sub"] == SUB
    assert claims["role"] == "recruiter"
    assert claims["exp"] - claims["iat"] == 3600
    assert claims["jti"]
    assert time.time() < claims["exp"]


def test_dev_token_rejects_non_uuid_sub():
    result = subprocess.run(
        ["just", "dev-token", "not-a-uuid"],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
    )
    assert result.returncode != 0
    assert "sub must be a UUID" in result.stdout + result.stderr


def test_dev_token_lowercases_an_uppercase_sub():
    subprocess.run(["just", "jwt-dev-keys"], cwd=REPO_ROOT, check=True, capture_output=True)
    result = subprocess.run(
        ["just", "dev-token", SUB.upper(), "candidate"],
        cwd=REPO_ROOT,
        check=True,
        capture_output=True,
        text=True,
    )
    payload = result.stdout.strip().split(".")[1]
    payload += "=" * (-len(payload) % 4)
    claims = json.loads(urlsafe_b64decode(payload))
    assert claims["sub"] == SUB.lower()
