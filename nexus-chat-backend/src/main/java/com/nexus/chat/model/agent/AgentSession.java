package com.nexus.chat.model.agent;

import jakarta.persistence.*;
import lombok.Data;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * Per-user chat session with the Nexus AI Assistant. Acts as the index that backs the
 * "history conversations" dropdown — actual messages still live in Redis short-term
 * memory keyed by {@code agent:ctx:{userId}:{sessionId}:messages}.
 */
@Entity
@Table(name = "agent_session", uniqueConstraints = {
        @UniqueConstraint(name = "uk_agent_session_sid", columnNames = {"session_id"})
}, indexes = {
        @Index(name = "idx_agent_session_owner_parent", columnList = "user_id, parent_session_id")
})
@Data
public class AgentSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** Public session identifier (the {@code as_xxxx} string clients see). */
    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    /** Optional public identifier of the parent session; null for existing roots. */
    @Column(name = "parent_session_id", nullable = true, length = 64)
    private String parentSessionId;

    /** Optional source run in the owned parent session; not a retry relationship. */
    @Column(name = "origin_run_id", nullable = true, length = 64)
    private String originRunId;

    /**
     * User-friendly title shown in the history dropdown. Auto-generated from the first
     * user message if blank.
     */
    @Column(length = 100)
    private String title;

    /** Entry provenance only; never an authority substitute for persisted scope. */
    @Column(name = "bound_chat_id")
    private Long boundChatId;

    /**
     * Durable lifecycle fact, not a scope grant: NULL means this row has not entered
     * the session-binding protocol. Only successful binding initialization records V1.
     * Once recorded it must never be cleared; a missing binding is then corruption.
     */
    @Column(name = "scope_contract_version", updatable = false)
    @lombok.Setter(lombok.AccessLevel.NONE)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Integer scopeContractVersion;

    public void initializeScopeContractV1() {
        if (scopeContractVersion != null)
            throw new IllegalStateException("Session scope contract is already initialized");
        scopeContractVersion = 1;
    }

    /** Creation-time persona fact; never reloaded from the mutable role directory. */
    @Column(name = "preset_snapshot_json", columnDefinition = "TEXT", updatable = false)
    @lombok.Setter(lombok.AccessLevel.NONE)
    @lombok.ToString.Exclude
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String presetSnapshotJson;

    public void bindPresetSnapshotJson(String snapshot) {
        if (snapshot == null || snapshot.isBlank() || presetSnapshotJson != null
                || id != null || createdAt != null)
            throw new IllegalStateException("Preset snapshot can only be bound before session creation");
        presetSnapshotJson = snapshot;
    }

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
