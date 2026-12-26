"""2026-12-18 continuous-scope / model-budget synthetic regression sources.

These exercise pure policies and private nodes with synthetic clients only.
They do NOT prove live scope authorization, provider capacity, a migration,
real model completion, or runtime acceptance. Not executed in the source lease.
"""
import asyncio
import json
import time
from types import SimpleNamespace

import pytest

from app import orchestrator
from app.efficiency.budgets import resolve_model_budget
from app.efficiency.context import ContextBudget
from app.efficiency.results import BudgetLimited
from app.llm.base import LLMChunk, LLMToolCall, ProviderConfig
from app.schemas import Options


def test_auto_uses_trusted_model_capacity_instead_of_generic_reserve():
    result = resolve_model_budget({"contextWindowTokens": 128_000,
        "maxInputTokens": 120_000, "maxOutputTokens": 64_000}, source="configuration")
    assert result.limits.context_total_tokens == 128_000
    assert result.limits.output_reserve_tokens == 64_000
    assert result.source == "configuration"
    assert result.output_capacity_tokens == 64_000


def test_explicit_request_and_configuration_never_expand_provider_limits():
    result = resolve_model_budget({"contextWindowTokens": 10_000, "maxOutputTokens": 6000},
        source="directory", requested_output=90_000, configured_output=4000,
        configured_context=8000)
    assert result.limits.output_reserve_tokens == 4000
    assert result.limits.context_total_tokens == 8000
    assert result.output_capacity_tokens == 6000  # capacity != preference


def test_unknown_capacity_has_finite_labelled_fallback_not_fake_model_capacity():
    result = resolve_model_budget()
    assert result.source == "fallback"
    assert result.context_capacity_tokens is None
    assert result.input_capacity_tokens is None
    assert result.output_capacity_tokens is None
    assert result.limits.context_total_tokens == 32_768
    assert result.limits.output_reserve_tokens == 8_192


def test_independent_input_limit_is_not_a_combined_context_window():
    result = resolve_model_budget({"maxInputTokens": 8000, "maxOutputTokens": 4000},
                                  source="directory")
    assert result.context_capacity_tokens is None
    assert result.input_capacity_tokens == 8000
    assert result.limits.context_total_tokens == 12_000
    assert result.limits.output_reserve_tokens == 4000


@pytest.mark.parametrize("field,value", [("maxInputTokens", True),
    ("maxOutputTokens", 0), ("contextWindowTokens", -1), ("maxOutputTokens", "8192")])
def test_invalid_capability_does_not_become_trusted_budget(field, value):
    with pytest.raises(ValueError):
        resolve_model_budget({field: value}, source="configuration")


class Receipts:
    def __init__(self):
        self.rows = {}

    async def commit(self, run, kind, key, version, value):
        self.rows[(run, kind, key, version)] = value


class Model:
    signals_dispatch = True

    def __init__(self, chunks=None):
        self.calls = []
        self.stats = {"modelCalls": 1}
        self.chunks = chunks or [LLMChunk(kind="text", text="tail"),
                                 LLMChunk(kind="finish", finish_reason="stop")]

    async def complete(self, messages, **options):
        if options.get("on_dispatch"):
            await options["on_dispatch"]()
        elif options.get("_runtime_start"):
            emit, data = options["_runtime_start"]
            await emit("stage", data)
        self.calls.append((messages, options))
        self.stats["modelCalls"] += 1
        for chunk in self.chunks:
            yield chunk


def policy(**overrides):
    return {"calls": 6, "output": 2500, "context": 3000,
            "input_capacity": None, "capacity_source": "configuration",
            "deadline": time.time() + 60, **overrides}


@pytest.mark.asyncio
async def test_dispatch_adjusts_output_to_required_input_before_dropping_history(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", lambda: SimpleNamespace(model_timeout_sec=30))
    provider, store = Model(), Receipts()
    stats = {"modelCalls": 0, "reportedCalls": 0, "inputTokens": 0, "outputTokens": 0}
    client = orchestrator._MeteredClient(provider, store, "synthetic-run", stats, policy=policy())
    messages = [{"role": "system", "content": "Keep the scope boundary"},
                {"role": "user", "content": "q" * 800}]
    _ = [chunk async for chunk in client.complete(messages)]
    sent, options = provider.calls[0]
    estimated = ContextBudget(3000, 2500).estimate(sent, options["tools"])
    assert sent == messages
    assert 0 < options["max_tokens"] < 2500
    assert estimated + options["max_tokens"] <= 3000
    assert stats["modelCalls"] == 1


@pytest.mark.asyncio
async def test_independent_input_hard_limit_is_checked_before_dispatch(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", lambda: SimpleNamespace(model_timeout_sec=30))
    provider, store = Model(), Receipts()
    stats = {"modelCalls": 0, "reportedCalls": 0, "inputTokens": 0, "outputTokens": 0}
    client = orchestrator._MeteredClient(provider, store, "synthetic-run", stats,
        policy=policy(input_capacity=500))
    with pytest.raises(BudgetLimited):
        _ = [chunk async for chunk in client.complete([{"role": "user", "content": "q" * 800}])]
    assert provider.calls == []
    assert stats["modelCalls"] == 0
    assert store.rows == {}


class Outbox:
    def __init__(self):
        self.events = []

    async def emit(self, name, data):
        self.events.append((name, data))


def context(client=None, **changes):
    request = SimpleNamespace(actor=SimpleNamespace(userId=7),
        session=SimpleNamespace(operationType="ASSISTANT_CHAT"),
        input=SimpleNamespace(text="Original actual user question"),
        options=Options(temperature=0))
    values = dict(request=request, client=client or Model(),
        cfg=ProviderConfig(name="openai", base_url="https://provider.invalid/v1",
                           model="synthetic-model", api_key="synthetic"),
        outbox=Outbox(), max_model_calls=6, budget_policy=policy(), tools=None)
    values.update(changes)
    return SimpleNamespace(**values)


def length_state(**changes):
    values = dict(finish_reason="length", last_text="head", answer="head",
        model_calls=1, pending_tool_calls=[], tool_calls=[],
        messages=[{"role": "user", "content": "Original actual user question"},
                  {"role": "assistant", "content": "head"}])
    values.update(changes)
    return values


def settings():
    return SimpleNamespace(model_timeout_sec=30, trace_capture_content=False,
        max_length_continuations=3, model_capability_lookup_enabled=False,
        model_capabilities={}, context_max_tokens=None, max_output_tokens=None,
        model_fallback_context_tokens=32_768, model_fallback_output_tokens=8_192)


@pytest.mark.asyncio
async def test_real_length_continues_text_only_without_repeating_tools(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", settings)
    async def no_tools(*args):
        pytest.fail("text continuation must never discover or execute tools")
    monkeypatch.setattr(orchestrator, "_offered_tools", no_tools)
    ctx, state = context(), length_state()
    continuation = await orchestrator._validate_output(state, ctx)
    assert continuation["output_action"] == "continue_text"
    assert "Original actual user question" in continuation["messages"][0]["content"]
    assert "head" in continuation["messages"][0]["content"]
    assert continuation["continuation_origin"] == 0
    assert state["finish_reason"] == "length"  # real previous ending stays real
    next_state = {**state, **continuation,
                  "messages": state["messages"] + continuation["messages"]}
    update = await orchestrator._reason(next_state, ctx)
    assert ctx.client.calls[0][1]["tools"] == []
    assert ctx.client.calls[0][1]["tool_choice"] is None
    assert update["answer"] == "headtail"
    assert update["finish_reason"] == "stop"  # actual new provider finish, not rewritten length
    assert any(data.get("finishReason") == "length" for _, data in ctx.outbox.events)


@pytest.mark.parametrize("change", [{"last_text": ""},
    {"pending_tool_calls": [{"id": "unfinished", "name": "write"}]},
    {"text_continuations": 3}])
@pytest.mark.asyncio
async def test_unsafe_or_exhausted_continuation_keeps_unfinished_diagnostic(monkeypatch, change):
    monkeypatch.setattr(orchestrator, "get_settings", settings)
    state, ctx = length_state(**change), context()
    update = await orchestrator._validate_output(state, ctx)
    assert update == {"output_action": "settle"}
    assert state["finish_reason"] == "length"
    assert ctx.client.calls == []


@pytest.mark.asyncio
async def test_continuation_does_not_reset_deadline_or_durable_call_budget(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", settings)
    for saved in (policy(deadline=time.time() - 1), policy(calls=1)):
        ctx, state = context(budget_policy=saved), length_state()
        assert await orchestrator._validate_output(state, ctx) == {"output_action": "settle"}
        assert ctx.client.calls == []


@pytest.mark.asyncio
async def test_empty_stop_is_not_a_false_completed_answer(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", settings)
    ctx = context(Model([LLMChunk(kind="finish", finish_reason="stop")]))
    update = await orchestrator._reason(length_state(output_action="continue_text"), ctx)
    assert update["finish_reason"] == "length"
    assert update["answer"] == "head"
    assert "incomplete" in update["output_error"]
    assert any(data.get("status") == "incomplete" and data.get("finishReason") == "stop"
               for _, data in ctx.outbox.events)


@pytest.mark.asyncio
async def test_unexpected_tool_call_during_continuation_is_not_executed(monkeypatch):
    monkeypatch.setattr(orchestrator, "get_settings", settings)
    client = Model([LLMChunk(kind="tool_call", tool_call=LLMToolCall(
        id="write-once", name="write", arguments={})),
        LLMChunk(kind="finish", finish_reason="tool_calls")])
    ctx = context(client)
    with pytest.raises(orchestrator._RunFailed):
        await orchestrator._reason(length_state(output_action="continue_text"), ctx)
    assert ctx.client.calls[0][1]["tools"] == []
    assert any(data.get("code") == "AGENT_CONTINUATION_TOOL_CALL" for _, data in ctx.outbox.events)


@pytest.mark.asyncio
async def test_capability_configuration_is_bound_to_actor_provider_origin_and_model():
    ctx, configured = context(), settings()
    key = json.dumps([7, "openai", "https://provider.invalid/v1", "synthetic-model"],
                     separators=(",", ":"))
    configured.model_capabilities[key] = {"contextWindowTokens": 64_000, "maxOutputTokens": 16_000}
    result = await orchestrator._model_budget_projection(ctx.request, ctx.cfg, None, configured)
    assert result.source == "configuration"
    assert result.limits.output_reserve_tokens == 16_000
    ctx.request.actor.userId = 8
    other = await orchestrator._model_budget_projection(ctx.request, ctx.cfg, None, configured)
    assert other.source == "fallback"


@pytest.mark.asyncio
async def test_unknown_window_uses_conservative_input_policy_without_claiming_a_total():
    ctx, configured = context(), settings()
    key = json.dumps([7, "openai", "https://provider.invalid/v1", "synthetic-model"], separators=(",", ":"))
    configured.model_capabilities[key] = {"maxInputTokens": 8000, "maxOutputTokens": 4000}
    configured.context_max_tokens = 64000
    result = await orchestrator._model_budget_projection(ctx.request, ctx.cfg, None, configured)
    assert result.context_capacity_tokens is None
    assert result.limits.context_total_tokens == 8000  # finite conservative policy, not an inferred window
    assert result.input_capacity_tokens == 8000 and result.output_capacity_tokens == 4000


@pytest.mark.asyncio
async def test_enabled_existing_directory_projects_only_the_actual_selected_model(monkeypatch):
    from app.llm import model_service
    async def catalog(provider, *, projection):
        assert projection == "runtime"
        assert provider["model"] == "synthetic-model"
        return {"status": "ready", "models": [
            {"id": "other-model", "maxInputTokens": 999_999, "maxOutputTokens": 999_999},
            {"id": "synthetic-model", "maxInputTokens": 32_000, "maxOutputTokens": 12_000}]}
    monkeypatch.setattr(model_service, "catalog", catalog)
    ctx, configured = context(), settings()
    configured.model_capability_lookup_enabled = True
    result = await orchestrator._model_budget_projection(ctx.request, ctx.cfg, None, configured)
    assert result.source == "directory"
    assert result.input_capacity_tokens == 32_000
    assert result.output_capacity_tokens == 12_000
    assert result.context_capacity_tokens is None
    assert result.limits.context_total_tokens == 32_000  # finite conservative policy from reported input, not a claimed total
    assert result.limits.context_total_tokens != result.input_capacity_tokens + result.output_capacity_tokens
