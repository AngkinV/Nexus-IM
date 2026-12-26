"""Google Gemini adapter (google-genai SDK).

Each call builds its own client: the previous SDK configured the API key and
endpoint process-wide, so two users' concurrent requests could cross over.
"""
from __future__ import annotations

import asyncio
import base64
import json
import logging
import sys
from typing import Any, AsyncIterator

from .base import LLMChunk, LLMClient, LLMError, LLMToolCall, LLMUsage, ModelTransport, classify_error, close_model_transport, error_chunks, model_ack, model_protocol_ack
from .base import ReasoningCapability, controlled_reasoning_error, reasoning_effort_error

log = logging.getLogger(__name__)

_FINISH = {"STOP": "stop", "MAX_TOKENS": "length", "SAFETY": "content_filter", "RECITATION": "content_filter",
           "BLOCKLIST": "content_filter", "PROHIBITED_CONTENT": "content_filter", "SPII": "content_filter"}


def _to_gemini(messages: list[dict[str, Any]], types: Any) -> tuple[str, list[Any]]:
    system: list[str] = []
    contents: list[Any] = []
    for m in messages:
        role = m.get("role")
        text = m.get("content") or ""
        if role == "system":
            system.append(text)
        elif role == "user":
            contents.append(types.Content(role="user", parts=[types.Part(text=text)]))
        elif role == "assistant":
            parts = [types.Part(text=text)] if text else []
            for call in m.get("tool_calls") or []:
                function = call["function"]
                signature = call.get("signature")
                parts.append(types.Part(
                    function_call=types.FunctionCall(
                        name=function["name"], args=json.loads(function["arguments"] or "{}")),
                    # Gemini rejects a replayed function call that lost its thought signature.
                    thought_signature=base64.b64decode(signature) if signature else None,
                ))
            if parts:
                contents.append(types.Content(role="model", parts=parts))
        elif role == "tool":
            try:
                response = json.loads(text)
            except ValueError:
                response = None
            if not isinstance(response, dict):
                response = {"content": text}
            part = types.Part(function_response=types.FunctionResponse(
                name=m.get("name", "unknown"), response=response))
            previous = contents[-1] if contents else None
            if previous is not None and previous.role == "user" and previous.parts[0].function_response:
                previous.parts.append(part)
            else:
                contents.append(types.Content(role="user", parts=[part]))
    return "\n\n".join(system), contents


class GeminiClient(LLMClient):
    signals_dispatch = True
    # Verified SDK protocol values only; this is NOT the selected account model's capability list.
    native_reasoning_efforts = ("minimal", "low", "medium", "high", "xhigh")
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
            from google import genai
            from google.genai import types
        except ImportError:
            for chunk in error_chunks(LLMError("DEPENDENCY", "google-genai SDK is not installed")):
                yield chunk
            return

        system, contents = _to_gemini(messages, types)
        config: dict[str, Any] = {"temperature": temperature}
        if reasoning_effort is not None:
            # google-genai 3.6.1 ThinkingLevel: exact enum case conversion, never max->xhigh or a budget.
            config["thinking_config"] = {"thinking_level": reasoning_effort.upper()}
        if max_tokens is not None:
            config["max_output_tokens"] = max_tokens
        if system:
            config["system_instruction"] = system
        if tools:
            config["tools"] = [types.Tool(function_declarations=[
                types.FunctionDeclaration(
                    name=t["function"]["name"],
                    description=t["function"].get("description", ""),
                    parameters_json_schema=t["function"].get("parameters", {"type": "object", "properties": {}}),
                ) for t in tools
            ])]
            config["tool_config"] = types.ToolConfig(function_calling_config=types.FunctionCallingConfig(
                mode="ANY" if tool_choice == "required" else "AUTO"))
            # The agent graph executes tools; the SDK must not call anything itself.
            config["automatic_function_calling"] = types.AutomaticFunctionCallingConfig(disable=True)

        try:
            client = genai.Client(api_key=self.cfg.api_key, http_options=types.HttpOptions(
                # Keep the saved endpoint and the original single-attempt transport.
                base_url=self.cfg.base_url or None,
                client_args={'trust_env': False, 'follow_redirects': False},
                async_client_args={'transport': ModelTransport(), 'follow_redirects': False, 'trust_env': False},
                retry_options=types.HttpRetryOptions(attempts=1),
            ))
        except Exception as exc:
            if reasoning_effort is None:
                raise
            for chunk in error_chunks(controlled_reasoning_error(classify_error(exc, self.cfg))):
                yield chunk
            return
        stream = None
        calls: list[LLMToolCall] = []
        usage: Any = None
        finish_name: str | None = None
        error: LLMError | None = None
        ack_observed = False
        notifying_ack = False
        try:
            if on_dispatch is not None:
                # Outside the provider error handling: a refusal is the caller's, not the provider's.
                await on_dispatch()
            try:
                stream = await asyncio.wait_for(
                    client.aio.models.generate_content_stream(
                        model=self.cfg.model, contents=contents,
                        config=types.GenerateContentConfig(**config)),
                    timeout=timeout_sec,
                )
                while True:
                    try:
                        chunk = await asyncio.wait_for(stream.__anext__(), timeout=timeout_sec)
                    except StopAsyncIteration:
                        break
                    if not ack_observed:
                        ack = model_protocol_ack(self.cfg.name, chunk, protocol="gemini")
                        if ack is not None:
                            ack_observed = True
                            if on_provider_ack is not None:
                                notifying_ack = True
                                await on_provider_ack(ack)
                                notifying_ack = False
                    reported = chunk.usage_metadata
                    if reported and any(getattr(reported, name, None) is not None for name in (
                            "prompt_token_count", "candidates_token_count", "thoughts_token_count", "total_token_count")):
                        usage = reported
                    for candidate in chunk.candidates or []:
                        if candidate.finish_reason:
                            finish_name = getattr(candidate.finish_reason, "name", str(candidate.finish_reason))
                        for part in (candidate.content.parts if candidate.content else None) or []:
                            if part.function_call and part.function_call.name:
                                call = part.function_call
                                calls.append(LLMToolCall(
                                    id=call.id or f"gem_{len(calls)}_{call.name}",
                                    name=call.name,
                                    arguments=dict(call.args or {}),
                                    signature=(base64.b64encode(part.thought_signature).decode("ascii")
                                               if part.thought_signature else None),
                                ))
                            elif part.text:
                                yield LLMChunk(kind="reasoning" if part.thought else "text", text=part.text)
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
                log.warning("Gemini stream failed: code=%s http=%s", error.code, error.http_status)
        finally:
            await close_model_transport(stream.aclose if stream is not None else None, client.aio.aclose,
                on_transport_close, preserve_error=sys.exc_info()[0] is not None or error is not None,
                final_close=client.close)

        if error is None and finish_name is None:
            error = LLMError("INCOMPLETE", "model stream ended without a finish reason")
        elif error is None and finish_name not in _FINISH:
            error = LLMError("UPSTREAM", f"model stopped abnormally: {finish_name}", upstream_code=finish_name)

        if usage is not None:
            raw_in = getattr(usage, "prompt_token_count", None)
            raw_out = getattr(usage, "candidates_token_count", None)
            thoughts = getattr(usage, "thoughts_token_count", None)
            if type(thoughts) is int and thoughts >= 0:
                raw_out = (raw_out or 0) + thoughts
            raw_total = getattr(usage, "total_token_count", None)
            in_tok = raw_in if type(raw_in) is int and raw_in >= 0 else None
            out_tok = raw_out if type(raw_out) is int and raw_out >= 0 else None
            total_tok = raw_total if type(raw_total) is int and raw_total >= 0 else None
            if in_tok is not None or out_tok is not None or total_tok is not None:
                yield LLMChunk(kind="usage", usage=LLMUsage(
                    input_tokens=in_tok,
                    output_tokens=out_tok,
                    total_tokens=total_tok,
                ))
        if error is not None:
            if reasoning_effort is not None:
                error = controlled_reasoning_error(error)
            for chunk in error_chunks(error):
                yield chunk
            return
        finish = _FINISH[finish_name]
        if finish == "stop":
            for call in calls:
                yield LLMChunk(kind="tool_call", tool_call=call)
            if calls:
                finish = "tool_calls"
        yield LLMChunk(kind="finish", finish_reason=finish)
