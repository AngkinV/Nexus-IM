package com.nexus.chat.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "messages")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Message {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chat_id", nullable = false)
    private Long chatId;

    // v2 permits an AGENT's NULL sender; USER adapters still require their real non-null user ID.
    @Column(name = "sender_id", nullable = true)
    private Long senderId;

    @Column(columnDefinition = "TEXT")
    private String content;

    @Enumerated(EnumType.STRING)
    @Column(name = "message_type", nullable = false)
    private MessageType messageType = MessageType.text;

    @Column(name = "file_url", columnDefinition = "TEXT")
    private String fileUrl;

    @Column(name = "sequence_number")
    private Long sequenceNumber;

    @Column(name = "client_message_id", length = 36, unique = true)
    private String clientMessageId;

    @Column(name = "client_request_id", length = 128)
    private String clientRequestId;

    // Immutable send parameters survive later edits/recalls, unlike message content.
    @Column(name = "client_request_fingerprint", length = 64)
    private String clientRequestFingerprint;

    private Long revision;

    /** Body identity only; read/reaction/delivery keep this unchanged. */
    @Column(name = "content_revision", nullable = false)
    private Long contentRevision = 1L;

    @Column(name = "reply_to_message_id")
    private Long replyToMessageId;

    @Column(name = "is_edited")
    private Boolean isEdited = false;

    @Column(name = "edited_at")
    private LocalDateTime editedAt;

    @Column(name = "is_recalled")
    private Boolean isRecalled = false;

    @Column(name = "recalled_at")
    private LocalDateTime recalledAt;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    public enum MessageType {
        text, image, file, emoji, video, audio
    }

}
