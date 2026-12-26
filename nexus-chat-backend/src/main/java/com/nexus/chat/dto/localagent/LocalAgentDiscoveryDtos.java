package com.nexus.chat.dto.localagent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public final class LocalAgentDiscoveryDtos {
    private LocalAgentDiscoveryDtos() {
    }

    public record DiscoveryResponse(String status, String message, List<ProcessDto> processes, List<SessionDto> sessions,
                                    List<ObservationErrorDto> observationErrors,
                                    @JsonInclude(JsonInclude.Include.NON_NULL) String authorizationEpoch) {
        public DiscoveryResponse {
            processes = List.copyOf(processes);
            sessions = List.copyOf(sessions);
            observationErrors = List.copyOf(observationErrors);
        }
        public DiscoveryResponse(String status, String message, List<ProcessDto> processes, List<SessionDto> sessions,
                                 List<ObservationErrorDto> observationErrors) {
            this(status, message, processes, sessions, observationErrors, null);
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

    public record ProductConsent(boolean workspaceBinding, boolean terminalFocus) {}

    public record NativeProcessMetadata(long pid, long uid, long startEpochSeconds, long startNanos,
                                        String executable, String executablePath) {}

    /** Observation metadata, NOT a Terminal TargetView or a control/attach capability. */
    public record SessionDto(String id, String agentKind, String sessionId, String lifecycle, String source,
                             String instanceId, long lifecycleGeneration, String processId, boolean processAlive,
                             String event, String startSource, String startedAt, String observedAt,
                             String taskState, List<String> capabilities, boolean observationOnly,
                             String cwd, String sessionFile, String controllingTty,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String authorizationEpoch) {
        public SessionDto { capabilities = List.copyOf(capabilities); }
        public SessionDto(String id, String agentKind, String sessionId, String lifecycle, String source,
                          String instanceId, long lifecycleGeneration, String processId, boolean processAlive,
                          String event, String startSource, String startedAt, String observedAt,
                          String taskState, List<String> capabilities, boolean observationOnly,
                          String cwd, String sessionFile, String controllingTty) {
            this(id, agentKind, sessionId, lifecycle, source, instanceId, lifecycleGeneration, processId, processAlive,
                    event, startSource, startedAt, observedAt, taskState, capabilities, observationOnly, cwd, sessionFile, controllingTty, null);
        }
        public SessionDto(String id, String agentKind, String sessionId, String lifecycle, String source,
                          String instanceId, long lifecycleGeneration, String processId, boolean processAlive,
                          String event, String startSource, String startedAt, String observedAt,
                          String taskState, List<String> capabilities, boolean observationOnly, String authorizationEpoch) {
            this(id, agentKind, sessionId, lifecycle, source, instanceId, lifecycleGeneration, processId, processAlive,
                    event, startSource, startedAt, observedAt, taskState, capabilities, observationOnly, null, null, null, authorizationEpoch);
        }
        public SessionDto(String id, String agentKind, String sessionId, String lifecycle, String source,
                          String instanceId, long lifecycleGeneration, String processId, boolean processAlive,
                          String event, String startSource, String startedAt, String observedAt,
                          String taskState, List<String> capabilities, boolean observationOnly) {
            this(id, agentKind, sessionId, lifecycle, source, instanceId, lifecycleGeneration, processId, processAlive,
                    event, startSource, startedAt, observedAt, taskState, capabilities, observationOnly, null, null, null);
        }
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
