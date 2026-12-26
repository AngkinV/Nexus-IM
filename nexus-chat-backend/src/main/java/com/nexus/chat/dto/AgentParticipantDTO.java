package com.nexus.chat.dto;

import com.nexus.chat.model.AgentActor;

/** Client-safe projection of an explicitly configured system participant. */
public record AgentParticipantDTO(String id, String displayName, String avatarUrl) {
    public static AgentParticipantDTO from(AgentActor actor) {
        return new AgentParticipantDTO(actor.id(), actor.displayName(), actor.avatarUrl());
    }
}
