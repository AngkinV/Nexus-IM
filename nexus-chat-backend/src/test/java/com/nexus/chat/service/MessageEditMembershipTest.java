package com.nexus.chat.service;

import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.exception.BusinessException;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageEditHistory;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.repository.FileUploadRepository;
import com.nexus.chat.repository.MessageDeliveryStatusRepository;
import com.nexus.chat.repository.MessageEditHistoryRepository;
import com.nexus.chat.repository.MessageReactionRepository;
import com.nexus.chat.repository.MessageReadStatusRepository;
import com.nexus.chat.repository.MessageRepository;
import com.nexus.chat.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Synthetic, repository-only regressions: no Spring application or real database. */
class MessageEditMembershipTest {
    private MessageRepository messages;
    private ChatMemberRepository members;
    private MessageEditHistoryRepository history;
    private MessageService service;
    private Message original;
    private MessagePublicationService publication;
    private FileAccessService files;

    @BeforeEach
    void setUp() {
        messages = mock(MessageRepository.class);
        members = mock(ChatMemberRepository.class);
        history = mock(MessageEditHistoryRepository.class);
        publication = mock(MessagePublicationService.class);
        files = mock(FileAccessService.class);
        var chats = mock(com.nexus.chat.repository.ChatRepository.class);
        for (long id : new long[]{201L, 202L}) {
            var chat = new com.nexus.chat.model.Chat();
            chat.setId(id);
            chat.setType(com.nexus.chat.model.Chat.ChatType.group);
            when(chats.findById(id)).thenReturn(Optional.of(chat));
        }
        service = new MessageService(messages, mock(UserRepository.class), members,
                mock(MessageReadStatusRepository.class), mock(FileUploadRepository.class),
                mock(MessageSequenceService.class), mock(MessageReactionRepository.class),
                mock(MessageDeliveryStatusRepository.class), history, files, mock(MessageRevisionService.class),
                publication, chats);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "interactionPolicy", mock(ContactInteractionPolicy.class));
        original = new Message();
        original.setId(101L);
        original.setChatId(201L);
        original.setSenderId(301L);
        original.setContent("original text");
        original.setMessageType(Message.MessageType.text);
        original.setCreatedAt(LocalDateTime.now().minusMinutes(1));
        when(messages.findById(101L)).thenReturn(Optional.of(original));
    }

    @Test
    void formerMemberCannotEditEvenTheirOwnRecentMessage() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(false);
        reject("error.chat.not.member", "changed text");
        verifyNoInteractions(history);
        assertEquals("original text", original.getContent());
        assertFalse(original.getIsEdited());
    }

    @Test
    void formerMemberCannotUseUnchangedContentAsAReadBackdoor() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(false);
        reject("error.chat.not.member", original.getContent());
        verifyNoInteractions(history);
    }

    @Test
    void formerMemberCannotUseNullContentAsANoOpBackdoor() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(false);
        reject("error.chat.not.member", null);
        verifyNoInteractions(history);
    }

    @Test
    void currentAuthorCanStillEditAndHistoryKeepsBothContents() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        when(messages.save(any(Message.class))).thenAnswer(call -> call.getArgument(0));
        MessageDTO result = service.editMessage(101L, 301L, "changed text");
        assertEquals("changed text", result.getContent());
        assertTrue(result.getIsEdited());
        assertNotNull(result.getEditedAt());
        ArgumentCaptor<MessageEditHistory> entry = ArgumentCaptor.forClass(MessageEditHistory.class);
        verify(history).save(entry.capture());
        assertEquals(101L, entry.getValue().getMessageId());
        assertEquals(201L, entry.getValue().getChatId());
        assertEquals(301L, entry.getValue().getEditorUserId());
        assertEquals("original text", entry.getValue().getPreviousContent());
        assertEquals("changed text", entry.getValue().getNewContent());
    }

    @Test
    void membershipDoesNotGrantEditingOtherUsersMessages() {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.editMessage(101L, 302L, "changed text"));
        assertEquals("error.message.edit.forbidden", failure.getMessageKey());
        verifyNoInteractions(members, history);
        verify(messages, never()).save(any(Message.class));
    }

    @Test
    void existingEditWindowRemainsEnforced() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setCreatedAt(LocalDateTime.now().minusMinutes(16));
        reject("error.message.edit.expired", "changed text");
    }

    @Test
    void recalledMessageRemainsUneditable() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setIsRecalled(true);
        reject("error.message.recalled", "changed text");
    }

    @Test
    void unsupportedMessageTypeRemainsUneditable() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setMessageType(Message.MessageType.image);
        reject("error.message.edit.unsupported_type", "changed text");
    }

    @Test
    void editLimitRemainsEnforced() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        when(history.countByMessageId(101L)).thenReturn(3L);
        reject("error.message.edit.too_many", "changed text");
    }

    @Test
    void lastPermittedEditReportsThatFurtherEditingIsUnavailable() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        when(history.countByMessageId(101L)).thenReturn(2L, 3L);
        when(messages.save(any(Message.class))).thenAnswer(call -> call.getArgument(0));
        MessageDTO result = service.editMessage(101L, 301L, "third edit");
        assertEquals(3, result.getEditCount());
        assertFalse(result.getCanEdit());
        verify(history).save(any(MessageEditHistory.class));
    }

    @Test
    void senderScopedRetryReturnsOriginalWithoutSecondWriteOrUnread() {
        original.setClientMessageId("external-id");
        original.setSequenceNumber(9L);
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
        MessageDTO dto = service.sendMessage(201L, 301L, "original text",
                Message.MessageType.text, null, "external-id", null);
        assertEquals(101L, dto.getId());
        assertEquals(9L, dto.getSequenceNumber());
        assertEquals("external-id", dto.getClientMsgId());
        verify(messages, never()).save(any());
        verify(members, never()).incrementUnreadForOthers(any(), any());
        verify(publication).sent(dto, true);
    }

    @Test
    void retryCannotMoveOriginalIntoDifferentChat() {
        when(members.existsByChatIdAndUserId(202L, 301L)).thenReturn(true);
        when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
        assertThrows(BusinessException.class, () -> service.sendMessage(202L, 301L,
                "retry", Message.MessageType.text, null, "external-id", null));
        verify(messages, never()).save(any());
        verifyNoInteractions(publication);
    }

    @Test
    void anotherSenderUsesNamespacedStorageWhileDtoKeepsExternalRequest() {
        when(members.existsByChatIdAndUserId(201L, 302L)).thenReturn(true);
        when(messages.findRequest(302L, "external-id")).thenReturn(Optional.empty());
        when(messages.maxSequence(201L)).thenReturn(19L);
        when(messages.save(any(Message.class))).thenAnswer(call -> {
            Message message = call.getArgument(0);
            message.setId(102L);
            message.setCreatedAt(LocalDateTime.now());
            return message;
        });
        MessageDTO dto = service.sendMessage(201L, 302L, "hello", Message.MessageType.text,
                null, "external-id", null);
        assertEquals("external-id", dto.getClientMsgId());
        assertEquals(20L, dto.getSequenceNumber());
        ArgumentCaptor<Message> stored = ArgumentCaptor.forClass(Message.class);
        verify(messages).save(stored.capture());
        assertEquals(36, stored.getValue().getClientMessageId().length());
        assertNotEquals("external-id", stored.getValue().getClientMessageId());
        assertEquals("external-id", stored.getValue().getClientRequestId());
        verify(publication).sent(dto, false);
    }

    @Test
    void sameLogicalIdRejectsDifferentBodyTypeAttachmentOrReplyWithoutWrites() {
        for (int variant = 0; variant < 4; variant++) {
            setUp();
            when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
            when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
            String body = variant == 0 ? "changed payload" : "original text";
            Message.MessageType type = variant == 1 ? Message.MessageType.emoji : Message.MessageType.text;
            String attachment = variant == 2 ? "/api/files/download/synthetic-file" : null;
            Long reply = variant == 3 ? 88L : null;
            BusinessException failure = assertThrows(BusinessException.class, () -> service.sendMessage(
                    201L, 301L, body, type, attachment, "external-id", reply));
            assertEquals("error.message.request.conflict", failure.getMessageKey());
            verify(messages, never()).save(any());
            verify(members, never()).incrementUnreadForOthers(any(), any());
            verifyNoInteractions(publication);
        }
    }

    @Test
    void immutableRequestParametersPermitRetryAfterMessageWasEdited() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setClientRequestId("external-id");
        original.setClientRequestFingerprint(org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "requestFingerprint", 201L, "original text", Message.MessageType.text, null, null));
        original.setIsEdited(true);
        original.setContent("edited text");
        when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
        MessageDTO result = service.sendMessage(201L, 301L, "original text", Message.MessageType.text,
                null, "external-id", null);
        assertEquals(101L, result.getId());
        assertEquals("edited text", result.getContent());
        assertTrue(result.getIsEdited());
        verify(messages, never()).save(any());
    }

    @Test
    void immutableParametersPermitRetryAfterRecallWithoutResurrectingText() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setClientRequestId("external-id");
        original.setClientRequestFingerprint(org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
                "requestFingerprint", 201L, "original text", Message.MessageType.text, null, null));
        original.setIsRecalled(true);
        original.setContent("");
        when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
        MessageDTO result = service.sendMessage(201L, 301L, "original text", Message.MessageType.text,
                null, "external-id", null);
        assertTrue(result.getIsRecalled());
        assertEquals("", result.getContent());
        verify(messages, never()).save(any());
    }

    @Test
    void legacyEditedRetryUsesActualOriginalEditEvidence() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        original.setIsEdited(true);
        original.setContent("edited text");
        MessageEditHistory initial = new MessageEditHistory();
        initial.setPreviousContent("original text");
        when(history.findByMessageIdOrderByEditedAtAsc(101L)).thenReturn(java.util.List.of(initial));
        when(messages.findRequest(301L, "external-id")).thenReturn(Optional.of(original));
        MessageDTO result = service.sendMessage(201L, 301L, "original text", Message.MessageType.text,
                null, "external-id", null);
        assertEquals("edited text", result.getContent());
        verify(messages, never()).save(any());
    }

    @Test
    void markupOnlyTextIsRejectedButOptionalFileCaptionRemainsLegal() {
        when(members.existsByChatIdAndUserId(201L, 301L)).thenReturn(true);
        BusinessException denied = assertThrows(BusinessException.class, () -> service.sendMessage(201L, 301L,
                "<b></b>", Message.MessageType.text, null, null, null));
        assertEquals("error.message.content.required", denied.getMessageKey());
        when(messages.save(any(Message.class))).thenAnswer(call -> {
            Message value = call.getArgument(0);
            value.setId(102L);
            return value;
        });
        String url = "/api/files/download/synthetic-file";
        when(files.authorizeAttachment(url, 301L)).thenReturn(url);
        assertDoesNotThrow(() -> service.sendMessage(201L, 301L, "", Message.MessageType.file, url, null, null));
    }

    private void reject(String key, String replacement) {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.editMessage(101L, 301L, replacement));
        assertEquals(key, failure.getMessageKey());
        verify(history, never()).save(any(MessageEditHistory.class));
        verify(messages, never()).save(any(Message.class));
    }
}
