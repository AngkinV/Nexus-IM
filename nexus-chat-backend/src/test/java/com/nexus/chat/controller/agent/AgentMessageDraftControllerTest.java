package com.nexus.chat.controller.agent;

import com.nexus.chat.dto.agent.AgentMessageDtos;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.AgentSessionActorBinding;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.model.MessageSource;
import com.nexus.chat.model.MessageWriteAuthorization;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.security.JwtTokenProvider;
import com.nexus.chat.service.AgentMessageDraftService;
import com.nexus.chat.service.AgentSessionActorBindingService;
import com.nexus.chat.service.MessageService;
import com.nexus.chat.service.agent.*;
import com.nexus.chat.service.agent.memory.AgentMemoryService;
import com.nexus.chat.service.agent.scope.AgentScopeService;
import com.nexus.chat.service.agent.scope.ScopeDtos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** SOURCE ONLY / NOT RUN: real controller and closed request adapters, mocked server boundaries; no HTTP/model runtime. */
class AgentMessageDraftControllerTest {
    private final AgentGatewayService gateway=mock(AgentGatewayService.class);
    private final AgentRunService runs=mock(AgentRunService.class);
    private final AgentSessionActorBindingService bindings=mock(AgentSessionActorBindingService.class);
    private final AgentMessageDraftService drafts=mock(AgentMessageDraftService.class);
    private final MessageService messages=mock(MessageService.class);
    private final AgentScopeService scopes=mock(AgentScopeService.class);
    private final MockHttpServletRequest http=new MockHttpServletRequest();
    private AgentController controller;
    @BeforeEach void setup() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L,"synthetic",List.of()));
        http.addHeader("Authorization","Bearer synthetic-jwt");
        var jwt=mock(JwtTokenProvider.class);when(jwt.getUserIdFromToken("synthetic-jwt")).thenReturn(7L);when(jwt.getUsernameFromToken("synthetic-jwt")).thenReturn("synthetic");
        var members=mock(ChatMemberRepository.class);when(members.existsByChatIdAndUserId(10L,7L)).thenReturn(true);
        controller=new AgentController(gateway,jwt,members,mock(MessageRepository.class),mock(AgentMemoryService.class),
                mock(AgentSessionService.class),runs,mock(AgentWorkspaceService.class));
        ReflectionTestUtils.setField(controller,"messageAuthorBindings",bindings);ReflectionTestUtils.setField(controller,"messageDrafts",drafts);
        ReflectionTestUtils.setField(controller,"messageService",messages);ReflectionTestUtils.setField(controller,"scopeService",scopes);
    }
    @AfterEach void clear(){SecurityContextHolder.clearContext();}

    @Test void legacyAndMalformedProtocolNeverGenerateIssueOrSubmit() throws Exception {
        var response=new MockHttpServletResponse();
        controller.generateMessageDraft("as_owned",generation(),http,response);
        assertEquals(426,response.getStatus());assertEquals("typed-author-v1",response.getHeader("Upgrade"));assertEquals("",response.getContentAsString());
        var draft=controller.generatedMessageDraft("as_owned","run_owned_001",null,http);
        assertEquals(426,draft.getStatusCode().value());assertNull(draft.getBody());
        var confirm=controller.confirmMessageDraft("as_owned","run_owned_001",Map.of(),http);
        assertEquals(426,confirm.getStatusCode().value());assertNull(confirm.getBody());
        verifyNoInteractions(bindings,drafts,runs,gateway,messages,scopes);
        http.addHeader(MessageProtocol.HEADER," typed-author-v1 ");
        assertThrows(RuntimeException.class,()->controller.generatedMessageDraft("as_owned","run_owned_001",null,http));
        verifyNoInteractions(drafts,messages);
    }

    @Test void closedGenerationUsesBoundModelTargetAndActualPersistentReplyHandler() throws Exception {
        typed();
        when(bindings.requireCurrent("as_owned")).thenReturn(new AgentSessionActorBinding("as_owned",7L,10L,"research-bot",42L,"model-A",1,LocalDateTime.of(2026,12,18,10,0)));
        var selection=new ScopeDtos.Selection(List.of(),ScopeDtos.TimeRange.unbounded());
        when(scopes.get(7L,"as_owned")).thenReturn(new ScopeDtos.Binding(1,1,selection));
        when(scopes.checkedSelection(7L,selection)).thenReturn(selection);
        var scope=new ScopeDtos.AuthorizedScope(1,"synthetic-grant",7L,"as_owned","run_owned_001",1,1,1,List.of(10L),List.of(),ScopeDtos.TimeRange.unbounded(),
                AgentScopeService.key(7L,"as_owned",1,List.of(10L),List.of(),ScopeDtos.TimeRange.unbounded()));
        when(scopes.authorize(eq(7L),eq("as_owned"),eq("run_owned_001"),eq(selection),eq(true),eq(1L),isNull(),eq(false))).thenReturn(scope);
        when(runs.beginReplyWriter(eq(7L),eq("as_owned"),eq("run_owned_001"),any(),eq(101L),eq(102L))).thenReturn("synthetic-lease");
        doAnswer(call->{java.io.OutputStream out=call.getArgument(5);out.write("event: done\ndata: {\"finishReason\":\"stop\"}\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));return null;})
                .when(gateway).streamPythonRaw(eq(7L),anyString(),anyString(),eq("as_owned"),any(),any());
        var response=new MockHttpServletResponse();controller.generateMessageDraft("as_owned",generation(),http,response);
        assertEquals(200,response.getStatus());assertTrue(response.getContentAsString().contains("event: done"));
        var command=org.mockito.ArgumentCaptor.forClass(AgentSessionAndChatDtos.SessionChatRequest.class);
        verify(gateway).streamPythonRaw(eq(7L),anyString(),anyString(),eq("as_owned"),command.capture(),any());
        assertEquals(42L,command.getValue().getProviderId());assertEquals(10L,command.getValue().getChatContext().getChatId());
        assertEquals(101L,command.getValue().getSourceMessageId());assertEquals(102L,command.getValue().getReplyToMessageId());
        assertEquals(scope,command.getValue().getAuthorizedScope());
        verify(runs).finish(7L,"as_owned","run_owned_001","synthetic-lease");verifyNoInteractions(messages,drafts);
    }

    @Test void canonicalDraftResponseIsServerOwnedAndBodyCannotEditConfirmContentActorOrTarget() {
        typed();
        var canonical=new MessageWriteAuthorization.Draft(MessageWriteAuthorization.Action.AGENT_REPLY_PUBLISH,ActorRef.agent("research-bot"),7L,10L,
                "Canonical generated reply",Message.MessageType.text,null,new MessageSource(MessageSource.Trigger.AGENT_CONFIRMED_REPLY,"as_owned","run_owned_001",101L),102L);
        var response=new AgentMessageDraftService.AuthorizedDraft(UUID.randomUUID(),canonical,canonical.payloadHash(),LocalDateTime.of(2026,12,18,12,5));
        when(drafts.resolveGenerated("as_owned","run_owned_001")).thenReturn(response);
        assertSame(response,controller.generatedMessageDraft("as_owned","run_owned_001",Map.of(),http).getBody().getData());
        assertThrows(IllegalArgumentException.class,()->controller.generatedMessageDraft("as_owned","run_owned_001",Map.of("content","client edit"),http));
        var valid=Map.<String,Object>of("authorizationId",response.authorizationId().toString(),"clientMsgId","stable-request");
        assertEquals(response.authorizationId(),AgentMessageDtos.Confirmation.read(valid).authorizationId());
        for(String key:List.of("content","author","targetChatId","confirmed","writeAuthorization","invokingUserId")){
            var body=new java.util.LinkedHashMap<>(valid);body.put(key,"client claim");
            assertThrows(IllegalArgumentException.class,()->controller.confirmMessageDraft("as_owned","run_owned_001",body,http));
        }
        assertThrows(IllegalArgumentException.class,()->AgentMessageDtos.Confirmation.read(Map.of("authorizationId","client-string","clientMsgId","stable-request")));
        verify(drafts,never()).prepareConfirmation(anyString(),anyString(),any(),anyString());verifyNoInteractions(messages);
        var wrong=new java.util.LinkedHashMap<>(generation());wrong.put("targetChatId",11L);
        assertThrows(IllegalArgumentException.class,()->controller.generateMessageDraft("as_owned",wrong,http,new MockHttpServletResponse()));
        verifyNoInteractions(bindings,gateway,runs);
    }

    @Test void mismatchedJwtPrincipalCannotReadBindingsGenerateOrIssue() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L,"synthetic",List.of()));
        typed();assertThrows(RuntimeException.class,()->controller.messageAuthorBinding("as_owned",http));
        assertThrows(RuntimeException.class,()->controller.generatedMessageDraft("as_owned","run_owned_001",null,http));
        verifyNoInteractions(bindings,drafts,gateway,runs,messages);
    }
    @Test void unknownWhitespaceAndDuplicateProtocolsAreExactly400BeforeAnyServerBoundary() throws Exception {
        for (List<String> declarations : List.of(List.of("unknown-v9"), List.of(" typed-author-v1 "),
                List.of(MessageProtocol.HTTP_TYPED, MessageProtocol.HTTP_TYPED), List.of("typed-author-v1,typed-author-v1"))) {
            var request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer synthetic-jwt");
            declarations.forEach(value -> request.addHeader(MessageProtocol.HEADER, value));
            var generationError = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> controller.generateMessageDraft("as_owned", generation(), request, new MockHttpServletResponse()));
            var draftError = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> controller.generatedMessageDraft("as_owned", "run_owned_001", Map.of(), request));
            var confirmError = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> controller.confirmMessageDraft("as_owned", "run_owned_001", confirmation(), request));
            assertEquals(400, generationError.getStatusCode().value());
            assertEquals(400, draftError.getStatusCode().value());
            assertEquals(400, confirmError.getStatusCode().value());
        }
        verifyNoInteractions(bindings, drafts, runs, gateway, messages, scopes);
    }

    @Test void confirmationAndGenerationRejectEveryClientActorContentTargetAndOwnerClaim() {
        typed();
        for (String key : List.of("content", "draft", "actor", "actorType", "actorId", "author", "agentId",
                "targetChatId", "chatId", "ownerUserId", "userId", "invokingUserId", "source", "confirmed")) {
            var confirm = new java.util.LinkedHashMap<>(confirmation()); confirm.put(key, "client claim");
            assertThrows(IllegalArgumentException.class,
                    () -> controller.confirmMessageDraft("as_owned", "run_owned_001", confirm, http));
            var generate = new java.util.LinkedHashMap<>(generation()); generate.put(key, "client claim");
            assertThrows(IllegalArgumentException.class,
                    () -> controller.generateMessageDraft("as_owned", generate, http, new MockHttpServletResponse()));
        }
        for (Object id : List.of("00000001-1-1-1-1", "DEADBEEF-0000-4000-8000-000000000001", "client-string", 1)) {
            assertThrows(IllegalArgumentException.class, () -> controller.confirmMessageDraft("as_owned", "run_owned_001",
                    Map.of("authorizationId", id, "clientMsgId", "stable-request"), http));
        }
        for (String key : List.of("", " unstable", "unstable ", "with space", "x".repeat(129))) {
            assertThrows(IllegalArgumentException.class, () -> controller.confirmMessageDraft("as_owned", "run_owned_001",
                    Map.of("authorizationId", confirmation().get("authorizationId"), "clientMsgId", key), http));
        }
        verifyNoInteractions(bindings, drafts, runs, gateway, messages, scopes);
    }

    @Test void missingJwtAndMismatchedPrincipalCannotGenerateResolveOrConfirm() {
        typed();
        var missing = new MockHttpServletRequest(); missing.addHeader(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED);
        assertThrows(RuntimeException.class, () -> controller.generateMessageDraft("as_owned", generation(), missing, new MockHttpServletResponse()));
        assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft("as_owned", "run_owned_001", Map.of(), missing));
        assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft("as_owned", "run_owned_001", confirmation(), missing));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(8L, "synthetic", List.of()));
        assertThrows(RuntimeException.class, () -> controller.generateMessageDraft("as_owned", generation(), http, new MockHttpServletResponse()));
        assertThrows(RuntimeException.class, () -> controller.generatedMessageDraft("as_owned", "run_owned_001", Map.of(), http));
        assertThrows(RuntimeException.class, () -> controller.confirmMessageDraft("as_owned", "run_owned_001", confirmation(), http));
        verifyNoInteractions(bindings, drafts, runs, gateway, messages, scopes);
    }

    private Map<String,Object> confirmation() {
        return Map.of("authorizationId", "deadbeef-0000-4000-8000-000000000001", "clientMsgId", "stable-request");
    }
    private void typed(){http.addHeader(MessageProtocol.HEADER,MessageProtocol.HTTP_TYPED);}
    private Map<String,Object> generation(){return Map.of("input","Generate a draft","runId","run_owned_001","scopeConfirmed",true,"expectedBindingVersion",1,
            "sourceMessageId",101,"replyToMessageId",102);}
}
