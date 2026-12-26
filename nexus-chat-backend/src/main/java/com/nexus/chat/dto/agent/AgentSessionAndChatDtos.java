package com.nexus.chat.dto.agent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.Map;

public final class AgentSessionAndChatDtos {

    private AgentSessionAndChatDtos() {}

    @Data
    public static class CreateSessionRequest {
        @NotNull
        private AgentEnums.OperationType entryMode;
        @NotBlank
        private String title;
        private Long boundChatId;
        @Pattern(regexp = "^[A-Za-z0-9_-]{8,64}$")
        private String creationRequestId;
        /** Optional public parent session ID; not a message or retry parent. */
        @Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$", message = "must be 1-64 of A-Z a-z 0-9 _ -")
        private String parentSessionId;
        /** Optional source run in that parent; the service contract requires an owned parent. */
        @Pattern(regexp = "^[A-Za-z0-9_-]{8,64}$", message = "must be 8-64 of A-Z a-z 0-9 _ -")
        private String originRunId;
        /** Both fields are optional together; version 0 is a real first role version. */
        private Long presetId;
        private Long expectedPresetVersion;

        @com.fasterxml.jackson.annotation.JsonSetter("presetId")
        public void readPresetId(com.fasterxml.jackson.databind.JsonNode value) {
            presetId = presetInteger(value, false);
        }

        @com.fasterxml.jackson.annotation.JsonSetter("expectedPresetVersion")
        public void readExpectedPresetVersion(com.fasterxml.jackson.databind.JsonNode value) {
            expectedPresetVersion = presetInteger(value, true);
        }

        @com.fasterxml.jackson.annotation.JsonSetter("presetSnapshot")
        @com.fasterxml.jackson.annotation.JsonAlias({"presetSnapshotJson", "sessionPresetSnapshot"})
        public void rejectPresetSnapshot(com.fasterxml.jackson.databind.JsonNode ignored) {
            throw new IllegalArgumentException("Preset snapshot is server-owned; select an owned preset id and version");
        }

        private static Long presetInteger(com.fasterxml.jackson.databind.JsonNode value, boolean zeroAllowed) {
            if (value == null || value.isNull()) return null;
            if (!value.isIntegralNumber() || !value.canConvertToLong()
                    || value.longValue() < (zeroAllowed ? 0 : 1))
                throw new IllegalArgumentException("Invalid preset identity/version");
            return value.longValue();
        }
    }

    @Data
    public static class EnsureSyncSessionRequest {
        @NotNull
        private Long chatId;
        @NotBlank
        @Size(max = 128)
        private String sourceKey;
        @NotBlank
        @Size(max = 100)
        private String title;
        private AgentEnums.OperationType entryMode = AgentEnums.OperationType.ASSISTANT_CHAT;
    }

    /** A command's source, not a client read cursor or a permission to publish. */
    public enum SummarySource { MESSAGE_ANCHOR, READ_WATERMARK }

    @Data
    public static class SessionChatRequest {
        @com.fasterxml.jackson.annotation.JsonSetter("presetSnapshot")
        @com.fasterxml.jackson.annotation.JsonAlias({"presetSnapshotJson", "sessionPresetSnapshot"})
        public void rejectPresetSnapshot(com.fasterxml.jackson.databind.JsonNode ignored) {
            throw new IllegalArgumentException("Preset snapshot is immutable and is loaded from the owned session");
        }

        @NotNull
        private AgentEnums.OperationType operationType;
        private String input;
        /** Optional for legacy/from-here summaries; READ_WATERMARK must be selected explicitly. */
        private SummarySource summarySource;
        /** Only names are retained: READ_WATERMARK rejects extra client claims independent of JSON property order. */
        @JsonIgnore
        private final java.util.Set<String> unsupportedFields = new java.util.LinkedHashSet<>();
        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void ignoreUnsupportedField(String name, Object ignored) { unsupportedFields.add(name); }

        @JsonIgnore
        @jakarta.validation.constraints.AssertTrue(message = "input is required for ordinary turns and must be absent for READ_WATERMARK")
        public boolean isInputValid() {
            return summarySource == SummarySource.READ_WATERMARK ? input == null && unsupportedFields.isEmpty() : input != null && !input.isBlank();
        }
        @Valid
        private ChatContext chatContext;
        @Valid
        private Options options;
        /** Optional: override the user's default LLM provider for this request. */
        private Long providerId;
        /**
         * Module B: optional knowledge base bound to this turn. When set, the
         * Python orchestrator runs the user's query through knowledge_rag.retrieve
         * (filtered by both kbId and userId) and injects the top-K chunks into
         * the system prompt as a citable reference block.
         */
        private String linkedKbId;
        /**
         * Client-chosen identity of this turn. Optional: when absent the gateway makes one.
         * Its shape is validated so it can be used as a checkpoint key.
         */
        @Pattern(regexp = "^[A-Za-z0-9_-]{8,64}$", message = "must be 8-64 of A-Z a-z 0-9 _ -")
        private String runId;
        /** The run this one retries; the old answer stays. */
        @Pattern(regexp = "^[A-Za-z0-9_-]{8,64}$", message = "must be 8-64 of A-Z a-z 0-9 _ -")
        private String retryOfRunId;
        private com.nexus.chat.service.agent.scope.ScopeDtos.Selection scopeSelection;
        private Boolean scopeConfirmed;
        private Long expectedBindingVersion;
        @JsonIgnore
        private com.nexus.chat.service.agent.scope.ScopeDtos.AuthorizedScope authorizedScope;
        /** Validated server value only; clients cannot bypass the complete root parser. */
        @JsonIgnore
        private WorkbenchDtos.WorkbenchRequest workbench;
        @Min(1)
        private Long sourceMessageId;
        @Min(1)
        private Long replyToMessageId;
        /** CHAT_SUMMARY only: the selected ID; sequence/revision/time and end are resolved by Java. */
        @Min(1)
        private Long anchorMessageId;
        /** Only the run producer may populate these after checking current Scope and reference rows. */
        @JsonIgnore
        private List<Long> requiredMessageIds;
        /** Java-owned v1 range; READ_WATERMARK adds origin/readCursor/references, never a read/write grant. */
        @JsonIgnore
        private Map<String, Object> summaryContext;
        /** Attachments the client picked; Java resolves them into {@link #resolvedAttachments}. */
        @Size(max = 4, message = "at most 4 attachments")
        private List<String> attachmentIds;
        /**
         * Filled in by the server from the owned workspace. Ignored when a client sends it,
         * so an upload's text can only come from what was actually uploaded.
         */
        @JsonIgnore
        private List<Map<String, Object>> resolvedAttachments;
    }

    @Data
    public static class ResumeRequest {
        @com.fasterxml.jackson.annotation.JsonSetter("presetSnapshot")
        @com.fasterxml.jackson.annotation.JsonAlias({"presetSnapshotJson", "sessionPresetSnapshot"})
        public void rejectPresetSnapshot(com.fasterxml.jackson.databind.JsonNode ignored) {
            throw new IllegalArgumentException("Resume uses the immutable server preset, never a client snapshot");
        }

        private Boolean scopeConfirmed;
        private Long expectedBindingVersion;
        private Long providerId;
    }

    @Data
    public static class ChatContext {
        private Long chatId;
    }

    @Data
    public static class Options {
        private AgentEnums.Visibility visibility = AgentEnums.Visibility.PRIVATE_ONLY;
        private Integer maxOutputTokens;
        /** Exact request value, not a claim about the selected model's capability. */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private String reasoningEffort;
        /** Compatibility input only; never a new default or a vendor budget mapping. */
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
        private Boolean thinking;
        private static final java.util.Set<String> REASONING_EFFORTS =
                java.util.Set.of("none", "minimal", "low", "medium", "high", "xhigh", "max");

        @com.fasterxml.jackson.annotation.JsonSetter("reasoningEffort")
        public void readReasoningEffort(com.fasterxml.jackson.databind.JsonNode value) {
            if (value == null || value.isNull()) { setReasoningEffort(null); return; }
            if (!value.isTextual()) throw new IllegalArgumentException("Invalid reasoningEffort");
            setReasoningEffort(value.textValue());
        }

        public void setReasoningEffort(String value) {
            validateReasoning(value, thinking);
            reasoningEffort = value;
        }

        @com.fasterxml.jackson.annotation.JsonSetter("thinking")
        public void readThinking(com.fasterxml.jackson.databind.JsonNode value) {
            if (value == null || value.isNull()) { setThinking(null); return; }
            if (!value.isBoolean()) throw new IllegalArgumentException("Invalid thinking");
            setThinking(value.booleanValue());
        }

        public void setThinking(Boolean value) {
            validateReasoning(reasoningEffort, value);
            thinking = value;
        }

        public void validateReasoningEffort() { validateReasoning(reasoningEffort, thinking); }

        private static void validateReasoning(String effort, Boolean thinking) {
            if (effort == null) return;
            if (!REASONING_EFFORTS.contains(effort)) throw new IllegalArgumentException("Invalid reasoningEffort");
            if ((Boolean.FALSE.equals(thinking) && !"none".equals(effort))
                    || (Boolean.TRUE.equals(thinking) && "none".equals(effort))) {
                throw new IllegalArgumentException("reasoningEffort conflicts with thinking");
            }
        }

        @com.fasterxml.jackson.annotation.JsonSetter("maxOutputTokens")
        public void readMaxOutputTokens(com.fasterxml.jackson.databind.JsonNode value) {
            maxOutputTokens = com.nexus.chat.dto.ModelOutputTokens.parse(value);
        }
        @DecimalMin(value = "0.0", message = "must be between 0 and 2")
        @DecimalMax(value = "2.0", message = "must be between 0 and 2")
        private Double temperature = 0.2;
        @Min(value = 1, message = "must be at least 1")
        @Max(value = 32, message = "must be at most 32")
        private Integer maxIterations = 6;
        /** Opt-in: three analysts run concurrently and one synthesis answers. */
        private Boolean collaborationEnabled = false;
        /** Opt-in: the turn may search the web. */
        private Boolean webSearchEnabled = false;
    }

    @Data
    public static class ToolCallSummary {
        private String toolName;
        private String status;
        private Integer latencyMs;
    }

    @Data
    public static class TokenUsage {
        private Integer inputTokens;
        private Integer outputTokens;
        private Integer totalTokens;
    }

    @Data
    public static class ChatAnswerData {
        private String answer;
        private AgentEnums.OperationType operationType;
        private List<ToolCallSummary> toolCalls;
        private TokenUsage usage;
        private String finishReason;
        private Map<String, Object> raw;
    }
}
