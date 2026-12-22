package com.nexus.chat.dto.localagent;

import java.util.List;

public final class LocalAgentDiscoveryDtos {
    private LocalAgentDiscoveryDtos() {
    }

    public record DiscoveryResponse(String status, String message, List<ProcessDto> processes, List<SessionDto> sessions,
                                    List<ObservationErrorDto> observationErrors) {
        public DiscoveryResponse {
            processes = List.copyOf(processes);
            sessions = List.copyOf(sessions);
            observationErrors = List.copyOf(observationErrors);
        }
        public DiscoveryResponse(String status, String message, List<ProcessDto> processes, List<SessionDto> sessions) {
            this(status, message, processes, sessions, List.of());
        }
        public DiscoveryResponse(String status, String message, List<ProcessDto> processes) {
            this(status, message, processes, List.of());
        }
    }

    /** Fixed diagnostic codes only: never include registry contents, paths or account credentials. */
    public record ObservationErrorDto(String agentKind, String code) {}

    /** Observation metadata, NOT a Terminal TargetView or a control/attach capability. */
    public record SessionDto(String id, String agentKind, String sessionId, String lifecycle, String source,
                             String instanceId, long lifecycleGeneration, String processId, boolean processAlive,
                             String event, String startSource, String startedAt, String observedAt,
                             String taskState, List<String> capabilities, boolean observationOnly) {
        public SessionDto { capabilities = List.copyOf(capabilities); }
    }

    public record SetupResponse(String status, String accountId, boolean authorized, boolean bridgeRequired,
                                boolean observationOnly, String authorizationEpoch, String message) {}

    public record ProcessDto(
            String id,
            String agentKind,
            String status,
            String taskState,
            String sessionId,
            List<String> capabilities,
            boolean processAlive) {
        public ProcessDto {
            capabilities = List.copyOf(capabilities);
        }
    }
}
