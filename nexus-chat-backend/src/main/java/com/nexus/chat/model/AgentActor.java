package com.nexus.chat.model;

/** An immutable directory identity; agents cannot log in or own a user inbox. */
public record AgentActor(String id, String displayName, String avatarUrl) {
    public AgentActor {
        ActorRef.agent(id);
        if (displayName == null || displayName.isBlank()) throw new IllegalArgumentException("Agent name required");
    }

    public ActorRef author() { return ActorRef.agent(id); }
}
