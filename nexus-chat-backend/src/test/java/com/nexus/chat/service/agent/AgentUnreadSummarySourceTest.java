package com.nexus.chat.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.agent.AgentScopeTestDouble;
import com.nexus.chat.dto.agent.AgentEnums;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.agent.AgentScopeGrantRepository;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** SOURCE ONLY: actual DTO + existing Scope service/test repository boundary. No HTTP/model/DB execution in this batch. */
class AgentUnreadSummarySourceTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private static final String SID = "as_unread_source";

    @BeforeEach
    void currentUser() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L, "synthetic", List.of()));
    }
    @AfterEach
    void clearUser() { SecurityContextHolder.clearContext(); }

    private AgentSessionAndChatDtos.SessionChatRequest dto(String json) throws Exception {
        return mapper.readValue(json, AgentSessionAndChatDtos.SessionChatRequest.class);
    }

    @Test
    void explicitReadSourceNeedsNoClientInputAndNeverDeserializesAProtectedSnapshot() throws Exception {
        var request = dto("""
                {"operationType":"CHAT_SUMMARY","summarySource":"READ_WATERMARK","chatContext":{"chatId":5},
                 "runId":"run_unread_source","expectedBindingVersion":1,
                 "summaryContext":{"readCursor":{"readWatermark":999}},"requiredMessageIds":[999],
                 "authorizedScope":{"grantId":"client-grant"},"resolvedAttachments":[{"content":"client body"}]}
                """);
        assertTrue(request.isInputValid()); assertNull(request.getInput());
        assertEquals(AgentSessionAndChatDtos.SummarySource.READ_WATERMARK, request.getSummarySource());
        assertNull(request.getSummaryContext()); assertNull(request.getRequiredMessageIds());
        assertNull(request.getAuthorizedScope()); assertNull(request.getResolvedAttachments());
        var json = mapper.valueToTree(request);
        for (String key : List.of("inputValid", "unsupportedFields", "summaryContext", "requiredMessageIds", "authorizedScope",
                "readWatermark", "readCursor", "reader", "userId", "writeAuthorization")) assertFalse(json.has(key), key);
    }

    @Test
    void extraReadClaimsAreRejectedIndependentOfPropertyOrderAndTheirValuesAreNotRetained() throws Exception {
        for (String key : List.of("readWatermark", "readCursor", "reader", "userId", "uid", "content", "confirmed", "origin",
                "writeGrant", "writeAuthorization", "throughMessageId")) {
            for (boolean first : List.of(true, false)) {
                String source = "\"operationType\":\"CHAT_SUMMARY\",\"summarySource\":\"READ_WATERMARK\"";
                String claim = "\"" + key + "\":{\"body\":\"DO_NOT_RETAIN_CLIENT_TEXT\"}";
                var request = dto("{" + (first ? claim + "," + source : source + "," + claim) + "}");
                assertFalse(request.isInputValid(), key);
                assertEquals(java.util.Set.of(key), request.getUnsupportedFields());
                assertFalse(mapper.writeValueAsString(request).contains("DO_NOT_RETAIN_CLIENT_TEXT"));
            }
        }
        var body = dto("{\"operationType\":\"CHAT_SUMMARY\",\"summarySource\":\"READ_WATERMARK\",\"input\":\"client text\"}");
        assertFalse(body.isInputValid());
        assertThrows(Exception.class, () -> dto("{\"operationType\":\"CHAT_SUMMARY\",\"summarySource\":\"UNKNOWN\"}"));
    }

    @Test
    void legacyInputAndMessageAnchorAliasesRemainOrdinaryTurnsNotUnreadCommands() throws Exception {
        var legacy = dto("{\"operationType\":\"CHAT_SUMMARY\",\"input\":\"original summary\"}");
        assertTrue(legacy.isInputValid()); assertNull(legacy.getSummarySource());
        var anchor = dto("{\"operationType\":\"CHAT_SUMMARY\",\"summarySource\":\"MESSAGE_ANCHOR\",\"input\":\"from here\",\"sourceMessageId\":101}");
        assertTrue(anchor.isInputValid()); assertEquals(101L, anchor.getSourceMessageId()); assertNull(anchor.getAnchorMessageId());
        for (var operation : List.of(AgentEnums.OperationType.CHAT_SUMMARY, AgentEnums.OperationType.REPLY_SUGGEST, AgentEnums.OperationType.ASSISTANT_CHAT)) {
            var request = new AgentSessionAndChatDtos.SessionChatRequest(); request.setOperationType(operation);
            assertFalse(request.isInputValid()); request.setInput("  "); assertFalse(request.isInputValid());
            request.setInput("original USER input"); assertTrue(request.isInputValid());
        }
    }

    @Test
    void currentLiveScopeIsInheritedWithItsExactTimeBoundsAndANewServerOwnedRunUuid() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        var range = new ScopeDtos.TimeRange(Instant.parse("2026-12-18T00:00:00Z"), Instant.parse("2026-12-19T00:00:00Z"), "Asia/Shanghai");
        var selection = new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), range);
        scopes.create(7L, SID, selection);
        var original = scopes.authorize(7L, SID, "run_scope_original", selection, true, 1L, null, false);
        var confirmed = scopes.confirmSummaryScope(7L, SID, scopeRequest("run_scope_unread"));
        var current = scopes.authorizeCurrentSummary(7L, SID, "run_scope_unread", 5L, 1L);
        assertEquals(confirmed.scope(), current); // Same fixed run and UUID, not a second authorization.
        assertEquals(original.chatIds(), current.chatIds()); assertEquals(List.of(5L), current.chatIds());
        assertEquals(original.contactUserIds(), current.contactUserIds()); assertEquals(range, current.timeRange());
        assertEquals(original.scopeKey(), current.scopeKey()); assertEquals(original.bindingVersion(), current.bindingVersion());
        assertEquals(original.sessionGeneration(), current.sessionGeneration()); assertEquals("run_scope_unread", current.runId());
        assertEquals(SID, current.sessionId()); assertEquals(7L, current.actorUserId());
        assertNotEquals(original.grantId(), current.grantId()); assertEquals(current.grantId(), UUID.fromString(current.grantId()).toString());
        assertEquals(current, scopes.validate(7L, SID, current.runId(), current));
        assertThrows(ResponseStatusException.class, () -> scopes.authorize(7L, SID, "run_legacy_unconfirmed", selection, false, 1L, null, false));
    }

    private ScopeDtos.SummaryScopeRequest scopeRequest(String run) {
        return new ScopeDtos.SummaryScopeRequest(5L, 1L, run, ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE);
    }

    @Test
    void firstExplicitConsentCreatesOneRealReadScopeAndFixedRunInheritanceDoesNotAuthorizeAgain() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        var selection = new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded());
        scopes.create(7L, SID, selection);
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        var bindings = (com.nexus.chat.repository.agent.AgentScopeBindingRepository) ReflectionTestUtils.getField(scopes, "bindings");
        var before = scopes.get(7L, SID); clearInvocations(grants, bindings);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_first_consent", 5L, 1L)).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any());
        var confirmation = scopes.confirmSummaryScope(7L, SID, scopeRequest("run_first_consent"));
        assertEquals("run_first_consent", confirmation.runId()); assertEquals(before, confirmation.binding());
        assertEquals(List.of(5L), confirmation.scope().chatIds()); assertEquals(List.of(9L), confirmation.scope().contactUserIds());
        assertEquals(selection.timeRange(), confirmation.scope().timeRange()); assertEquals(1L, confirmation.scope().bindingVersion());
        assertEquals(confirmation.scope().grantId(), UUID.fromString(confirmation.scope().grantId()).toString());
        var duplicate = scopes.confirmSummaryScope(7L, SID, scopeRequest(confirmation.runId()));
        assertEquals(confirmation, duplicate);
        assertEquals(confirmation.scope(), scopes.authorizeCurrentSummary(7L, SID, confirmation.runId(), 5L, 1L));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_other_unconfirmed", 5L, 1L)).getStatusCode().value());
        verify(grants, times(1)).saveAndFlush(any()); verify(grants, never()).save(any()); verify(bindings, never()).saveAndFlush(any());
        assertEquals(before, scopes.get(7L, SID));
    }

    @Test
    void independentConsentDtoHasOnlyFourFieldsAndRejectsUidReaderOverridesBoundsAndWriteClaims() throws Exception {
        assertEquals(List.of("chatId", "expectedBindingVersion", "runId", "consent"),
                java.util.Arrays.stream(ScopeDtos.SummaryScopeRequest.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList());
        String body = "\"chatId\":5,\"expectedBindingVersion\":1,\"runId\":\"run_explicit_consent\",\"consent\":\"CONFIRM_CURRENT_READ_SCOPE\"";
        var request = mapper.readValue("{" + body + "}", ScopeDtos.SummaryScopeRequest.class);
        assertEquals(scopeRequest("run_explicit_consent"), request);
        for (String key : List.of("userId", "reader", "uid", "selection", "scopeSelection", "timeRange", "upper", "readWatermark", "readCursor",
                "scopeConfirmed", "confirmed", "summarySource", "input", "throughMessageId", "upperSequence", "writeGrant", "writeAuthorization", "scope", "expectedAuthorizationVersion")) {
            String claim = "\"" + key + "\":{\"clientClaim\":true}";
            assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                    () -> mapper.readValue("{" + claim + "," + body + "}", ScopeDtos.SummaryScopeRequest.class), key);
            assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                    () -> mapper.readValue("{" + body + "," + claim + "}", ScopeDtos.SummaryScopeRequest.class), key);
        }
        assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class, () -> mapper.readValue(
                "{\"chatId\":5,\"expectedBindingVersion\":1,\"consent\":\"IMPLICIT_SUMMARY\"}", ScopeDtos.SummaryScopeRequest.class));
    }

    @Test
    void missingConsentCancellationBadRunChatAndBindingCannotCreateAGrant() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        scopes.create(7L, SID, new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded()));
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID, null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID,
                new ScopeDtos.SummaryScopeRequest(5L, 1L, "run_cancelled_consent", null))).getStatusCode().value());
        for (String run : List.of("", "short", "invalid run", "../run_scope", "x".repeat(65)))
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID, scopeRequest(run))).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID,
                new ScopeDtos.SummaryScopeRequest(6L, 1L, "run_other_chat", ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE))).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID,
                new ScopeDtos.SummaryScopeRequest(5L, 2L, "run_stale_binding", ScopeDtos.SummaryScopeConsent.CONFIRM_CURRENT_READ_SCOPE))).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any()); verify(grants, never()).save(any());
    }

    @Test
    void serverChosenRunIdIsReturnedAndCannotBeReplacedWithAnotherRunAtReadTime() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        scopes.create(7L, SID, new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded()));
        var result = scopes.confirmSummaryScope(7L, SID, scopeRequest(null));
        assertTrue(result.runId().matches("[A-Za-z0-9_-]{8,64}")); assertEquals(result.runId(), result.scope().runId());
        assertEquals(result.scope(), scopes.authorizeCurrentSummary(7L, SID, result.runId(), 5L, 1L));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_guessed_replacement", 5L, 1L)).getStatusCode().value());
    }

    @Test
    void concurrentBindingChangeIs409BeforeTheOriginalAuthorizeWritesAnything() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        scopes.create(7L, SID, new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded()));
        var bindings = (com.nexus.chat.repository.agent.AgentScopeBindingRepository) ReflectionTestUtils.getField(scopes, "bindings");
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        var row = bindings.findById(SID).orElseThrow(); var locks = new java.util.concurrent.atomic.AtomicInteger();
        when(bindings.lockBySessionId(SID)).thenAnswer(call -> { if (locks.incrementAndGet() == 2) row.bindingVersion++; return java.util.Optional.of(row); });
        var failure = assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID, scopeRequest("run_concurrent_binding")));
        assertEquals(409, failure.getStatusCode().value()); assertEquals("Binding version conflict", failure.getReason());
        verify(grants, never()).saveAndFlush(any()); verify(grants, never()).save(any());
    }

    @Test
    void revokedSameRunAndOutOfBindingTimeScopeCannotBeRevivedByRepeatingConsent() throws Exception {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        var range = new ScopeDtos.TimeRange(Instant.parse("2026-12-18T00:00:00Z"), Instant.parse("2026-12-19T00:00:00Z"), "Asia/Shanghai");
        scopes.create(7L, SID, new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), range));
        var confirmed = scopes.confirmSummaryScope(7L, SID, scopeRequest("run_exact_time_scope"));
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        var row = grants.findById(confirmed.scope().grantId()).orElseThrow(); var original = row.scopeJson;
        var s = confirmed.scope(); var wider = ScopeDtos.TimeRange.unbounded();
        row.scopeJson = mapper.writeValueAsString(new ScopeDtos.AuthorizedScope(1, s.grantId(), s.actorUserId(), s.sessionId(), s.runId(),
                s.bindingVersion(), s.authorizationVersion(), s.sessionGeneration(), s.chatIds(), s.contactUserIds(), wider,
                com.nexus.chat.service.agent.scope.AgentScopeService.key(7L, SID, s.sessionGeneration(), s.chatIds(), s.contactUserIds(), wider)));
        clearInvocations(grants);
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> scopes.confirmSummaryScope(7L, SID, scopeRequest(s.runId()))).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, s.runId(), 5L, 1L)).getStatusCode().value());
        row.scopeJson = original; scopes.revokeSession(7L, SID); clearInvocations(grants);
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> scopes.confirmSummaryScope(7L, SID, scopeRequest(s.runId()))).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, s.runId(), 5L, 1L)).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any()); verify(grants, never()).save(any());
    }

    @Test
    void ambiguousRowsForTheFixedRunAreRefusedInsteadOfChoosingOrReissuingAGrant() throws Exception {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        scopes.create(7L, SID, new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded()));
        var confirmed = scopes.confirmSummaryScope(7L, SID, scopeRequest("run_ambiguous_scope")); var s = confirmed.scope();
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        var duplicate = new com.nexus.chat.model.agent.AgentScopeGrant(); duplicate.grantId = UUID.randomUUID().toString();
        duplicate.actorUserId = 7L; duplicate.sessionId = SID; duplicate.runId = s.runId(); duplicate.active = true;
        duplicate.scopeJson = mapper.writeValueAsString(new ScopeDtos.AuthorizedScope(1, duplicate.grantId, 7L, SID, s.runId(),
                s.bindingVersion(), s.authorizationVersion(), s.sessionGeneration(), s.chatIds(), s.contactUserIds(), s.timeRange(), s.scopeKey()));
        grants.saveAndFlush(duplicate); clearInvocations(grants); // Synthetic corrupt repository state only.
        var repeat = assertThrows(ResponseStatusException.class, () -> scopes.confirmSummaryScope(7L, SID, scopeRequest(s.runId())));
        assertEquals(409, repeat.getStatusCode().value()); assertEquals("UNREAD_SUMMARY_SCOPE_GRANT_AMBIGUOUS", repeat.getReason());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, s.runId(), 5L, 1L)).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any()); verify(grants, never()).save(any());
    }

    @Test
    void bindingAloneOrARevokedGrantIsNotALiveReadScopeAndDoesNotIssueANewGrant() {
        var world = new AgentScopeTestDouble(); var scopes = world.service();
        var selection = new ScopeDtos.Selection(List.of(new ScopeDtos.Target("contact", 9L)), ScopeDtos.TimeRange.unbounded());
        scopes.create(7L, SID, selection);
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants");
        var absent = assertThrows(ResponseStatusException.class, () -> scopes.authorizeCurrentSummary(7L, SID, "run_no_live_scope", 5L, 1L));
        assertEquals(409, absent.getStatusCode().value()); assertEquals("UNREAD_SUMMARY_LIVE_SCOPE_UNAVAILABLE", absent.getReason());
        verify(grants, never()).saveAndFlush(any());
        scopes.authorize(7L, SID, "run_scope_original", selection, true, 1L, null, false);
        scopes.revokeSession(7L, SID); clearInvocations(grants);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_revoked_scope", 5L, 1L)).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any());
    }

    @Test
    void wrongChatReaderMembershipOrBindingCannotBeFixedWithAClientConfirmationOrSnapshot() {
        var world = new AgentScopeTestDouble(); var original = world.grantFor(7L, SID, "run_scope_original", 9L); var scopes = world.service();
        var grants = (AgentScopeGrantRepository) ReflectionTestUtils.getField(scopes, "grants"); clearInvocations(grants);
        assertThrows(ResponseStatusException.class, () -> scopes.authorizeCurrentSummary(7L, SID, "run_wrong_chat", 6L, 1L));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_missing_version", 5L, null)).getStatusCode().value());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_wrong_reader", 5L, 1L)).getStatusCode().value());
        currentUser();
        var members = (ChatMemberRepository) ReflectionTestUtils.getField(scopes, "members");
        when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(false);
        assertThrows(ResponseStatusException.class, () -> scopes.authorizeCurrentSummary(7L, SID, "run_revoked_member", 5L, 1L));
        when(members.existsByChatIdAndUserId(5L, 7L)).thenReturn(true);
        var binding = scopes.get(7L, SID); scopes.update(7L, SID, new ScopeDtos.Update(binding.bindingVersion(), binding.selection()));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_changed_binding", 5L, original.bindingVersion())).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> scopes.authorizeCurrentSummary(7L, SID, "run_changed_no_live", 5L, scopes.get(7L, SID).bindingVersion())).getStatusCode().value());
        verify(grants, never()).saveAndFlush(any());
    }
}
