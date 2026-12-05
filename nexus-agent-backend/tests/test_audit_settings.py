"""Synthetic settings only; no imports of application routers or service calls."""
from app.config import Settings, get_settings


def test_audit_ignores_dotenv_and_never_selects_mock(monkeypatch):
    calls = []

    def settings(**kwargs):
        calls.append(kwargs)
        return Settings(_env_file=None, openai_api_key=None, embedding_api_key=None,
                        embedding_provider=None, use_real_model=False)

    monkeypatch.setenv("NEXUS_AUDIT_MODE", "true")
    monkeypatch.setattr("app.config.Settings", settings)
    get_settings.cache_clear()
    try:
        assert get_settings().use_real_model is True
        assert calls == [{"_env_file": None}]
    finally:
        get_settings.cache_clear()


def test_audit_rejects_server_model_credentials(monkeypatch):
    import pytest
    monkeypatch.setenv("NEXUS_AUDIT_MODE", "true")
    monkeypatch.setattr("app.config.Settings", lambda **kw: Settings(
        _env_file=None, openai_api_key="synthetic-fixture-only"))
    get_settings.cache_clear()
    try:
        with pytest.raises(ValueError, match="unconfigured"):
            get_settings()
    finally:
        get_settings.cache_clear()
