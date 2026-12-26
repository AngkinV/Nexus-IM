"""Direct isolated tests for RFC 8785 JCS unification, exact 17-key semantic_budget_hash,
and required-context budgeting in app.efficiency.workbench_budget.
"""
from __future__ import annotations

import copy
import math

import pytest

from app.efficiency.jcs import jcs_bytes, jcs_sha256
from app.efficiency.results import BudgetLimited
from app.efficiency.workbench_budget import (
    ESTIMATION_METHOD,
    SEMANTIC_BUDGET_EXACT_KEYS,
    SEMANTIC_BUDGET_SCHEMA_VERSION,
    estimate_context_tokens,
    fit_required_context,
    fixed_frame_digest,
    semantic_budget_hash,
    serialized_byte_cost,
)

# Shared hardcoded RFC 8785 cross-language vectors (verified identically in Java test)
EXPECTED_NUMBERS_BYTES = (
    b'{"a":0,"b":0,"c":5e-324,"d":0.000001,"e":1e-7,'
    b'"f":100000000000000000000,"g":1e+21}'
)
EXPECTED_NUMBERS_SHA256 = "ef6dac4b4ceeb36eea2eeb02d7d889d44f0bb3c659987222227c134fa97b9b54"

EXPECTED_UTF16_BYTES = ('{"a":1,"' + chr(0x1F600) + '":2,"' + chr(0xE000) + '":3,"' + chr(0xFFFF) + '":4}').encode("utf-8")
EXPECTED_UTF16_SHA256 = "51208543cd7e49b25dd75813a4212d908b0c7c7d07ca6eadd645f87cc17768f7"

EXPECTED_FRAME_SHA256 = "de61147e17ec03846069174318191cbfa50480ae8b0194af58a78050b5c8a780"
EXPECTED_SEMANTIC_17_SHA256 = "df7d6ec0d04ff54c303fce1545749f185dbda09a010a1fe4f56cf7be384e5896"


def _valid_17_key_binding() -> dict:
    return {
        "schemaVersion": SEMANTIC_BUDGET_SCHEMA_VERSION,
        "providerId": 7,
        "providerAdapter": "openai",
        "model": "gpt-test",
        "profileId": "prof-1",
        "profileVersion": "3",
        "policyVersion": "wb-budget-v1",
        "inputCapSource": "clamped_policy_and_catalog",
        "outputCapSource": "explicit_policy",
        "requestedOutputMode": "explicit",
        "estimationMethod": ESTIMATION_METHOD,
        "totalEstimateBudgetTokens": 4096,
        "reservedOutputTokens": 512,
        "fixedFrameEstimatedTokens": 512,
        "effectiveInputEstimateCapacity": 3072,
        "fixedFrameDeductedOnce": True,
        "fixedFrameDigest": EXPECTED_FRAME_SHA256,
    }


def test_jcs_matches_hardcoded_rfc8785_numbers_and_utf16_vectors() -> None:
    numbers = {
        "g": 1e21,
        "f": 1e20,
        "e": 1e-7,
        "d": 1e-6,
        "c": 5e-324,
        "b": -0.0,
        "a": 0.0,
    }
    assert jcs_bytes(numbers) == EXPECTED_NUMBERS_BYTES
    assert jcs_sha256(numbers) == EXPECTED_NUMBERS_SHA256

    utf16_keys = {chr(0xFFFF): 4, chr(0xE000): 3, chr(0x1F600): 2, "a": 1}
    assert jcs_bytes(utf16_keys) == EXPECTED_UTF16_BYTES
    assert jcs_sha256(utf16_keys) == EXPECTED_UTF16_SHA256


def test_jcs_rejects_non_finite_surrogates_unsafe_ints_and_non_json_types() -> None:
    for bad in (float("nan"), float("inf"), float("-inf"), 2**53 + 1, chr(0xD800), {chr(0xDFFF): 1}):
        with pytest.raises(ValueError):
            jcs_bytes(bad)
    for bad_type in ({1, 2}, (1, 2), b"raw"):
        with pytest.raises(TypeError):
            jcs_bytes(bad_type)


def test_fixed_frame_digest_uses_jcs_while_serialized_byte_cost_keeps_compact_json() -> None:
    messages = [{"role": "system", "content": "be concise"}]
    tools = [
        {
            "name": "fetch",
            "parameters": {
                "type": "object",
                "properties": {
                    "limit": {
                        chr(0xE000): 1,
                        "type": "number",
                        "minimum": 0.0,
                        chr(0x1F600): 2,
                    }
                },
            },
        }
    ]
    assert fixed_frame_digest(messages, tools) == EXPECTED_FRAME_SHA256

    # Compact JSON wire cost must NOT be replaced by JCS canonical byte count:
    # compact JSON serializes 0.0 as "0.0" (15 bytes), while JCS emits "0" (13 bytes).
    sample = {"minimum": 0.0}
    assert serialized_byte_cost(sample) == len(b'{"minimum":0.0}')
    assert len(jcs_bytes(sample)) == len(b'{"minimum":0}')


def test_semantic_budget_hash_enforces_exact_17_keys_and_matches_java_vector() -> None:
    binding = _valid_17_key_binding()
    assert set(binding.keys()) == SEMANTIC_BUDGET_EXACT_KEYS
    assert len(SEMANTIC_BUDGET_EXACT_KEYS) == 17
    assert semantic_budget_hash(binding) == EXPECTED_SEMANTIC_17_SHA256

    # Missing any single required key must be rejected
    for key in SEMANTIC_BUDGET_EXACT_KEYS:
        incomplete = copy.deepcopy(binding)
        del incomplete[key]
        with pytest.raises(ValueError):
            semantic_budget_hash(incomplete)

    # Extra volatile, provenance, identity, or unknown keys must be rejected
    for extra_key, extra_val in (
        ("catalogRevision", "rev-1"),
        ("ownerUserId", 42),
        ("provenanceHash", "a" * 64),
        ("semanticBudgetHash", "b" * 64),
        ("runId", "run-1"),
        ("sessionId", "sess-1"),
        ("issuedAtEpochMs", 1700000000000),
        ("apiKey", "sk-secret"),
        ("unknownExtra", True),
    ):
        with_extra = copy.deepcopy(binding)
        with_extra[extra_key] = extra_val
        with pytest.raises(ValueError):
            semantic_budget_hash(with_extra)


def test_fit_required_context_never_drops_history_and_enforces_exact_bound() -> None:
    messages = [
        {"role": "system", "content": "sys"},
        {"role": "user", "content": "turn-1"},
        {"role": "assistant", "content": "reply-1"},
        {"role": "user", "content": "turn-2"},
    ]
    exact_estimate = estimate_context_tokens(messages)
    prepared = fit_required_context(messages, total_tokens=exact_estimate + 128, output_reserve=128)
    assert prepared.estimated_input_tokens == exact_estimate
    assert prepared.reserved_output_tokens == 128
    assert prepared.dropped_history_turns == 0

    # Mutating caller list must not affect detached PreparedContext
    messages[1]["content"] = "mutated"
    assert prepared.messages[1]["content"] == "turn-1"

    # One token below exact estimate must fail with BudgetLimited("context-required-input")
    with pytest.raises(BudgetLimited) as exc_info:
        fit_required_context(
            [
                {"role": "system", "content": "sys"},
                {"role": "user", "content": "turn-1"},
                {"role": "assistant", "content": "reply-1"},
                {"role": "user", "content": "turn-2"},
            ],
            total_tokens=exact_estimate + 127,
            output_reserve=128,
        )
    assert exc_info.value.reason == "context-required-input"
    assert math.isfinite(exc_info.value.observed)
