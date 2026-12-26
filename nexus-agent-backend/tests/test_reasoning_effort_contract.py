"""NEW-04 isolated source regressions. Not executed by the source-only writer.

Loads selected AST nodes, never app/__init__, App, a Store or a real SDK client.
All providers/models/capabilities below are synthetic test declarations.
"""
from __future__ import annotations

import abc
import base64
import contextlib
from collections.abc import Mapping
from contextvars import ContextVar
import math
import time
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import ast
import asyncio
import dataclasses
import json
import logging
from pathlib import Path
import sys
import types
from typing import Any, AsyncIterator, Awaitable, Callable, Literal
import unittest
from unittest.mock import patch

import httpx
import httpx2
from pydantic import BaseModel, Field, ValidationError, field_validator

ROOT = Path(__file__).resolve().parents[1]


def source_nodes(relative, names, namespace):
    tree = ast.parse((ROOT / relative).read_text(encoding="utf-8"))
    nodes, found = [], set()
    for node in tree.body:
        if isinstance(node, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)):
            name = node.name
        elif isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            name = node.target.id
        else:
            continue
        if name in names:
            nodes.append(node)
            found.add(name)
    if found != set(names):
        raise AssertionError(f"Missing contract nodes: {set(names) - found}")
    module = types.ModuleType("reasoning_contract_" + relative.replace("/", "_").replace(".", "_"))
    module.__dict__.update({key: value for key, value in namespace.items() if not key.startswith("__")})
    parsed = ast.Module(body=[ast.ImportFrom(module="__future__", names=[
        ast.alias(name="annotations")], level=0), *nodes], type_ignores=[])
    with patch.dict(sys.modules, {module.__name__: module}):
        exec(compile(ast.fix_missing_locations(parsed), relative, "exec"), module.__dict__)
    return module


def options_type():
    return source_nodes("app/schemas.py", {"Options"}, {
        "BaseModel": BaseModel, "Field": Field, "Literal": Literal,
        "field_validator": field_validator,
    }).Options


class TestReasoningEffortDto(unittest.TestCase):
    def test_absent_and_null_preserve_old_defaults(self):
        Options = options_type()
        for options in (Options(), Options(reasoningEffort=None)):
            self.assertIsNone(options.reasoningEffort)
            self.assertEqual(options.temperature, 0.2)
            self.assertEqual(options.maxIterations, 6)

    def test_canonical_values_are_not_aliased_or_downgraded(self):
        Options = options_type()
        for effort in ("none", "minimal", "low", "medium", "high", "xhigh", "max"):
            self.assertEqual(Options(reasoningEffort=effort).reasoningEffort, effort)

    def test_invalid_enum_and_non_string_types_are_rejected(self):
        Options = options_type()
        for value in ("", "HIGH", "auto", "maximum", " high ", 1, True, [], {}):
            with self.subTest(value=value), self.assertRaises(ValidationError):
                Options(reasoningEffort=value)

    def test_explicit_legacy_thinking_conflicts_are_rejected(self):
        Options = options_type()
        for values in ({"thinking": False, "reasoningEffort": "high"},
                       {"thinking": True, "reasoningEffort": "none"}):
            with self.assertRaises(ValidationError):
                Options(**values)
        self.assertIsNone(Options(thinking=False).reasoningEffort)
        self.assertEqual(Options(thinking=False, reasoningEffort="none").reasoningEffort, "none")

    def test_options_roundtrip_preserves_retry_resume_request_value(self):
        Options = options_type()
        requested = Options(reasoningEffort="max")
        for _ in range(3):
            requested = Options(**requested.model_dump())
            self.assertEqual(requested.reasoningEffort, "max")

MODEL = "synthetic-model-30"
KEY = "fixture-only-30"
MESSAGES = [{"role": "system", "content": "system"}, {"role": "user", "content": "question"}]
NATIVE = {
    "openai": ("minimal", "low", "medium", "high"),
    "anthropic": ("low", "medium", "high", "xhigh", "max"),
    "gemini": ("minimal", "low", "medium", "high", "xhigh"),
}


def base_types():
    names = {"ProviderConfig", "ReasoningCapability", "REASONING_EFFORTS", "_REASONING_AUTH_SEAL",
             "_AuthenticatedModelContext", "_CURRENT_AUTHENTICATED_MODEL_CONTEXT", "LLMUsage", "LLMToolCall",
             "LLMError", "LLMChunk", "LLMClient", "error_chunks", "reasoning_effort_error",
             "reasoning_effort_metadata", "controlled_reasoning_error", "classify_error",
             "close_model_transport", "ProviderModelClosure", "ProviderModelAck",
             "_model_response_metadata", "model_ack", "model_protocol_ack",
             "_upstream_code", "retry_after", "_retry_after", "_SUMMARY_LIMIT", "CONTEXT_HINTS"}
    return source_nodes("app/llm/base.py", names, dict(globals()))


def synthetic_authenticated(base, cfg):
    """Controlled adapter-contract fixture; its independent scope uses the real signed verifier.

    Vendor/report declarations here remain synthetic. Production never rewrites them.
    No trusted=True shortcut or fabricated current expectation is used.
    """
    if cfg.reasoning_capability is None:
        return cfg
    from test_reasoning_capability_producer import (
        BODY, TIMESTAMP, capability_header, security, signed_arguments,
    )
    declaration = cfg.reasoning_capability
    levels = tuple(e for e in ("low", "medium", "high", "xhigh", "max")
                   if e in (declaration.supported_reasoning_efforts or ()))
    encoded = capability_header(levels, model=declaration.model)
    args = signed_arguments(encoded, model=declaration.model, nonce="synthetic-contract-" + str(id(cfg)))
    sec = security(base)

    async def body():
        return BODY  # immediate in-memory body; never real HTTP or a scheduler

    pending = sec.verify_internal_signature(types.SimpleNamespace(body=body), **args)
    with patch.object(sec.time, "time", return_value=int(TIMESTAMP) / 1000):
        try:
            pending.send(None)
        except StopIteration as complete:
            verified_declaration = complete.value["provider"]["reasoningCapability"]
        else:
            pending.close()
            raise AssertionError("Isolated signed scope fixture attempted I/O")
    for name in ("_internal_auth_seal", "_internal_model_context"):
        object.__setattr__(declaration, name, getattr(verified_declaration, name))
    object.__setattr__(declaration, "_internal_provider_binding", (
        cfg.name, cfg.base_url, cfg.model, cfg.api_key))
    return cfg


def config(base, kind, supported=None, *, source="account_model_declaration", model=MODEL):
    declaration = None if supported is None else base.ReasoningCapability(model, tuple(supported), source)
    return synthetic_authenticated(base, base.ProviderConfig(
        kind, "https://synthetic.invalid/v1", model, KEY, declaration))


def normalized(value):
    if isinstance(value, types.SimpleNamespace):
        return {key: normalized(item) for key, item in vars(value).items()}
    if isinstance(value, dict):
        return {key: normalized(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [normalized(item) for item in value]
    return value


def adapter_type(base, kind):
    filename, cls = {"openai": ("openai_like.py", "OpenAILikeClient"),
                     "anthropic": ("anthropic_client.py", "AnthropicClient"),
                     "gemini": ("gemini_client.py", "GeminiClient")}[kind]
    names = {cls, "_FINISH"}
    if kind != "openai":
        names.add("_to_" + kind)
    namespace = dict(base.__dict__)
    namespace.update({
        "log": logging.getLogger("reasoning-contract"),
        "ModelTransport": lambda: object(), "AnthropicTransport": lambda: object(),
        "httpx": types.SimpleNamespace(AsyncClient=lambda **kwargs: types.SimpleNamespace(**kwargs)),
        "httpx2": types.SimpleNamespace(AsyncClient=lambda **kwargs: types.SimpleNamespace(**kwargs)),
    })
    return getattr(source_nodes("app/llm/" + filename, names, namespace), cls)


class FakeStream:
    def __init__(self, events):
        self.events = iter(events)
        self.closed = False

    def __aiter__(self):
        return self

    async def __anext__(self):
        try:
            return next(self.events)
        except StopIteration:
            raise StopAsyncIteration from None

    async def close(self):
        self.closed = True

    async def aclose(self):
        await self.close()


class SyntheticUpstreamFailure(Exception):
    status_code = 429

    def __init__(self):
        super().__init__(KEY + " Authorization: synthetic-header raw-exception-marker")
        self.body = {"error": {"code": "synthetic-upstream-secret"}}
        self.response = types.SimpleNamespace(headers={"retry-after": "3", "authorization": "synthetic-header"})


class FakeSdk:
    """The actual adapter calls these SDK entry points; none can perform IO."""
    def __init__(self, kind, *, failure=None, initialization_failure=None):
        self.kind = kind
        self.failure, self.initialization_failure = failure, initialization_failure
        self.calls, self.constructors = [], []
        self.dispatches, self.retrievals, self.closes = 0, 0, 0

    async def dispatched(self):
        self.dispatches += 1

    async def close(self):
        self.closes += 1

    def close_sync(self):
        self.closes += 1

    async def retrieve(self, model):
        self.retrievals += 1
        return types.SimpleNamespace(max_tokens=512)

    def events(self):
        N = types.SimpleNamespace
        if self.kind == "openai":
            return [N(usage=None, choices=[N(finish_reason="stop",
                       delta=N(content="answer", reasoning_content=None, tool_calls=[]))])]
        if self.kind == "anthropic":
            return [N(type="content_block_delta", delta=N(type="text_delta", text="answer")),
                    N(type="message_delta", delta=N(stop_reason="end_turn"), usage=N(output_tokens=0))]
        return [N(usage_metadata=None, candidates=[N(finish_reason=N(name="STOP"),
                  content=N(parts=[N(text="answer", thought=False, function_call=None)]))])]

    async def create(self, **kwargs):
        self.calls.append(normalized(kwargs))
        if self.failure:
            raise self.failure
        return FakeStream(self.events())

    def construct(self, **kwargs):
        self.constructors.append(kwargs)
        if self.initialization_failure:
            raise self.initialization_failure
        N = types.SimpleNamespace
        return N(chat=N(completions=N(create=self.create)), messages=N(create=self.create),
                 models=N(retrieve=self.retrieve),
                 aio=N(models=N(generate_content_stream=self.create), aclose=self.close),
                 close=self.close_sync if self.kind == "gemini" else self.close)

    def modules(self):
        if self.kind != "gemini":
            module = types.ModuleType("openai" if self.kind == "openai" else "anthropic")
            setattr(module, "AsyncOpenAI" if self.kind == "openai" else "AsyncAnthropic", self.construct)
            return {module.__name__: module}
        google = types.ModuleType("google")
        google.__path__ = []
        genai = types.ModuleType("google.genai")
        sdk_types = types.ModuleType("google.genai.types")
        for name in ("Content", "Part", "FunctionCall", "FunctionResponse", "Tool", "FunctionDeclaration",
                     "ToolConfig", "FunctionCallingConfig", "AutomaticFunctionCallingConfig",
                     "HttpOptions", "HttpRetryOptions", "GenerateContentConfig"):
            setattr(sdk_types, name, lambda **kwargs: types.SimpleNamespace(**kwargs))
        genai.Client, genai.types, google.genai = self.construct, sdk_types, genai
        return {"google": google, "google.genai": genai, "google.genai.types": sdk_types}


async def collect(completion):
    async with contextlib.aclosing(completion) as chunks:
        return [chunk async for chunk in chunks]


def legacy_kwargs(kind, *, maximum=128):
    if kind == "openai":
        result = {"model": MODEL, "messages": MESSAGES, "temperature": 0.2, "stream": True,
                  "stream_options": {"include_usage": True}}
        if maximum is not None:
            result["max_completion_tokens"] = maximum
        return result
    if kind == "anthropic":
        return {"model": MODEL, "messages": [{"role": "user", "content": "question"}],
                "max_tokens": maximum if maximum is not None else 512, "stream": True, "system": "system"}
    config_values = {"temperature": 0.2, "system_instruction": "system"}
    if maximum is not None:
        config_values["max_output_tokens"] = maximum
    return {"model": MODEL, "contents": [{"role": "user", "parts": [{"text": "question"}]}],
            "config": config_values}


class TestReasoningCapability(unittest.TestCase):
    def test_not_reported_is_distinct_from_explicit_unsupported(self):
        base = base_types()
        unknown, unsupported = config(base, "openai"), config(base, "openai", ())
        self.assertEqual(base.reasoning_effort_error(unknown, "low").code, "REASONING_UNREPORTED")
        self.assertEqual(base.reasoning_effort_error(unsupported, "low").code, "REASONING_UNSUPPORTED")
        self.assertIsNone(base.reasoning_effort_error(unknown, None))
        self.assertIsNone(base.reasoning_effort_error(unsupported, None))

    def test_model_name_never_manufactures_max_support(self):
        base = base_types()
        cfg = config(base, "anthropic", model="synthetic-claims-max-xhigh")
        self.assertEqual(base.reasoning_effort_error(cfg, "max").code, "REASONING_UNREPORTED")

    def test_metadata_sources_and_requested_effective_are_separate(self):
        base = base_types()
        for source in ("provider_reported", "account_model_declaration"):
            cfg = config(base, "anthropic", ("max",), source=source)
            metadata = base.reasoning_effort_metadata(cfg, "max", status="completed_unconfirmed")
            self.assertEqual(metadata["source"], source)
            self.assertEqual(metadata["requested"], "max")
            self.assertEqual(metadata["supportedReasoningEfforts"], ["max"])
            self.assertIsNone(metadata["effective"])
        unknown = base.reasoning_effort_metadata(config(base, "openai"), "low", status="requested")
        self.assertEqual(unknown["source"], "not_reported")
        self.assertIsNone(unknown["supportedReasoningEfforts"])

    def test_invalid_declarations_are_rejected_without_raw_values(self):
        base = base_types()
        for value in ({}, {"model": MODEL, "source": "model_name", "supportedReasoningEfforts": ["max"]},
                      {"model": MODEL, "source": "not_reported", "supportedReasoningEfforts": []},
                      {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": ["maximum"]},
                      {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": ["max", "max"]},
                      {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": [True]},
                      {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": "max"},
                      {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": [], "apiKey": KEY}):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "^Invalid reasoning capability declaration$"):
                base.ReasoningCapability.from_metadata(value)

    def test_switching_model_cannot_reuse_an_old_capability(self):
        base = base_types()
        original = config(base, "anthropic", ("max",))
        switched = dataclasses.replace(original, model="synthetic-other-model")
        self.assertEqual(base.reasoning_effort_error(switched, "max").code, "REASONING_MODEL_MISMATCH")
        self.assertIsNone(base.reasoning_effort_metadata(switched, "max", status="rejected")["supportedReasoningEfforts"])
        self.assertEqual(original.reasoning_capability.supported_reasoning_efforts, ("max",))

    def test_options_cannot_spoof_trusted_model_capabilities(self):
        base = base_types()
        options = options_type()(reasoningEffort="max", supportedReasoningEfforts=["max"],
                                 reasoningEffortSource="provider_reported")
        self.assertEqual(base.reasoning_effort_error(config(base, "anthropic"), options.reasoningEffort).code,
                         "REASONING_UNREPORTED")


class TestVendorReasoningEffort(unittest.IsolatedAsyncioTestCase):
    async def invoke(self, kind, cfg, sdk, **kwargs):
        client = adapter_type(self.base, kind)(cfg)
        with patch.dict(sys.modules, sdk.modules()):
            return await collect(client.complete(MESSAGES, None, max_tokens=128,
                                                  on_dispatch=sdk.dispatched, **kwargs))

    def setUp(self):
        self.base = base_types()

    async def test_all_three_absent_and_none_kwargs_equal_the_old_contract(self):
        for kind in NATIVE:
            for supplied in ({}, {"reasoning_effort": None}):
                sdk = FakeSdk(kind)
                chunks = await self.invoke(kind, config(self.base, kind), sdk, **supplied)
                self.assertEqual(sdk.calls, [legacy_kwargs(kind)])
                self.assertEqual(chunks[-1].finish_reason, "stop")

    async def test_all_three_automatic_output_kwargs_remain_unchanged(self):
        for kind in NATIVE:
            sdk = FakeSdk(kind)
            client = adapter_type(self.base, kind)(config(self.base, kind))
            with patch.dict(sys.modules, sdk.modules()):
                await collect(client.complete(MESSAGES, None, reasoning_effort=None))
            self.assertEqual(sdk.calls, [legacy_kwargs(kind, maximum=None)])
            self.assertEqual(sdk.retrievals, int(kind == "anthropic"))

    async def test_legacy_tool_kwargs_do_not_gain_reasoning_fields(self):
        tool = {"type": "function", "function": {"name": "do", "description": "fixture",
                "parameters": {"type": "object", "properties": {}}}}
        for kind in NATIVE:
            sdk = FakeSdk(kind)
            client = adapter_type(self.base, kind)(config(self.base, kind))
            with patch.dict(sys.modules, sdk.modules()):
                await collect(client.complete(MESSAGES, [tool], max_tokens=128, tool_choice="required",
                                              reasoning_effort=None))
            expected = legacy_kwargs(kind)
            if kind == "openai":
                expected.update(tools=[tool], tool_choice="required")
            elif kind == "anthropic":
                expected.update(tools=[{"name": "do", "description": "fixture",
                                       "input_schema": {"type": "object", "properties": {}}}],
                                tool_choice={"type": "any"})
            else:
                expected["config"].update(
                    tools=[{"function_declarations": [{"name": "do", "description": "fixture",
                             "parameters_json_schema": {"type": "object", "properties": {}}}]}],
                    tool_config={"function_calling_config": {"mode": "ANY"}},
                    automatic_function_calling={"disable": True})
            self.assertEqual(sdk.calls, [expected])

    async def test_openai_native_field_is_captured_for_each_verified_value(self):
        for effort in NATIVE["openai"]:
            sdk = FakeSdk("openai")
            await self.invoke("openai", config(self.base, "openai", NATIVE["openai"]), sdk,
                              reasoning_effort=effort)
            expected = legacy_kwargs("openai")
            expected["reasoning_effort"] = effort
            self.assertEqual(sdk.calls, [expected])
            self.assertEqual(sdk.constructors[0]["max_retries"], 0)

    async def test_anthropic_native_max_and_xhigh_are_not_aliased(self):
        for effort in NATIVE["anthropic"]:
            sdk = FakeSdk("anthropic")
            await self.invoke("anthropic", config(self.base, "anthropic", NATIVE["anthropic"]), sdk,
                              reasoning_effort=effort)
            expected = legacy_kwargs("anthropic")
            expected["output_config"] = {"effort": effort}
            self.assertEqual(sdk.calls, [expected])
            self.assertNotIn("thinking", sdk.calls[0])
            self.assertEqual(sdk.constructors[0]["max_retries"], 0)

    async def test_gemini_native_enum_has_no_token_budget_or_max_alias(self):
        for effort in NATIVE["gemini"]:
            sdk = FakeSdk("gemini")
            await self.invoke("gemini", config(self.base, "gemini", NATIVE["gemini"]), sdk,
                              reasoning_effort=effort)
            expected = legacy_kwargs("gemini")
            expected["config"]["thinking_config"] = {"thinking_level": effort.upper()}
            self.assertEqual(sdk.calls, [expected])
            self.assertEqual(sdk.constructors[0]["http_options"].retry_options.attempts, 1)

    async def test_unknown_models_are_rejected_before_sdk_or_dispatch(self):
        for kind in NATIVE:
            sdk = FakeSdk(kind)
            chunks = await self.invoke(kind, config(self.base, kind), sdk, reasoning_effort="low")
            self.assertEqual(chunks[0].error.code, "REASONING_UNREPORTED")
            self.assertEqual((sdk.calls, sdk.constructors, sdk.dispatches), ([], [], 0))

    async def test_reported_unsupported_models_are_not_silently_called(self):
        for kind in NATIVE:
            sdk = FakeSdk(kind)
            chunks = await self.invoke(kind, config(self.base, kind, ()), sdk, reasoning_effort="low")
            self.assertEqual(chunks[0].error.code, "REASONING_UNSUPPORTED")
            self.assertEqual((sdk.calls, sdk.constructors, sdk.dispatches), ([], [], 0))

    async def test_unverified_protocol_values_never_downgrade(self):
        for kind, effort in (("openai", "max"), ("openai", "xhigh"), ("openai", "none"),
                             ("anthropic", "minimal"), ("anthropic", "none"),
                             ("gemini", "max"), ("gemini", "none")):
            sdk = FakeSdk(kind)
            chunks = await self.invoke(kind, config(self.base, kind, (effort,)), sdk, reasoning_effort=effort)
            self.assertEqual(chunks[0].error.code, "REASONING_PROTOCOL_UNSUPPORTED")
            self.assertEqual((sdk.calls, sdk.constructors, sdk.dispatches), ([], [], 0))

    async def test_model_switch_preserves_max_but_demands_a_current_declaration(self):
        sdk = FakeSdk("anthropic")
        cfg = dataclasses.replace(config(self.base, "anthropic", ("max",)), model="synthetic-other-model")
        chunks = await self.invoke("anthropic", cfg, sdk, reasoning_effort="max")
        self.assertEqual(chunks[0].error.code, "REASONING_MODEL_MISMATCH")
        self.assertEqual(sdk.calls, [])
        cfg = config(self.base, "anthropic", ("max",), model="synthetic-other-model")
        await self.invoke("anthropic", cfg, sdk, reasoning_effort="max")
        self.assertEqual(sdk.calls[0]["output_config"], {"effort": "max"})

    async def test_sdk_failures_are_controlled_and_do_not_retry(self):
        for kind in NATIVE:
            sdk = FakeSdk(kind, failure=SyntheticUpstreamFailure())
            chunks = await self.invoke(kind, config(self.base, kind, ("low",)), sdk, reasoning_effort="low")
            error = chunks[0].error
            self.assertEqual(error.code, "RATE_LIMIT")
            self.assertEqual((len(sdk.calls), len(sdk.constructors), sdk.dispatches), (1, 1, 1))
            self.assertIsNone(error.upstream_code)
            for marker in (KEY, "synthetic-header", "raw-exception-marker", "synthetic-upstream-secret"):
                self.assertNotIn(marker, repr(error))
            self.assertEqual(error.summary, "Model reasoning effort request failed; no fallback was attempted")

    async def test_initialization_failures_do_not_expose_raw_exceptions(self):
        for kind in NATIVE:
            sdk = FakeSdk(kind, initialization_failure=SyntheticUpstreamFailure())
            chunks = await self.invoke(kind, config(self.base, kind, ("low",)), sdk, reasoning_effort="low")
            self.assertEqual((sdk.calls, len(sdk.constructors), sdk.dispatches), ([], 1, 0))
            self.assertNotIn(KEY, repr(chunks))
            self.assertNotIn("raw-exception-marker", repr(chunks))

    async def test_raw_request_metadata_is_not_an_adapter_capability(self):
        sdk = FakeSdk("openai")
        chunks = await self.invoke("openai", config(self.base, "openai"), sdk, reasoning_effort="low",
                                   reasoning_capability={"model": MODEL, "supportedReasoningEfforts": ["low"]})
        self.assertEqual(chunks[0].error.code, "REASONING_CAPABILITY_INVALID")
        self.assertEqual((sdk.calls, sdk.constructors), ([], []))


class NoIoReceipts:
    def __init__(self):
        self.records = []

    async def commit(self, *args):
        self.records.append(args)


class SyntheticRunFailed(Exception):
    def __init__(self, finish_reason, *usage):
        self.finish_reason = finish_reason


class SyntheticScopeDenied(Exception):
    pass


class SyntheticBudgetLimited(Exception):
    pass


context_types = source_nodes("app/efficiency/context.py", {"PreparedContext", "ContextBudget"}, {
    "dataclass": dataclasses.dataclass, "json": json, "BudgetLimited": SyntheticBudgetLimited,
    "json_bytes": source_nodes("app/efficiency/results.py", {"json_bytes"}, {"json": json}).json_bytes,
})


class SyntheticSpan:
    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def set_attribute(self, *args):
        pass

    def set_status(self, *args):
        pass


def runtime_types(base, offered=None, collaborate=None):
    async def no_tools(*args):
        return []

    namespace = dict(base.__dict__)
    namespace.update({
        "get_settings": lambda: types.SimpleNamespace(model_timeout_sec=30, trace_capture_content=False),
        "BudgetLimits": lambda: types.SimpleNamespace(), "ContextBudget": context_types.ContextBudget,
        "BudgetLimited": SyntheticBudgetLimited, "ScopeDenied": SyntheticScopeDenied,
        "_RunFailed": SyntheticRunFailed, "_ConsumerStalled": type("SyntheticStalled", (Exception,), {}),
        "_offered_tools": offered or no_tools, "run_collaboration": collaborate,
        "reuse_authorizer": None, "_authorization": lambda request: {},
        "tracer": types.SimpleNamespace(start_as_current_span=lambda *args, **kwargs: SyntheticSpan()),
        "trace": types.SimpleNamespace(Status=lambda *args: None, StatusCode=types.SimpleNamespace(ERROR="error")),
    })
    return source_nodes("app/orchestrator.py", {
        "_MeteredClient", "_reasoning_call_options", "_check_reasoning_request", "_resolve_provider_config",
        "_reason", "_collaborate", "_operation_required_tool", "_own_call_ids"}, namespace)


def metered(runtime, base, cfg, client, effort):
    receipts = NoIoReceipts()
    stats = {"modelCalls": 0, "reportedCalls": 0, "inputTokens": 0, "outputTokens": 0}
    policy = {"calls": 8, "output": 512, "context": 1000, "deadline": time.time() + 30}
    wrapper = runtime._MeteredClient(client, receipts, "synthetic-thread", stats, policy=policy,
                                      reasoning_effort=effort, reasoning_config=cfg)
    return wrapper, receipts


class SpyClient:
    signals_dispatch = True

    def __init__(self, base):
        self.base, self.calls = base, []

    async def complete(self, messages, **kwargs):
        self.calls.append(kwargs)
        if kwargs.get("on_dispatch"):
            await kwargs["on_dispatch"]()
        yield self.base.LLMChunk(kind="finish", finish_reason="stop")


class TestReasoningRuntime(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.base = base_types()

    async def test_absent_runtime_request_adds_no_effort_kwargs(self):
        runtime = runtime_types(self.base)
        cfg, spy = config(self.base, "openai"), SpyClient(self.base)
        wrapper, receipts = metered(runtime, self.base, cfg, spy, None)
        await collect(wrapper.complete(MESSAGES, tools=[], max_tokens=128))
        self.assertNotIn("reasoning_effort", spy.calls[0])
        self.assertNotIn("reasoning_capability", spy.calls[0])
        self.assertEqual(len(receipts.records), 1)

    async def test_runtime_keeps_the_same_request_on_each_analyst_or_retry_call(self):
        runtime = runtime_types(self.base)
        cfg, spy = config(self.base, "anthropic", ("max",)), SpyClient(self.base)
        wrapper, receipts = metered(runtime, self.base, cfg, spy, "max")
        for _ in range(3):
            await collect(wrapper.complete(MESSAGES, tools=[], max_tokens=128))
        self.assertEqual([call["reasoning_effort"] for call in spy.calls], ["max"] * 3)
        self.assertTrue(all(call["reasoning_capability"] is cfg.reasoning_capability for call in spy.calls))
        self.assertEqual(len(receipts.records), 3)

    async def test_runtime_rejects_a_caller_downgrade_before_receipt_or_dispatch(self):
        runtime = runtime_types(self.base)
        cfg, spy = config(self.base, "anthropic", ("max",)), SpyClient(self.base)
        wrapper, receipts = metered(runtime, self.base, cfg, spy, "max")
        for lower in (None, "high", "xhigh"):
            chunks = await collect(wrapper.complete(MESSAGES, tools=[], reasoning_effort=lower))
            self.assertEqual(chunks[0].error.code, "REASONING_REQUEST_CONFLICT")
        self.assertEqual((spy.calls, receipts.records), ([], []))

    async def test_runtime_rejects_a_substituted_capability(self):
        runtime = runtime_types(self.base)
        cfg, spy = config(self.base, "anthropic", ("max",)), SpyClient(self.base)
        wrapper, receipts = metered(runtime, self.base, cfg, spy, "max")
        other = self.base.ReasoningCapability("synthetic-other-model", ("max",), "provider_reported")
        chunks = await collect(wrapper.complete(MESSAGES, tools=[], reasoning_capability=other))
        self.assertEqual(chunks[0].error.code, "REASONING_REQUEST_CONFLICT")
        self.assertEqual((spy.calls, receipts.records), ([], []))

    async def test_retry_resume_options_and_new_provider_revalidate_without_mutation(self):
        runtime = runtime_types(self.base)
        options = options_type()(reasoningEffort="max")
        saved = options.model_dump()
        provider = {"name": "anthropic", "model": "synthetic-other-model", "apiKey": KEY,
                    "reasoningCapability": {"model": MODEL, "supportedReasoningEfforts": ["max"],
                                             "source": "account_model_declaration"}}
        for _ in range(2):
            options = options_type()(**saved)
            cfg = synthetic_authenticated(self.base, runtime._resolve_provider_config(provider))
            self.assertEqual(runtime._reasoning_call_options(cfg, options)["reasoning_effort"], "max")
            self.assertEqual(self.base.reasoning_effort_error(cfg, options.reasoningEffort).code,
                             "REASONING_MODEL_MISMATCH")
        provider["reasoningCapability"]["model"] = provider["model"]
        cfg = synthetic_authenticated(self.base, runtime._resolve_provider_config(provider))
        self.assertIsNone(self.base.reasoning_effort_error(cfg, options.reasoningEffort))
        self.assertEqual(saved["reasoningEffort"], "max")

    async def test_actual_reason_caller_runtime_and_fake_sdk_capture_native_field(self):
        runtime = runtime_types(self.base)
        cfg, sdk = config(self.base, "openai", ("low",)), FakeSdk("openai")
        # Production factory now retains authenticated metadata; no four-field workaround.
        adapter = adapter_type(self.base, "openai")(cfg)
        self.assertIs(adapter.cfg.reasoning_capability, cfg.reasoning_capability)
        wrapper, receipts = metered(runtime, self.base, cfg, adapter, "low")
        events = []

        async def emit(name, data):
            events.append((name, data))

        ctx = types.SimpleNamespace(cfg=cfg, client=wrapper, outbox=types.SimpleNamespace(emit=emit),
                                    request=types.SimpleNamespace(options=options_type()(reasoningEffort="low"),
                                                                  session=types.SimpleNamespace(operationType="ASSISTANT_CHAT")))
        with patch.dict(sys.modules, sdk.modules()):
            result = await runtime._reason({"messages": MESSAGES}, ctx)
        self.assertEqual(result["answer"], "answer")
        self.assertEqual(sdk.calls[0]["reasoning_effort"], "low")
        self.assertEqual(len(receipts.records), 1)
        metadata = [data["reasoningEffort"] for name, data in events
                    if name == "stage" and "reasoningEffort" in data]
        self.assertTrue(metadata)
        self.assertTrue(all(item["requested"] == "low" and item["effective"] is None
                            and item["source"] == "account_model_declaration" for item in metadata))
        self.assertEqual(metadata[-1]["status"], "completed_unconfirmed")

    async def test_actual_reason_unknown_is_refused_before_tools_or_sdk(self):
        offered_calls, events = [], []

        async def offered(*args):
            offered_calls.append(args)
            raise AssertionError("Unknown capability must be refused first")

        async def emit(name, data):
            events.append((name, data))

        runtime = runtime_types(self.base, offered=offered)
        cfg, spy = config(self.base, "openai"), SpyClient(self.base)
        ctx = types.SimpleNamespace(cfg=cfg, client=spy, outbox=types.SimpleNamespace(emit=emit),
                                    request=types.SimpleNamespace(options=options_type()(reasoningEffort="low"),
                                                                  session=types.SimpleNamespace(operationType="ASSISTANT_CHAT")))
        with self.assertRaises(SyntheticRunFailed):
            await runtime._reason({"messages": MESSAGES}, ctx)
        self.assertEqual((offered_calls, spy.calls), ([], []))
        self.assertEqual(events[0][1]["reason"], "REASONING_UNREPORTED")
        self.assertIsNone(events[0][1]["reasoningEffort"]["effective"])

    async def test_actual_collaboration_caller_shared_runtime_preserves_max(self):
        cfg, sdk = config(self.base, "anthropic", ("max",)), FakeSdk("anthropic")
        events, collaborator_options = [], []

        async def emit(name, data):
            events.append((name, data))

        async def collaborate(messages, client, tools, emit_call, **kwargs):
            collaborator_options.append(kwargs["options"].reasoningEffort)
            for agent in ("code", "doc", "arch"):
                await collect(client.complete(messages, tools=None, max_tokens=128,
                    _runtime_start=(emit_call, {"phase": "model", "status": "start", "agentId": agent})))
            return {"usage_in": 0, "usage_out": 0, "answer": "synthesis", "messages": [],
                    "finish_reason": "stop", "failed": False}

        runtime = runtime_types(self.base, collaborate=collaborate)
        wrapper, receipts = metered(runtime, self.base, cfg, adapter_type(self.base, "anthropic")(cfg), "max")
        ctx = types.SimpleNamespace(cfg=cfg, client=wrapper, tools=object(), run_id="synthetic-run",
                                    store=receipts, attempt_id="synthetic-attempt",
                                    outbox=types.SimpleNamespace(emit=emit),
                                    request=types.SimpleNamespace(options=options_type()(reasoningEffort="max",
                                                                  collaborationEnabled=True),
                                                                  session=types.SimpleNamespace(operationType="ASSISTANT_CHAT")))
        with patch.dict(sys.modules, sdk.modules()):
            result = await runtime._collaborate({"messages": MESSAGES}, ctx)
        self.assertEqual(result["answer"], "synthesis")
        self.assertEqual(collaborator_options, ["max"])
        self.assertEqual([call["output_config"] for call in sdk.calls], [{"effort": "max"}] * 3)
        self.assertEqual(len(receipts.records), 3)

    async def test_source_connectors_restore_saved_options_and_preserve_graph_shape(self):
        source = (ROOT / "app/orchestrator.py").read_text(encoding="utf-8")
        self.assertIn('request = InvokeRequest(**{**saved, "traceId": trace_id})', source)
        self.assertIn('"options": request.options.model_dump()', source)
        self.assertIn('**_reasoning_call_options(ctx.cfg, request.options)', source)
        self.assertIn('reasoning_effort=request.options.reasoningEffort', source)
        self.assertNotIn('reasoningEffort"] = "high"', source)

    async def test_missing_provider_effort_cannot_enter_mock_or_open_a_store(self):
        tree = ast.parse((ROOT / "app/orchestrator.py").read_text(encoding="utf-8"))
        driver = next(node for node in tree.body if isinstance(node, ast.AsyncFunctionDef)
                      and node.name == "_drive_execution")
        calls = [node for node in ast.walk(driver) if isinstance(node, ast.Call)
                 and isinstance(node.func, ast.Name)]
        guards = [node for node in calls if node.func.id == "reasoning_effort_error"]
        stores = [node for node in calls if node.func.id == "open_run_store"]
        self.assertEqual(len(guards), 2)  # initial request and restored request / selected model
        self.assertLess(min(node.lineno for node in guards), min(node.lineno for node in stores))
