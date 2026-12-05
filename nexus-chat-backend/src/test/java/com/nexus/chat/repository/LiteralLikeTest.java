package com.nexus.chat.repository;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class LiteralLikeTest {
    @Test void wildcardsAndEscapeAreLiteralButBackslashIsUnchanged() {
        assertEquals("!%", LiteralLike.escape("%"));
        assertEquals("!_", LiteralLike.escape("_"));
        assertEquals("\\", LiteralLike.escape("\\"));
        assertEquals("!!", LiteralLike.escape("!"));
        assertEquals("a!%b!_c\\d!!", LiteralLike.escape("a%b_c\\d!"));
        assertEquals("' OR 1=1 --", LiteralLike.escape("' OR 1=1 --"));
        assertEquals("ordinary words", LiteralLike.escape("ordinary words"));
    }
}
