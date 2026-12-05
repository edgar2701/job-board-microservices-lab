import pytest
from cryptography.hazmat.primitives import serialization
from fastapi.testclient import TestClient

from auth.config import Settings
from auth.db import ping
from auth.main import Deps, create_app

pytestmark = pytest.mark.integration


def test_health_pings_the_database(db_pool, key_file):
    key = serialization.load_pem_private_key(key_file.read_bytes(), password=None)
    settings = Settings(database_url="postgresql://unused", jwt_private_key_file=key_file)
    app = create_app(settings, Deps(key=key, ping=lambda: ping(db_pool)))
    response = TestClient(app).get("/health")
    assert response.status_code == 200
    assert response.json() == {"status": "up"}
