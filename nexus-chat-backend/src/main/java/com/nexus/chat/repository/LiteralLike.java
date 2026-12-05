package com.nexus.chat.repository;

/** Literal contains search, using ! (not backslash) as the explicit SQL LIKE escape. */
public final class LiteralLike {
    private LiteralLike() {}

    public static String escape(String value) {
        if (value == null) return null;
        // Escape our escape character first. Backslash is literal with ESCAPE '!'.
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
