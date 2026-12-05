import pytest

from notifications.config import ConfigError, load_settings

SECRET_URL = "redis://:hunter2-valkey@127.0.0.1:6379/0"


def base_env(public_pem_file, **extra):
    env = {"JWT_PUBLIC_KEY_FILE": str(public_pem_file), "VALKEY_URL": SECRET_URL}
    env.update(extra)
    return env


def test_missing_jwt_key_file_names_only_the_variable(public_pem_file):
    env = {"VALKEY_URL": SECRET_URL}
    with pytest.raises(ConfigError) as exc:
        load_settings(env)
    assert "JWT_PUBLIC_KEY_FILE" in str(exc.value)
    assert "hunter2" not in str(exc.value)


def test_missing_valkey_url_names_only_the_variable(public_pem_file):
    env = {"JWT_PUBLIC_KEY_FILE": str(public_pem_file)}
    with pytest.raises(ConfigError) as exc:
        load_settings(env)
    assert "VALKEY_URL" in str(exc.value)


def test_defaults(public_pem_file):
    settings = load_settings(base_env(public_pem_file))
    assert settings.port == 8086
    assert settings.kafka_bootstrap is None
    assert settings.topic == "applications.events"
    assert settings.dlq_topic == "applications.events.dlq"
    assert settings.group_id == "notifications.applications"
    assert settings.table == "notifications_inbox"
    assert settings.queue_name == "notifications-send"
    assert settings.dlq_queue_name == "notifications-send-dlq"
    assert settings.queue_visibility == 30
    assert settings.users_url == "http://127.0.0.1:8082"
    assert settings.email_fail_for == frozenset()


def test_explicit_values_are_read(public_pem_file):
    settings = load_settings(
        base_env(
            public_pem_file,
            PORT="9100",
            KAFKA_BOOTSTRAP_SERVERS="127.0.0.1:9092",
            NOTIFICATIONS_TABLE="inbox-x",
            NOTIFICATIONS_QUEUE="send-x",
            NOTIFICATIONS_QUEUE_VISIBILITY="2",
            NOTIFICATIONS_EMAIL_FAIL_FOR="ana-id, beto-id,,",
            USERS_URL="http://127.0.0.1:9999",
        )
    )
    assert settings.port == 9100
    assert settings.kafka_bootstrap == "127.0.0.1:9092"
    assert settings.table == "inbox-x"
    assert settings.queue_name == "send-x"
    assert settings.dlq_queue_name == "send-x-dlq"
    assert settings.queue_visibility == 2
    assert settings.email_fail_for == frozenset({"ana-id", "beto-id"})
    assert settings.users_url == "http://127.0.0.1:9999"


@pytest.mark.parametrize(
    "extra",
    [
        {"PORT": "abc"},
        {"PORT": "0"},
        {"PORT": "70000"},
        {"NOTIFICATIONS_QUEUE_VISIBILITY": "0"},
        {"NOTIFICATIONS_QUEUE_VISIBILITY": "43201"},
        {"NOTIFICATIONS_QUEUE_VISIBILITY": "soon"},
    ],
)
def test_bad_numbers_are_refused_without_echoing_values(public_pem_file, extra):
    with pytest.raises(ConfigError) as exc:
        load_settings(base_env(public_pem_file, **extra))
    assert "hunter2" not in str(exc.value)


def test_repr_masks_the_valkey_url(settings):
    text = repr(settings)
    assert "valkey-secret-7f3a" not in text
    assert "valkey_url=" not in text
    assert "port=8086" in text


def test_deps_carries_the_settings_the_app_runs_with(make_app, settings):
    app = make_app()
    assert app.state.deps.settings is settings
