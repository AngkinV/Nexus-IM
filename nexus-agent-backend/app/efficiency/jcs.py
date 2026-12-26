"""Pure RFC 8785 JSON Canonicalization Scheme (JCS) encoder matching Java CanonicalJsonV3.

Enforces strict JSON types, UTF-16 code-unit property ordering, ECMAScript/RFC 8785
finite binary64 number serialization (including 0.0/-0.0 -> 0 and 1e-6/1e21 boundaries),
and rejection of NaN/Infinity, unsafe integers, and unpaired UTF-16 surrogates.
"""
from __future__ import annotations

import hashlib
import math
from typing import Any

_CONTROL_ESCAPES = {
    '"': '\\"',
    "\\": "\\\\",
    "\b": "\\b",
    "\t": "\\t",
    "\n": "\\n",
    "\f": "\\f",
    "\r": "\\r",
}


def _quote_string(value: str) -> str:
    out = ['"']
    for ch in value:
        code = ord(ch)
        if 0xD800 <= code <= 0xDFFF:
            raise ValueError("JCS forbids unpaired UTF-16 surrogates")
        escaped = _CONTROL_ESCAPES.get(ch)
        if escaped is not None:
            out.append(escaped)
            continue
        if code < 0x20:
            out.append(f"\\u{code:04x}")
            continue
        out.append(ch)
    out.append('"')
    return "".join(out)


def _format_number(value: int | float) -> str:
    if isinstance(value, int):
        try:
            as_float = float(value)
        except OverflowError as exc:
            raise ValueError("integer exceeds IEEE-754 binary64 range") from exc
        if not math.isfinite(as_float) or int(as_float) != value:
            raise ValueError("integer is not exactly representable in IEEE-754 binary64")
        f = as_float
    else:
        if not math.isfinite(value):
            raise ValueError("JCS forbids NaN and Infinity")
        f = value

    if f == 0.0:
        return "0"

    negative = f < 0.0
    positive = -f if negative else f
    shortest = repr(positive)

    if "e" in shortest:
        mantissa_str, exp_str = shortest.split("e", 1)
        exponent = int(exp_str)
        digits = mantissa_str.replace(".", "").rstrip("0")
    else:
        whole, frac = shortest.split(".", 1)
        combined = whole + frac
        first_nonzero = 0
        while combined[first_nonzero] == "0":
            first_nonzero += 1
        exponent = len(whole) - 1 - first_nonzero
        digits = combined[first_nonzero:].rstrip("0")

    sig_len = len(digits)
    if -6 <= exponent < 21:
        if exponent >= sig_len - 1:
            rendered = digits + ("0" * (exponent - (sig_len - 1)))
        elif exponent >= 0:
            rendered = f"{digits[:exponent + 1]}.{digits[exponent + 1:]}"
        else:
            rendered = f"0.{'0' * (-exponent - 1)}{digits}"
    else:
        mantissa = digits[0] if sig_len == 1 else f"{digits[0]}.{digits[1:]}"
        sign = "+" if exponent >= 0 else ""
        rendered = f"{mantissa}e{sign}{exponent}"

    return f"-{rendered}" if negative else rendered


def _utf16_sort_key(key: str) -> bytes:
    if not isinstance(key, str):
        raise TypeError("JCS object keys must be strings")
    try:
        return key.encode("utf-16-be")
    except UnicodeEncodeError as exc:
        raise ValueError("JCS forbids unpaired UTF-16 surrogates in object keys") from exc


def _encode(value: Any, out: list[str], active: set[int]) -> None:
    if value is None:
        out.append("null")
        return
    if isinstance(value, bool):
        out.append("true" if value else "false")
        return
    if isinstance(value, (int, float)):
        out.append(_format_number(value))
        return
    if isinstance(value, str):
        out.append(_quote_string(value))
        return
    if isinstance(value, list):
        obj_id = id(value)
        if obj_id in active:
            raise ValueError("JCS forbids cyclic structures")
        active.add(obj_id)
        try:
            out.append("[")
            for idx, item in enumerate(value):
                if idx:
                    out.append(",")
                _encode(item, out, active)
            out.append("]")
        finally:
            active.remove(obj_id)
        return
    if isinstance(value, dict):
        obj_id = id(value)
        if obj_id in active:
            raise ValueError("JCS forbids cyclic structures")
        active.add(obj_id)
        try:
            ordered_keys = sorted(value.keys(), key=_utf16_sort_key)
            out.append("{")
            for idx, key in enumerate(ordered_keys):
                if idx:
                    out.append(",")
                out.append(_quote_string(key))
                out.append(":")
                _encode(value[key], out, active)
            out.append("}")
        finally:
            active.remove(obj_id)
        return
    raise TypeError(f"unsupported JCS JSON type: {type(value).__name__}")


def jcs_text(value: Any) -> str:
    """Return RFC 8785 canonical JSON text for a strict JSON value."""
    out: list[str] = []
    _encode(value, out, set())
    return "".join(out)


def jcs_bytes(value: Any) -> bytes:
    """Return RFC 8785 canonical JSON UTF-8 bytes for a strict JSON value."""
    return jcs_text(value).encode("utf-8")


def jcs_sha256(value: Any) -> str:
    """Return lowercase 64-hex SHA-256 of RFC 8785 canonical JSON bytes."""
    return hashlib.sha256(jcs_bytes(value)).hexdigest()
