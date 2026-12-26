package com.nexus.chat.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.ChatDTO;
import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.SyncResponseDTO;
import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.repository.*;
import com.nexus.chat.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** SOURCE ONLY / NOT RUN. Real controllers/protocol and selected real read-service methods, Mock dependencies.
 * No JWT filter/service boot, network, H2, DB, migration or write/receipt pipeline is exercised. */
class HttpMessageProtocolGateTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> HISTORY = List.of("/api/messages/chat/10", "/api/messages/chat/10/window",
            "/api/messages/chat/10/around/55", "/api/messages/chat/10/search");

    @BeforeEach
    void authenticatedPrincipal() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(7L,
                "synthetic-principal", List.of()));
    }

    @AfterEach
    void clearSyntheticContexts() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void userPagesWithMissingOrLegacyHeaderKeepOriginalBodiesAndNoReadSideEffects() throws Exception {
        Fixture fixture = new Fixture();
        fixture.page(List.of(user()));
        for (String route : HISTORY) {
            String body = fixture.mvc.perform(history(route)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            JsonNode page = JSON.readTree(body);
            JsonNode messages = page.isArray() ? page : page.get("messages");
            assertEquals(1, messages.size());
            assertEquals("USER", messages.get(0).get("author").get("type").asText());
            assertFalse(messages.get(0).get("isRead").asBoolean());
            fixture.mvc.perform(history(route).header(MessageProtocol.HEADER, MessageProtocol.HTTP_LEGACY))
                    .andExpect(status().isOk());
        }
        noWrites(fixture.messages);
    }

    @Test
    void mixedAgentPagesRequireWholePageUpgradeWithoutRowsWindowCursorOrPartialUserSuccess() throws Exception {
        Fixture fixture = new Fixture();
        fixture.page(List.of(user(), agent()));
        for (String route : HISTORY) {
            for (String protocol : List.of("missing", MessageProtocol.HTTP_LEGACY, "LEGACY_USER")) {
                MockHttpServletRequestBuilder request = history(route);
                if (!protocol.equals("missing")) request.header(MessageProtocol.HEADER, protocol);
                fixture.mvc.perform(request).andExpect(status().isUpgradeRequired())
                        .andExpect(header().string(HttpHeaders.UPGRADE, MessageProtocol.HTTP_TYPED))
                        .andExpect(header().string(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                        .andExpect(content().string(""));
            }
        }
        verify(fixture.messages, times(3)).getChatMessages(10L, 7L, 0, 50);
        verify(fixture.messages, times(3)).getHistoryWindow(10L, 7L, null, 50);
        noWrites(fixture.messages);
    }

    @Test
    void typedReadsReturnCompleteMixedPageAndOriginalWindowCursor() throws Exception {
        Fixture fixture = new Fixture();
        fixture.page(List.of(user(), agent()));
        for (String route : HISTORY) {
            String body = fixture.mvc.perform(history(route).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            JsonNode page = JSON.readTree(body);
            JsonNode messages = page.isArray() ? page : page.get("messages");
            assertEquals(2, messages.size());
            assertEquals(101L, messages.get(0).get("id").asLong());
            assertEquals(102L, messages.get(1).get("id").asLong());
            assertTrue(messages.get(1).get("senderId").isNull());
            assertEquals("AGENT", messages.get(1).get("author").get("type").asText());
            if (!page.isArray()) {
                assertTrue(page.get("hasMore").asBoolean());
                assertEquals(101L, page.get("nextBeforeId").asLong());
            }
        }
        fixture.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, "TYPED_AUTHOR_V1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        noWrites(fixture.messages);
    }

    @Test
    void unknownExplicitAuthorAndNestedAgentReplyAreNotReinterpretedOrStripped() throws Exception {
        for (boolean nested : List.of(false, true)) {
            Fixture fixture = new Fixture();
            MessageDTO unsafe = user();
            if (nested) unsafe.setReplyToMessage(agent());
            else unsafe.setAuthor(null);
            fixture.page(List.of(unsafe));
            fixture.mvc.perform(history(HISTORY.get(0))).andExpect(status().isUpgradeRequired()).andExpect(content().string(""));
            String body = fixture.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            JsonNode message = JSON.readTree(body).get(0);
            if (nested) assertEquals("AGENT", message.get("replyToMessage").get("author").get("type").asText());
            else assertTrue(message.get("author").isNull());
            noWrites(fixture.messages);
        }
    }

    @Test
    void malformedUnknownRepeatedOrCommaJoinedHeaderIsRejectedEvenForUserAndEmptyPages() throws Exception {
        for (String value : List.of("", " ", "typed_author_v1", "typed-author-v2", "Typed-Author-V1", "true",
                "typed-author-v1,typed-author-v1")) {
            Fixture fixture = new Fixture();
            fixture.page(List.of(user()));
            fixture.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, value))
                    .andExpect(status().isBadRequest()).andExpect(content().string(""));
            verifyNoInteractions(fixture.messages);
        }
        Fixture duplicate = new Fixture();
        duplicate.page(List.of());
        duplicate.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER,
                        MessageProtocol.HTTP_TYPED, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        duplicate.mvc.perform(get("/api/sync/delta").header(MessageProtocol.HEADER,
                        MessageProtocol.HTTP_TYPED, "TYPED_AUTHOR_V1"))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        verifyNoInteractions(duplicate.messages, duplicate.chats, duplicate.contacts);
    }

    @Test
    void legacyDeltaWithAgentOrAgentChatPreviewReturnsNoCursorAndTypedKeepsRevisionFilling() throws Exception {
        Fixture fixture = new Fixture();
        fixture.delta(new MessageService.BoundedDelta(80L, 12L, 102L, true, List.of(user(), agent()), List.of(10L)));
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages").param("knownChatIds", "10,99"))
                .andExpect(status().isUpgradeRequired()).andExpect(content().string(""));
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages").param("knownChatIds", "10,99")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.upperRevision").value(80)).andExpect(jsonPath("$.nextRevision").value(12))
                .andExpect(jsonPath("$.nextId").value(102)).andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.removedChatIds[0]").value(99));
        fixture.delta(new MessageService.BoundedDelta(80L, 80L, 0L, false, List.of(user(), agent()), List.of(10L)));
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(80))
                .andExpect(jsonPath("$.nextRevision").value(80)).andExpect(jsonPath("$.nextId").value(0));
        fixture.delta(new MessageService.BoundedDelta(80L, 80L, 0L, false, List.of(user()), List.of(10L)));
        ChatDTO chat = new ChatDTO(); chat.setId(10L); chat.setLastMessage(agent());
        when(fixture.chats.getUserChats(7L)).thenReturn(List.of(chat));
        when(fixture.messages.getMessageForUser(102L, 7L)).thenReturn(agent());
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages,chats"))
                .andExpect(status().isUpgradeRequired()).andExpect(content().string(""));
        noWrites(fixture.messages);
    }

    @Test
    void emptyAndErrorReadsNeverBecomeReadOrReceiptActionsAndOldAdaptersRemainCompatible() throws Exception {
        Fixture fixture = new Fixture();
        fixture.page(List.of());
        fixture.mvc.perform(history(HISTORY.get(0))).andExpect(status().isOk()).andExpect(content().json("[]"));
        fixture.delta(new MessageService.BoundedDelta(80L, 80L, 0L, false, List.of(), List.of(10L)));
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(0))
                .andExpect(jsonPath("$.nextRevision").value(80)).andExpect(jsonPath("$.nextId").value(0));
        fixture.page(List.of(user()));
        RequestContextHolder.resetRequestAttributes();
        assertEquals(200, fixture.controller.getChatMessages(10L, null, 0, 50).getStatusCode().value());
        assertEquals(200, fixture.sync.getDelta(null, "messages").getStatusCode().value());
        when(fixture.messages.getChatMessages(10L, 7L, 0, 50)).thenThrow(new IllegalArgumentException("synthetic invalid history"));
        fixture.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        noWrites(fixture.messages);
    }

    @Test
    void declarationCannotReplaceAuthenticationClaimOrRealMemberGuard() throws Exception {
        Fixture fixture = new Fixture();
        SecurityContextHolder.clearContext();
        fixture.mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        fixture.mvc.perform(get("/api/sync/delta").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        verifyNoInteractions(fixture.messages);
        authenticatedPrincipal();
        fixture.mvc.perform(history(HISTORY.get(0)).param("userId", "8").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isForbidden());
        verifyNoInteractions(fixture.messages);
        MessageService realRead = mock(MessageService.class, CALLS_REAL_METHODS);
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        MessageRepository rows = mock(MessageRepository.class);
        ReflectionTestUtils.setField(realRead, "chatMemberRepository", members);
        ReflectionTestUtils.setField(realRead, "messageRepository", rows);
        MessageController controller = new MessageController(realRead, members, mock(PresenceService.class),
                mock(RedisCacheService.class), mock(RedisMessageRelay.class));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(history(HISTORY.get(0)).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        verify(members).existsByChatIdAndUserId(10L, 7L);
        verifyNoInteractions(rows);
        noWrites(realRead);
    }

    @Test
    void realBoundedDeltaUsesOnlyCurrentUsersMemberChatsAndDoesNotAdvanceOrWrite() throws Exception {
        MessageService realRead = mock(MessageService.class, CALLS_REAL_METHODS);
        ChatMemberRepository members = mock(ChatMemberRepository.class);
        MessageRepository rows = mock(MessageRepository.class);
        MessageRevisionService revisions = mock(MessageRevisionService.class);
        ReflectionTestUtils.setField(realRead, "chatMemberRepository", members);
        ReflectionTestUtils.setField(realRead, "messageRepository", rows);
        ReflectionTestUtils.setField(realRead, "revisions", revisions);
        when(revisions.current()).thenReturn(80L);
        ChatMember member = new ChatMember(); member.setChatId(10L); member.setUserId(7L);
        when(members.findByUserId(7L)).thenReturn(List.of(member));
        Message first = new Message(); first.setId(101L); first.setChatId(10L); first.setRevision(11L);
        Message second = new Message(); second.setId(102L); second.setChatId(10L); second.setRevision(12L);
        when(rows.boundedDelta(eq(List.of(10L)), eq(0L), eq(0L), eq(80L), any(Pageable.class))).thenReturn(List.of(first, second));
        doReturn(user()).when(realRead).mapToDTO(first, 7L);
        doReturn(agent()).when(realRead).mapToDTO(second, 7L); // Synthetic presentation; scope/query below stays the real method.
        Fixture fixture = new Fixture(realRead);
        fixture.mvc.perform(get("/api/sync/delta").param("types", "messages").param("knownChatIds", "10,99")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.authoritativeChatIds[0]").value(10)).andExpect(jsonPath("$.removedChatIds[0]").value(99))
                .andExpect(jsonPath("$.nextRevision").value(80));
        verify(members).findByUserId(7L);
        verify(rows).boundedDelta(eq(List.of(10L)), eq(0L), eq(0L), eq(80L), any(Pageable.class));
        verify(revisions, never()).advance(); verify(revisions, never()).lock();
        assertTrue(mockingDetails(rows).getInvocations().stream().allMatch(call -> call.getMethod().getName().equals("boundedDelta")));
        noWrites(realRead);
    }

    // SOURCE_ONLY / NOT RUN. The existing assertions/fixtures remain unchanged; only the original window accepts an optional cut.
    @Test void boundedWindowForwardsTheCapturedCutAndCurrentJwtUserButKeepsWholePageTyped426() throws Exception {
        Fixture fixture = new Fixture();
        when(fixture.messages.getHistoryWindow(10L, 7L, 105L, 2, 80L))
                .thenReturn(new MessageService.HistoryWindow(List.of(user(), agent()), true, 101L));
        for (String declaration : List.of("missing", MessageProtocol.HTTP_LEGACY)) {
            MockHttpServletRequestBuilder request = get("/api/messages/chat/10/window")
                    .param("beforeId", "105").param("size", "2").param("upperRevision", "80").param("userId", "8");
            if (!declaration.equals("missing")) request.header(MessageProtocol.HEADER, declaration);
            fixture.mvc.perform(request).andExpect(status().isUpgradeRequired()).andExpect(content().string(""))
                    .andExpect(header().string(HttpHeaders.UPGRADE, MessageProtocol.HTTP_TYPED));
        }
        fixture.mvc.perform(get("/api/messages/chat/10/window").param("beforeId", "105").param("size", "2")
                        .param("upperRevision", "80").param("userId", "8").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[1].author.type").value("AGENT"))
                .andExpect(jsonPath("$.hasMore").value(true)).andExpect(jsonPath("$.nextBeforeId").value(101));
        verify(fixture.messages, times(3)).getHistoryWindow(10L, 7L, 105L, 2, 80L);
        verify(fixture.messages, never()).getHistoryWindow(anyLong(), anyLong(), nullable(Long.class), anyInt());
        noWrites(fixture.messages);
    }

    @Test void noUpperDirectSignatureAndAroundStayOnTheirOriginalReadPaths() throws Exception {
        Fixture fixture = new Fixture(); fixture.page(List.of(user()));
        fixture.mvc.perform(get("/api/messages/chat/10/window")).andExpect(status().isOk())
                .andExpect(jsonPath("$.nextBeforeId").value(101));
        RequestContextHolder.resetRequestAttributes();
        assertEquals(200, fixture.controller.historyWindow(10L, null, 50).getStatusCode().value());
        fixture.mvc.perform(get("/api/messages/chat/10/around/55").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isOk());
        verify(fixture.messages, times(2)).getHistoryWindow(10L, 7L, null, 50);
        verify(fixture.messages).getAround(10L, 7L, 55L, 50);
        verify(fixture.messages, never()).getHistoryWindow(anyLong(), anyLong(), nullable(Long.class), anyInt(), nullable(Long.class));
        noWrites(fixture.messages);
    }

    @Test void actualBoundedServiceThroughHttpKeepsLookaheadFinalMinIdAndEmptyNullCursor() throws Exception {
        HistoryReadFixture fixture = new HistoryReadFixture();
        when(fixture.rows.olderWindowAtRevision(eq(10L), isNull(), eq(80L), any(Pageable.class)))
                .thenReturn(List.of(historyRow(105, 70), historyRow(104, 60), historyRow(103, 50)));
        when(fixture.rows.olderWindowAtRevision(eq(10L), eq(104L), eq(80L), any(Pageable.class)))
                .thenReturn(List.of(historyRow(103, 50)));
        when(fixture.rows.olderWindowAtRevision(eq(10L), eq(103L), eq(80L), any(Pageable.class))).thenReturn(List.of());
        fixture.http.mvc.perform(get("/api/messages/chat/10/window").param("size", "2").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isOk())
                .andExpect(jsonPath("$.messages[0].id").value(104)).andExpect(jsonPath("$.messages[1].id").value(105))
                .andExpect(jsonPath("$.hasMore").value(true)).andExpect(jsonPath("$.nextBeforeId").value(104));
        fixture.http.mvc.perform(get("/api/messages/chat/10/window").param("beforeId", "104").param("size", "2").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(false)).andExpect(jsonPath("$.nextBeforeId").value(103));
        fixture.http.mvc.perform(get("/api/messages/chat/10/window").param("beforeId", "103").param("size", "2").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(0)).andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.nextBeforeId").value(org.hamcrest.Matchers.nullValue()));
        verify(fixture.rows).olderWindowAtRevision(eq(10L), isNull(), eq(80L), argThat(page -> page.getPageSize() == 3));
        verify(fixture.rows, times(3)).unprovableHistoryRevisions(10L);
        verify(fixture.rows, never()).olderWindow(anyLong(), nullable(Long.class), any(Pageable.class)); fixture.noWrites();
    }

    @Test void badUpperAndUnknownLegacyThroughActualHttpServiceAreExplicitErrorsWithoutAWindowOrWrites() throws Exception {
        for (String upper : List.of("-1", "81", Long.toString(Long.MAX_VALUE))) {
            HistoryReadFixture fixture = new HistoryReadFixture();
            fixture.http.mvc.perform(get("/api/messages/chat/10/window").param("upperRevision", upper)
                            .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isBadRequest());
            verifyNoInteractions(fixture.rows); fixture.noWrites();
        }
        for (String upper : List.of("not-a-cut", "9223372036854775808")) {
            Fixture fixture = new Fixture();
            fixture.mvc.perform(get("/api/messages/chat/10/window").param("upperRevision", upper))
                    .andExpect(status().isBadRequest()); verifyNoInteractions(fixture.messages);
        }
        HistoryReadFixture unknown = new HistoryReadFixture();
        when(unknown.rows.unprovableHistoryRevisions(10L)).thenReturn(1L);
        unknown.http.mvc.perform(get("/api/messages/chat/10/window").param("beforeId", "2").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isConflict());
        verify(unknown.rows).unprovableHistoryRevisions(10L);
        verify(unknown.rows, never()).olderWindowAtRevision(anyLong(), nullable(Long.class), anyLong(), any(Pageable.class));
        verify(unknown.service, never()).mapToDTO(any(Message.class), anyLong()); unknown.noWrites();
        HistoryReadFixture zero = new HistoryReadFixture(); when(zero.clock.current()).thenReturn(0L);
        when(zero.rows.olderWindowAtRevision(eq(10L), isNull(), eq(0L), any(Pageable.class))).thenReturn(List.of());
        zero.http.mvc.perform(get("/api/messages/chat/10/window").param("upperRevision", "0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(0))
                .andExpect(jsonPath("$.nextBeforeId").value(org.hamcrest.Matchers.nullValue()));
        verify(zero.service).getHistoryWindow(10L, 7L, null, 50, 0L); zero.noWrites();
    }

    @Test void boundedWindowCannotReplaceJwtPrincipalOrOriginalMemberGuardWithCapabilityOrPayload() throws Exception {
        Fixture fixture = new Fixture(); SecurityContextHolder.clearContext();
        fixture.mvc.perform(get("/api/messages/chat/10/window").param("upperRevision", "80")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("AGENT:nexus-assistant", "synthetic", List.of()));
        fixture.mvc.perform(get("/api/messages/chat/10/window").param("upperRevision", "80").param("userId", "7")
                        .header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        verifyNoInteractions(fixture.messages);
        authenticatedPrincipal();
        HistoryReadFixture denied = new HistoryReadFixture(); when(denied.members.existsByChatIdAndUserId(10L, 7L)).thenReturn(false);
        MockMvc guarded = MockMvcBuilders.standaloneSetup(denied.http.controller).setControllerAdvice(
                new com.nexus.chat.exception.GlobalExceptionHandler(mock(org.springframework.context.MessageSource.class))).build();
        guarded.perform(get("/api/messages/chat/10/window").param("upperRevision", "80").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.messageKey").value("error.chat.not.member")); // Original member-error contract.
        verifyNoInteractions(denied.rows, denied.clock); denied.noWrites();
    }

    // M3_PREVIEW_SOURCE_GRANT_20261220_01 — SOURCE_ONLY / NOT RUN.
    // Independent chat-preview boundary; original HISTORY/Fixture/cut/times assertions below and above are unchanged.
    @Test
    void chatPreviewUserEmptyAndNoLastMessageKeepCompleteLegacyDtoAndList() throws Exception {
        for (int variant : List.of(0, 1, 2)) {
            PreviewFixture fixture = new PreviewFixture();
            ChatDTO chat = PreviewFixture.chat(10L, variant == 0 ? user() : null);
            List<ChatDTO> page = variant == 1 ? List.of() : List.of(chat);
            fixture.page(page);
            when(fixture.chats.getChatById(10L, 7L)).thenReturn(chat);
            for (String declaration : List.of("missing", MessageProtocol.HTTP_LEGACY, "LEGACY_USER")) {
                MockHttpServletRequestBuilder list = get("/api/chats/user/7");
                MockHttpServletRequestBuilder detail = get("/api/chats/10");
                if (!declaration.equals("missing")) {
                    list.header(MessageProtocol.HEADER, declaration); detail.header(MessageProtocol.HEADER, declaration);
                }
                String listBody = fixture.mvc.perform(list).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                String detailBody = fixture.mvc.perform(detail).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertEquals(JSON.valueToTree(page), JSON.readTree(listBody), "No filtering or API page wrapper");
                assertEquals(JSON.valueToTree(chat), JSON.readTree(detailBody), "Original full chat DTO");
            }
            fixture.readOnly();
        }
    }

    @Test
    void chatPreviewMixedAgentListAndAgentDetailRequireWholeResponseUpgrade() throws Exception {
        PreviewFixture fixture = new PreviewFixture();
        MessageDTO agentMessage = agent(); agentMessage.setChatId(20L);
        ChatDTO agentChat = PreviewFixture.chat(20L, agentMessage);
        fixture.page(List.of(PreviewFixture.chat(10L, user()), agentChat));
        for (String declaration : List.of("missing", MessageProtocol.HTTP_LEGACY, "LEGACY_USER")) {
            for (String route : List.of("/api/chats/user/7", "/api/chats/20")) {
                MockHttpServletRequestBuilder request = get(route);
                if (!declaration.equals("missing")) request.header(MessageProtocol.HEADER, declaration);
                fixture.mvc.perform(request).andExpect(status().isUpgradeRequired()).andExpect(content().string(""))
                        .andExpect(header().string(HttpHeaders.UPGRADE, MessageProtocol.HTTP_TYPED))
                        .andExpect(header().string(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED));
            }
        }
        fixture.readOnly();
    }

    @Test
    void typedChatPreviewKeepsEveryDtoAndListFieldIncludingNullAgentSenderAndAuthor() throws Exception {
        PreviewFixture fixture = new PreviewFixture();
        MessageDTO agentMessage = agent(); agentMessage.setChatId(20L);
        ChatDTO agentChat = PreviewFixture.chat(20L, agentMessage);
        List<ChatDTO> page = List.of(PreviewFixture.chat(10L, user()), agentChat);
        fixture.page(page);
        for (String declaration : List.of(MessageProtocol.HTTP_TYPED, "TYPED_AUTHOR_V1")) {
            String listBody = fixture.mvc.perform(get("/api/chats/user/7").header(MessageProtocol.HEADER, declaration))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            String detailBody = fixture.mvc.perform(get("/api/chats/20").param("userId", "7").header(MessageProtocol.HEADER, declaration))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertEquals(JSON.valueToTree(page), JSON.readTree(listBody));
            assertEquals(JSON.valueToTree(agentChat), JSON.readTree(detailBody));
            JsonNode list = JSON.readTree(listBody), detail = JSON.readTree(detailBody);
            assertEquals(2, list.size());
            assertTrue(list.get(1).get("lastMessage").get("senderId").isNull());
            assertTrue(detail.get("lastMessage").get("senderId").isNull());
            assertEquals("AGENT", detail.get("lastMessage").get("author").get("type").asText());
            assertEquals("nexus-assistant", detail.get("lastMessage").get("author").get("id").asText());
            assertFalse(detail.get("lastMessage").get("isRead").asBoolean());
            assertEquals(3, detail.get("unreadCount").asInt());
        }
        fixture.readOnly();
    }

    @Test
    void chatPreviewExplicitUnknownOrNestedAgentRequiresLegacyUpgradeAndIsNotRepairedForTyped() throws Exception {
        for (boolean nested : List.of(false, true)) {
            PreviewFixture fixture = new PreviewFixture(); MessageDTO lastMessage = user();
            if (nested) lastMessage.setReplyToMessage(agent()); else lastMessage.setAuthor(null);
            ChatDTO chat = PreviewFixture.chat(10L, lastMessage); List<ChatDTO> page = List.of(chat); fixture.page(page);
            for (String route : List.of("/api/chats/user/7", "/api/chats/10")) {
                fixture.mvc.perform(get(route)).andExpect(status().isUpgradeRequired()).andExpect(content().string(""))
                        .andExpect(header().string(HttpHeaders.UPGRADE, MessageProtocol.HTTP_TYPED))
                        .andExpect(header().string(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED));
                String body = fixture.mvc.perform(get(route).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                JsonNode result = JSON.readTree(body);
                assertEquals(route.contains("/user/") ? JSON.valueToTree(page) : JSON.valueToTree(chat), result);
                JsonNode preview = (result.isArray() ? result.get(0) : result).get("lastMessage");
                if (nested) {
                    assertEquals("AGENT", preview.get("replyToMessage").get("author").get("type").asText());
                    assertTrue(preview.get("replyToMessage").get("senderId").isNull());
                } else {
                    assertTrue(preview.get("author").isNull());
                    assertEquals(8L, preview.get("senderId").asLong(), "Unknown is not reinterpreted as USER(senderId)");
                }
            }
            fixture.readOnly();
        }
    }

    @Test
    void malformedUnknownAndRepeatedChatPreviewDeclarationsReturn400BeforeAnyServiceRead() throws Exception {
        for (String route : List.of("/api/chats/user/7", "/api/chats/10")) {
            for (String declaration : List.of("", " ", "typed-author-v2", "Typed-Author-V1", "true", "typed-author-v1,typed-author-v1")) {
                PreviewFixture fixture = new PreviewFixture(); fixture.page(List.of(PreviewFixture.chat(10L, user())));
                fixture.mvc.perform(get(route).header(MessageProtocol.HEADER, declaration))
                        .andExpect(status().isBadRequest()).andExpect(content().string(""));
                verifyNoInteractions(fixture.chats);
            }
            PreviewFixture repeated = new PreviewFixture(); repeated.page(List.of());
            repeated.mvc.perform(get(route).header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED, MessageProtocol.HTTP_TYPED))
                    .andExpect(status().isBadRequest()).andExpect(content().string(""));
            verifyNoInteractions(repeated.chats);
        }
    }

    @Test
    void chatPreviewAuthenticationAndClaimsRemainOutsideProtocolAndDetail404Catch() throws Exception {
        PreviewFixture fixture = new PreviewFixture(); fixture.page(List.of(PreviewFixture.chat(10L, agent())));
        SecurityContextHolder.clearContext();
        for (String declaration : List.of(MessageProtocol.HTTP_TYPED, "typed-author-v2")) {
            fixture.mvc.perform(get("/api/chats/user/7").header(MessageProtocol.HEADER, declaration)).andExpect(status().isUnauthorized());
            fixture.mvc.perform(get("/api/chats/10").param("userId", "7").header(MessageProtocol.HEADER, declaration)).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(fixture.chats);
        authenticatedPrincipal();
        for (String declaration : List.of(MessageProtocol.HTTP_TYPED, "typed-author-v2")) {
            fixture.mvc.perform(get("/api/chats/user/8").header(MessageProtocol.HEADER, declaration)).andExpect(status().isForbidden());
            fixture.mvc.perform(get("/api/chats/10").param("userId", "8").header(MessageProtocol.HEADER, declaration)).andExpect(status().isForbidden());
        }
        verifyNoInteractions(fixture.chats);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("AGENT:nexus-assistant", "synthetic", List.of()));
        fixture.mvc.perform(get("/api/chats/user/7").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        fixture.mvc.perform(get("/api/chats/10").header(MessageProtocol.HEADER, MessageProtocol.HTTP_TYPED)).andExpect(status().isUnauthorized());
        verifyNoInteractions(fixture.chats);
    }

    @Test
    void chatPreviewDetailKeepsOriginalServiceFailure404AndHeaderFailureDoesNotCallService() throws Exception {
        for (String declaration : List.of("missing", MessageProtocol.HTTP_LEGACY, MessageProtocol.HTTP_TYPED)) {
            PreviewFixture fixture = new PreviewFixture();
            when(fixture.chats.getChatById(404L, 7L)).thenThrow(new IllegalArgumentException("synthetic original missing chat/member read"));
            MockHttpServletRequestBuilder request = get("/api/chats/404");
            if (!declaration.equals("missing")) request.header(MessageProtocol.HEADER, declaration);
            fixture.mvc.perform(request).andExpect(status().isNotFound()).andExpect(content().string(""));
            verify(fixture.chats).getChatById(404L, 7L); verifyNoMoreInteractions(fixture.chats);
            fixture.readOnly();
        }
        PreviewFixture malformed = new PreviewFixture();
        when(malformed.chats.getChatById(404L, 7L)).thenThrow(new IllegalArgumentException("must not be reached"));
        malformed.mvc.perform(get("/api/chats/404").header(MessageProtocol.HEADER, "typed-author-v2"))
                .andExpect(status().isBadRequest()).andExpect(content().string(""));
        verifyNoInteractions(malformed.chats);
    }

    @Test
    void chatPreviewOriginalDirectSignaturesReturnTheSameCompleteObjectsWithoutWriteOrAckEntries() {
        PreviewFixture fixture = new PreviewFixture(); ChatDTO chat = PreviewFixture.chat(10L, user()); List<ChatDTO> page = List.of(chat);
        fixture.page(page); RequestContextHolder.resetRequestAttributes();
        assertSame(page, fixture.controller.getUserChats(7L).getBody());
        assertSame(chat, fixture.controller.getChatById(10L, null).getBody());
        verify(fixture.chats).getUserChats(7L); verify(fixture.chats).getChatById(10L, 7L); verifyNoMoreInteractions(fixture.chats);
        fixture.readOnly();
    }

    private static final class PreviewFixture {
        final ChatService chats = mock(ChatService.class);
        final ChatController controller = new ChatController(chats);
        final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        static ChatDTO chat(Long id, MessageDTO lastMessage) {
            ChatDTO dto = new ChatDTO(); dto.setId(id); dto.setName("preview-" + id); dto.setDescription("Complete original preview fixture");
            dto.setIsPrivate(false); dto.setCreatedBy(7L); dto.setMemberCount(2); dto.setUnreadCount(3); dto.setMembers(List.of()); dto.setLastMessage(lastMessage);
            return dto;
        }
        void page(List<ChatDTO> page) {
            when(chats.getUserChats(7L)).thenReturn(page);
            for (ChatDTO chat : page) when(chats.getChatById(chat.getId(), 7L)).thenReturn(chat);
        }
        void readOnly() {
            // Only original authorized read methods at the real controller/protocol boundary: no write or ACK entry.
            assertTrue(mockingDetails(chats).getInvocations().stream().allMatch(call ->
                    Set.of("getUserChats", "getChatById").contains(call.getMethod().getName())));
            verify(chats, never()).createDirectChat(anyLong(), anyLong());
            verify(chats, never()).createGroupChat(anyLong(), any());
        }
    }

    private static Message historyRow(long id, long revision) {
        Message row = new Message(); row.setId(id); row.setChatId(10L); row.setSenderId(8L); row.setRevision(revision); return row;
    }
    private static final class HistoryReadFixture {
        final MessageService service = mock(MessageService.class, CALLS_REAL_METHODS);
        final MessageRepository rows = mock(MessageRepository.class);
        final ChatMemberRepository members = mock(ChatMemberRepository.class);
        final MessageRevisionService clock = mock(MessageRevisionService.class);
        final Fixture http;
        HistoryReadFixture() {
            ReflectionTestUtils.setField(service, "messageRepository", rows); ReflectionTestUtils.setField(service, "chatMemberRepository", members);
            ReflectionTestUtils.setField(service, "revisions", clock);
            when(members.existsByChatIdAndUserId(10L, 7L)).thenReturn(true); when(clock.current()).thenReturn(80L);
            when(rows.unprovableHistoryRevisions(10L)).thenReturn(0L);
            doAnswer(call -> {
                Message row = call.getArgument(0); MessageDTO dto = user(); dto.setId(row.getId()); dto.setRevision(row.getRevision()); return dto;
            }).when(service).mapToDTO(any(Message.class), eq(7L));
            http = new Fixture(service);
        }
        void noWrites() { verify(clock, never()).advance(); verify(clock, never()).lock(); HttpMessageProtocolGateTest.noWrites(service); }
    }

    private static MockHttpServletRequestBuilder history(String route) { return get(route).param("query", "word"); }

    private static MessageDTO user() {
        MessageDTO dto = new MessageDTO(); dto.setId(101L); dto.setChatId(10L); dto.setSenderId(8L);
        dto.setAuthor(ActorRef.user(8L)); dto.setContent("human"); dto.setIsRead(false); dto.setRevision(11L);
        return dto;
    }
    private static MessageDTO agent() {
        MessageDTO dto = new MessageDTO(); dto.setId(102L); dto.setChatId(10L); dto.setSenderId(null);
        dto.setAuthor(ActorRef.agent("nexus-assistant")); dto.setContent("agent"); dto.setIsRead(false); dto.setRevision(12L);
        return dto;
    }
    private static void noWrites(MessageService messages) {
        Set<String> writes = Set.of("submit", "sendMessage", "markMessageDelivered", "markMessageAsRead", "markChatMessagesAsRead",
                "editMessage", "recallMessage", "toggleReaction");
        assertTrue(mockingDetails(messages).getInvocations().stream().noneMatch(call -> writes.contains(call.getMethod().getName())));
    }

    private static final class Fixture {
        private final MessageService messages;
        private final ChatService chats = mock(ChatService.class);
        private final ContactService contacts = mock(ContactService.class);
        private final MessageController controller;
        private final SyncController sync;
        private final MockMvc mvc;
        private Fixture() { this(mock(MessageService.class)); }
        private Fixture(MessageService messages) {
            this.messages = messages;
            controller = new MessageController(messages, mock(ChatMemberRepository.class), mock(PresenceService.class),
                    mock(RedisCacheService.class), mock(RedisMessageRelay.class));
            sync = new SyncController(mock(ChatRepository.class), mock(ChatMemberRepository.class), mock(MessageRepository.class),
                    mock(ContactRepository.class), mock(UserRepository.class), mock(PresenceService.class), contacts, messages, chats);
            mvc = MockMvcBuilders.standaloneSetup(controller, sync).build();
        }
        private void page(List<MessageDTO> page) {
            when(messages.getChatMessages(eq(10L), eq(7L), anyInt(), anyInt())).thenReturn(page);
            when(messages.getHistoryWindow(eq(10L), eq(7L), nullable(Long.class), anyInt()))
                    .thenReturn(new MessageService.HistoryWindow(page, !page.isEmpty(), page.isEmpty() ? null : 101L));
            when(messages.getAround(eq(10L), eq(7L), eq(55L), anyInt())).thenReturn(page);
            when(messages.searchMessages(eq(10L), eq(7L), anyString(), anyInt(), anyInt())).thenReturn(page);
        }
        private void delta(MessageService.BoundedDelta delta) {
            when(messages.getBoundedDelta(eq(7L), anyLong(), anyLong(), nullable(Long.class), anyInt())).thenReturn(delta);
        }
    }
}
