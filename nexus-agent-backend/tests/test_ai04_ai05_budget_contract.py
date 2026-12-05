"""AI04/05 regression sources. No real endpoint or credentials required."""
import asyncio
import time

import pytest

from app.collaboration import run_collaboration
from app.efficiency.results import BudgetLimited
from app.llm.base import LLMChunk
from app.orchestrator import _MeteredClient, _call_stats


class Receipts:
    def __init__(self):
        self.rows = {}

    async def committed(self, run, kind, key, version):
        return self.rows.get((run, kind, key, version))

    async def commit(self, run, kind, key, version, value):
        await asyncio.sleep(0)
        self.rows[(run, kind, key, version)] = value


class SingleProvider:
    signals_dispatch = True

    def __init__(self):
        self.calls = []
        self.active = 0
        self.peak = 0

    async def complete(self, messages, *, on_dispatch, **options):
        await on_dispatch()
        self.calls.append(options)
        self.active += 1
        self.peak = max(self.peak, self.active)
        try:
            await asyncio.sleep(0)
            yield LLMChunk(kind="text", text="partial finding")
            yield LLMChunk(kind="finish", finish_reason="length")
        finally:
            self.active -= 1


def policy(calls=4):
    return {"calls": calls, "output": 32, "context": 12000,
            "deadline": time.time() + 30}


@pytest.mark.asyncio
async def test_downstream_clamp_serial_and_durable_attempt_limit():
    store, provider = Receipts(), SingleProvider()
    stats = await _call_stats(store, "run")
    saved = policy()
    client = _MeteredClient(provider, store, "run", stats, policy=saved)

    async def consume():
        return [chunk async for chunk in client.complete(
            [{"role": "user", "content": "hello"}], max_tokens=99999)]

    await asyncio.gather(*(consume() for _ in range(4)))
    assert provider.peak == 1
    assert [call["max_tokens"] for call in provider.calls] == [32] * 4
    assert stats["modelCalls"] == 4
    assert stats["reportedCalls"] == 0  # unknown usage is not invented
    restored = _MeteredClient(provider, store, "run", await _call_stats(store, "run"), policy=saved)
    with pytest.raises(BudgetLimited):
        _ = [chunk async for chunk in restored.complete(
            [{"role": "user", "content": "resume"}], max_tokens=32)]
    assert len(provider.calls) == 4


@pytest.mark.asyncio
async def test_limited_recomputation_cannot_reset_budget():
    from types import SimpleNamespace

    class Options(SimpleNamespace):
        def model_dump(self):
            return vars(self)

    options = Options(temperature=0, maxOutputTokens=99999)
    store, provider = Receipts(), SingleProvider()
    saved = policy()
    async def emit(*args):
        pass

    async def invoke():
        client = _MeteredClient(provider, store, "run", await _call_stats(store, "run"), policy=saved)
        return await run_collaboration(
            [{"role": "user", "content": "hello"}], client, None, emit,
            run_id="run", options=options, store=store, attempt_id="attempt")

    first = await invoke()
    assert all(result["limited"] for result in first["agent_results"])
    assert len(provider.calls) == 4
    assert not any(key[1] == "agent" for key in store.rows)
    second = await invoke()
    assert second["failed"] is True
    assert len(provider.calls) == 4


@pytest.mark.asyncio
async def test_expired_policy_rejects_without_dispatch():
    store, provider = Receipts(), SingleProvider()
    saved = {**policy(), "deadline": time.time() - 1}
    client = _MeteredClient(provider, store, "run", await _call_stats(store, "run"), policy=saved)
    with pytest.raises(BudgetLimited):
        _ = [chunk async for chunk in client.complete([{"role": "user", "content": "hello"}])]
    assert provider.calls == []
    assert store.rows == {}


@pytest.mark.asyncio
async def test_complete_cache_requires_authorization_and_reuses_without_dispatch():
    from types import SimpleNamespace

    class Options(SimpleNamespace):
        def model_dump(self):
            return vars(self)

    class CompleteProvider(SingleProvider):
        async def complete(self, messages, **kwargs):
            async for chunk in super().complete(messages, **kwargs):
                if chunk.kind == "finish":
                    chunk.finish_reason = "stop"
                yield chunk

    store, provider = Receipts(), CompleteProvider()
    saved = policy(6)
    options = Options(temperature=0, maxOutputTokens=32)
    async def emit(*args):
        pass
    async def allowed(agent):
        return True
    async def denied(agent):
        return False
    async def invoke(authorizer=None):
        client = _MeteredClient(provider, store, "run", await _call_stats(store, "run"), policy=saved)
        return await run_collaboration(
            [{"role": "user", "content": "hello"}], client, None, emit,
            run_id="run", options=options, store=store, attempt_id="attempt",
            authorize_reuse=authorizer, authorization="same-binding")
    await invoke()
    assert len(provider.calls) == 4
    with pytest.raises(PermissionError):
        await invoke(denied)
    assert len(provider.calls) == 4
    await invoke(allowed)
    assert len(provider.calls) == 5  # three authorized cache hits, one new synthesis
