"""Synthetic public-entry regressions; source only, not executed in this delivery.

Reuse existing isolated lifecycle fixtures (real graph/store, no provider IO).
"""
import time

import pytest
from pydantic import ValidationError

from app import orchestrator
from app.config import get_settings
from app.llm import LLMChunk
from app.schemas import Options, ResumeRequest
from test_orchestrator_error_memory import _env, fake_memory, _req


@pytest.mark.parametrize("field,value", [
    ("maxIterations", 0), ("maxIterations", 33), ("maxIterations", True),
    ("maxIterations", "6"), ("maxOutputTokens", 0), ("maxOutputTokens", 2147483648),
    ("maxOutputTokens", 1.5), ("temperature", -0.1), ("temperature", 2.1),
    ("temperature", float("nan")), ("temperature", float("inf")),
    ("collaborationEnabled", "true"), ("webSearchEnabled", 1),
])
def test_options_reject_invalid_values(field, value):
    with pytest.raises(ValidationError):
        Options(**{field: value})


def test_options_accept_java_numeric_boundaries():
    assert Options(maxIterations=32, maxOutputTokens=8192, temperature=2).temperature == 2
    assert Options(maxIterations=1, maxOutputTokens=1, temperature=0).maxOutputTokens == 1
    assert Options(maxOutputTokens=2147483647).maxOutputTokens == 2147483647
    assert Options(maxOutputTokens='auto').maxOutputTokens is None


async def test_public_invoke_resume_reuses_attempt_ceiling(monkeypatch, fake_memory):
    monkeypatch.setattr(get_settings(), "max_iterations", 1)
    calls = []

    class Client:
        signals_dispatch = True

        async def complete(self, messages, *, on_dispatch, **kwargs):
            await on_dispatch()
            calls.append(kwargs)
            yield LLMChunk(kind="text", text="visible partial")
            raise RuntimeError("synthetic interruption")

    monkeypatch.setattr(orchestrator, "build_client", lambda cfg: Client())
    request = _req()
    first = [e async for e in orchestrator.run_agent(request)]
    assert first[-1].data["result"]["modelCalls"] == 1
    assert first[-1].data["result"]["resumable"] is True
    resume = ResumeRequest(traceId=request.traceId, actor=request.actor,
                           sessionId=request.session.sessionId, runId=request.runId,
                           scope=request.scope)
    second = [e async for e in orchestrator.resume_agent(resume)]
    result = second[-1].data["result"]
    assert len(calls) == 1
    assert result["modelCalls"] == 1
    assert result["finishReason"] == "limited"
    assert result["usageComplete"] is False
    assert not any(role == "assistant" for role, text in fake_memory.turns)


async def test_public_invoke_passes_smaller_provider_timeout(monkeypatch, fake_memory):
    calls = []
    monkeypatch.setattr(get_settings(), "model_timeout_sec", 0.5)

    class Client:
        signals_dispatch = True

        async def complete(self, messages, *, on_dispatch, **kwargs):
            await on_dispatch()
            calls.append(kwargs)
            yield LLMChunk(kind="text", text="visible limited answer")
            yield LLMChunk(kind="finish", finish_reason="length")

    monkeypatch.setattr(orchestrator, "build_client", lambda cfg: Client())
    events = [e async for e in orchestrator.run_agent(_req())]
    result = events[-1].data["result"]
    assert calls[0]["timeout_sec"] <= 0.5
    assert result["answer"] == "visible limited answer"
    assert result["finishReason"] == "length"
    assert not any(role == "assistant" for role, text in fake_memory.turns)
