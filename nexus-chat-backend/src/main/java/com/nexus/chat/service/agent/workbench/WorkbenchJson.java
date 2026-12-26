package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Strict WB subobjects only. Does not change the application's legacy mapper. */
public final class WorkbenchJson {
    private WorkbenchJson() {}
    public static ObjectNode object(JsonNode n, String reason) {
        if (n == null || !n.isObject()) throw WorkbenchException.invalid(reason);
        return (ObjectNode)n;
    }
    public static void keys(JsonNode n, String... allowed) { keys(n, Set.of(allowed), Set.of()); }
    public static void exact(JsonNode n, String... required) { keys(n, Set.of(required), Set.of(required)); }
    public static void keys(JsonNode n, Set<String> allowed, Set<String> required) {
        object(n, "not_object");
        n.fieldNames().forEachRemaining(k -> { if (!allowed.contains(k)) throw WorkbenchException.fail("unknown_field"); });
        for (String k : required) if (!n.has(k)) throw WorkbenchException.fail("unknown_field");
    }
    public static String text(JsonNode n, int cap, String reason) {
        if (n == null || !n.isTextual() || n.textValue().length() > cap) throw WorkbenchException.invalid(reason);
        return n.textValue();
    }
    public static String id(JsonNode n) {
        String s = text(n, 64, "bad_plan_node");
        if (!s.matches("[A-Za-z0-9_-]{1,64}")) throw WorkbenchException.invalid("bad_plan_node");
        return s;
    }
    public static String hash(JsonNode n) { return hash(n,"input_proof_mismatch"); }
    public static String hash(JsonNode n,String reason) {
        String s = text(n, 64, reason);
        if (!s.matches("[a-f0-9]{64}")) throw WorkbenchException.fail(reason);
        return s;
    }
    public static long integer(JsonNode n, long lo, long hi, String reason) {
        if (n == null || !n.isIntegralNumber() || !n.canConvertToLong()) throw WorkbenchException.invalid(reason);
        long v = n.longValue(); if (v < lo || v > hi) throw WorkbenchException.invalid(reason); return v;
    }
    public static boolean bool(JsonNode n) {
        if (n == null || !n.isBoolean()) throw WorkbenchException.invalid("bad_plan_node");
        return n.booleanValue();
    }
    public static ArrayNode array(JsonNode n, int cap, String reason) {
        if (n == null || !n.isArray() || n.size() > cap) throw WorkbenchException.invalid(reason);
        return (ArrayNode)n;
    }
    public static void each(JsonNode n, int cap, Consumer<JsonNode> validator) {
        array(n, cap, "bad_plan_node").forEach(validator);
    }
    public static void enumValue(JsonNode n, Set<String> values, String reason) {
        if (n == null || !n.isTextual() || !values.contains(n.textValue())) throw WorkbenchException.invalid(reason);
    }
    public static void same(JsonNode actual, JsonNode expected, String reason) {
        if (actual == null || expected == null || !CanonicalJsonV3.hash(actual).equals(CanonicalJsonV3.hash(expected)))
            throw WorkbenchException.fail(reason); // canonical numeric equality after strict scalar validation; WB only
    }
    public static ObjectNode parse(ObjectMapper mapper, byte[] body) {
        try (var parser = mapper.getFactory().createParser(body)) {
            parser.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            ObjectNode result = object(mapper.readTree(parser), "not_object");
            if (parser.nextToken() != null) throw WorkbenchException.fail("unknown_field");
            return result;
        } catch (WorkbenchException e) { throw e; }
        catch (java.io.IOException e) { throw WorkbenchException.invalid("not_object"); }
    }
    public static void uniqueIds(JsonNode n, int cap) {
        HashSet<Long> ids = new HashSet<>();
        each(n, cap, i -> { if (!ids.add(integer(i, 1, Long.MAX_VALUE, "bad_plan_node"))) throw WorkbenchException.invalid("bad_plan_node"); });
    }
}
