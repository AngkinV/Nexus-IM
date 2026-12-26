package com.nexus.chat.service.agent.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.dto.agent.WorkbenchDtos;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The root parser runs before membership, typed retry, authorization or begin.
 * It neither creates a grant nor substitutes a fake request for an owned retry.
 */
@Service
public final class WorkbenchRequestParser {
    private static final List<String> GOALS = List.of("summary", "todo", "reply", "review");
    private final ObjectMapper mapper;
    private final WorkbenchProfileReader profiles;
    private final jakarta.validation.Validator validator;
    public WorkbenchRequestParser(ObjectMapper mapper, WorkbenchProfileReader profiles, jakarta.validation.Validator validator) {
        this.mapper = mapper; this.profiles = profiles; this.validator = validator;
    }
    public WorkbenchDtos.ParsedChatRequest parse(JsonNode raw, Long actor) {
        ObjectNode root = WorkbenchJson.object(raw, "not_object");
        if (!root.has("workbench")) {
            var request = decode(root); validate(request);
            return new WorkbenchDtos.ParsedChatRequest(request, null);
        }
        JsonNode wb = root.get("workbench"), selection = root.get("scopeSelection");
        WorkbenchJson.object(wb, "not_object");
        clientKeys(root, "operationType,input,chatContext,options,providerId,linkedKbId,runId,retryOfRunId,scopeSelection,scopeConfirmed,expectedBindingVersion,attachmentIds,workbench");
        clientKeys(wb, "version,executionMode,goals,historyMode,mediaPolicy,roleProfileIds");
        WorkbenchJson.object(selection, "bad_time_range"); clientKeys(selection, "targets,timeRange");
        JsonNode time = selection.get("timeRange"); WorkbenchJson.object(time, "bad_time_range");
        clientKeys(time, "fromInclusive,toExclusive,timeZone");
        if (root.hasNonNull("chatContext")) clientKeys(root.get("chatContext"), "chatId");
        if (root.hasNonNull("options")) {
            JsonNode options=root.get("options");clientKeys(options, "visibility,maxOutputTokens,temperature,maxIterations,collaborationEnabled,webSearchEnabled,reasoningEffort");
            if(options.hasNonNull("visibility"))WorkbenchJson.enumValue(options.get("visibility"),Set.of("PRIVATE_ONLY","PUBLISH_TO_CHAT"),"bad_plan_node");
            for(String key:List.of("collaborationEnabled","webSearchEnabled"))if(options.hasNonNull(key)&&!options.get(key).isBoolean())throw WorkbenchException.fail("bad_plan_node");
            if(options.hasNonNull("maxIterations"))WorkbenchJson.integer(options.get("maxIterations"),1,32,"bad_plan_node");
            if(options.hasNonNull("temperature")&&(!options.get("temperature").isNumber()||!Double.isFinite(options.get("temperature").doubleValue())||options.get("temperature").doubleValue()<0||options.get("temperature").doubleValue()>2))throw WorkbenchException.fail("bad_plan_node");
            if(options.hasNonNull("maxOutputTokens")&&!options.get("maxOutputTokens").isIntegralNumber()&&!(options.get("maxOutputTokens").isTextual()&&"auto".equals(options.get("maxOutputTokens").textValue())))throw WorkbenchException.fail("bad_plan_node");
        }
        for(String key:List.of("scopeConfirmed"))if(root.hasNonNull(key)&&!root.get(key).isBoolean())throw WorkbenchException.fail("bad_plan_node");
        for(String key:List.of("providerId","expectedBindingVersion"))if(root.hasNonNull(key))WorkbenchJson.integer(root.get(key),1,Long.MAX_VALUE,"bad_plan_node");
        for(String key:List.of("runId","retryOfRunId","linkedKbId"))if(root.hasNonNull(key))WorkbenchJson.text(root.get(key),64,"bad_plan_node");
        if(root.hasNonNull("input")&&!root.get("input").isTextual())throw WorkbenchException.fail("bad_plan_node");
        if(root.hasNonNull("operationType")&&!root.get("operationType").isTextual())throw WorkbenchException.fail("bad_plan_node");
        if(root.hasNonNull("chatContext")&&root.get("chatContext").hasNonNull("chatId"))WorkbenchJson.integer(root.get("chatContext").get("chatId"),1,Long.MAX_VALUE,"bad_targets");
        if(root.hasNonNull("attachmentIds"))WorkbenchJson.array(root.get("attachmentIds"),4,"bad_plan_node").forEach(i->WorkbenchJson.id(i));
        WorkbenchJson.integer(wb.get("version"), 2, 2, "bad_version");
        WorkbenchJson.enumValue(wb.get("executionMode"), Set.of("auto", "single", "manual"), "bad_mode");
        JsonNode goals = WorkbenchJson.array(wb.get("goals"), 4, "bad_goals");
        goals.forEach(g -> WorkbenchJson.enumValue(g, Set.copyOf(GOALS), "bad_goals"));
        String mode = wb.get("executionMode").textValue();
        if (!"auto".equals(mode) && goals.isEmpty()) throw WorkbenchException.invalid("bad_goals");
        WorkbenchJson.enumValue(wb.get("historyMode"), Set.of("day1", "day7", "all", "custom"), "bad_history_mode");
        if ("custom".equals(wb.get("historyMode").textValue())
                && (!time.hasNonNull("fromInclusive") || !time.hasNonNull("toExclusive")))
            throw WorkbenchException.invalid("bad_history_mode");
        WorkbenchJson.enumValue(wb.get("mediaPolicy"), Set.of("metadata_only"), "bad_media_policy");
        ArrayList<Long> roleIds = new ArrayList<>();
        WorkbenchJson.array(wb.get("roleProfileIds"), 8, "bad_role_profile").forEach(i -> {
            long id = WorkbenchJson.integer(i, 1, Long.MAX_VALUE, "bad_role_profile");
            if (!roleIds.contains(id)) roleIds.add(id);
        });
        for (Long id : roleIds) profiles.requireEnabledOwner(actor, id);
        if ("manual".equals(mode) && roleIds.isEmpty()) throw WorkbenchException.invalid("bad_role_profile");
        String zone = WorkbenchJson.text(time.get("timeZone"), 128, "missing_timezone");
        if (zone.isBlank()) throw WorkbenchException.invalid("missing_timezone");
        JsonNode targets = WorkbenchJson.array(selection.get("targets"), 8, "bad_targets");
        if (targets.isEmpty()) throw WorkbenchException.invalid("empty_selection");
        targets.forEach(t -> {
            clientKeys(t, "type,id");
            if (t.size() != 2) throw WorkbenchException.invalid("bad_targets");
            WorkbenchJson.enumValue(t.get("type"), Set.of("contact", "group"), "bad_targets");
            WorkbenchJson.integer(t.get("id"), 1, Long.MAX_VALUE, "bad_targets");
        });
        try {
            if (!ZoneId.getAvailableZoneIds().contains(zone)) throw WorkbenchException.invalid("bad_time_range");
            Instant from = instant(time.get("fromInclusive")), to = instant(time.get("toExclusive"));
            if (from != null && to != null && !from.isBefore(to)) throw WorkbenchException.invalid("bad_time_range");
        } catch (java.time.DateTimeException e) { throw WorkbenchException.invalid("bad_time_range"); }
        // Exactly one Selection conversion, after the raw checks above. The
        // legacy decoder does not get another chance to default this field.
        ScopeDtos.Selection converted;
        try { converted = mapper.treeToValue(selection, ScopeDtos.Selection.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) { throw WorkbenchException.invalid("bad_time_range"); }
        converted = new ScopeDtos.Selection(converted.targets().stream().distinct()
                .sorted(java.util.Comparator.comparing(ScopeDtos.Target::type).thenComparing(ScopeDtos.Target::id)).toList(), converted.timeRange());
        ObjectNode copy = root.deepCopy(); copy.remove(List.of("workbench", "scopeSelection"));
        AgentSessionAndChatDtos.SessionChatRequest request = decode(copy); request.setScopeSelection(converted);
        List<String> canonicalGoals = GOALS.stream().filter(g -> { for (JsonNode n : goals) if (g.equals(n.textValue())) return true; return false; }).toList();
        var options = new WorkbenchDtos.WorkbenchRequest(2, mode, canonicalGoals, wb.get("historyMode").textValue(), "metadata_only", roleIds);
        request.setWorkbench(options); validate(request);
        return new WorkbenchDtos.ParsedChatRequest(request, options);
    }
    private AgentSessionAndChatDtos.SessionChatRequest decode(JsonNode root) {
        try { return mapper.treeToValue(root, AgentSessionAndChatDtos.SessionChatRequest.class); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new org.springframework.http.converter.HttpMessageNotReadableException("Invalid chat request", e); }
    }
    private void validate(AgentSessionAndChatDtos.SessionChatRequest request) {
        var errors = new org.springframework.validation.BeanPropertyBindingResult(request, "request");
        for (var violation : validator.validate(request))
            errors.rejectValue(violation.getPropertyPath().toString(), "validation", violation.getMessage());
        if (errors.hasErrors()) throw new WorkbenchValidationException(errors);
    }
    private static Instant instant(JsonNode n) {
        if (n == null || n.isNull()) return null;
        Instant i = Instant.parse(WorkbenchJson.text(n, 64, "bad_time_range"));
        if (i.getNano() % 1_000_000 != 0) throw WorkbenchException.invalid("bad_time_range"); return i;
    }
    private static void clientKeys(JsonNode n, String names) {
        WorkbenchJson.object(n, "not_object"); Set<String> allowed = Set.of(names.split(","));
        n.fieldNames().forEachRemaining(k -> { if (!allowed.contains(k)) throw WorkbenchException.invalid("unknown_key"); });
    }
}
