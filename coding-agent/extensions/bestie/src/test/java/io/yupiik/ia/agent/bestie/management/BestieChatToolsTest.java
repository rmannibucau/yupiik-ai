/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.management;

import static java.util.Collections.singletonMap;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Action;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Command;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Owner;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.Row;
import io.yupiik.ia.agent.bestie.ui.BestieManagement.View;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BestieChatToolsTest {
    private static final Owner OWNER = new Owner("owner");
    private static final String SECRET = "do-not-send-to-the-model";
    private static final String URL = "http://127.0.0.1:8080/reports/report-1";

    @Test
    void reportMetadataAndVerifiedLinksAreSeparate() {
        final var reports = new RecordingPort(
                "reports",
                List.of(
                        row(
                                "report-1",
                                Map.of(
                                        "status",
                                        "published",
                                        "publishedBytes",
                                        20,
                                        "context",
                                        Map.of("taskId", "task-1", "runId", "run-1", "notes", SECRET),
                                        "html",
                                        SECRET,
                                        "summary",
                                        SECRET,
                                        "location",
                                        location("report-1", URL))),
                        row("report-2", Map.of("status", "published", "location", location("report-2", URL))),
                        row(
                                "report-3",
                                Map.of("status", "expired", "location", location("report-3", URL.replace("-1", "-3")))),
                        row(
                                "report-4",
                                Map.of(
                                        "status",
                                        "published",
                                        "location",
                                        location("report-4", URL.replace("-1", "-4") + "?secret=" + SECRET)))));
        final var chat = tools(reports);
        final var result = chat.call("bestie_reports", Map.of(), false);
        assertEquals(List.of(new BestieChatTools.Link("Open report report-1", URL)), result.links());
        assertEquals(
                Map.of(
                        "id",
                        "report-1",
                        "status",
                        "published",
                        "publishedBytes",
                        20L,
                        "taskId",
                        "task-1",
                        "runId",
                        "run-1"),
                ((List<?>) result.data().get("items")).getFirst());
        assertFalse(result.data().toString().contains(SECRET));
        assertFalse(result.data().toString().contains(URL));
        assertNull(result.proposal());
        assertTrue(reports.commands.isEmpty());
    }

    @Test
    void reportsListWithoutAFilterAndValidateExplicitFilters() {
        final var reports = new RecordingPort("reports", List.of(row("report-1", Map.of()), row("report-2", Map.of())));
        final var chat = tools(reports);
        final var listed = chat.call("bestie_reports", Map.of(), true);
        assertEquals(
                List.of(Map.of("id", "report-1"), Map.of("id", "report-2")),
                listed.data().get("items"));
        for (final var value : new String[] {null, "", " \t"}) {
            assertEquals(listed, chat.call("bestie_reports", singletonMap("reportId", value), true));
        }
        assertEquals(
                List.of(Map.of("id", "report-2")),
                chat.call("bestie_reports", Map.of("reportId", "report-2"), true)
                        .data()
                        .get("items"));
        for (final var invalid : List.<Map<String, Object>>of(
                Map.of("reportId", 1), Map.of("reportId", "../report-1"), Map.of("reportId", "", "extra", true))) {
            assertEquals(
                    "invalid-arguments",
                    chat.call("bestie_reports", invalid, true).data().get("status"));
        }
    }

    @Test
    void latestRunUsesTaskSelectionAndDoesNotReturnFailureText() {
        final var runs = new RecordingPort(
                "runs",
                List.of(row(
                        "run-1",
                        Map.of(
                                "taskId",
                                "task-1",
                                "status",
                                "succeeded",
                                "reason",
                                SECRET,
                                "failureExcerpt",
                                List.of(SECRET)))));
        final var chat = tools(runs);
        final var result = chat.call("bestie_latest_run", Map.of("taskId", "task-1"), false);
        assertEquals("task-1", runs.latestFor);
        assertEquals(0, runs.reads);
        assertEquals(
                List.of(Map.of("id", "run-1", "taskId", "task-1", "status", "succeeded")),
                result.data().get("items"));
        assertEquals(
                List.of(),
                chat.call("bestie_latest_run", Map.of("taskId", "task-2"), false)
                        .data()
                        .get("items"));
        assertEquals(
                "invalid-arguments",
                chat.call("bestie_run", Map.of("runId", "../run-1"), false)
                        .data()
                        .get("status"));
        assertEquals(
                "invalid-arguments",
                chat.call("bestie_run", Map.of("runId", "run-1", "owner", "other"), false)
                        .data()
                        .get("status"));
    }

    @Test
    void cancelRequiresAdminAndTheOriginalProposalAndOnlySubmitsOnce() {
        final var runs = new RecordingPort("runs", List.of(row("run-1", Map.of(), Action.CANCEL, Action.RESUME)));
        final var chat = tools(runs);
        final var args = Map.<String, Object>of("runId", "run-1");
        assertEquals(
                "forbidden",
                chat.call("bestie_propose_cancel", args, false).data().get("status"));
        assertEquals(0, runs.reads);
        final var result = chat.call("bestie_propose_cancel", args, true);
        assertEquals(Map.of("status", "confirmation-required"), result.data());
        assertTrue(runs.commands.isEmpty());
        final var proposal = result.proposal();
        assertNotNull(proposal);
        assertEquals("Invalid proposal.", tools(runs).confirm(proposal));
        assertTrue(chat.confirm(proposal, () -> false).contains("authorization"));
        assertTrue(runs.commands.isEmpty());
        runs.revision = "new-journal-revision";
        assertTrue(chat.confirm(proposal).contains("termination is not confirmed"));
        assertTrue(chat.confirm(proposal).contains("termination is not confirmed"));
        assertEquals(
                List.of(new Command(
                        "runs", Action.CANCEL, "run-1", "observation", "target-rev", proposal.id(), true, Map.of())),
                runs.commands);
        assertEquals(
                "unknown-tool",
                chat.call("bestie_propose_resume", args, true).data().get("status"));
        assertTrue(BestieChatTools.definitions(true).stream()
                .noneMatch(tool -> tool.function().name().equals("bestie_propose_run")));
        assertTrue(BestieChatTools.definitions(false).stream()
                .noneMatch(tool -> tool.function().name().startsWith("bestie_propose_")));
    }

    @Test
    void pauseAndAcknowledgmentAreRevisionBoundAndDoNotSendContent() {
        final var automations = new RecordingPort(
                "automations",
                List.of(row("auto-1", Map.of("enabled", true, "trigger", Map.of("secret", SECRET)), Action.SAVE)));
        final var chat = tools(automations);
        final var pause = chat.call("bestie_propose_pause", Map.of("automationId", "auto-1"), true)
                .proposal();
        assertTrue(chat.confirm(pause).contains("definition paused"));
        assertEquals(Map.of("pauseOnly", true), automations.commands.getFirst().input());
        final var inbox = new RecordingPort(
                "inbox",
                List.of(row(
                        "inbox-1",
                        Map.of(
                                "unread",
                                true,
                                "content",
                                Map.of("summary", SECRET, "runId", "run-1", "needsAttention", true)),
                        Action.ACKNOWLEDGE)));
        final var inboxChat = tools(inbox);
        assertFalse(inboxChat
                .call("bestie_inbox", Map.of(), false)
                .data()
                .toString()
                .contains(SECRET));
        final var acknowledgment = inboxChat
                .call("bestie_propose_acknowledge", Map.of("inboxId", "inbox-1"), true)
                .proposal();
        final var checks = new AtomicInteger();
        assertTrue(inboxChat
                .confirm(acknowledgment, () -> checks.getAndIncrement() == 0)
                .contains("authorization"));
        final var stale = inboxChat
                .call("bestie_propose_acknowledge", Map.of("inboxId", "inbox-1"), true)
                .proposal();
        inbox.revision = "changed";
        assertTrue(inboxChat.confirm(stale).contains("Nothing was submitted"));
        assertTrue(inbox.commands.isEmpty());
        final var current = inboxChat
                .call("bestie_propose_acknowledge", Map.of("inboxId", "inbox-1"), true)
                .proposal();
        assertEquals("Inbox item marked read.", inboxChat.confirm(current));
        assertEquals(Action.ACKNOWLEDGE, inbox.commands.getFirst().action());
        assertEquals("changed", inbox.commands.getFirst().expectedRevision());
    }

    private static Map<String, Object> location(final String id, final String url) {
        return Map.of("reportId", id, "viewerUrl", url, "servingStatus", "ready");
    }

    private static BestieChatTools tools(final RecordingPort port) {
        return new BestieChatTools(new BestieManagement(Map.of(port.page, port)), OWNER);
    }

    private static Row row(final String id, final Map<String, Object> fields, final Action... actions) {
        return new Row(id, "target-rev", SECRET, fields, List.of(actions));
    }

    private static final class RecordingPort implements BestieManagement.Port {
        private final String page;
        private final List<Row> rows;
        private final List<Command> commands = new ArrayList<>();
        private String revision = "observation";
        private int reads;
        private String latestFor;

        private RecordingPort(final String page, final List<Row> rows) {
            this.page = page;
            this.rows = rows;
        }

        @Override
        public CompletionStage<View> read(final Owner owner, final String target) {
            assertEquals(OWNER, owner);
            reads++;
            return view();
        }

        @Override
        public CompletionStage<View> latestRunForTask(final Owner owner, final String taskId) {
            assertEquals(OWNER, owner);
            latestFor = taskId;
            return view();
        }

        private CompletionStage<View> view() {
            return completedFuture(new View(page, revision, "available", SECRET, rows, List.of()));
        }

        @Override
        public CompletionStage<BestieManagement.Result> mutate(final Owner owner, final Command command) {
            assertEquals(OWNER, owner);
            commands.add(command);
            return completedFuture(new BestieManagement.Result(
                    command.action() == Action.CANCEL ? "recorded" : "applied", SECRET, Map.of("content", SECRET)));
        }
    }
}
