/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.web;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.Tool;
import io.yupiik.ia.agent.core.llm.ToolCall;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieManagementChatTest {
    @TempDir
    Path home;

    @Test
    void boundedToolsFollowupsAndProposalConfirmationStayWithTheSession() throws Exception {
        final var route = new ChatSettings("exact", "tool-model", null, null);
        final var applied = new AtomicInteger();
        final var calls = new AtomicInteger();
        final var valid = new AtomicBoolean(true);
        final var tools = new BestieManagementChat.Operations() {
            public List<Tool> definitions(final boolean admin) {
                return admin ? List.of(Tool.function("propose", "Example", Map.of())) : List.of();
            }

            public BestieManagementChat.ToolResult call(
                    final String name, final Map<String, Object> arguments, final boolean admin) {
                assertTrue(admin);
                return new BestieManagementChat.ToolResult(
                        Map.of("status", "confirmation-required"),
                        List.of(Map.of("label", "Report", "url", "http://localhost:6062/reports/example")),
                        new BestieManagementChat.Proposal() {
                            public String label() {
                                return "Pause the example automation?";
                            }

                            public String description() {
                                return "Existing runs are unaffected.";
                            }

                            public String confirm(final BooleanSupplier authorized) {
                                assertTrue(authorized.getAsBoolean());
                                applied.incrementAndGet();
                                return "Paused";
                            }
                        });
            }
        };
        try (final var support = new ArtifactTestSupport(home)) {
            final var chat =
                    new BestieManagementChat(support.mapper(), tools, (actual, messages, allowed, cancelled) -> {
                        assertEquals(route, actual);
                        return switch (calls.incrementAndGet()) {
                            case 1 ->
                                Message.assistant(
                                        null,
                                        List.of(new ToolCall(
                                                "one", "function", new ToolCall.FunctionCall("propose", "{}"), 0)));
                            case 2 -> {
                                assertFalse(messages.toString().contains("localhost"));
                                assertTrue(messages.toString().contains("confirmation-required"));
                                yield Message.assistant("Please review the proposal.", null);
                            }
                            default -> {
                                assertTrue(messages.stream().anyMatch(msg -> "Paused".equals(msg.content())));
                                yield Message.assistant("It was paused.", null);
                            }
                        };
                    });
            final var access = new BestieManagementChat.Access("session-one", true, route, valid::get);
            final var reply = chat.send(access, null, "Pause the example automation");
            final var id = (String) reply.get("conversationId");
            final var proposalId = (String) ((Map<?, ?>) reply.get("proposal")).get("id");
            assertEquals(0, applied.get());
            assertFalse(((List<?>) reply.get("links")).isEmpty());
            assertThrows(
                    BestieManagementChat.Missing.class,
                    () -> chat.confirm(
                            new BestieManagementChat.Access("another-session", true, route, () -> true),
                            id,
                            proposalId));
            assertThrows(
                    SecurityException.class,
                    () -> chat.confirm(
                            new BestieManagementChat.Access("session-one", false, route, valid::get), id, proposalId));
            valid.set(false);
            assertThrows(SecurityException.class, () -> chat.confirm(access, id, proposalId));
            valid.set(true);
            assertEquals("Paused", chat.confirm(access, id, proposalId).get("text"));
            assertEquals("Paused", chat.confirm(access, id, proposalId).get("text"));
            assertEquals(1, applied.get());
            assertEquals("It was paused.", chat.send(access, id, "Did it work?").get("text"));
            chat.clear(access, id);
            assertThrows(BestieManagementChat.Missing.class, () -> chat.send(access, id, "What changed?"));
        }
    }
}
