/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.core.session;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.ToolCall;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SessionEvidenceTest {
    @Test
    void incompleteHistoryCannotInvokeAnUnlabelledSyntheticRepair() {
        final var call = new ToolCall("id", "function", new ToolCall.FunctionCall("read", "{}"), 0);
        final var assistant = Message.assistant("", List.of(call));
        final var result = Message.tool("id", "output", false);
        assertDoesNotThrow(() -> SessionEvidence.requirePairedHistory(List.of(assistant, result)));
        assertThrows(IllegalArgumentException.class, () -> SessionEvidence.requirePairedHistory(List.of(assistant)));
        assertThrows(IllegalArgumentException.class, () -> SessionEvidence.requirePairedHistory(List.of(result)));
        assertThrows(
                IllegalArgumentException.class,
                () -> SessionEvidence.requirePairedHistory(List.of(assistant, result, result)));
    }

    @Test
    void preservesProtocolButNeverProviderLineageOrReasoning() {
        final var call = new ToolCall("id", "function", new ToolCall.FunctionCall("read", "{\"path\":\"fixture\"}"), 0);
        final var assistant = SessionEvidence.protocolEntry(SessionEntry.of(
                1, "assistant", "", List.of(call), null, null, Map.of("source", "forged", "thinking", "private")));
        assertEquals(List.of(call), assistant.toolCalls());
        assertNull(assistant.others());
        final var tool = SessionEvidence.protocolEntry(SessionEntry.of(
                2,
                "tool",
                "Read failed.",
                null,
                "id",
                "read",
                Map.of("is_error", true, "source", "forged", "detail", "private")));
        assertEquals("id", tool.toolCallId());
        assertEquals("read", tool.name());
        assertEquals(Map.of("is_error", true), tool.others());
    }

    @Test
    void rejectsEventsMissingIdentitiesAndDuplicateCalls() {
        assertThrows(
                IllegalArgumentException.class,
                () -> SessionEvidence.protocolEntry(
                        new SessionEntry(1, "assistant", "notice", null, null, null, "notice", null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> SessionEvidence.protocolEntry(SessionEntry.of(1, "tool", "output", null, null)));
        final var call = new ToolCall("id", "function", new ToolCall.FunctionCall("read", "{}"), 0);
        assertThrows(
                IllegalArgumentException.class,
                () -> SessionEvidence.protocolEntry(SessionEntry.of(1, "assistant", "", List.of(call, call), null)));
        assertThrows(
                IllegalArgumentException.class,
                () -> SessionEvidence.protocolEntry(SessionEntry.of(1, "user", "", List.of(call), null)));
    }
}
