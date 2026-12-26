package com.nexus.chat.controller;

import com.nexus.chat.config.MessageValidationInterceptor;
import com.nexus.chat.dto.EditMessageRequest;
import com.nexus.chat.dto.MessageDTO;
import com.nexus.chat.dto.MessageEditHistoryDTO;
import com.nexus.chat.dto.MessageReactionDTO;
import com.nexus.chat.dto.ReactionRequest;
import com.nexus.chat.dto.WebSocketMessage;
import com.nexus.chat.model.ChatMember;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageProtocol;
import com.nexus.chat.repository.ChatMemberRepository;
import com.nexus.chat.security.CurrentUser;
import com.nexus.chat.service.MessageService;
import com.nexus.chat.service.PresenceService;
import com.nexus.chat.service.RedisCacheService;
import com.nexus.chat.service.RedisMessageRelay;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/messages")
@RequiredArgsConstructor
public class MessageController {

    private final MessageService messageService;
    private final ChatMemberRepository chatMemberRepository;
    private final PresenceService presenceService;
    private final RedisCacheService redisCacheService;
    private final RedisMessageRelay redisMessageRelay;

    @PostMapping
    public ResponseEntity<MessageDTO> sendMessage(@RequestBody Map<String, Object> request) {
        Long senderId = CurrentUser.require(
                request.get("senderId") == null ? null : Long.valueOf(request.get("senderId").toString()));
        try {
            Long chatId = Long.valueOf(request.get("chatId").toString());
            String content = (String) request.get("content");
            String messageTypeStr = (String) request.get("messageType");
            String fileUrl = (String) request.get("fileUrl");
            String clientMsgId = (String) request.get("clientMsgId");
            Long replyToMessageId = request.get("replyToMessageId") == null
                    ? null
                    : Long.valueOf(request.get("replyToMessageId").toString());

            Message.MessageType messageType = messageTypeStr != null
                    ? Message.MessageType.valueOf(messageTypeStr.toLowerCase())
                    : Message.MessageType.text;

            MessageDTO message = messageService.sendMessage(chatId, senderId, content, messageType, fileUrl, clientMsgId, replyToMessageId);

            // 发送 WebSocket 通知给所有聊天成员
            // Publication is registered inside the message transaction.

            return ResponseEntity.ok(message);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("发送消息失败: {}", e.getMessage());
            return ResponseEntity.badRequest().build();
        }
    }

    @GetMapping("/chat/{chatId}")
    public ResponseEntity<List<MessageDTO>> getChatMessages(
            @PathVariable Long chatId,
            @RequestParam(name = "userId", required = false) Long claimedUserId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        Long userId = CurrentUser.require(claimedUserId);
        try {
            return MessageProtocol.readHttp(() -> messageService.getChatMessages(chatId, userId, page, size));
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @GetMapping("/chat/{chatId}/window")
    public ResponseEntity<MessageService.HistoryWindow> historyWindow(@PathVariable Long chatId,
            @RequestParam(required = false) Long beforeId, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) Long upperRevision) {
        Long userId = CurrentUser.require();
        return MessageProtocol.readHttp(() -> upperRevision == null
                ? messageService.getHistoryWindow(chatId, userId, beforeId, size)
                : messageService.getHistoryWindow(chatId, userId, beforeId, size, upperRevision));
    }

    // Source-compatible direct adapter; the original no-upper read still uses the same identity/protocol gate.
    public ResponseEntity<MessageService.HistoryWindow> historyWindow(Long chatId, Long beforeId, int size) {
        return historyWindow(chatId, beforeId, size, null);
    }

    @GetMapping("/chat/{chatId}/around/{messageId}")
    public ResponseEntity<List<MessageDTO>> around(@PathVariable Long chatId, @PathVariable Long messageId,
            @RequestParam(defaultValue = "50") int size) {
        Long userId = CurrentUser.require();
        return MessageProtocol.readHttp(() -> messageService.getAround(chatId, userId, messageId, size));
    }

    @GetMapping("/chat/{chatId}/search")
    public ResponseEntity<List<MessageDTO>> searchMessages(
            @PathVariable Long chatId,
            @RequestParam String query,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "30") int size) {
        Long userId = CurrentUser.require();
        return MessageProtocol.readHttp(() -> messageService.searchMessages(chatId, userId, query, page, size));
    }

    @PatchMapping("/{messageId}")
    public ResponseEntity<MessageDTO> editMessage(
            @PathVariable Long messageId,
            @RequestBody EditMessageRequest request) {
        Long userId = CurrentUser.require();
        String content = request.getContent();
        MessageValidationInterceptor.validateTextContent(content);
        content = MessageValidationInterceptor.sanitizeContent(content);
        MessageDTO message = messageService.editMessage(messageId, userId, content);
        return ResponseEntity.ok(message);
    }

    @PostMapping("/{messageId}/recall")
    public ResponseEntity<MessageDTO> recallMessage(@PathVariable Long messageId) {
        Long userId = CurrentUser.require();
        MessageDTO message = messageService.recallMessage(messageId, userId);
        return ResponseEntity.ok(message);
    }

    @PostMapping("/{messageId}/reactions")
    public ResponseEntity<List<MessageReactionDTO>> toggleReaction(
            @PathVariable Long messageId,
            @RequestBody ReactionRequest request) {
        Long userId = CurrentUser.require();
        List<MessageReactionDTO> reactions = messageService.toggleReaction(messageId, userId, request.getEmoji());
        return ResponseEntity.ok(reactions);
    }

    @GetMapping("/{messageId}/edits")
    public ResponseEntity<List<MessageEditHistoryDTO>> editHistory(@PathVariable Long messageId) {
        Long userId = CurrentUser.require();
        return ResponseEntity.ok(messageService.getEditHistory(messageId, userId));
    }

    @PostMapping("/{messageId}/delivered")
    public ResponseEntity<Void> markDelivered(@PathVariable Long messageId) {
        Long userId = CurrentUser.require();
        messageService.markMessageDelivered(messageId, userId);
        return ResponseEntity.ok().build();
    }

    @PutMapping("/{messageId}/read")
    public ResponseEntity<Void> markMessageAsRead(
            @PathVariable Long messageId,
            @RequestParam(name = "userId", required = false) Long claimedUserId) {
        Long userId = CurrentUser.require(claimedUserId);
        try {
            messageService.markMessageAsRead(messageId, userId);
            return ResponseEntity.ok().build();
        } catch (ResponseStatusException e) {
            throw e; // An unprovable legacy state is a controlled refusal, never a successful read.
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @GetMapping("/chat/{chatId}/read-state")
    public ResponseEntity<MessageService.ReadState> getReadState(@PathVariable Long chatId,
            @RequestParam(name = "userId", required = false) Long claimedUserId) {
        return ResponseEntity.ok(messageService.getReadState(chatId, CurrentUser.require(claimedUserId)));
    }

    /** Original direct-call signature remains an explicit full-read adapter. */
    public ResponseEntity<Void> markChatMessagesAsRead(Long chatId, Long claimedUserId) {
        return markChatMessagesAsRead(chatId, claimedUserId, null);
    }

    @PutMapping("/chat/{chatId}/read")
    public ResponseEntity<Void> markChatMessagesAsRead(
            @PathVariable Long chatId,
            @RequestParam(name = "userId", required = false) Long claimedUserId,
            @RequestParam(name = "throughMessageId", required = false) Long throughMessageId) {
        Long userId = CurrentUser.require(claimedUserId);
        try {
            if (throughMessageId == null) messageService.markChatMessagesAsRead(chatId, userId);
            else messageService.markChatMessagesAsRead(chatId, userId, throughMessageId);
            return ResponseEntity.ok().build();
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
    }

}
