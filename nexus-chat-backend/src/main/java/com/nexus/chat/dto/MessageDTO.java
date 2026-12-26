package com.nexus.chat.dto;

import com.nexus.chat.model.ActorRef;
import com.nexus.chat.model.Message;
import com.nexus.chat.model.MessageSource;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class MessageDTO {
    private Long id;
    private Long chatId;
    private Long senderId;
    private ActorRef author;
    private Long invokingUserId;
    private MessageSource source;
    private String senderNickname;
    private String senderAvatar;
    private String content;
    private Message.MessageType messageType;
    private String fileUrl;
    private LocalDateTime createdAt;
    private Boolean isRead;
    private Boolean isEdited;
    private LocalDateTime editedAt;
    private Integer editCount;
    private Boolean canEdit;
    private Boolean canRecall;
    private Boolean isRecalled;
    private LocalDateTime recalledAt;
    private Long replyToMessageId;
    private MessageDTO replyToMessage;
    private List<MessageReactionDTO> reactions;
    private Integer deliveredCount;
    private Integer readCount;

    // Sequence + deduplication (Phase 3)
    private Long revision;
    private Long sequenceNumber;
    private String clientMsgId;

    // 文件消息扩展字段
    private String fileId;
    private String fileName;
    private Long fileSize;
    private String mimeType;
    private String downloadUrl;
    private String previewUrl;
}
