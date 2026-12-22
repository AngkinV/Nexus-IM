package com.nexus.chat.service.terminal;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Public wire types are deliberately disjoint from Nexus's internal Agent sessions/runs. */
public final class TerminalDtos {
    private TerminalDtos() {}
    public static final String CODEX_PROTOCOL_COMMIT = "9cba57fcb74d4c6fece8140ad4bc11ee0f7fc255";
    public static final Map<String, String> CODEX_CONTROL_SEMANTICS = Map.of(
            "send", "active-turn-steer", "stop", "interrupt-await-interrupted-event",
            "reconnect", "reattach-best-effort-observation-replay");
    public record RegisterHost(String hostId, String name, String location, boolean confirmed) {}
    public record Connect(String hostId, String connectorInstanceId) {}
    public record TargetReport(String externalSessionId, String instanceId, String kind, String product, String name,
                               String taskState, String activeTurnId, List<String> capabilities, String unsupportedReason,
                               String protocolCommit, String serverUserAgent, boolean protocolVerified) {
        /** Compatibility for connectors that predate the explicit product field; never infer product from kind. */
        public TargetReport(String externalSessionId, String instanceId, String kind, String name,
                            String taskState, String activeTurnId, List<String> capabilities, String unsupportedReason,
                            String protocolCommit, String serverUserAgent, boolean protocolVerified) {
            this(externalSessionId, instanceId, kind, "unknown", name, taskState, activeTurnId, capabilities,
                    unsupportedReason, protocolCommit, serverUserAgent, protocolVerified);
        }
        public TargetReport(String externalSessionId, String instanceId, String kind, String name,
                            String taskState, String activeTurnId, List<String> capabilities, String unsupportedReason) {
            this(externalSessionId, instanceId, kind, "unknown", name, taskState, activeTurnId, capabilities,
                    unsupportedReason, null, null, false);
        }
    }
    public record EventReport(String externalSessionId, String instanceId, long targetGeneration, long sequence, String type,
                              String text, String turnId, String taskState, Instant occurredAt, boolean sourceGap) {}
    public record ReceiptReport(String targetId, String instanceId, long targetGeneration, String requestId, String status,
                                String code, String turnId) {}
    public record Exchange(String hostId, String connectorInstanceId, String hostEpoch, List<TargetReport> targets,
                           List<EventReport> events, List<ReceiptReport> receipts) {}
    public record Binding(String hostEpoch, String externalSessionId, String instanceId, long targetGeneration) {}
    public record GrantRequest(String hostEpoch, String externalSessionId, String instanceId, long targetGeneration, String action,
                               String expectedTurnId, boolean confirmed) {}
    public record CommandRequest(String requestId, String hostEpoch, String externalSessionId, String instanceId, long targetGeneration,
                                 String action, String input, String expectedTurnId, String grantId, boolean confirmed) {}
    public record Claim(String hostId, String connectorInstanceId, String hostEpoch, String targetId,
                        String externalSessionId, String instanceId, long targetGeneration, String requestId,
                        String grantId, String expectedTurnId) {}
    public record HostView(String hostId, String name, String location, String connectionState, String hostEpoch,
                           Instant lastSeenAt, boolean registered) {}
    public record TargetView(String targetId, String hostId, String hostName, String location, String hostEpoch,
                             String externalSessionId, String instanceId, long targetGeneration, String kind, String product, String name,
                             String connectionState, String taskState, String activeTurnId, List<String> capabilities,
                             String unsupportedReason, Instant lastSeenAt, long cursor, long firstCursor,
                             String protocolCommit, String serverUserAgent, Map<String, String> controlSemantics) {}
    public record Event(long cursor, long sequence, String instanceId, String type, String text,
                        String turnId, Instant occurredAt, boolean sourceGap) {}
    public record EventPage(String targetId, String hostEpoch, String instanceId, long targetGeneration, List<Event> events,
                            long cursor, String nextCursor, long firstCursor, boolean gap, boolean hasMore) {}
    public record Receipt(String requestId, String targetId, String instanceId, long targetGeneration, String action, String status,
                          String code, String turnId, Instant createdAt, Instant updatedAt) {}
    public record Dispatch(String hostId, String connectorInstanceId, String targetId, String hostEpoch,
                           String externalSessionId, String instanceId, long targetGeneration,
                           String requestId, String grantId, String action, String controlSemantics, String protocolCommit,
                           String input, String expectedTurnId, Instant expiresAt) {}
    public record EventAck(String externalSessionId, String instanceId, long targetGeneration, long sequence) {}
    public record ReceiptAck(String targetId, String instanceId, long targetGeneration, String requestId) {}
    public record ExchangeResult(List<TargetView> targets, List<Dispatch> commands,
                                 List<EventAck> eventAcks, List<ReceiptAck> receiptAcks) {}
}
