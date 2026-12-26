package com.nexus.chat.dto.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import java.util.List;

/** WB-only server DTOs. Null keys are significant in the frozen strict schemas. */
public final class WorkbenchDtos {
    private WorkbenchDtos() {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record WorkbenchRequest(int version, String executionMode, List<String> goals,
            String historyMode, String mediaPolicy, List<Long> roleProfileIds) {
        public WorkbenchRequest {
            goals = List.copyOf(goals); roleProfileIds = List.copyOf(roleProfileIds);
        }
    }
    public record ParsedChatRequest(AgentSessionAndChatDtos.SessionChatRequest request,
                                   WorkbenchRequest workbench) {}
    /** Internal accepted context: fixed trusted ledger route, no future attempt. */
    public record AcceptedContext(long actorUserId,String sessionId,String runId,String invokeTraceId,
                                  ParsedChatRequest validatedRequest,String ledgerOwnerId,ObjectNode storeIdentity) {
        public AcceptedContext { storeIdentity=storeIdentity.deepCopy(); }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ActualCaller(Long actorUserId, String traceId, String sessionId, String runId,
            String attemptId, String agentId, String nodeId, ScopeDtos.AuthorizedScope scope) {}
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SemanticScope(List<Long> chatIds, List<Long> contactUserIds,
            Long fromInclusiveMs, Long toExclusiveMs, String timeZone, String visibilityPolicyVersion) {}
    public record TrustedBoundary(String manifestId, String snapshotId, long snapshotSeq,
            long chatId, long watermark, Long fromInclusiveMs, Long toExclusiveMs,
            String storageZone, long appendVersion, long mutationVersion) {}
    /** These trees have already passed the relevant strict schema validator;
     * not arbitrary dictionaries accepted from the model. */
    public record ApprovedUnit(ObjectNode definition, ObjectNode binding) {}
    public record VerifiedSummary(ObjectNode receipt, List<ObjectNode> completeSourceClosure,
                                  ObjectNode hold) {}
}
