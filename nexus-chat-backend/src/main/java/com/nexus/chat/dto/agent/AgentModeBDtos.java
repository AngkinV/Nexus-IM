package com.nexus.chat.dto.agent;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.Map;

public final class AgentModeBDtos {

    private AgentModeBDtos() {}

    @Data
    public static class SummarizeRequest {
        @Positive
        private Long providerId;
        @Size(min = 64, max = 64)
        @Pattern(regexp = "^[a-fA-F0-9]{64}$")
        private String expectedProviderRevision;
        @NotNull
        private AgentEnums.SummaryRangeType summaryRangeType;
        private Integer rangeValue;
        private String outputStyle = "BULLET";
        private AgentEnums.Visibility visibility = AgentEnums.Visibility.PRIVATE_ONLY;
    }

    @Data
    public static class TodoExtractRequest {
        @Positive
        private Long providerId;
        @Size(min = 64, max = 64)
        @Pattern(regexp = "^[a-fA-F0-9]{64}$")
        private String expectedProviderRevision;
        @NotNull
        private AgentEnums.SummaryRangeType summaryRangeType;
        private Integer rangeValue;
        private AgentEnums.Visibility visibility = AgentEnums.Visibility.PRIVATE_ONLY;
    }

    @Data
    public static class ReplySuggestRequest {
        @Positive
        private Long providerId;
        @Size(min = 64, max = 64)
        @Pattern(regexp = "^[a-fA-F0-9]{64}$")
        private String expectedProviderRevision;
        @Positive
        @NotNull
        private Long targetMessageId;
        private String tone = "PROFESSIONAL";
        private String length = "SHORT";
        private AgentEnums.Visibility visibility = AgentEnums.Visibility.PRIVATE_ONLY;
    }

    @Data
    public static class ReplyPublishRequest {
        @NotBlank
        @Size(max = 10000)
        private String draft;
        @Size(max = 128)
        private String clientMsgId;
        private Long replyToMessageId;
        private String source = "AGENT_REPLY_SUGGEST";
    }

    @Data
    public static class TodoItem {
        private String owner;
        private String task;
        private String dueAt;
        private Double confidence;
    }

    @Data
    public static class ReplySuggestData {
        private Long providerId;
        private String providerRevision;
        private Long targetMessageId;
        private Map<String, Object> readEvidence;
        private String draft;
        private List<String> alternatives;
    }
}
