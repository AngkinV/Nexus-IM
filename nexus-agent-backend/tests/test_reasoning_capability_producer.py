"""Producer/auth/factory source regressions; synthetic fixtures, never real model I/O.

Uses the existing selected-AST harness. This source-only batch does not execute it.
"""
from __future__ import annotations

import asyncio
import base64
import dataclasses
import hashlib
import hmac
import json
import re
import time
import types
from typing import Annotated
import unittest
from unittest.mock import AsyncMock, patch
import sys

from fastapi import Header, HTTPException, status
from test_reasoning_effort_contract import (
    source_nodes, base_types, runtime_types, adapter_type, FakeSdk, collect, MESSAGES, KEY, MODEL,
)

SECRET = "synthetic-signing-secret"
SERVICE, ACTOR, TRACE = "nexus-chat-backend", "7", "synthetic-trace"
TIMESTAMP, NONCE = "1700000000000", "synthetic-nonce"
BODY = b'{"options":{"reasoningEffort":"max"},"providerId":31}'
REVISION = "0" * 64


def model_info(**levels):
    effort = {"supported": True, **{e: {"supported": levels.get(e, False)}
                                  for e in ("low", "medium", "high", "max")}}
    if "xhigh" in levels:
        effort["xhigh"] = {"supported": levels["xhigh"]}
    return {"id": MODEL, "type": "model", "lifecycle": "active",
            "capabilities": {"effort": effort}}


def producer():
    return source_nodes("app/llm/model_service.py", {"normalize_reasoning_capability"}, {})


def capability_header(levels=("low", "max"), *, provider_id=31, revision=REVISION, model=MODEL):
    meta = {"providerId": provider_id, "revision": revision, "model": model,
            "source": "provider_reported", "supportedReasoningEfforts": list(levels)}
    return base64.b64encode(json.dumps(meta, ensure_ascii=False,
                                      separators=(",", ":")).encode()).decode()


def security(base):
    settings = types.SimpleNamespace(expected_caller=SERVICE, nonce_skew_ms=300000,
                                     internal_signing_secret=SECRET)
    return source_nodes("app/security.py", {
        "_CAPABILITY_LEVELS", "_sha256_hex", "_hmac_sha256_hex", "_seen_nonces",
        "_accept_nonce", "_capability_signature_context", "_unique_capability_object",
        "_parse_model_capabilities", "verify_internal_signature",
    }, {"base64": base64, "hashlib": hashlib, "hmac": hmac, "json": json, "re": re,
        "time": time, "Annotated": Annotated, "Header": Header, "HTTPException": HTTPException,
        "status": status, "Request": object, "get_settings": lambda: settings,
        "ReasoningCapability": base.ReasoningCapability, "_REASONING_AUTH_SEAL": base._REASONING_AUTH_SEAL,
        "_AuthenticatedModelContext": base._AuthenticatedModelContext,
        "_CURRENT_AUTHENTICATED_MODEL_CONTEXT": base._CURRENT_AUTHENTICATED_MODEL_CONTEXT})


def signed_arguments(encoded=None, *, extended=True, body=BODY, actor=ACTOR, nonce=NONCE, model=MODEL):
    key = base64.b64encode(KEY.encode()).decode()
    args = dict(x_internal_service=SERVICE, x_internal_timestamp=TIMESTAMP,
                x_internal_nonce=nonce, x_trace_id=TRACE, x_actor_user_id=actor,
                x_model_provider="anthropic", x_model_base_url="https://synthetic.invalid/v1",
                x_model_name=model, x_model_api_key=key, x_model_capabilities=encoded)
    sha = lambda value: hashlib.sha256(value).hexdigest()
    payload = TIMESTAMP + "." + nonce + "." + sha(body)
    payload += "." + sha("|".join(("anthropic", args["x_model_base_url"], model, key)).encode())
    if encoded is not None and extended:
        b64 = lambda value: base64.b64encode(value.encode()).decode()
        canonical = "|".join(("model-capability-v1", b64(SERVICE), actor, b64(TRACE), encoded))
        payload += "." + sha(canonical.encode())
    args["x_internal_signature"] = hmac.new(SECRET.encode(), payload.encode(), hashlib.sha256).hexdigest()
    return args


async def verified(sec, args, body=BODY):
    request = types.SimpleNamespace(body=AsyncMock(return_value=body))
    with patch.object(sec.time, "time", return_value=int(TIMESTAMP) / 1000):
        return await sec.verify_internal_signature(request, **args)


def factory(base, anthropic_adapter=None):
    spy = lambda cfg: types.SimpleNamespace(cfg=cfg)
    module = source_nodes("app/llm/factory.py", {
        "OPENAI_COMPATIBLE_DEFAULT_BASE_URLS", "ANTHROPIC_NAMES", "GEMINI_NAMES",
        "is_anthropic", "is_gemini", "model_endpoint", "build_client",
    }, {"replace": dataclasses.replace, "ProviderConfig": base.ProviderConfig,
        "ReasoningCapability": base.ReasoningCapability, "_REASONING_AUTH_SEAL": base._REASONING_AUTH_SEAL,
        "LLMClient": object, "OpenAILikeClient": spy,
        "_CURRENT_AUTHENTICATED_MODEL_CONTEXT": base._CURRENT_AUTHENTICATED_MODEL_CONTEXT})
    module.__package__ = "synthetic_capability_llm"
    parent = types.ModuleType(module.__package__)
    parent.__path__ = []
    child = types.ModuleType(module.__package__ + ".anthropic_client")
    child.AnthropicClient = anthropic_adapter or spy
    gemini = types.ModuleType(module.__package__ + ".gemini_client")
    gemini.GeminiClient = spy
    return module, {parent.__name__: parent, child.__name__: child, gemini.__name__: gemini}


class TestCapabilityProducer(unittest.TestCase):
    def test_real_model_info_shape_keeps_only_reported_levels_and_binding(self):
        normalized = producer().normalize_reasoning_capability(model_info(low=True, max=True), MODEL, anthropic=True)
        self.assertEqual(normalized["reasoningCapability"],
                         {"model": MODEL, "source": "provider_reported", "supportedReasoningEfforts": ["low", "max"],
                          "unreportedReasoningEfforts": ["xhigh"]})
        self.assertNotIn("xhigh", normalized["supportedReasoningEfforts"])
        self.assertEqual(normalized["reasoningEffortStatus"], "supported")

    def test_boolean_unknown_and_bad_schema_never_expand_sdk_enums(self):
        rows = [model_info(), model_info(), model_info(), model_info()]
        rows[0]["capabilities"]["effort"] = True
        rows[1]["capabilities"]["effort"] = {"supported": False}
        rows[2]["capabilities"]["effort"]["low"]["supported"] = 1
        del rows[3]["capabilities"]["effort"]["high"]
        for row in rows:
            report = producer().normalize_reasoning_capability(row, MODEL, anthropic=True)
            self.assertIsNone(report["reasoningCapability"])
            self.assertIsNone(report["supportedReasoningEfforts"])
        self.assertIsNone(producer().normalize_reasoning_capability(
            {"id": MODEL, "capabilities": None}, MODEL, anthropic=True)["reasoningCapability"])

    def test_explicit_false_optional_xhigh_and_inconsistent_reports(self):
        row = model_info()
        row["capabilities"]["effort"]["supported"] = False
        row["capabilities"]["effort"]["xhigh"] = None
        result = producer().normalize_reasoning_capability(row, MODEL, anthropic=True)
        self.assertEqual(result["supportedReasoningEfforts"], [])
        self.assertEqual(result["reasoningEffortStatus"], "unreported")
        self.assertEqual(result["unreportedReasoningEfforts"], ["xhigh"])
        row["capabilities"]["effort"]["xhigh"] = {"supported": False}
        self.assertEqual(producer().normalize_reasoning_capability(row, MODEL, anthropic=True)["reasoningEffortStatus"], "unsupported")
        row["capabilities"]["effort"]["max"]["supported"] = True
        self.assertIsNone(producer().normalize_reasoning_capability(row, MODEL, anthropic=True)["reasoningCapability"])
        result = producer().normalize_reasoning_capability(model_info(xhigh=True), MODEL, anthropic=True)
        self.assertEqual(result["supportedReasoningEfforts"], ["xhigh"])

    def test_wrong_model_and_other_vendor_have_no_authority(self):
        normalize = producer().normalize_reasoning_capability
        self.assertIsNone(normalize(model_info(max=True), "synthetic-other-model", anthropic=True)["reasoningCapability"])
        self.assertIsNone(normalize(model_info(max=True), MODEL, anthropic=False)["reasoningCapability"])


class TestCapabilityAuthentication(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.base = base_types()
        self.sec = security(self.base)

    async def test_signed_metadata_reaches_runtime_and_factory_without_loss(self):
        ctx = await verified(self.sec, signed_arguments(capability_header()))
        cfg = runtime_types(self.base)._resolve_provider_config(ctx["provider"])
        self.assertTrue(cfg.reasoning_capability._is_authenticated(cfg))
        build, modules = factory(self.base)
        with patch.dict(sys.modules, modules):
            client = build.build_client(cfg)
        cap = client.cfg.reasoning_capability
        self.assertEqual((cap.model, cap.source, cap.supported_reasoning_efforts), (MODEL, "provider_reported", ("low", "max")))
        self.assertTrue(cap._is_authenticated(client.cfg))
        self.assertIsNone(self.base.reasoning_effort_error(client.cfg, "max", capability=cfg.reasoning_capability))
        self.assertEqual(ctx["provider"]["providerId"], 31)
        self.assertEqual(ctx["provider"]["revision"], REVISION)
        self.assertNotIn(KEY, repr(cap))
        self.assertNotIn("_internal_auth_seal", dataclasses.asdict(cap))
        expected = self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get()
        self.assertIs(cap._internal_model_context, expected)
        self.assertEqual((expected.actor_user_id, expected.provider_id, expected.revision, expected.model),
                         (int(ACTOR), 31, REVISION, MODEL))
        self.assertNotIn("_internal_model_context", dataclasses.asdict(cap))
        again = await verified(self.sec, signed_arguments(capability_header(), nonce="synthetic-same-scope"))
        self.assertIsNot(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get(), expected)
        self.assertEqual(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get(), expected)
        self.assertEqual(again["actorUserId"], int(ACTOR))
        self.assertTrue(cfg.reasoning_capability._is_authenticated(cfg))
        with patch.dict(sys.modules, modules):
            same_scope = build.build_client(cfg).cfg
        self.assertIs(same_scope.reasoning_capability._internal_model_context,
                      self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get())
        self.assertEqual(dataclasses.asdict(same_scope.reasoning_capability), dataclasses.asdict(cfg.reasoning_capability))

    async def test_metadata_actor_trace_body_provider_and_revision_tampering_rejected(self):
        original = signed_arguments(capability_header())
        changed = [
            {"x_actor_user_id": "8"}, {"x_trace_id": "synthetic-other-trace"},
            {"x_model_base_url": "https://synthetic-other.invalid/v1"},
            {"x_model_api_key": base64.b64encode(b"synthetic-other-key").decode()},
            {"x_model_capabilities": capability_header(("high",))},
        ]
        meta = json.loads(base64.b64decode(capability_header()))
        meta["providerId"], meta["revision"] = 32, "1" * 64
        changed.append({"x_model_capabilities": base64.b64encode(json.dumps(meta, separators=(",", ":")).encode()).decode()})
        for change in changed:
            with self.subTest(change=change), self.assertRaises(HTTPException) as error:
                await verified(self.sec, {**original, **change})
            self.assertEqual(error.exception.status_code, 403)
            self.assertNotIn(KEY, str(error.exception.detail))
        with self.assertRaises(HTTPException):
            await verified(self.sec, original, BODY + b" ")

    async def test_unsigned_capability_cannot_use_legacy_signature_or_no_provider(self):
        with self.assertRaises(HTTPException) as error:
            await verified(self.sec, signed_arguments(capability_header(), extended=False))
        self.assertEqual(error.exception.status_code, 403)
        args = signed_arguments(capability_header())
        args["x_model_provider"] = None
        with self.assertRaises(HTTPException) as error:
            await verified(self.sec, args)
        self.assertEqual(error.exception.status_code, 403)

    async def test_absent_metadata_preserves_exact_legacy_signature_and_context(self):
        args = signed_arguments()
        ctx = await verified(self.sec, args)
        self.assertEqual(set(ctx["provider"]), {"name", "baseUrl", "model", "apiKey"})
        self.assertEqual(args["x_internal_signature"], "6cecb7517ec2fcfb09ab6fbdb8fe45a29d23bf1c17b93c6a33123d9d78c36415")
        self.assertIsNone(runtime_types(self.base)._resolve_provider_config(ctx["provider"]).reasoning_capability)
        args = signed_arguments()
        with self.assertRaises(HTTPException) as replay:
            await verified(self.sec, args)
        self.assertEqual(replay.exception.status_code, 403)

    async def test_java_python_canonical_vector_and_signed_source(self):
        encoded = capability_header()
        expected = "model-capability-v1|" + base64.b64encode(SERVICE.encode()).decode() + "|" + ACTOR + "|" + base64.b64encode(TRACE.encode()).decode() + "|" + encoded
        self.assertEqual(self.sec._capability_signature_context(SERVICE, ACTOR, TRACE, encoded), expected)
        self.assertEqual(signed_arguments(encoded)["x_internal_signature"], "681190ae8eefe0790689a357afed48b56ebf1fa6d6230b0aaffcf3a32cb6ce41")
        meta = json.loads(base64.b64decode(encoded))
        for changes in ({"model": "synthetic-other-model"}, {"source": "account_model_declaration"},
                        {"supportedReasoningEfforts": ["max", "low"]}, {"supportedReasoningEfforts": [True]},
                        {"supportedReasoningEfforts": ["max", "max"]}, {"apiKey": KEY},
                        {"unreportedReasoningEfforts": ["low"]}, {"unreportedReasoningEfforts": ["xhigh", "xhigh"]}):
            header = base64.b64encode(json.dumps({**meta, **changes}, separators=(",", ":")).encode()).decode()
            with self.assertRaises(HTTPException) as error:
                await verified(self.sec, signed_arguments(header))
            self.assertEqual(error.exception.status_code, 400)
            self.assertEqual(error.exception.detail["message"], "invalid model capability metadata")

    async def test_direct_self_declaration_and_changed_channel_cannot_become_trusted(self):
        ctx = await verified(self.sec, signed_arguments(capability_header()))
        cfg = runtime_types(self.base)._resolve_provider_config(ctx["provider"])
        build, modules = factory(self.base)
        forged = self.base.ReasoningCapability(MODEL, ("max",), "provider_reported")
        class PretendCapability(self.base.ReasoningCapability):
            def _is_authenticated(self, cfg=None):
                return True  # caller override is not production authority
        pretend = PretendCapability(MODEL, ("max",), "provider_reported")
        cases = [dataclasses.replace(cfg, reasoning_capability=pretend),
                 dataclasses.replace(cfg, reasoning_capability=forged),
                 dataclasses.replace(cfg, name="openai"),
                 dataclasses.replace(cfg, model="synthetic-other-model"),
                 dataclasses.replace(cfg, api_key="synthetic-other-key"),
                 dataclasses.replace(cfg, base_url="https://synthetic-other.invalid/v1")]
        with patch.dict(sys.modules, modules):
            for changed in cases:
                client = build.build_client(changed)
                self.assertIsNone(client.cfg.reasoning_capability)
                self.assertEqual(self.base.reasoning_effort_error(client.cfg, "max").code, "REASONING_UNREPORTED")
                self.assertIsNone(self.base.reasoning_effort_error(client.cfg, None))
        with self.assertRaises(ValueError):
            self.base.ReasoningCapability.from_metadata(forged)

    async def test_signed_model_native_max_unsupported_and_overrides_do_not_downgrade(self):
        ctx = await verified(self.sec, signed_arguments(capability_header()))
        cfg = runtime_types(self.base)._resolve_provider_config(ctx["provider"])
        build, modules = factory(self.base, adapter_type(self.base, "anthropic"))
        sdk = FakeSdk("anthropic")
        with patch.dict(sys.modules, {**modules, **sdk.modules()}):
            client = build.build_client(cfg)
            chunks = await collect(client.complete(MESSAGES, tools=[], reasoning_effort="max"))
        self.assertEqual(sdk.calls[0]["output_config"], {"effort": "max"})
        self.assertFalse(any(chunk.kind == "error" for chunk in chunks))
        self.assertIsNone(self.base.reasoning_effort_metadata(cfg, "max", status="completed_unconfirmed")["effective"])
        different = self.base.ReasoningCapability(MODEL, ("high",), "provider_reported")
        self.assertEqual(self.base.reasoning_effort_error(cfg, "max", capability=different).code, "REASONING_REQUEST_CONFLICT")
        self.assertEqual(self.base.reasoning_effort_error(dataclasses.replace(cfg, model="synthetic-other-model"), "max").code, "REASONING_MODEL_MISMATCH")
        empty = await verified(security(self.base), signed_arguments(capability_header(())))
        empty_cfg = runtime_types(self.base)._resolve_provider_config(empty["provider"])
        self.assertEqual(self.base.reasoning_effort_error(empty_cfg, "max").code, "REASONING_UNSUPPORTED")
        meta = json.loads(base64.b64decode(capability_header()))
        meta["unreportedReasoningEfforts"] = ["xhigh"]
        header = base64.b64encode(json.dumps(meta, separators=(",", ":")).encode()).decode()
        partial = await verified(security(self.base), signed_arguments(header))
        partial_cfg = runtime_types(self.base)._resolve_provider_config(partial["provider"])
        self.assertIsNone(self.base.reasoning_effort_error(partial_cfg, "max"))
        self.assertEqual(self.base.reasoning_effort_error(partial_cfg, "xhigh").code, "REASONING_UNREPORTED")
        with patch.dict(sys.modules, modules):
            copied = build.build_client(partial_cfg).cfg
        self.assertEqual(copied.reasoning_capability.unreported_reasoning_efforts, ("xhigh",))
        self.assertEqual(self.base.reasoning_effort_metadata(copied, "xhigh", status="rejected")["source"], "provider_reported")

    async def test_same_four_fields_reject_cross_actor_provider_id_and_revision(self):
        for actor, provider_id, revision in (("8", 31, REVISION), (ACTOR, 32, REVISION), (ACTOR, 31, "1" * 64)):
            with self.subTest(actor=actor, provider_id=provider_id, revision=revision):
                original = await verified(security(self.base), signed_arguments(capability_header()))
                old_cfg = runtime_types(self.base)._resolve_provider_config(original["provider"])
                body = json.dumps({"options": {"reasoningEffort": "max"}, "providerId": provider_id},
                                  separators=(",", ":")).encode()
                current = await verified(security(self.base), signed_arguments(
                    capability_header(provider_id=provider_id, revision=revision), actor=actor,
                    nonce="synthetic-current-scope", body=body), body)
                current_cfg = runtime_types(self.base)._resolve_provider_config(current["provider"])
                fields = lambda cfg: (cfg.name, cfg.base_url, cfg.model, cfg.api_key)
                self.assertEqual(fields(old_cfg), fields(current_cfg))
                self.assertFalse(old_cfg.reasoning_capability._is_authenticated(old_cfg))
                self.assertEqual(self.base.reasoning_effort_error(old_cfg, "max").code, "REASONING_UNREPORTED")
                self.assertIsNone(self.base.reasoning_effort_error(old_cfg, None))
                self.assertTrue(current_cfg.reasoning_capability._is_authenticated(current_cfg))
                self.assertIsNone(self.base.reasoning_effort_error(current_cfg, "max"))
                with self.assertRaises(ValueError):
                    self.base.ReasoningCapability.from_metadata(old_cfg.reasoning_capability)
                build, modules = factory(self.base)
                with patch.dict(sys.modules, modules):
                    self.assertIsNone(build.build_client(old_cfg).cfg.reasoning_capability)

    async def test_missing_forged_or_cleared_expectation_cannot_self_attest_scope(self):
        ctx = await verified(self.sec, signed_arguments(capability_header()))
        cfg = runtime_types(self.base)._resolve_provider_config(ctx["provider"])
        original = cfg.reasoning_capability
        expected = self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get()
        self.assertEqual({f.name for f in dataclasses.fields(expected)},
                         {"actor_user_id", "provider_id", "revision", "model"})
        with self.assertRaises(dataclasses.FrozenInstanceError):
            expected.actor_user_id = 8
        forged_scopes = (None, types.SimpleNamespace(actor_user_id=7, provider_id=31, revision=REVISION, model=MODEL),
                         dataclasses.replace(expected), dataclasses.replace(expected, actor_user_id=8),
                         dataclasses.replace(expected, provider_id=32), dataclasses.replace(expected, revision="1" * 64))
        for scope in forged_scopes:
            forged = dataclasses.replace(original)
            for name in ("_internal_auth_seal", "_internal_provider_binding"):
                object.__setattr__(forged, name, getattr(original, name))
            object.__setattr__(forged, "_internal_model_context", scope)
            changed = dataclasses.replace(cfg, reasoning_capability=forged)
            self.assertFalse(forged._is_authenticated(changed))
            self.assertEqual(self.base.reasoning_effort_error(changed, "max").code, "REASONING_UNREPORTED")
        with self.assertRaises(HTTPException):
            await verified(self.sec, signed_arguments(capability_header(), extended=False, nonce="synthetic-unsigned-scope"))
        self.assertIsNone(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get())
        self.assertFalse(original._is_authenticated(cfg))
        legacy = await verified(self.sec, signed_arguments(nonce="synthetic-legacy-scope"))
        self.assertEqual(set(legacy["provider"]), {"name", "baseUrl", "model", "apiKey"})
        self.assertIsNone(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get())
        build, modules = factory(self.base)
        with patch.dict(sys.modules, modules):
            self.assertIsNone(build.build_client(cfg).cfg.reasoning_capability)
        self.assertIsNone(self.base.reasoning_effort_error(cfg, None))

    async def test_authenticated_expectation_is_task_local_not_latest_scope(self):
        ctx = await verified(self.sec, signed_arguments(capability_header()))
        cfg = runtime_types(self.base)._resolve_provider_config(ctx["provider"])
        parent = self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get()
        build, modules = factory(self.base)

        async def other_actor():
            current = await verified(security(self.base), signed_arguments(
                capability_header(), actor="8", nonce="synthetic-other-task"))
            other_cfg = runtime_types(self.base)._resolve_provider_config(current["provider"])
            self.assertEqual(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get().actor_user_id, 8)
            self.assertFalse(cfg.reasoning_capability._is_authenticated(cfg))
            self.assertIsNone(self.base.reasoning_effort_error(other_cfg, "max"))
            with patch.dict(sys.modules, modules):
                self.assertIsNone(build.build_client(cfg).cfg.reasoning_capability)

        await asyncio.create_task(other_actor())
        self.assertIs(self.base._CURRENT_AUTHENTICATED_MODEL_CONTEXT.get(), parent)
        self.assertTrue(cfg.reasoning_capability._is_authenticated(cfg))
        with patch.dict(sys.modules, modules):
            copied = build.build_client(cfg).cfg
        self.assertTrue(copied.reasoning_capability._is_authenticated(copied))
        self.assertEqual(dataclasses.asdict(copied.reasoning_capability), dataclasses.asdict(cfg.reasoning_capability))

