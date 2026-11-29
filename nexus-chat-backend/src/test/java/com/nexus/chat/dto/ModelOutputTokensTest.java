package com.nexus.chat.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexus.chat.dto.agent.AgentSessionAndChatDtos;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class ModelOutputTokensTest {
    final ObjectMapper json = new ObjectMapper();

    @Test void javaOptionsAcceptAutomaticAndLargeExplicitOutputBudgets() throws Exception {
        for (String value : new String[]{"{}", "{\"maxOutputTokens\":null}", "{\"maxOutputTokens\":\"auto\"}"}) {
            assertNull(json.readValue(value, AgentSessionAndChatDtos.Options.class).getMaxOutputTokens());
        }
        assertEquals(131072, json.readValue("{\"maxOutputTokens\":131072}", AgentSessionAndChatDtos.Options.class).getMaxOutputTokens());
        var role = json.readValue("{\"credentialId\":7,\"contextHorizon\":1000000,\"maxOutputTokens\":\"auto\"}", CompanionModelBindingRequest.class);
        assertEquals(1000000, role.contextHorizon()); assertNull(ModelOutputTokens.parse(role.maxOutputTokens()));
    }

    @Test void invalidOutputValuesAndRoleNamesFailAtTheBoundary() throws Exception {
        for (String value : new String[]{"0", "-1", "1.5", "true", "\"unlimited\"", "2147483648"}) {
            assertThrows(ResponseStatusException.class, () -> ModelOutputTokens.parse(json.readTree(value)));
        }
        assertEquals("名".repeat(50), new CompanionRoleName("名".repeat(50)).value());
        for (String name : new String[]{"", "  ", "Name\n", "Name\u0085", "名".repeat(51)}) {
            assertThrows(ResponseStatusException.class, () -> new CompanionRoleName(name));
        }
    }
}
