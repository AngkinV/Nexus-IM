"""OpenAI-compatible adapter — covers OpenAI, DeepSeek, Moonshot, Zhipu (compat
mode), Tongyi (compat mode), Together, Groq, Ollama, and any other provider that
exposes the OpenAI Chat Completions interface.
"""
from __future__ import annotations

import asyncio
import json
import logging
import sys
from typing import Any, AsyncIterator

import httpx

from .base import LLMChunk, LLMClient, LLMError, LLMToolCall, LLMUsage, ModelTransport, classify_error, close_model_transport, error_chunks, model_ack, model_protocol_ack
from .base import ReasoningCapability, controlled_reasoning_error, reasoning_effort_error

log = logging.getLogger(__name__)

_FINISH = {"stop": "stop", "tool_calls": "tool_calls", "function_call": "tool_calls",
           "length": "length", "content_filter": "content_filter"}


class OpenAILikeClient(LLMClient):
    signals_dispatch = True
    # Verified SDK protocol values only; this is NOT the selected account model's capability list.
    native_reasoning_efforts = ("minimal", "low", "medium", "high")
    signals_model_lifecycle = True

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
        on_dispatch=None,
        on_provider_ack=None,
        on_transport_close=None,
    ) -> AsyncIterator[LLMChunk]:
        problem = reasoning_effort_error(self.cfg, reasoning_effort, capability=reasoning_capability,
                                         native_efforts=self.native_reasoning_efforts)
        if problem is not None:
            for chunk in error_chunks(problem):
                yield chunk
            return
        try:
            from openai import AsyncOpenAI
        except ImportError as exc:
            if reasoning_effort is None:
                raise RuntimeError("openai SDK not installed") from exc
            for chunk in error_chunks(LLMError("DEPENDENCY", "openai SDK is not installed")):
                yield chunk
            return

        kwargs: dict[str, Any] = {
            "model": self.cfg.model,
            "messages": messages,
            "temperature": temperature,
            "stream": True,
            "stream_options": {"include_usage": True},
        }
        if max_tokens is not None:
            kwargs["max_completion_tokens" if self.cfg.name == "openai" else "max_tokens"] = max_tokens
        if reasoning_effort is not None:
            kwargs["reasoning_effort"] = reasoning_effort
        if tools:
            kwargs["tools"] = tools
            if tool_choice:
                kwargs["tool_choice"] = tool_choice

        # max_retries=0: a silent retry of a 429 only deepens the rate limit.
        try:
            client = AsyncOpenAI(api_key=self.cfg.api_key, base_url=self.cfg.base_url or None, max_retries=0,
                                 http_client=httpx.AsyncClient(transport=ModelTransport(), follow_redirects=False, trust_env=False))
        except Exception as exc:
            if reasoning_effort is None:
                raise
            for chunk in error_chunks(controlled_reasoning_error(classify_error(exc, self.cfg))):
                yield chunk
            return
        stream = None
        tool_acc: dict[int, dict[str, str]] = {}
        usage: Any = None
        finish_reason: str | None = None
        error: LLMError | None = None
        ack_observed = False
        notifying_ack = False
        try:
            if on_dispatch is not None:
                # Outside the provider error handling: a refusal is the caller's, not the provider's.
                await on_dispatch()
            try:
                stream = await asyncio.wait_for(client.chat.completions.create(**kwargs), timeout=timeout_sec)
                ack = model_ack(self.cfg.name, getattr(stream, "response", None), accepted=True)
                if ack is not None:
                    ack_observed = True
                    if on_provider_ack is not None:
                        notifying_ack = True
                        await on_provider_ack(ack)
                        notifying_ack = False
                while True:
                    try:
                        chunk = await asyncio.wait_for(stream.__anext__(), timeout=timeout_sec)
                    except StopAsyncIteration:
                        break
                    if not ack_observed:
                        ack = model_protocol_ack(self.cfg.name, chunk, protocol="openai")
                        if ack is not None:
                            ack_observed = True
                            if on_provider_ack is not None:
                                notifying_ack = True
                                await on_provider_ack(ack)
                                notifying_ack = False
                    if getattr(chunk, "usage", None):
                        usage = chunk.usage
                    if not chunk.choices:
                        continue
                    choice = chunk.choices[0]
                    if choice.finish_reason:
                        finish_reason = choice.finish_reason
                    delta = choice.delta
                    if delta is None:
                        continue
                    reasoning = getattr(delta, "reasoning_content", None)
                    if isinstance(reasoning, str) and reasoning:
                        yield LLMChunk(kind="reasoning", text=reasoning)
                    if delta.content:
                        yield LLMChunk(kind="text", text=delta.content)
                    for tc in delta.tool_calls or []:
                        acc = tool_acc.setdefault(tc.index, {"id": "", "name": "", "arguments": ""})
                        if tc.id:
                            acc["id"] = tc.id
                        if tc.function:
                            if tc.function.name:
                                acc["name"] += tc.function.name
                            if tc.function.arguments:
                                acc["arguments"] += tc.function.arguments
            except asyncio.TimeoutError:
                if notifying_ack:
                    raise
                error = LLMError("TIMEOUT", f"model stream idle timeout after {timeout_sec}s")
            except Exception as exc:
                if notifying_ack:
                    raise
                error = classify_error(exc, self.cfg)
                if not ack_observed and on_provider_ack is not None:
                    ack = model_ack(self.cfg.name, getattr(exc, "response", None), accepted=False)
                    if ack is not None:
                        await on_provider_ack(ack)
                log.warning("OpenAI-compatible stream failed: code=%s http=%s", error.code, error.http_status)
        finally:
            await close_model_transport(stream.close if stream is not None else None, client.close,
                on_transport_close, preserve_error=sys.exc_info()[0] is not None or error is not None)

        if error is None and finish_reason is None:
            # The connection closed without the provider saying the turn was over.
            error = LLMError("INCOMPLETE", "model stream ended without a finish reason")
        finish = _FINISH.get(finish_reason or "", finish_reason or "stop")

        calls: list[LLMToolCall] = []
        if error is None and finish in ("stop", "tool_calls"):
            for idx in sorted(tool_acc):
                acc = tool_acc[idx]
                if not acc["name"].strip():
                    error = LLMError("BAD_TOOL_CALL", "model returned a tool call without a complete function name",
                                     upstream_code=finish_reason)
                    break
                try:
                    args = json.loads(acc["arguments"]) if acc["arguments"].strip() else {}
                    if not isinstance(args, dict):
                        raise ValueError("arguments are not a JSON object")
                except ValueError:
                    error = LLMError("BAD_TOOL_CALL", f"model returned malformed arguments for tool {acc['name']!r}",
                                     upstream_code=finish_reason)
                    break
                calls.append(LLMToolCall(id=acc["id"] or f"call_{idx}", name=acc["name"], arguments=args))

        if usage is not None:
            raw_in = getattr(usage, "prompt_tokens", None)
            raw_out = getattr(usage, "completion_tokens", None)
            raw_total = getattr(usage, "total_tokens", None)
            in_tok = raw_in if type(raw_in) is int and raw_in >= 0 else None
            out_tok = raw_out if type(raw_out) is int and raw_out >= 0 else None
            total_tok = raw_total if type(raw_total) is int and raw_total >= 0 else None
            if in_tok is not None or out_tok is not None or total_tok is not None:
                yield LLMChunk(
                    kind="usage",
                    usage=LLMUsage(
                        input_tokens=in_tok,
                        output_tokens=out_tok,
                        total_tokens=total_tok,
                    ),
                )
        if error is not None:
            if reasoning_effort is not None:
                error = controlled_reasoning_error(error)
            for chunk in error_chunks(error):
                yield chunk
            return
        for call in calls:
            yield LLMChunk(kind="tool_call", tool_call=call)
        yield LLMChunk(kind="finish", finish_reason="tool_calls" if calls else finish)
