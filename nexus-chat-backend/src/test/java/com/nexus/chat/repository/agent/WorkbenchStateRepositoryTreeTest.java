package com.nexus.chat.repository.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nexus.chat.service.agent.workbench.WorkbenchException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkbenchStateRepositoryTreeTest {
    // Synthetic tree-only fixture: no JDBC connection or Spring context.
    private final ObjectMapper json = new ObjectMapper();
    private final WorkbenchStateRepository repository = new WorkbenchStateRepository(null, json);

    @Test
    void sqlNullUsesReaderConfigInvalidBody() {
        assertFailure(null, "AGENT_WORKBENCH_50306", "reader_config_invalid");
    }

    @Test
    void nonStringInputsUseReaderConfigInvalidBody() {
        for (Object value : new Object[]{1, true, Map.of("key", "value"), List.of("value"), new byte[]{1, 2}}) {
            assertFailure(value, "AGENT_WORKBENCH_50306", "reader_config_invalid");
        }
    }

    @Test
    void malformedJsonUsesReaderConfigInvalidBody() {
        assertFailure("{", "AGENT_WORKBENCH_50306", "reader_config_invalid");
    }

    @Test
    void validObjectsRetainNestedAndEmptyObjects() {
        assertEquals(json.createObjectNode(), repository.tree("{}"));
        ObjectNode expected = json.createObjectNode();
        expected.putObject("nested").put("value", 7);
        expected.putObject("empty");
        assertEquals(expected, repository.tree("{\"nested\":{\"value\":7},\"empty\":{}}"));
    }

    @Test
    void validNonObjectsRetainNotObjectBody() {
        for (String value : List.of("null", "[]", "1", "true", "\"text\"")) {
            assertFailure(value, "AGENT_WORKBENCH_40003", "not_object");
        }
    }

    private void assertFailure(Object value, String code, String reason) {
        WorkbenchException failure = assertThrows(WorkbenchException.class, () -> repository.tree(value));
        assertEquals(Map.of(
                "code", code,
                "reason", reason,
                "retryable", false,
                "counted", false), failure.body());
    }
}
