"""HMAC signature verification for Java -> Python internal calls.

Header contract (see Java 网关与 Python Agent 接口契约.md §3.2):
  X-Internal-Service:   nexus-chat-backend
  X-Internal-Timestamp: <ms>
  X-Internal-Nonce:     <uuid>
  X-Internal-Signature: HMAC-SHA256(secret, timestamp + "." + nonce + "." + sha256(body)
                                            + (if provider headers present)
                                              "." + sha256(provider|baseUrl|model|apiKeyB64))
  With X-Model-Capabilities only, append "." + sha256(v1 canonical of caller,
  actor, trace and the exact base64 metadata header); legacy absence is unchanged.
  X-Model-Capabilities: <optional, server-produced model-bound metadata; never unsigned>
  X-Trace-Id:           <trace>
  X-Actor-User-Id:      <userId>
  X-Model-Provider:     <optional, e.g. "openai" / "deepseek-1">
  X-Model-Base-URL:     <optional, OpenAI-compatible base URL>
  X-Model-Name:         <optional, model id>
  X-Model-Api-Key:      <optional, base64-encoded plaintext key>
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import re
import time
from typing import Annotated

from fastapi import Header, HTTPException, Request, status

from .config import get_settings
from .llm.base import (
    ReasoningCapability, _REASONING_AUTH_SEAL, _AuthenticatedModelContext,
    _CURRENT_AUTHENTICATED_MODEL_CONTEXT,
)


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _hmac_sha256_hex(secret: str, content: str) -> str:
    return hmac.new(secret.encode("utf-8"), content.encode("utf-8"), hashlib.sha256).hexdigest()


# Nonces already accepted, mapped to their expiry (ms). A valid signature alone
# is replayable within the timestamp skew window, so each nonce may be used
# once. Entries are only recorded AFTER signature verification passes —
# unauthenticated traffic cannot grow the cache. Single-process by design
# (uvicorn runs one worker); a multi-worker deployment must move this to Redis.
_seen_nonces: dict[str, int] = {}


def _accept_nonce(nonce: str, now_ms: int, window_ms: int) -> bool:
    """Record the nonce; return False if it was already seen within the window."""
    expired = [n for n, expiry in _seen_nonces.items() if expiry <= now_ms]
    for n in expired:
        del _seen_nonces[n]
    if nonce in _seen_nonces:
        return False
    _seen_nonces[nonce] = now_ms + window_ms
    return True


_CAPABILITY_LEVELS = ("low", "medium", "high", "xhigh", "max")


def _capability_signature_context(service: str, actor: str, trace: str, encoded: str) -> str:
    """Identical Java/Python v1 canonical; body and four provider fields remain bound."""
    b64 = lambda value: base64.b64encode(value.encode("utf-8")).decode("ascii")
    return "|".join(("model-capability-v1", b64(service), actor, b64(trace), encoded))


def _unique_capability_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Invalid model capability metadata")
        result[key] = value
    return result


def _parse_model_capabilities(encoded: str, provider: str, model: str):
    try:
        if type(encoded) is not str or not 1 <= len(encoded) <= 4096:
            raise ValueError()
        raw = base64.b64decode(encoded, validate=True)
        if base64.b64encode(raw).decode("ascii") != encoded:
            raise ValueError()
        meta = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique_capability_object)
        fields = {"providerId", "revision", "model", "source", "supportedReasoningEfforts"}
        if (type(meta) is not dict or set(meta) not in (fields, fields | {"unreportedReasoningEfforts"})
                or type(meta["providerId"]) is not int or not 0 < meta["providerId"] <= 2**63 - 1
                or type(meta["revision"]) is not str or not re.fullmatch(r"[0-9a-f]{64}", meta["revision"])
                or meta["model"] != model or meta["source"] != "provider_reported"
                or provider not in ("anthropic", "claude")):
            raise ValueError()
        levels = meta["supportedReasoningEfforts"]
        if (type(levels) is not list or any(type(e) is not str or e not in _CAPABILITY_LEVELS for e in levels)
                or levels != [e for e in _CAPABILITY_LEVELS if e in levels]):
            raise ValueError()
        unknown = meta.get("unreportedReasoningEfforts", [])
        if (type(unknown) is not list or unknown not in ([], ["xhigh"])
                or any(level in levels for level in unknown)):
            raise ValueError()
        capability = ReasoningCapability.from_metadata({key: meta[key] for key in (
            "model", "source", "supportedReasoningEfforts", "unreportedReasoningEfforts") if key in meta})
        return capability, meta
    except (ValueError, TypeError, UnicodeError, RecursionError):
        raise HTTPException(status.HTTP_400_BAD_REQUEST, detail={
            "code": "AGENT_PARAM_40001", "message": "invalid model capability metadata"}) from None


async def verify_internal_signature(
    request: Request,
    x_internal_service: str = Header(..., alias="X-Internal-Service"),
    x_internal_timestamp: str = Header(..., alias="X-Internal-Timestamp"),
    x_internal_nonce: str = Header(..., alias="X-Internal-Nonce"),
    x_internal_signature: str = Header(..., alias="X-Internal-Signature"),
    x_trace_id: str = Header(..., alias="X-Trace-Id"),
    x_actor_user_id: str = Header(..., alias="X-Actor-User-Id"),
    x_model_provider: str | None = Header(None, alias="X-Model-Provider"),
    x_model_base_url: str | None = Header(None, alias="X-Model-Base-URL"),
    x_model_name: str | None = Header(None, alias="X-Model-Name"),
    x_model_api_key: str | None = Header(None, alias="X-Model-Api-Key"),
    x_model_capabilities: Annotated[str | None, Header(alias="X-Model-Capabilities")] = None,
) -> dict:
    # Failed, legacy or repeated verification cannot inherit a previous request's expectation.
    _CURRENT_AUTHENTICATED_MODEL_CONTEXT.set(None)
    settings = get_settings()

    if x_internal_service != settings.expected_caller:
        raise HTTPException(status.HTTP_403_FORBIDDEN, detail={"code": "AGENT_AUTHZ_40301", "message": "invalid caller"})

    try:
        ts_ms = int(x_internal_timestamp)
    except ValueError as exc:
        raise HTTPException(status.HTTP_400_BAD_REQUEST, detail={"code": "AGENT_PARAM_40001", "message": "bad timestamp"}) from exc

    now_ms = int(time.time() * 1000)
    if abs(now_ms - ts_ms) > settings.nonce_skew_ms:
        raise HTTPException(status.HTTP_403_FORBIDDEN, detail={"code": "AGENT_AUTHZ_40301", "message": "stale timestamp"})

    body = await request.body()
    body_hash = _sha256_hex(body)
    sig_input = f"{x_internal_timestamp}.{x_internal_nonce}.{body_hash}"

    provider_present = x_model_provider is not None
    if provider_present:
        provider_blob = "|".join([
            x_model_provider or "",
            x_model_base_url or "",
            x_model_name or "",
            x_model_api_key or "",
        ])
        sig_input = sig_input + "." + _sha256_hex(provider_blob.encode("utf-8"))

    capability = capability_meta = None
    if x_model_capabilities is not None:
        if not provider_present:
            raise HTTPException(status.HTTP_403_FORBIDDEN, detail={
                "code": "AGENT_AUTHZ_40301", "message": "model capability requires a signed provider"})
        try:
            actor = int(x_actor_user_id)
            if (not 0 < actor <= 2**63 - 1 or str(actor) != x_actor_user_id
                    or not x_trace_id.strip() or len(x_trace_id) > 512 or any(ord(c) < 32 for c in x_trace_id)):
                raise ValueError()
        except (ValueError, TypeError):
            raise HTTPException(status.HTTP_400_BAD_REQUEST, detail={
                "code": "AGENT_PARAM_40001", "message": "invalid model capability context"}) from None
        capability, capability_meta = _parse_model_capabilities(
            x_model_capabilities, x_model_provider, x_model_name)
        sig_input += "." + _sha256_hex(_capability_signature_context(
            x_internal_service, x_actor_user_id, x_trace_id, x_model_capabilities).encode("utf-8"))

    expected = _hmac_sha256_hex(settings.internal_signing_secret, sig_input)
    if not hmac.compare_digest(expected, x_internal_signature):
        raise HTTPException(status.HTTP_403_FORBIDDEN, detail={"code": "AGENT_AUTHZ_40301", "message": "bad signature"})

    if not _accept_nonce(x_internal_nonce, now_ms, settings.nonce_skew_ms):
        raise HTTPException(status.HTTP_403_FORBIDDEN, detail={"code": "AGENT_AUTHZ_40301", "message": "replayed nonce"})

    api_key_plain: str | None = None
    if x_model_api_key:
        try:
            api_key_plain = base64.b64decode(x_model_api_key).decode("utf-8")
        except Exception:
            raise HTTPException(status.HTTP_400_BAD_REQUEST, detail={"code": "AGENT_PARAM_40001", "message": "bad X-Model-Api-Key encoding"})

    provider_ctx = None
    if provider_present:
        provider_ctx = {
            "name": x_model_provider,
            "baseUrl": x_model_base_url or None,
            "model": x_model_name or None,
            "apiKey": api_key_plain,
        }
        if capability is not None:
            # These identities come only from the already verified signed context/metadata.
            context = _AuthenticatedModelContext(
                actor_user_id=int(x_actor_user_id), provider_id=capability_meta["providerId"],
                revision=capability_meta["revision"], model=capability.model)
            object.__setattr__(context, "_internal_auth_seal", _REASONING_AUTH_SEAL)
            # Private provenance/binding is not serialized, logged or checkpointed.
            object.__setattr__(capability, "_internal_auth_seal", _REASONING_AUTH_SEAL)
            object.__setattr__(capability, "_internal_provider_binding", (
                x_model_provider, x_model_base_url or None, x_model_name or None, api_key_plain))
            object.__setattr__(capability, "_internal_model_context", context)
            _CURRENT_AUTHENTICATED_MODEL_CONTEXT.set(context)
            provider_ctx["reasoningCapability"] = capability
            provider_ctx["providerId"] = capability_meta["providerId"]
            provider_ctx["revision"] = capability_meta["revision"]

    return {
        "traceId": x_trace_id,
        "actorUserId": int(x_actor_user_id),
        "provider": provider_ctx,
    }

