package com.nexus.chat.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class SyncResponseDTO {
    private List<MessageDTO> messages;
    private List<ChatDTO> chats;
    private List<ContactDTO> contacts;
    private Long revision;
    private Long upperRevision;
    private Long nextRevision;
    private Long nextId;
    private boolean hasMore;
    private boolean cursorReliable;
    private List<Long> authoritativeChatIds;
    private List<Long> bootstrapChatIds;
    private List<Long> removedChatIds;
}
