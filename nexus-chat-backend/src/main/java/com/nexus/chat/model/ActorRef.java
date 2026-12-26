package com.nexus.chat.model;

import java.util.Objects;

/** An author identity, not a login principal or an agent's invoking user. */
public record ActorRef(Type type, String id) {
    public enum Type { USER, AGENT }

    public ActorRef {
        Objects.requireNonNull(type, "Actor type required");
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
            throw new IllegalArgumentException("Stable actor id required");
        }
        if (type == Type.USER) {
            long userId;
            try { userId = Long.parseLong(id); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("USER id must be a user id", invalid); }
            if (userId < 1 || !Long.toString(userId).equals(id)) {
                throw new IllegalArgumentException("USER id must be a canonical positive user id");
            }
        }
    }

    public static ActorRef user(Long userId) {
        if (userId == null) throw new IllegalArgumentException("USER id required");
        return new ActorRef(Type.USER, userId.toString());
    }

    public static ActorRef agent(String agentId) {
        return new ActorRef(Type.AGENT, agentId);
    }

    public boolean isUser(Long userId) {
        return type == Type.USER && userId != null && id.equals(userId.toString());
    }

    public Long userId() {
        if (type != Type.USER) throw new IllegalStateException("An AGENT does not have a user id");
        return Long.valueOf(id);
    }
}
