"""Workbench required-input budget helpers built on ContextBudget.estimate/PreparedContext.

Foundation module only: does not wire into orchestrator, checkpoint, or legacy
ContextBudget.fit truncation paths in this batch.
"""
from __future__ import annotations

import json
from collections.abc import Callable, Mapping, Sequence
from typing import Any

from .context import ContextBudget, PreparedContext
from .jcs import jcs_sha256
from .results import BudgetLimited, json_bytes

SEMANTIC_BUDGET_SCHEMA_VERSION = "wb-budget-material-v1"
ESTIMATION_METHOD = "compact-json-utf8-plus-envelope-not-actual-usage"
_CAP_SOURCES = frozenset({"explicit_policy", "provider_catalog", "clamped_policy_and_catalog"})
_REQUESTED_OUTPUT_MODES = frozenset({"auto", "explicit"})
_HEX_LOWER = frozenset("0123456789abcdef")

# Exact 17-key allowlist matching WorkbenchBudgetMaterialService.java lines 196-214.
SEMANTIC_BUDGET_EXACT_KEYS = frozenset({
    "schemaVersion",
    "providerId",
    "providerAdapter",
    "model",
    "profileId",
    "profileVersion",
    "policyVersion",
    "inputCapSource",
    "outputCapSource",
    "requestedOutputMode",
    "estimationMethod",
    "totalEstimateBudgetTokens",
    "reservedOutputTokens",
    "fixedFrameEstimatedTokens",
    "effectiveInputEstimateCapacity",
    "fixedFrameDeductedOnce",
    "fixedFrameDigest",
})


def _positive_int(value: Any, name: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise ValueError(f"{name} must be a positive integer")
    return value


def _non_blank_str(value: Any, name: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{name} must be a non-blank string")
    return value


def _sha256_hex(value: Any, name: str) -> str:
    if not isinstance(value, str) or len(value) != 64 or any(ch not in _HEX_LOWER for ch in value):
        raise ValueError(f"{name} must be a 64-char lowercase hex SHA-256")
    return value


def serialized_byte_cost(value: Any, *, sort_keys: bool = False) -> int:
    """Exact UTF-8 byte length of compact JSON serialization via results.json_bytes.

    Not a JCS canonical byte cost: compact JSON wire cost is used for ContextBudget
    estimation, while JCS canonicalization is used strictly for cross-language hashing.
    """
    return len(json_bytes(value, sort_keys=sort_keys))


def estimate_context_tokens(
    messages: Sequence[Mapping[str, Any]],
    tools: Sequence[Mapping[str, Any]] = (),
    *,
    estimator: Callable[[list[dict[str, Any]], list[dict[str, Any]]], int] | None = None,
    estimation_method: str | None = None,
) -> int:
    """Estimate envelope token upper bound using ContextBudget.estimate on detached copies."""
    detached_messages = json.loads(json_bytes(list(messages)))
    detached_tools = json.loads(json_bytes(list(tools)))
    ContextBudget._validate_transcript(detached_messages)
    budget = ContextBudget(
        total_tokens=2,
        output_reserve=1,
        estimator=estimator,
        estimation_method=estimation_method,
    )
    return budget.estimate(detached_messages, detached_tools)


def fixed_frame_digest(
    messages: Sequence[Mapping[str, Any]],
    tools: Sequence[Mapping[str, Any]] = (),
) -> str:
    """Deterministic RFC 8785 JCS SHA-256 digest of {"messages": ..., "tools": ...}.

    Matches Java CanonicalJsonV3.hash(frameNode) byte-for-byte including UTF-16 key
    order and ES number canonicalization across nested fixedTools schemas.
    """
    if isinstance(messages, (str, bytes)) or isinstance(tools, (str, bytes)):
        raise TypeError("messages and tools must be JSON array sequences, not str/bytes")
    return jcs_sha256({"messages": list(messages), "tools": list(tools)})


def semantic_budget_hash(binding: Mapping[str, Any]) -> str:
    """Stable RFC 8785 JCS SHA-256 over the exact 17 semantic budget keys from Java.

    Uses a strict 17-key allowlist (no blacklist): any missing key or extra key
    (such as catalogRevision, ownerUserId, provenanceHash, semanticBudgetHash,
    runId, sessionId, or issuedAtEpochMs) is rejected.
    """
    if not isinstance(binding, Mapping):
        raise ValueError("semantic budget binding must be a mapping")
    keys = set(binding.keys())
    if keys != SEMANTIC_BUDGET_EXACT_KEYS:
        missing = sorted(SEMANTIC_BUDGET_EXACT_KEYS - keys)
        extra = sorted(keys - SEMANTIC_BUDGET_EXACT_KEYS)
        raise ValueError(f"semantic budget keys mismatch (missing={missing}, extra={extra})")

    if binding["schemaVersion"] != SEMANTIC_BUDGET_SCHEMA_VERSION:
        raise ValueError("unsupported semantic budget schemaVersion")
    if binding["estimationMethod"] != ESTIMATION_METHOD:
        raise ValueError("unsupported semantic budget estimationMethod")
    if binding["inputCapSource"] not in _CAP_SOURCES:
        raise ValueError("invalid inputCapSource")
    if binding["outputCapSource"] not in _CAP_SOURCES:
        raise ValueError("invalid outputCapSource")
    if binding["requestedOutputMode"] not in _REQUESTED_OUTPUT_MODES:
        raise ValueError("invalid requestedOutputMode")
    if binding["fixedFrameDeductedOnce"] is not True:
        raise ValueError("fixedFrameDeductedOnce must be boolean true")

    total = _positive_int(binding["totalEstimateBudgetTokens"], "totalEstimateBudgetTokens")
    reserved = _positive_int(binding["reservedOutputTokens"], "reservedOutputTokens")
    fixed = _positive_int(binding["fixedFrameEstimatedTokens"], "fixedFrameEstimatedTokens")
    effective = _positive_int(binding["effectiveInputEstimateCapacity"], "effectiveInputEstimateCapacity")
    if total - reserved - fixed != effective:
        raise ValueError("effectiveInputEstimateCapacity must equal total - reserved - fixed")

    canonical_payload = {
        "schemaVersion": SEMANTIC_BUDGET_SCHEMA_VERSION,
        "providerId": _positive_int(binding["providerId"], "providerId"),
        "providerAdapter": _non_blank_str(binding["providerAdapter"], "providerAdapter"),
        "model": _non_blank_str(binding["model"], "model"),
        "profileId": _non_blank_str(binding["profileId"], "profileId"),
        "profileVersion": _non_blank_str(binding["profileVersion"], "profileVersion"),
        "policyVersion": _non_blank_str(binding["policyVersion"], "policyVersion"),
        "inputCapSource": binding["inputCapSource"],
        "outputCapSource": binding["outputCapSource"],
        "requestedOutputMode": binding["requestedOutputMode"],
        "estimationMethod": ESTIMATION_METHOD,
        "totalEstimateBudgetTokens": total,
        "reservedOutputTokens": reserved,
        "fixedFrameEstimatedTokens": fixed,
        "effectiveInputEstimateCapacity": effective,
        "fixedFrameDeductedOnce": True,
        "fixedFrameDigest": _sha256_hex(binding["fixedFrameDigest"], "fixedFrameDigest"),
    }
    return jcs_sha256(canonical_payload)


def fit_required_context(
    messages: Sequence[Mapping[str, Any]],
    tools: Sequence[Mapping[str, Any]] = (),
    *,
    total_tokens: int,
    output_reserve: int,
    max_output_tokens: int | None = None,
    estimator: Callable[[list[dict[str, Any]], list[dict[str, Any]]], int] | None = None,
    estimation_method: str | None = None,
) -> PreparedContext:
    """Validate and budget required workbench context without dropping any turn or source.

    Enforces strict positive explicit limits (no 12k/1k defaults), detaches
    inputs before estimation, verifies transcript integrity, and requires
    ``estimate <= total_tokens - reserve``. Exceeding available input capacity
    always raises ``BudgetLimited("context-required-input")`` rather than
    silently trimming history or parent sources.
    """
    budget = ContextBudget(
        total_tokens=_positive_int(total_tokens, "total_tokens"),
        output_reserve=_positive_int(output_reserve, "output_reserve"),
        estimator=estimator,
        estimation_method=estimation_method,
    )
    reserve = budget.output_reserve if max_output_tokens is None else _positive_int(
        max_output_tokens, "max_output_tokens"
    )
    if reserve > budget.output_reserve:
        raise ValueError("output tokens may only tighten the positive reserve")

    raw_messages = json_bytes(list(messages))
    raw_tools = json_bytes(list(tools))
    detached_messages = json.loads(raw_messages)
    detached_tools = json.loads(raw_tools)

    ContextBudget._validate_transcript(detached_messages)
    estimate = budget.estimate(detached_messages, detached_tools)
    input_limit = budget.total_tokens - reserve
    if estimate > input_limit:
        raise BudgetLimited("context-required-input", limit=input_limit, observed=estimate)

    return PreparedContext(
        serialized_messages=raw_messages,
        serialized_tools=raw_tools,
        estimated_input_tokens=estimate,
        reserved_output_tokens=reserve,
        dropped_history_turns=0,
        estimation_method=budget.method,
    )
