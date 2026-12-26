"""Explicit fake SDK/HTTP vectors; these fixtures never assert production authority."""
from __future__ import annotations

import asyncio
import dataclasses
import json
import sys
import unittest
from types import ModuleType, SimpleNamespace
from unittest.mock import patch

import httpx

from app.llm.base import ProviderConfig, ProviderModelAck, ProviderModelClosure, model_ack, model_protocol_ack
from app.llm.openai_like import OpenAILikeClient
from app.llm.anthropic_client import AnthropicClient
from app.llm.gemini_client import GeminiClient


class ObservedStream:
    def __init__(self, chunks, events, *, response=None, failure=None, close_failure=None):
        self.chunks = iter(chunks)
        self.events = events
        self.response = response
        self.failure = failure
        self.close_failure = close_failure

    async def __anext__(self):
        if self.failure is not None:
            failure, self.failure = self.failure, None
            raise failure
        try:
            chunk = next(self.chunks)
        except StopIteration:
            raise StopAsyncIteration from None
        self.events.append("sdk_response")
        return chunk

    async def close(self):
        self.events.append("stream_close")
        if self.close_failure is not None:
            raise self.close_failure

    async def aclose(self):
        await self.close()


class FakeHttpRefusal(RuntimeError):
    def __init__(self, response):
        super().__init__("explicit fake HTTP refusal")
        self.response = response
        self.status_code = response.status_code


class FakeSdk:
    stream = None
    create_failure = None
    close_failure = None
    events = None
    instances = None

    def __init__(self, **options):
        self.options = options
        self.http_client = options.get("http_client")
        self.calls = []
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self.create))
        self.messages = SimpleNamespace(create=self.create)
        self.models = SimpleNamespace(retrieve=self.retrieve)
        self.aio = SimpleNamespace(models=SimpleNamespace(generate_content_stream=self.create), aclose=self.close)
        self.instances.append(self)

    async def create(self, **kwargs):
        self.events.append("sdk_create")
        self.calls.append(kwargs)
        if self.create_failure is not None:
            raise self.create_failure
        return self.stream

    async def retrieve(self, model):
        self.events.append("sdk_catalog")
        return SimpleNamespace(max_tokens=16)

    async def close(self):
        self.events.append("client_close")
        if self.http_client is not None:
            await self.http_client.aclose()
        if self.close_failure is not None:
            raise self.close_failure


class FakeGeminiSdk(FakeSdk):
    def __init__(self, **options):
        super().__init__(**options)
        self.aio = SimpleNamespace(models=SimpleNamespace(generate_content_stream=self.create), aclose=self.close_async)

    async def close_async(self):
        self.events.append("client_async_close")
        if self.close_failure is not None:
            raise self.close_failure

    def close(self):
        self.events.append("client_close")


class ProviderModelAckTest(unittest.IsolatedAsyncioTestCase):
    def setup_sdk(self, provider, *, response=True, empty=False, create_failure=None, close_failure=None, stream_failure=None):
        events = []
        http_response = httpx.Response(200, headers={"x-request-id": "fake-http-request-id",
            "x-private-header": "fixture-private-key"}) if response else None
        if provider == "openai":
            chunks = [SimpleNamespace(usage=None, choices=[SimpleNamespace(index=0, finish_reason=None,
                delta=SimpleNamespace(content="hello", tool_calls=[], reasoning_content=None))]),
                SimpleNamespace(usage=SimpleNamespace(prompt_tokens=5, completion_tokens=2, total_tokens=7),
                    choices=[SimpleNamespace(index=0, finish_reason="stop", delta=None)])]
        elif provider == "anthropic":
            chunks = [SimpleNamespace(type="message_start", message=SimpleNamespace(usage=SimpleNamespace(input_tokens=5))),
                SimpleNamespace(type="content_block_delta", index=0,
                    delta=SimpleNamespace(type="text_delta", text="hello")),
                SimpleNamespace(type="message_delta", delta=SimpleNamespace(stop_reason="end_turn"),
                    usage=SimpleNamespace(output_tokens=2))]
        else:
            chunks = [SimpleNamespace(sdk_http_response=http_response, usage_metadata=None, candidates=[SimpleNamespace(
                finish_reason=None, content=SimpleNamespace(parts=[SimpleNamespace(function_call=None, text="hello", thought=False)]))]),
                SimpleNamespace(sdk_http_response=http_response,
                    usage_metadata=SimpleNamespace(prompt_token_count=5, candidates_token_count=2, total_token_count=7),
                    candidates=[SimpleNamespace(finish_reason=SimpleNamespace(name="STOP"), content=None)])]
        sdk = FakeGeminiSdk if provider == "gemini" else FakeSdk
        sdk.events, sdk.instances = events, []
        sdk.create_failure, sdk.close_failure = create_failure, close_failure
        sdk.stream = ObservedStream([] if empty else chunks, events, response=http_response,
            failure=stream_failure, close_failure=None)
        module = ModuleType(provider)
        if provider == "openai":
            module.AsyncOpenAI = sdk
            modules = {"openai": module}
            adapter = OpenAILikeClient
        elif provider == "anthropic":
            module.AsyncAnthropic = sdk
            modules = {"anthropic": module}
            adapter = AnthropicClient
        else:
            google = ModuleType("google")
            google.__path__ = []
            genai = ModuleType("google.genai")
            genai.Client = sdk
            genai.types = SimpleNamespace(HttpOptions=SimpleNamespace, HttpRetryOptions=SimpleNamespace,
                GenerateContentConfig=SimpleNamespace, Content=SimpleNamespace, Part=SimpleNamespace,
                FunctionDeclaration=SimpleNamespace, Tool=SimpleNamespace, AutomaticFunctionCallingConfig=SimpleNamespace,
                FunctionCall=SimpleNamespace, FunctionResponse=SimpleNamespace, ToolConfig=SimpleNamespace, FunctionCallingConfig=SimpleNamespace)
            google.genai = genai
            modules = {"google": google, "google.genai": genai}
            adapter = GeminiClient
        return adapter(ProviderConfig(provider, None, "fake-model", "fixture-private-key")), modules, sdk

    async def collect(self, client, sdk, **kwargs):
        acks, closures = [], []

        async def dispatched():
            sdk.events.append("dispatch")
            self.assertEqual(acks, [])

        async def acknowledged(ack):
            sdk.events.append("ack")
            self.assertIsInstance(ack, ProviderModelAck)
            acks.append(ack)

        async def closed(closure):
            sdk.events.append("closure")
            self.assertIsInstance(closure, ProviderModelClosure)
            closures.append(closure)

        chunks = [chunk async for chunk in client.complete([], None, max_tokens=16, temperature=0.4,
            on_dispatch=dispatched, on_provider_ack=acknowledged, on_transport_close=closed, **kwargs)]
        return chunks, acks, closures

    def test_missing_response_and_client_metadata_cannot_mint_provider_ack(self):
        for response in (None, {}, SimpleNamespace(status_code=200, headers={"request-id": "not-an-http-response"}), object()):
            self.assertIsNone(model_ack("explicit-fake-provider", response, accepted=True))
            self.assertIsNone(model_ack("explicit-fake-provider", response, accepted=False))
        self.assertEqual(model_ack("explicit-fake-provider", httpx.Response(200), accepted=True).outcome, "accepted")
        self.assertEqual(model_ack("explicit-fake-provider", httpx.Response(403), accepted=True).outcome, "rejected")
        self.assertIsNone(model_ack("explicit-fake-provider", httpx.Response(200), accepted=False))
        for protocol in ("openai", "anthropic", "gemini"):
            for event in (None, {}, SimpleNamespace(), SimpleNamespace(id="not-a-request-id", finish_reason="stop")):
                self.assertIsNone(model_protocol_ack("explicit-fake-provider", event, protocol=protocol))

    def test_positive_protocol_events_do_not_invent_request_id_or_http_status(self):
        vectors = [("openai", SimpleNamespace(id="fake-message-id", usage=None, choices=[SimpleNamespace(index=0,
            delta=SimpleNamespace(content="actual fake protocol text", tool_calls=[]), finish_reason=None)])),
            ("anthropic", SimpleNamespace(type="message_start", message=SimpleNamespace(
                id="fake-message-id", usage=SimpleNamespace(input_tokens=3)))),
            ("anthropic", SimpleNamespace(type="content_block_delta", delta=SimpleNamespace(type="input_json_delta", partial_json="{}"))),
            ("gemini", SimpleNamespace(usage_metadata=SimpleNamespace(prompt_token_count=3), candidates=[])),
            ("gemini", SimpleNamespace(usage_metadata=None, candidates=[],
                prompt_feedback=SimpleNamespace(block_reason="SAFETY")))]
        for protocol, event in vectors:
            with self.subTest(protocol=protocol):
                ack = model_protocol_ack("explicit-fake-provider", event, protocol=protocol)
                self.assertIsInstance(ack, ProviderModelAck)
                self.assertEqual(ack.outcome, "accepted")
                self.assertEqual(ack.response_observation, "sdk_protocol")
                self.assertIsNone(ack.http_status)
                self.assertIsNone(ack.request_id)

    def test_malformed_protocol_fields_and_legacy_ack_have_no_positive_observation(self):
        vectors = [("openai", SimpleNamespace(usage=None, choices=[SimpleNamespace(
            delta=SimpleNamespace(content="unindexed payload", tool_calls=[]))])),
            ("openai", SimpleNamespace(usage=SimpleNamespace(prompt_tokens=True), choices=[])),
            ("openai", {"usage": {"prompt_tokens": 3}, "choices": []}),
            ("anthropic", SimpleNamespace(type="content_block_start", content_block=SimpleNamespace(type="unknown", name="not a tool"))),
            ("anthropic", SimpleNamespace(type="content_block_delta", delta=SimpleNamespace(type="text_delta", partial_json="wrong field"))),
            ("gemini", SimpleNamespace(usage_metadata={"prompt_token_count": 3}, candidates=[])),
            ("gemini", SimpleNamespace(usage_metadata=None, candidates=[],
                prompt_feedback=SimpleNamespace(block_reason="BLOCK_REASON_UNSPECIFIED"))),
            ("gemini", SimpleNamespace(usage_metadata=SimpleNamespace(prompt_token_count=3), candidates=[], sdk_http_response=httpx.Response(403)))]
        for protocol, event in vectors:
            with self.subTest(protocol=protocol):
                self.assertIsNone(model_protocol_ack("explicit-fake-provider", event, protocol=protocol))
        legacy = ProviderModelAck("explicit-fake-provider", "accepted", 1, None, None)
        self.assertIsNone(legacy.response_observation)

    async def test_no_http_response_empty_bad_or_finish_only_sdk_events_never_ack(self):
        finish_events = {"openai": SimpleNamespace(usage=None, choices=[SimpleNamespace(index=0, delta=None, finish_reason="stop")]),
            "anthropic": SimpleNamespace(type="message_delta", delta=SimpleNamespace(stop_reason="end_turn"), usage=None),
            "gemini": SimpleNamespace(usage_metadata=None, candidates=[SimpleNamespace(
                finish_reason=SimpleNamespace(name="STOP"), content=None)])}
        for provider in ("openai", "anthropic", "gemini"):
            for events in ([], [None], [{}], [SimpleNamespace()], [finish_events[provider]]):
                client, modules, sdk = self.setup_sdk(provider, response=False)
                sdk.stream.chunks = iter(events)
                with self.subTest(provider=provider, events=len(events)), patch.dict(sys.modules, modules):
                    chunks, acks, closures = await self.collect(client, sdk)
                self.assertEqual(acks, [])
                self.assertEqual(sdk.events.count("sdk_create"), 1)
                self.assertEqual(closures, [ProviderModelClosure(True, True, False)])

    async def test_first_unqualified_event_does_not_hide_later_positive_protocol_ack(self):
        empty_events = {"openai": SimpleNamespace(usage=None, choices=[]),
            "anthropic": SimpleNamespace(type="ping"),
            "gemini": SimpleNamespace(usage_metadata=None, candidates=[])}
        for provider in ("openai", "anthropic", "gemini"):
            client, modules, sdk = self.setup_sdk(provider, response=False)
            sdk.stream.chunks = iter([empty_events[provider], *list(sdk.stream.chunks)])
            with patch.dict(sys.modules, modules):
                chunks, acks, closures = await self.collect(client, sdk)
            self.assertEqual(len(acks), 1)
            self.assertEqual(sdk.events[:sdk.events.index("ack")].count("sdk_response"), 2)
            self.assertIsNone(acks[0].request_id)
            self.assertIsNone(acks[0].http_status)
            self.assertEqual(chunks[-1].finish_reason, "stop")

    async def test_successful_model_catalog_lookup_and_send_entry_are_not_ack(self):
        client, modules, sdk = self.setup_sdk("anthropic", response=False, empty=True)
        acks = []

        async def dispatched():
            sdk.events.append("dispatch")
            self.assertEqual(acks, [])

        async def acknowledged(ack):
            acks.append(ack)

        with patch.dict(sys.modules, modules):
            chunks = [chunk async for chunk in client.complete([], None, max_tokens=None,
                on_dispatch=dispatched, on_provider_ack=acknowledged)]
        self.assertEqual(acks, [])
        self.assertEqual(sdk.events.count("sdk_catalog"), 1)
        self.assertEqual(sdk.events.count("sdk_create"), 1)
        self.assertLess(sdk.events.index("sdk_catalog"), sdk.events.index("dispatch"))
        self.assertEqual(chunks[-1].finish_reason, "error")

    async def test_real_http_refusal_after_lazy_stream_creation_is_still_rejected(self):
        for provider in ("openai", "anthropic", "gemini"):
            client, modules, sdk = self.setup_sdk(provider, response=False,
                stream_failure=FakeHttpRefusal(httpx.Response(403, headers={"request-id": "fake-late-refusal"})))
            with patch.dict(sys.modules, modules):
                chunks, acks, closures = await self.collect(client, sdk)
            self.assertEqual(len(acks), 1)
            self.assertEqual((acks[0].outcome, acks[0].http_status), ("rejected", 403))
            self.assertEqual(closures, [ProviderModelClosure(True, True, False)])

    async def test_three_real_adapter_boundaries_emit_one_ack_then_actual_cleanup(self):
        for provider in ("openai", "anthropic", "gemini"):
            with self.subTest(provider=provider):
                client, modules, sdk = self.setup_sdk(provider)
                with patch.dict(sys.modules, modules):
                    chunks, acks, closures = await self.collect(client, sdk)
                self.assertEqual(len(acks), 1)
                self.assertEqual(acks[0].response_observation, "sdk_protocol" if provider == "gemini" else "http_response")
                self.assertEqual((acks[0].outcome, acks[0].request_id, acks[0].http_status),
                    ("accepted", "fake-http-request-id", 200))
                self.assertEqual(closures, [ProviderModelClosure(True, True, False)])
                self.assertLess(sdk.events.index("dispatch"), sdk.events.index("sdk_create"))
                if provider == "gemini":
                    self.assertLess(sdk.events.index("sdk_response"), sdk.events.index("ack"))
                self.assertLess(sdk.events.index("client_close"), sdk.events.index("closure"))
                self.assertEqual([chunk.text for chunk in chunks if chunk.kind == "text"], ["hello"])
                self.assertEqual(chunks[-1].finish_reason, "stop")
                self.assertEqual(next(chunk.usage for chunk in chunks if chunk.kind == "usage").input_tokens, 5)
                if provider == "gemini":
                    self.assertEqual(sdk.instances[0].options["http_options"].retry_options.attempts, 1)
                    self.assertEqual(sdk.instances[0].calls[0]["config"].temperature, 0.4)
                if provider != "gemini":
                    self.assertEqual(sdk.instances[0].options["max_retries"], 0)
                    self.assertEqual(sdk.instances[0].calls[0]["temperature"], 0.4)
                material = json.dumps([dataclasses.asdict(acks[0]), dataclasses.asdict(closures[0])])
                self.assertNotIn("fixture-private-key", material)
                self.assertNotIn("x-private-header", material)

    async def test_unreported_http_fields_remain_none_not_uuid_or_fake_200(self):
        for provider in ("openai", "anthropic", "gemini"):
            client, modules, sdk = self.setup_sdk(provider, response=False)
            with patch.dict(sys.modules, modules):
                chunks, acks, closures = await self.collect(client, sdk)
            self.assertEqual(len(acks), 1)
            self.assertIsNone(acks[0].request_id)
            self.assertIsNone(acks[0].http_status)
            self.assertLess(sdk.events.index("sdk_response"), sdk.events.index("ack"))

    async def test_gemini_stream_construction_and_empty_iterator_are_not_ack(self):
        client, modules, sdk = self.setup_sdk("gemini", empty=True)
        with patch.dict(sys.modules, modules):
            chunks, acks, closures = await self.collect(client, sdk)
        self.assertEqual(acks, [])
        self.assertEqual(closures, [ProviderModelClosure(True, True, False)])
        self.assertEqual(chunks[-1].finish_reason, "error")

    async def test_pre_send_refusal_never_creates_or_acknowledges_request(self):
        client, modules, sdk = self.setup_sdk("openai")
        acks, closures = [], []

        async def refused():
            raise RuntimeError("fake pre-send refusal")

        async def acked(value):
            acks.append(value)

        async def closed(value):
            closures.append(value)

        with patch.dict(sys.modules, modules), self.assertRaisesRegex(RuntimeError, "pre-send refusal"):
            [chunk async for chunk in client.complete([], None, max_tokens=16,
                on_dispatch=refused, on_provider_ack=acked, on_transport_close=closed)]
        self.assertNotIn("sdk_create", sdk.events)
        self.assertEqual(acks, [])
        self.assertEqual(closures, [ProviderModelClosure(None, True, False)])

    async def test_real_http_refusal_and_no_response_timeout_are_distinct(self):
        refusal = FakeHttpRefusal(httpx.Response(403, headers={"request-id": "fake-refusal-id"}))
        for provider in ("openai", "anthropic", "gemini"):
            client, modules, sdk = self.setup_sdk(provider, create_failure=refusal)
            with patch.dict(sys.modules, modules):
                chunks, acks, closures = await self.collect(client, sdk)
            self.assertEqual((acks[0].outcome, acks[0].http_status), ("rejected", 403))
            self.assertIsNone(closures[0].stream_closed)
            client, modules, sdk = self.setup_sdk(provider, create_failure=asyncio.TimeoutError())
            with patch.dict(sys.modules, modules):
                chunks, acks, closures = await self.collect(client, sdk)
            self.assertEqual(acks, [])
            self.assertEqual(chunks[-1].finish_reason, "timeout")

    async def test_cleanup_failure_never_reports_true_closed(self):
        client, modules, sdk = self.setup_sdk("openai")
        sdk.stream.close_failure = RuntimeError("fake stream close failure")
        closures = []

        async def closed(value):
            closures.append(value)

        with patch.dict(sys.modules, modules), self.assertRaisesRegex(RuntimeError, "stream close failure"):
            [chunk async for chunk in client.complete([], None, max_tokens=16, on_transport_close=closed)]
        self.assertEqual(closures, [ProviderModelClosure(None, True, True)])

    async def test_cancellation_is_not_masked_by_failed_client_cleanup(self):
        for provider in ("openai", "anthropic", "gemini"):
            client, modules, sdk = self.setup_sdk(provider, create_failure=asyncio.CancelledError(),
                close_failure=RuntimeError("fake cleanup failure"))
            closures = []

            async def closed(value):
                closures.append(value)

            with patch.dict(sys.modules, modules), self.assertRaises(asyncio.CancelledError):
                [chunk async for chunk in client.complete([], None, max_tokens=16, on_transport_close=closed)]
            self.assertEqual(closures, [ProviderModelClosure(None, None, True)])

    async def test_redirect_refusal_is_observed_without_following_or_fake_acceptance(self):
        client, modules, sdk = self.setup_sdk("openai",
            create_failure=FakeHttpRefusal(httpx.Response(302, headers={"location": "https://fake-redirect.invalid"})))
        with patch.dict(sys.modules, modules):
            chunks, acks, closures = await self.collect(client, sdk)
        self.assertEqual((acks[0].outcome, acks[0].http_status), ("rejected", 302))
        self.assertEqual(len(sdk.instances[0].calls), 1)

    async def test_cleanup_cancellation_survives_an_earlier_stream_close_error(self):
        client, modules, sdk = self.setup_sdk("openai", close_failure=asyncio.CancelledError())
        sdk.stream.close_failure = RuntimeError("fake earlier close failure")
        closures = []

        async def closed(value):
            closures.append(value)

        with patch.dict(sys.modules, modules), self.assertRaises(asyncio.CancelledError):
            [chunk async for chunk in client.complete([], None, max_tokens=16, on_transport_close=closed)]
        self.assertEqual(closures, [ProviderModelClosure(None, None, True)])

    async def test_runtime_ack_callback_failure_is_not_a_provider_error_chunk(self):
        client, modules, sdk = self.setup_sdk("gemini")

        async def rejected_owner(value):
            raise RuntimeError("fake retired lifecycle owner")

        with patch.dict(sys.modules, modules), self.assertRaisesRegex(RuntimeError, "retired lifecycle owner"):
            [chunk async for chunk in client.complete([], None, max_tokens=16, on_provider_ack=rejected_owner)]
