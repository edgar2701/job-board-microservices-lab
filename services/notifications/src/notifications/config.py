from collections.abc import Mapping
from pathlib import Path

from pydantic import BaseModel, Field, model_validator


class ConfigError(ValueError):
    pass


class Settings(BaseModel):
    port: int = 8086
    jwt_public_key_file: Path
    valkey_url: str = Field(repr=False)
    kafka_bootstrap: str | None = None
    topic: str = "applications.events"
    dlq_topic: str | None = None
    group_id: str = "notifications.applications"
    table: str = "notifications_inbox"
    queue_name: str = "notifications-send"
    dlq_queue_name: str | None = None
    queue_visibility: int = 30
    users_url: str = "http://127.0.0.1:8082"
    email_fail_for: frozenset[str] = frozenset()

    @model_validator(mode="after")
    def _derive_dead_letter_names(self) -> "Settings":
        if self.dlq_topic is None:
            self.dlq_topic = f"{self.topic}.dlq"
        if self.dlq_queue_name is None:
            self.dlq_queue_name = f"{self.queue_name}-dlq"
        return self


def load_settings(env: Mapping[str, str]) -> Settings:
    for name in ("JWT_PUBLIC_KEY_FILE", "VALKEY_URL"):
        if not env.get(name):
            raise ConfigError(f"{name} is required")
    try:
        port = int(env.get("PORT", "8086"))
        visibility = int(env.get("NOTIFICATIONS_QUEUE_VISIBILITY", "30"))
    except ValueError:
        raise ConfigError("PORT and NOTIFICATIONS_QUEUE_VISIBILITY must be integers") from None
    if not 1 <= port <= 65535:
        raise ConfigError("PORT must be between 1 and 65535")
    if not 1 <= visibility <= 43200:
        raise ConfigError("NOTIFICATIONS_QUEUE_VISIBILITY must be between 1 and 43200 seconds")
    fail_for = frozenset(
        part.strip() for part in env.get("NOTIFICATIONS_EMAIL_FAIL_FOR", "").split(",") if part.strip()
    )
    return Settings(
        port=port,
        jwt_public_key_file=Path(env["JWT_PUBLIC_KEY_FILE"]),
        valkey_url=env["VALKEY_URL"],
        kafka_bootstrap=env.get("KAFKA_BOOTSTRAP_SERVERS") or None,
        table=env.get("NOTIFICATIONS_TABLE") or "notifications_inbox",
        queue_name=env.get("NOTIFICATIONS_QUEUE") or "notifications-send",
        queue_visibility=visibility,
        users_url=env.get("USERS_URL") or "http://127.0.0.1:8082",
        email_fail_for=fail_for,
    )
