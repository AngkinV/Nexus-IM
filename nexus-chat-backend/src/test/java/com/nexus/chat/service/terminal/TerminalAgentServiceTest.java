package com.nexus.chat.service.terminal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZoneId;
import java.util.List;

import static com.nexus.chat.service.terminal.TerminalDtos.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pure in-memory regression source: no Spring context, environment credentials or network. */
class TerminalAgentServiceTest {
    private static final String EMOJI = "\uD83D\uDE00";
    private static final String FIXTURE_TOKEN = "fixture-only-".repeat(4);
    private TerminalAgentService service;
    private String epoch;
    private TerminalConnectorProperties.HostBinding policy;
    private MutableClock clock;
    private static final String UA = "fixture-codex-pinned";
    private static final class MutableClock extends Clock {
        Instant instant = Instant.parse("2026-12-16T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
        void advance(long seconds) { instant = instant.plusSeconds(seconds); }
    }

    @BeforeEach
    void prepare() {
        var config = new TerminalConnectorProperties();
        config.setEnabled(true);
        var binding = new TerminalConnectorProperties.HostBinding(); policy = binding; clock = new MutableClock();
        binding.setOwnerUserId(7L);
        binding.setCredentialEnv("TERMINAL_TEST_CREDENTIAL");
        config.getHosts().put("host_1", binding);
        service = new TerminalAgentService(config, clock, ignored -> FIXTURE_TOKEN);
        service.register(7L, new RegisterHost("host_1", "Fixture host", "local", true));
        epoch = service.connect("Bearer " + FIXTURE_TOKEN, new Connect("host_1", "connector_1")).hostEpoch();
    }

    private TargetReport report(String name) {
        return new TargetReport("thread_1", "instance_1", "codex", name, "unknown", null, List.of(), null);
    }

    private ExchangeResult exchange(String name, List<EventReport> events) {
        return service.exchange("Bearer " + FIXTURE_TOKEN,
                new Exchange("host_1", "connector_1", epoch, List.of(report(name)), events, List.of()));
    }

    private EventReport event(long generation, long sequence, String text) {
        return new EventReport("thread_1", "instance_1", generation, sequence, "item/agentMessage/delta", text, null, null, null, false);
    }

    @Test
    void explicitProductIsPreservedAndLegacyReportsNeverInferItFromKind() {
        assertEquals("unknown", report("Legacy report").product());
        TargetReport codex = new TargetReport("thread_1", "instance_1", "codex", "codex", "Fixture thread",
                "unknown", null, List.of(), null, null, null, false);
        TargetView target = controlledExchange(codex, List.of(), List.of()).targets().get(0);
        assertEquals("codex", target.product());
        TargetReport invalid = new TargetReport("thread_1", "instance_1", "codex", "not a product", "Fixture thread",
                "unknown", null, List.of(), null, null, null, false);
        assertEquals("TERMINAL_INVALID_PRODUCT", assertThrows(ResponseStatusException.class,
                () -> controlledExchange(invalid, List.of(), List.of())).getReason());
    }

    @Test
    void acceptsExactUtf16BoundariesForBmpEmojiAndMixedText() {
        String[] names = {"a".repeat(160), EMOJI.repeat(80), "a".repeat(158) + EMOJI};
        String[] texts = {"a".repeat(4096), EMOJI.repeat(2048), "a".repeat(4094) + EMOJI};
        long sequence = 0;
        for (int i = 0; i < names.length; i++) {
            TargetView target = exchange(names[i], List.of()).targets().get(0);
            var result = exchange(names[i], List.of(event(target.targetGeneration(), ++sequence, texts[i])));
            assertEquals(names[i], result.targets().get(0).name());
            assertEquals(1, result.eventAcks().size());
            EventPage page = service.events(7L, target.targetId(), epoch, "instance_1", target.targetGeneration(), "", 100);
            assertEquals(texts[i], page.events().get(page.events().size() - 1).text());
        }
    }

    @Test
    void rejectsOverlongOrUnpairedSurrogateNames() {
        for (String name : List.of("a".repeat(161), EMOJI.repeat(81), "a".repeat(159) + "\uD83D", "\uDE00")) {
            var error = assertThrows(ResponseStatusException.class, () -> exchange(name, List.of()));
            assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
            assertEquals("TERMINAL_INVALID_TEXT", error.getReason());
        }
    }

    @Test
    void rejectsOverlongOrUnpairedSurrogateEventsButKeepsEmptyEventsValid() {
        TargetView target = exchange("Fixture thread", List.of()).targets().get(0);
        for (String text : List.of("a".repeat(4097), EMOJI.repeat(2049), "a".repeat(4095) + "\uD83D", "\uDE00")) {
            var error = assertThrows(ResponseStatusException.class,
                    () -> exchange("Fixture thread", List.of(event(target.targetGeneration(), 1, text))));
            assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
            assertEquals("TERMINAL_EVENT_INVALID", error.getReason());
        }
        assertEquals(1, exchange("Fixture thread", List.of(event(target.targetGeneration(), 1, ""))).eventAcks().size());
    }

    private TargetReport controlledReport(String instance, String state, String turn) {
        List<String> caps = "running".equals(state) ? List.of("send", "stop") : List.of("reconnect");
        return new TargetReport("thread_1", instance, "codex", "Fixture thread", state, turn, caps, null,
                CODEX_PROTOCOL_COMMIT, UA, true);
    }
    private ExchangeResult controlledExchange(TargetReport report, List<EventReport> events, List<ReceiptReport> receipts) {
        return service.exchange("Bearer " + FIXTURE_TOKEN,
                new Exchange("host_1", "connector_1", epoch, List.of(report), events, receipts));
    }
    private TargetView controlTarget() {
        policy.setCodexControlEnabled(true); policy.setCodexProtocolCommit(CODEX_PROTOCOL_COMMIT); policy.setCodexUserAgents(List.of(UA));
        return controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of()).targets().get(0);
    }
    private GrantRequest grantRequest(TargetView t, String action) {
        return new GrantRequest(epoch, t.externalSessionId(), t.instanceId(), t.targetGeneration(), action, t.activeTurnId(), true);
    }
    private CommandRequest request(TargetView t, String action, String requestId, String grantId) {
        return new CommandRequest(requestId, epoch, t.externalSessionId(), t.instanceId(), t.targetGeneration(), action,
                "send".equals(action) ? "Fixture input" : "", t.activeTurnId(), grantId, true);
    }
    private CommandRequest authorized(TargetView t, String action, String requestId) {
        String grantId = (String) service.grant(7L, t.targetId(), grantRequest(t, action)).get("grantId");
        return request(t, action, requestId, grantId);
    }
    private Dispatch claim(TargetView t, CommandRequest request) {
        controlledExchange(controlledReport(t.instanceId(), "running", "turn_1"), List.of(), List.of());
        return service.claim("Bearer " + FIXTURE_TOKEN, new Claim("host_1", "connector_1", epoch, t.targetId(),
                t.externalSessionId(), t.instanceId(), t.targetGeneration(), request.requestId(), request.grantId(), request.expectedTurnId()));
    }
    private void denied(String reason, Runnable operation) {
        assertEquals(reason, assertThrows(ResponseStatusException.class, operation::run).getReason());
    }

    @Test
    void ownerHostIdentityAndPerActionGrantAreRequired() {
        TargetView t = controlTarget();
        assertEquals(List.of("send", "stop"), t.capabilities());
        denied("TERMINAL_TARGET_NOT_FOUND", () -> service.grant(8L, t.targetId(), grantRequest(t, "send")));
        denied("TERMINAL_CONNECTOR_DENIED", () -> service.exchange("Bearer invalid", new Exchange("host_1", "connector_1", epoch, List.of(), List.of(), List.of())));
        denied("TERMINAL_CONNECTION_EXPIRED", () -> service.exchange("Bearer " + FIXTURE_TOKEN, new Exchange("host_1", "other_connector", epoch, List.of(), List.of(), List.of())));
        denied("TERMINAL_GRANT_REQUIRED", () -> service.command(7L, t.targetId(), request(t, "send", "request_missing", "missing")));
        CommandRequest request = authorized(t, "send", "request_granted");
        assertEquals("queued", service.command(7L, t.targetId(), request).status());
        Dispatch dispatch = claim(t, request);
        assertEquals(CODEX_PROTOCOL_COMMIT, dispatch.protocolCommit());
        assertEquals("active-turn-steer", dispatch.controlSemantics());
        denied("TERMINAL_CLAIM_DENIED", () -> claim(t, request));
    }

    @Test
    void sameRequestIsIdempotentAndDifferentPayloadConflictsWithoutRedispatch() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "send", "request_once");
        Receipt first = service.command(7L, t.targetId(), request);
        assertEquals(first, service.command(7L, t.targetId(), request));
        CommandRequest different = new CommandRequest(request.requestId(), epoch, t.externalSessionId(), t.instanceId(), t.targetGeneration(),
                "send", "Different payload", "turn_1", request.grantId(), true);
        denied("TERMINAL_IDEMPOTENCY_CONFLICT", () -> service.command(7L, t.targetId(), different));
        assertEquals(1, controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of()).commands().size());
        assertEquals(0, controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of()).commands().size());
    }

    @Test
    void pinOrUserAgentChangeImmediatelyClosesControlIncludingQueuedClaims() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "send", "request_policy");
        service.command(7L, t.targetId(), request);
        policy.setCodexUserAgents(List.of("other-version"));
        assertTrue(service.target(7L, t.targetId()).capabilities().isEmpty());
        denied("TERMINAL_UNSUPPORTED", () -> service.grant(7L, t.targetId(), grantRequest(t, "send")));
        assertTrue(controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of()).commands().isEmpty());
        assertEquals("rejected", service.receipts(7L, t.targetId()).get(0).status());
    }

    @Test
    void oldGenerationEventsCursorsReceiptsAndGrantsCannotCrossAnInstanceReplacement() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "send", "request_old");
        service.command(7L, t.targetId(), request); claim(t, request);
        String cursor = service.events(7L, t.targetId(), epoch, t.instanceId(), t.targetGeneration(), "", 50).nextCursor();
        TargetView newer = controlledExchange(controlledReport("instance_2", "running", "turn_1"), List.of(), List.of()).targets().get(0);
        assertTrue(newer.targetGeneration() > t.targetGeneration());
        var late = controlledExchange(controlledReport("instance_2", "running", "turn_1"), List.of(event(t.targetGeneration(), 1, "obsolete")),
                List.of(new ReceiptReport(t.targetId(), t.instanceId(), t.targetGeneration(), request.requestId(), "accepted", "TURN_STEER_ACCEPTED", "turn_1")));
        assertTrue(late.eventAcks().isEmpty()); assertTrue(late.receiptAcks().isEmpty());
        denied("TERMINAL_CURSOR_EXPIRED", () -> service.events(7L, newer.targetId(), epoch, newer.instanceId(), newer.targetGeneration(), cursor, 50));
        denied("TERMINAL_STALE_BINDING", () -> service.grant(7L, t.targetId(), grantRequest(t, "send")));
        assertEquals("unknown", service.receipts(7L, t.targetId()).get(0).status());
    }

    @Test
    void interruptAcceptedStaysPendingUntilMatchingInterruptedEventEvenIfReceiptArrivesLate() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "stop", "request_interrupt");
        service.command(7L, t.targetId(), request); claim(t, request);
        ReceiptReport accepted = new ReceiptReport(t.targetId(), t.instanceId(), t.targetGeneration(), request.requestId(), "accepted", "INTERRUPT_ACCEPTED_AWAIT_EVENT", "turn_1");
        controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of(accepted));
        assertEquals("accepted", service.receipts(7L, t.targetId()).get(0).status());
        assertEquals("running", service.target(7L, t.targetId()).taskState());
        assertTrue(service.target(7L, t.targetId()).capabilities().isEmpty());
        EventReport stopped = new EventReport("thread_1", "instance_1", t.targetGeneration(), 1, "turn/completed", "", "turn_1", "interrupted", null, false);
        controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(stopped), List.of(accepted));
        Receipt receipt = service.receipts(7L, t.targetId()).get(0);
        assertEquals("interrupted", receipt.status()); assertEquals("TURN_INTERRUPTED", receipt.code()); assertEquals("turn_1", receipt.turnId());
        assertEquals("interrupted", service.target(7L, t.targetId()).taskState());
        assertNull(service.target(7L, t.targetId()).activeTurnId());
    }

    private void assertStopNotConfirmedAfterTerminalTurn(String terminalState) {
        TargetView t = controlTarget(); CommandRequest stop = authorized(t, "stop", "request_stop_" + terminalState);
        service.command(7L, t.targetId(), stop); claim(t, stop);
        ReceiptReport accepted = new ReceiptReport(t.targetId(), t.instanceId(), t.targetGeneration(), stop.requestId(),
                "accepted", "INTERRUPT_ACCEPTED_AWAIT_EVENT", "turn_1");
        controlledExchange(controlledReport("instance_1", "running", "turn_1"), List.of(), List.of(accepted));
        EventReport terminal = new EventReport("thread_1", "instance_1", t.targetGeneration(), 1,
                "turn/completed", "", "turn_1", terminalState, null, false);
        TargetView ended = controlledExchange(controlledReport("instance_1", terminalState, null), List.of(terminal), List.of(accepted))
                .targets().get(0);
        Receipt receipt = service.receipts(7L, t.targetId()).get(0);
        assertEquals("rejected", receipt.status());
        assertEquals("INTERRUPT_NOT_CONFIRMED_TURN_TERMINATED", receipt.code());
        assertEquals("turn_1", receipt.turnId());
        assertEquals(terminalState, ended.taskState());
        assertEquals(List.of("reconnect"), ended.capabilities());
        CommandRequest reconnect = authorized(ended, "reconnect", "request_reconnect_" + terminalState);
        assertEquals("queued", service.command(7L, ended.targetId(), reconnect).status());
    }

    @Test
    void completedTurnResolvesStopAsNotConfirmedAndAllowsReconnect() {
        assertStopNotConfirmedAfterTerminalTurn("completed");
    }

    @Test
    void failedTurnResolvesStopAsNotConfirmedAndAllowsReconnect() {
        assertStopNotConfirmedAfterTerminalTurn("failed");
    }

    @Test
    void aCompletedSnapshotDoesNotProveInterruptionAndLostResponseRemainsUnknown() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "stop", "request_unknown");
        service.command(7L, t.targetId(), request); claim(t, request);
        controlledExchange(controlledReport("instance_1", "completed", null), List.of(),
                List.of(new ReceiptReport(t.targetId(), t.instanceId(), t.targetGeneration(), request.requestId(), "unknown", "UPSTREAM_OUTCOME_UNKNOWN", null)));
        assertEquals("unknown", service.receipts(7L, t.targetId()).get(0).status());
        assertEquals("unknown", service.command(7L, t.targetId(), request).status());
        denied("TERMINAL_OUTCOME_UNKNOWN", () -> service.grant(7L, t.targetId(), new GrantRequest(epoch, "thread_1", "instance_1", t.targetGeneration(), "reconnect", null, true)));
        assertTrue(controlledExchange(controlledReport("instance_1", "completed", null), List.of(), List.of()).commands().isEmpty());
    }

    @Test
    void changedTurnExpiredLeaseAndRevokedGrantNeverReachConnector() {
        TargetView t = controlTarget(); CommandRequest request = authorized(t, "send", "request_turn");
        service.command(7L, t.targetId(), request);
        var changed = controlledExchange(controlledReport("instance_1", "running", "turn_2"), List.of(), List.of());
        assertTrue(changed.commands().isEmpty());
        assertEquals("rejected", service.receipts(7L, t.targetId()).get(0).status());
        TargetView current = service.target(7L, t.targetId());
        CommandRequest revoke = authorized(current, "send", "request_revoke"); service.command(7L, t.targetId(), revoke);
        service.revokeGrant(7L, t.targetId());
        assertEquals("rejected", service.receipts(7L, t.targetId()).get(1).status());
        clock.advance(16);
        assertEquals("unknown", service.target(7L, t.targetId()).taskState());
        denied("TERMINAL_CONNECTION_EXPIRED", () -> controlledExchange(controlledReport("instance_1", "running", "turn_2"), List.of(), List.of()));
    }

    @Test
    void defaultOrUnsupportedProtocolNeverExposesControlsAndIdleOnlyReattaches() {
        TargetView readonly = exchange("Fixture thread", List.of()).targets().get(0);
        assertTrue(readonly.capabilities().isEmpty());
        controlTarget();
        TargetView idle = controlledExchange(controlledReport("instance_1", "idle", null), List.of(), List.of()).targets().get(0);
        assertEquals(List.of("reconnect"), idle.capabilities());
        denied("TERMINAL_UNSUPPORTED", () -> service.grant(7L, idle.targetId(), grantRequest(idle, "send")));
        CommandRequest request = authorized(idle, "reconnect", "request_reattach");
        assertEquals("queued", service.command(7L, idle.targetId(), request).status());
    }
}
