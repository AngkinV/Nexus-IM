package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;

/** RFC 8785: UTF-16 property order, unmodified array order, ES number spelling.
 * No ordinary sort_keys/Double.toString approximation is used for content keys.
 */
public final class CanonicalJsonV3 {
    private CanonicalJsonV3() {}
    public static byte[] bytes(JsonNode value) {
        StringBuilder out = new StringBuilder();
        append(value, out);
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }
    public static String text(JsonNode value) { return new String(bytes(value), StandardCharsets.UTF_8); }
    public static String hash(JsonNode value) { return sha256(bytes(value)); }
    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void append(JsonNode node, StringBuilder out) {
        if (node == null || node.isNull()) { out.append("null"); return; }
        if (node.isObject()) {
            ArrayList<String> keys = new ArrayList<>(); node.fieldNames().forEachRemaining(keys::add);
            Collections.sort(keys); // Java String.compareTo is the required UTF-16 order.
            out.append('{'); boolean first = true;
            for (String key : keys) {
                if (!first) out.append(','); first = false;
                quote(key, out); out.append(':'); append(node.get(key), out);
            }
            out.append('}'); return;
        }
        if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) { if (i != 0) out.append(','); append(node.get(i), out); }
            out.append(']'); return;
        }
        if (node.isTextual()) { quote(node.textValue(), out); return; }
        if (node.isBoolean()) { out.append(node.booleanValue() ? "true" : "false"); return; }
        if (!node.isNumber()) throw WorkbenchException.invalid("unknown_field");
        double value = node.doubleValue();
        if (!Double.isFinite(value)) throw WorkbenchException.invalid("bad_plan_node");
        // Reject integers not exactly representable in the I-JSON number model;
        // never round a database identity into another identity's signed frame.
        if (node.isIntegralNumber() && new BigDecimal(value).toBigInteger().compareTo(node.bigIntegerValue()) != 0)
            throw WorkbenchException.invalid("bad_plan_node");
        out.append(number(value));
    }
    public static String number(double value) {
        if (!Double.isFinite(value)) throw WorkbenchException.invalid("bad_plan_node");
        if (value == 0) return "0"; // Includes negative zero.
        boolean negative = value < 0; double positive = Math.abs(value);
        BigDecimal exact = new BigDecimal(positive);
        int exponent = exact.precision() - exact.scale() - 1;
        BigDecimal shortest = null;
        // IEEE-754 binary64 needs at most 17 significant decimal digits. For
        // each precision inspect both adjacent decimal grid points; at powers
        // of two the round-trip interval can be asymmetric.
        for (int precision = 1; precision <= 17 && shortest == null; precision++) {
            int scale = precision - 1 - exponent;
            BigDecimal down = exact.setScale(scale, RoundingMode.FLOOR);
            BigDecimal up = down.add(BigDecimal.ONE.scaleByPowerOfTen(-scale));
            for (BigDecimal candidate : new BigDecimal[]{down, up}) {
                if (Double.doubleToRawLongBits(candidate.doubleValue()) != Double.doubleToRawLongBits(positive)) continue;
                if (shortest == null) shortest = candidate;
                else {
                    int distance = candidate.subtract(exact).abs().compareTo(shortest.subtract(exact).abs());
                    BigInteger significand = candidate.unscaledValue().abs();
                    if (distance < 0 || (distance == 0 && !significand.testBit(0))) shortest = candidate;
                }
            }
        }
        if (shortest == null) throw new IllegalStateException("Binary64 number conversion failed");
        shortest = shortest.stripTrailingZeros();
        int e = shortest.precision() - shortest.scale() - 1;
        String digits = shortest.unscaledValue().abs().toString();
        String result;
        if (e >= -6 && e < 21) result = shortest.toPlainString();
        else {
            result = digits.substring(0, 1) + (digits.length() == 1 ? "" : "." + digits.substring(1))
                    + "e" + (e >= 0 ? "+" : "") + e;
        }
        return negative ? "-" + result : result;
    }
    private static void quote(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1)))
                    throw WorkbenchException.invalid("bad_plan_node");
                out.append(c).append(value.charAt(++i)); continue;
            }
            if (Character.isLowSurrogate(c)) throw WorkbenchException.invalid("bad_plan_node");
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20) out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int)c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}
