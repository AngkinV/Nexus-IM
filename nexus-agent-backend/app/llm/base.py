"""Common types for the LLM abstraction layer."""
from __future__ import annotations

import abc
import asyncio
import dataclasses
import ipaddress
import math
import socket
from contextvars import ContextVar
import time
from collections.abc import Mapping
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime

import httpx
import httpx2

from ..config import get_settings
from typing import Any, AsyncIterator, Awaitable, Callable, Literal


@dataclasses.dataclass
class ProviderConfig:
    """Per-request provider configuration injected by the Java gateway."""
    name: str
    base_url: str | None
    model: str | None
    api_key: str | None
    reasoning_capability: ReasoningCapability | None = None


# Lexical request values, NOT a model capability catalogue.
REASONING_EFFORTS = ("none", "minimal", "low", "medium", "high", "xhigh", "max")
# In-process provenance, never a JSON field, constructor argument or checkpoint value.
_REASONING_AUTH_SEAL = object()


@dataclasses.dataclass(frozen=True, repr=False)
class _AuthenticatedModelContext:
    """Private identity expectation; attested only after the existing internal HMAC."""
    actor_user_id: int
    provider_id: int
    revision: str
    model: str


# Request/task local, not a cache or a process-global "latest scope".
_CURRENT_AUTHENTICATED_MODEL_CONTEXT: ContextVar[_AuthenticatedModelContext | None] = ContextVar(
    "nexus_authenticated_model_context", default=None)


@dataclasses.dataclass(frozen=True)
class ReasoningCapability:
    """Trusted model-bound declaration; never read from user request options."""
    model: str
    supported_reasoning_efforts: tuple[str, ...] | None = None
    source: str = "not_reported"
    # Missing optional vendor levels are unknown, not implicitly false.
    unreported_reasoning_efforts: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        if (type(self.model) is not str or not self.model.strip() or len(self.model) > 512
                or any(ord(c) < 32 for c in self.model)):
            raise ValueError("Invalid reasoning capability declaration")
        efforts = self.supported_reasoning_efforts
        if self.source == "not_reported":
            valid = efforts is None
        elif self.source in ("provider_reported", "account_model_declaration"):
            valid = (type(efforts) is tuple
                     and all(type(e) is str and e in REASONING_EFFORTS for e in efforts)
                     and len(set(efforts)) == len(efforts))
        else:
            valid = False
        unknown = self.unreported_reasoning_efforts
        valid = (valid and type(unknown) is tuple
                 and all(type(e) is str and e in REASONING_EFFORTS for e in unknown)
                 and len(set(unknown)) == len(unknown)
                 and not set(unknown).intersection(efforts or ())
                 and (self.source != "not_reported" or not unknown))
        if not valid:
            raise ValueError("Invalid reasoning capability declaration")

    def _is_authenticated(self, cfg: ProviderConfig | None = None) -> bool:
        expected = _CURRENT_AUTHENTICATED_MODEL_CONTEXT.get()
        origin = getattr(self, "_internal_model_context", None)
        if (getattr(self, "_internal_auth_seal", None) is not _REASONING_AUTH_SEAL
                or type(expected) is not _AuthenticatedModelContext or type(origin) is not _AuthenticatedModelContext
                or getattr(expected, "_internal_auth_seal", None) is not _REASONING_AUTH_SEAL
                or getattr(origin, "_internal_auth_seal", None) is not _REASONING_AUTH_SEAL
                or origin != expected or self.model != expected.model):
            return False
        return cfg is None or (cfg.model == expected.model
            and getattr(self, "_internal_provider_binding", None) == (
                cfg.name, cfg.base_url, cfg.model, cfg.api_key))

    @classmethod
    def from_metadata(cls, value: dict[str, Any] | ReasoningCapability | None) -> ReasoningCapability | None:
        # Only security's verified in-process object can cross this typed seam.
        # A plain dict claiming provider_reported is still an untrusted declaration.
        if type(value) is cls:
            if value._is_authenticated():
                return value
            raise ValueError("Invalid reasoning capability declaration")
        if value is None:
            return None
        if type(value) is not dict or set(value) - {"model", "supportedReasoningEfforts", "source", "unreportedReasoningEfforts"}:
            raise ValueError("Invalid reasoning capability declaration")
        efforts = value.get("supportedReasoningEfforts")
        if efforts is not None and type(efforts) is not list:
            raise ValueError("Invalid reasoning capability declaration")
        unknown = value.get("unreportedReasoningEfforts", [])
        if type(unknown) is not list:
            raise ValueError("Invalid reasoning capability declaration")
        return cls(model=value.get("model"), source=value.get("source", "not_reported"),
                   supported_reasoning_efforts=None if efforts is None else tuple(efforts),
                   unreported_reasoning_efforts=tuple(unknown))


def reasoning_effort_error(
    cfg: ProviderConfig | None, effort: str | None, *,
    capability: ReasoningCapability | None = None,
    native_efforts: tuple[str, ...] | None = None,
) -> LLMError | None:
    """Reject before dispatch. No name inference, fallback, or max/xhigh alias."""
    if effort is None:
        return None
    if type(effort) is not str or effort not in REASONING_EFFORTS:
        return LLMError("REASONING_INVALID", "Invalid reasoningEffort")
    if native_efforts is not None and effort not in native_efforts:
        return LLMError("REASONING_PROTOCOL_UNSUPPORTED", "This adapter has no verified native field for the requested reasoning effort")
    declared = cfg.reasoning_capability if cfg else None
    if ((declared is not None and type(declared) is not ReasoningCapability)
            or (capability is not None and type(capability) is not ReasoningCapability)):
        return LLMError("REASONING_CAPABILITY_INVALID", "Invalid reasoning capability declaration")
    if capability is not None and capability != declared:
        return LLMError("REASONING_REQUEST_CONFLICT", "A model caller changed the requested reasoning declaration")
    if declared is None or declared.source == "not_reported":
        return LLMError("REASONING_UNREPORTED", "The selected account model has not reported reasoning effort support")
    if cfg is None or declared.model != cfg.model:
        return LLMError("REASONING_MODEL_MISMATCH", "Reasoning capability belongs to a different model; obtain a current declaration")
    if not declared._is_authenticated(cfg):
        return LLMError("REASONING_UNREPORTED", "The selected account model has not reported reasoning effort support")
    if effort in declared.unreported_reasoning_efforts:
        return LLMError("REASONING_UNREPORTED", "The selected account model has not reported the requested reasoning effort level")
    if effort not in declared.supported_reasoning_efforts:
        return LLMError("REASONING_UNSUPPORTED", "The selected account model does not support the requested reasoning effort")
    return None


def reasoning_effort_metadata(cfg: ProviderConfig | None, effort: str | None, *, status: str) -> dict[str, Any]:
    declared = cfg.reasoning_capability if cfg else None
    valid = type(declared) is ReasoningCapability and declared._is_authenticated()
    current = valid and cfg is not None and declared.model == cfg.model and declared._is_authenticated(cfg)
    return {
        "requested": effort if type(effort) is str and effort in REASONING_EFFORTS else None,
        # SDK acceptance / a clean stream is not provider confirmation of an effective effort.
        "effective": None,
        "status": status if effort is not None else "not_requested",
        "source": declared.source if valid else "not_reported",
        "supportedReasoningEfforts": (list(declared.supported_reasoning_efforts)
                                     if current and declared.supported_reasoning_efforts is not None else None),
        "unreportedReasoningEfforts": list(declared.unreported_reasoning_efforts) if current else None,
    }


def controlled_reasoning_error(error: LLMError) -> LLMError:
    """Effort failures expose a controlled summary, never an SDK exception/body/header."""
    allowed = {"AUTH", "PERMISSION", "MODEL_NOT_FOUND", "RATE_LIMIT", "CONTEXT_LENGTH", "BAD_REQUEST",
               "TIMEOUT", "NETWORK", "UPSTREAM", "INCOMPLETE", "BAD_TOOL_CALL", "DEPENDENCY", "UNKNOWN",
               "CONFIG", "UNSUPPORTED", "OUTPUT_LIMIT", "CONTENT_FILTER", "EMPTY_RESPONSE"}
    return LLMError(
        code=error.code if error.code in allowed else "UPSTREAM",
        summary="Model reasoning effort request failed; no fallback was attempted",
        http_status=error.http_status if type(error.http_status) is int and 100 <= error.http_status <= 599 else None,
        upstream_code=None,
        retry_after_seconds=(error.retry_after_seconds if type(error.retry_after_seconds) is int
                             and error.retry_after_seconds >= 0 else None),
    )


@dataclasses.dataclass
class LLMUsage:
    input_tokens: int | None = None
    output_tokens: int | None = None
    total_tokens: int | None = None


@dataclasses.dataclass
class LLMToolCall:
    """A normalized tool invocation requested by the model."""
    id: str
    name: str
    arguments: dict[str, Any]
    # Opaque provider token that must be sent back with this call (Gemini thought signature).
    signature: str | None = None


@dataclasses.dataclass
class LLMError:
    """Why a model call failed, in terms a caller can act on.

    code, from a model call:
          AUTH | PERMISSION | MODEL_NOT_FOUND | RATE_LIMIT | CONTEXT_LENGTH |
          BAD_REQUEST | TIMEOUT | NETWORK | UPSTREAM | INCOMPLETE | BAD_TOOL_CALL |
          DEPENDENCY | UNKNOWN
    and additionally from the model API (catalog, test, complete):
          NOT_FOUND (the endpoint itself answered 404) | INVALID_RESPONSE | CONFIG |
          UNSUPPORTED | OUTPUT_LIMIT | CONTENT_FILTER | EMPTY_RESPONSE
    """
    code: str
    summary: str
    http_status: int | None = None
    upstream_code: str | None = None
    retry_after_seconds: int | None = None

    def as_payload(self) -> dict[str, Any]:
        return {
            "reason": self.code,
            "httpStatus": self.http_status,
            "upstreamCode": self.upstream_code,
            "retryAfterSeconds": self.retry_after_seconds,
        }


@dataclasses.dataclass
class LLMChunk:
    """One streaming event produced by an LLM client.

    Discriminator is `kind`:
      - "text"      : text is a partial assistant answer (delta)
      - "reasoning" : text is the model's own thinking, shown but never part of the answer
      - "tool_call" : tool_call holds a complete, parsed call
      - "usage"     : usage holds prompt/completion tokens
      - "error"     : text is the failure summary and error its classification;
                      display-only, never memory
      - "finish"    : always last; finish_reason is "stop" / "tool_calls" /
                      "length" / "content_filter" / "timeout" / "error"
    """
    kind: str
    text: str | None = None
    tool_call: LLMToolCall | None = None
    usage: LLMUsage | None = None
    finish_reason: str | None = None
    error: LLMError | None = None


def error_chunks(error: LLMError) -> list[LLMChunk]:
    return [
        LLMChunk(kind="error", text=error.summary, error=error),
        LLMChunk(kind="finish", finish_reason="timeout" if error.code == "TIMEOUT" else "error"),
    ]


_SUMMARY_LIMIT = 300
CONTEXT_HINTS = ("context length", "context_length", "context window", "maximum context", "too many tokens")


def _upstream_code(exc: BaseException) -> str | None:
    for attr in ("code", "status"):  # openai: code; google-genai: status
        value = getattr(exc, attr, None)
        if isinstance(value, str) and value:
            return value
    body = getattr(exc, "body", None)
    if isinstance(body, dict):
        detail = body["error"] if isinstance(body.get("error"), dict) else body
        for key in ("code", "type"):
            value = detail.get(key)
            if isinstance(value, str) and value:
                return value
    return None


def retry_after(value: str | None) -> int | None:
    if not value:
        return None
    try:
        return max(0, math.ceil(float(value)))
    except (ValueError, OverflowError):
        try:
            return max(0, math.ceil((parsedate_to_datetime(value) - datetime.now(timezone.utc)).total_seconds()))
        except (TypeError, ValueError, OverflowError):
            return None


def _retry_after(exc: BaseException) -> int | None:
    headers = getattr(getattr(exc, "response", None), "headers", None)
    return retry_after(headers.get("retry-after") if headers is not None else None)


def classify_error(exc: BaseException, cfg: ProviderConfig) -> LLMError:
    """Map any provider SDK exception onto one LLMError."""
    status = getattr(exc, "status_code", None)  # openai / anthropic
    if not isinstance(status, int):
        code = getattr(exc, "code", None)  # google-genai puts the HTTP status here
        status = code if isinstance(code, int) else None

    summary = str(exc) or type(exc).__name__
    if cfg.api_key:
        summary = summary.replace(cfg.api_key, "***")
    lowered = summary.lower()
    kind = type(exc).__name__.lower()

    if status == 401:
        code = "AUTH"
    elif status == 403:
        code = "PERMISSION"
    elif status == 404:
        code = "MODEL_NOT_FOUND"
    elif status == 429:
        code = "RATE_LIMIT"
    elif status in (408, 504):
        code = "TIMEOUT"
    elif status in (400, 413, 422):
        code = "CONTEXT_LENGTH" if any(hint in lowered for hint in CONTEXT_HINTS) else "BAD_REQUEST"
    elif status is not None and status >= 500:
        code = "UPSTREAM"
    elif isinstance(exc, TimeoutError) or "timeout" in kind:
        code = "TIMEOUT"
    elif "connect" in kind:
        code = "NETWORK"
    else:
        code = "UNKNOWN"

    return LLMError(
        code=code,
        summary=summary[:_SUMMARY_LIMIT],
        http_status=status,
        upstream_code=_upstream_code(exc),
        retry_after_seconds=_retry_after(exc),
    )


class UnsafeEndpoint(ValueError):
    pass


class _PinnedDestination:
    async def handle_async_request(self, request):
        url = request.url
        if url.scheme not in ('http', 'https') or not url.host or url.userinfo or '%' in url.host:
            raise UnsafeEndpoint('Invalid provider endpoint')
        addresses = await asyncio.get_running_loop().getaddrinfo(url.host, url.port or (443 if url.scheme == 'https' else 80),
                                                                 type=socket.SOCK_STREAM)
        allow_private = get_settings().model_endpoint_allow_private_network
        for _, _, _, _, addr in addresses:
            ip = ipaddress.ip_address(addr[0])
            ip = getattr(ip, 'ipv4_mapped', None) or ip
            if (ip.is_unspecified or ip.is_link_local or ip.is_multicast or (ip.is_reserved and not ip.is_loopback)
                    or str(ip) in ('100.100.100.200', 'fd00:ec2::254') or (not allow_private and not ip.is_global)):
                raise UnsafeEndpoint('Provider endpoint resolves to a disallowed network')
        addresses.sort(key=lambda address: address[0] != socket.AF_INET)
        # Use the checked IP for the actual connection; Host and TLS certificate validation retain the original hostname.
        pinned = type(request)(request.method, url.copy_with(host=addresses[0][4][0]), headers=request.headers,
                               stream=request.stream, extensions={**request.extensions, 'sni_hostname': url.raw_host.decode('ascii')})
        return await super().handle_async_request(pinned)


class ModelTransport(_PinnedDestination, httpx.AsyncHTTPTransport):
    pass


class AnthropicTransport(_PinnedDestination, httpx2.AsyncHTTPTransport):
    pass


@dataclasses.dataclass(frozen=True)
class ProviderModelAck:
    provider: str
    outcome: Literal["accepted", "rejected"]
    observed_at_ms: int
    request_id: str | None
    http_status: int | None
    response_observation: Literal["http_response", "sdk_protocol"] | None = None


@dataclasses.dataclass(frozen=True)
class ProviderModelClosure:
    stream_closed: bool | None
    connection_closed: bool | None
    cleanup_failed: bool


def _model_response_metadata(response: object | None) -> tuple[str | None, int | None]:
    http_status = getattr(response, "status_code", None)
    if type(http_status) is not int or not 100 <= http_status <= 599:
        http_status = None
    request_id = None
    headers = getattr(response, "headers", None)
    if isinstance(headers, Mapping):
        for name, value in headers.items():
            if (isinstance(name, str) and name.lower() in {"x-request-id", "request-id", "x-goog-request-id"}
                    and isinstance(value, str) and 0 < len(value) <= 256):
                request_id = value
                break
    return request_id, http_status


def model_ack(provider: str, response: object | None, *, accepted: bool) -> ProviderModelAck | None:
    if not isinstance(response, (httpx.Response, httpx2.Response)):
        return None
    request_id, http_status = _model_response_metadata(response)
    if http_status is None or http_status < 200 or (not accepted and http_status < 300):
        return None
    return ProviderModelAck(provider, "accepted" if http_status < 300 else "rejected",
                            int(time.time() * 1000), request_id, http_status, "http_response")


def model_protocol_ack(provider: str, event: object, *, protocol: Literal["openai", "anthropic", "gemini"]) -> ProviderModelAck | None:
    if event is None or isinstance(event, Mapping):
        return None
    observed = False
    response = getattr(event, "response", None)
    if protocol == "openai":
        usage = getattr(event, "usage", None)
        observed = any(type(value) is int and value >= 0 for value in
            (getattr(usage, name, None) for name in ("prompt_tokens", "completion_tokens", "total_tokens")))
        choices = getattr(event, "choices", None)
        if isinstance(choices, list):
            for choice in choices:
                if type(getattr(choice, "index", None)) is not int or choice.index < 0:
                    continue
                delta = getattr(choice, "delta", None)
                if ((getattr(event, "object", None) == "chat.completion.chunk"
                        and getattr(delta, "role", None) == "assistant") or any(isinstance(value, str) and value for value in
                        (getattr(delta, name, None) for name in ("content", "reasoning_content")))):
                    observed = True
                calls = getattr(delta, "tool_calls", None)
                if isinstance(calls, list):
                    for call in calls:
                        function = getattr(call, "function", None)
                        if (type(getattr(call, "index", None)) is int and call.index >= 0
                                and any(isinstance(value, str) and value for value in
                                    (getattr(function, name, None) for name in ("name", "arguments")))):
                            observed = True
    if protocol == "anthropic":
        kind = getattr(event, "type", None)
        if kind == "message_start":
            message = getattr(event, "message", None)
            usage = getattr(message, "usage", None)
            observed = (getattr(message, "type", None) == "message" and getattr(message, "role", None) == "assistant") or any(type(value) is int and value >= 0 for value in
                (getattr(usage, name, None) for name in ("input_tokens", "output_tokens")))
        if kind == "content_block_start":
            block = getattr(event, "content_block", None)
            observed = any(getattr(block, "type", None) == block_type and isinstance(value, str) and value
                for block_type, value in (("text", getattr(block, "text", None)),
                    ("thinking", getattr(block, "thinking", None)), ("tool_use", getattr(block, "name", None))))
        if kind == "content_block_delta":
            delta = getattr(event, "delta", None)
            observed = any(getattr(delta, "type", None) == delta_type and isinstance(value, str) and value
                for delta_type, value in (("text_delta", getattr(delta, "text", None)),
                    ("thinking_delta", getattr(delta, "thinking", None)), ("input_json_delta", getattr(delta, "partial_json", None))))
        if kind == "message_delta":
            usage = getattr(event, "usage", None)
            observed = type(getattr(usage, "output_tokens", None)) is int and usage.output_tokens >= 0
    if protocol == "gemini":
        response = getattr(event, "sdk_http_response", None)
        usage = getattr(event, "usage_metadata", None)
        observed = any(type(value) is int and value >= 0 for value in
            (getattr(usage, name, None) for name in ("prompt_token_count", "candidates_token_count", "total_token_count")))
        candidates = getattr(event, "candidates", None)
        if isinstance(candidates, list):
            for candidate in candidates:
                parts = getattr(getattr(candidate, "content", None), "parts", None)
                if isinstance(parts, list):
                    for part in parts:
                        text = getattr(part, "text", None)
                        name = getattr(getattr(part, "function_call", None), "name", None)
                        if (isinstance(text, str) and text) or (isinstance(name, str) and name):
                            observed = True
        feedback = getattr(event, "prompt_feedback", None)
        reason = getattr(feedback, "block_reason", None)
        reason = getattr(reason, "name", reason)
        if isinstance(reason, str) and reason and reason not in {"BLOCKED_REASON_UNSPECIFIED", "BLOCK_REASON_UNSPECIFIED", "UNSPECIFIED"}:
            observed = True
    if not observed:
        return None
    request_id, http_status = _model_response_metadata(response)
    if http_status is not None and not 200 <= http_status < 300:
        return None
    return ProviderModelAck(provider, "accepted", int(time.time() * 1000), request_id, http_status, "sdk_protocol")


async def close_model_transport(
    stream_close: Callable[[], Awaitable[None]] | None,
    connection_close: Callable[[], Awaitable[None]],
    on_close: Callable[[ProviderModelClosure], Awaitable[None]] | None,
    *, preserve_error: bool, final_close: Callable[[], None] | None = None,
) -> None:
    stream_closed = None
    connection_closed = None
    failure = None
    if stream_close is not None:
        try:
            await stream_close()
            stream_closed = True
        except BaseException as exc:
            failure = exc
    try:
        await connection_close()
        connection_closed = True
    except BaseException as exc:
        if failure is None or isinstance(exc, asyncio.CancelledError):
            failure = exc
    if final_close is not None:
        try:
            final_close()
        except BaseException as exc:
            connection_closed = None
            if failure is None or isinstance(exc, asyncio.CancelledError):
                failure = exc
    if on_close is not None:
        try:
            await on_close(ProviderModelClosure(stream_closed, connection_closed, failure is not None))
        except BaseException as exc:
            if not preserve_error and (failure is None or isinstance(exc, asyncio.CancelledError)):
                raise
    if failure is not None and not preserve_error:
        raise failure


class LLMClient(abc.ABC):
    """Abstract base for all LLM adapters."""

    # True for an adapter that awaits `on_dispatch` immediately before its request leaves.
    signals_dispatch = False
    signals_model_lifecycle = False

    def __init__(self, cfg: ProviderConfig) -> None:
        self.cfg = cfg

    @abc.abstractmethod
    async def complete(
        self,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None,
        *,
        tool_choice: str | None = None,
        temperature: float = 0.2,
        max_tokens: int | None = None,
        reasoning_effort: str | None = None,
        reasoning_capability: ReasoningCapability | None = None,
        timeout_sec: int = 30,
        on_dispatch: Callable[[], Awaitable[None]] | None = None,
        on_provider_ack: Callable[[ProviderModelAck], Awaitable[None]] | None = None,
        on_transport_close: Callable[[ProviderModelClosure], Awaitable[None]] | None = None,
    ) -> AsyncIterator[LLMChunk]:
        """Stream one model turn.

        Text and reasoning are yielded as they arrive. Tool calls are yielded
        only once complete and only when the turn ended cleanly. The request is
        attempted exactly once — no SDK-level retries — and the provider
        connection is released when the generator finishes or is closed.
        `timeout_sec` is an idle timeout: the longest silence allowed before the
        first byte and between chunks.
        `on_dispatch` is awaited once, after the request is built and before it is
        sent. If it raises, nothing is sent and the exception reaches the caller.
        """
        if False:  # pragma: no cover - mark as async generator
            yield LLMChunk(kind="text", text="")
