/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.runtime;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.question.Question;
import io.yupiik.ia.agent.core.question.UserFeedbackService;
import io.yupiik.ia.agent.core.sandbox.DisabledSandbox;
import io.yupiik.ia.agent.core.tools.ToolCategory;
import io.yupiik.ia.agent.core.tools.ToolContext;
import io.yupiik.ia.agent.testing.TestJsonMappers;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTaskToolTest {
    @TempDir
    private Path directory;

    private JsonMapper mapper;
    private final UserFeedbackService feedback = new UserFeedbackService();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean callCancelled = new AtomicBoolean();
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicInteger authentications = new AtomicInteger();
    private final List<Question> questions = new ArrayList<>();
    private final RecordingPort port = new RecordingPort();
    private BestieTaskTool tool;

    @BeforeEach
    void setUp() {
        mapper = TestJsonMappers.forModels(key -> Optional.empty(), Object.class);
        final var management =
                new BestieManagement(Map.of("tasks", port, "runs", port, "inbox", port, "reports", port));
        tool = new BestieTaskTool(mapper, () -> management, () -> {
            authentications.incrementAndGet();
            if (revoked.get()) {
                throw new SecurityException("private authentication details");
            }
            return new BestieManagement.Owner("owner");
        });
        feedback.setGate(batch -> {
            questions.addAll(batch);
            return Map.of(batch.getFirst().id(), "Confirm");
        });
    }

    @AfterEach
    void close() {
        mapper.close();
    }

    @Test
    void metadataAndReadOnlyProjectionsNeverAskOrMutate() {
        assertEquals("bestie_tasks", tool.name());
        assertEquals(ToolCategory.AGENT, tool.category());
        assertFalse(tool.readonly());
        assertTrue(tool.description(directory).contains("workspace:{path}"));
        assertTrue(tool.description(directory).contains("\"type\":\"string\",\"stringValue\":\"tests\""));
        assertTrue(tool.description(directory).contains("JSON strings"));
        final var properties = (Map<?, ?>) tool.schema().get("properties");
        assertEquals(List.of("read", "save", "run", "cancel"), ((Map<?, ?>) properties.get("operation")).get("enum"));
        assertFalse(properties.containsKey("consent"));
        for (final var page : List.of("tasks", "runs", "inbox", "reports")) {
            port.page = page;
            final var result = tool.execute(Map.of("operation", "read", "page", page), context(null));
            assertTrue(result.success());
            assertEquals(mapper.toString(port.view().json()), result.output());
        }
        assertEquals(4, port.reads);
        assertTrue(port.commands.isEmpty());
        assertTrue(questions.isEmpty());
    }

    @Test
    void saveConfirmationBindsExactCommandAndAuthenticatedOwner() {
        final var result = tool.execute(write("save", "tasks"), context(null));
        assertTrue(result.success());
        assertEquals(mapper.toString(port.result.json()), result.output());
        assertEquals(2, authentications.get());
        assertEquals(List.of(new BestieManagement.Owner("owner")), port.owners);
        final var command = port.commands.getFirst();
        assertEquals(BestieManagement.Action.SAVE, command.action());
        assertEquals("task1", command.target());
        assertEquals("observation-7", command.expectedRevision());
        assertEquals("definition-3", command.targetRevision());
        assertEquals("request-9", command.requestId());
        assertEquals(Map.of("title", "original", "nested", Map.of("values", List.of("a", "b"))), command.input());
        assertTrue(command.consent());
        assertEquals(1, questions.size());
        final var question = questions.getFirst();
        assertEquals(List.of("Confirm", "Cancel"), question.options());
        assertFalse(question.multiple());
        assertTrue(question.prompt().contains("owner owner"));
        final var shown = mapper.fromString(
                Object.class, question.prompt().substring(question.prompt().indexOf('\n') + 1));
        assertEquals(
                Map.of(
                        "page",
                        "tasks",
                        "action",
                        "SAVE",
                        "target",
                        "task1",
                        "expected_revision",
                        "observation-7",
                        "target_revision",
                        "definition-3",
                        "request_id",
                        "request-9",
                        "consent",
                        true,
                        "input",
                        command.input()),
                shown);
    }

    @Test
    void cancellationMissingGateAndNonExactAnswersNeverMutate() {
        final var rejected = new ArrayList<Object>();
        rejected.add(null);
        rejected.add("Cancel");
        rejected.add("confirm");
        rejected.add("Confirm ");
        rejected.add(List.of("Confirm"));
        rejected.add(Boolean.TRUE);
        for (final var answer : rejected) {
            feedback.setGate(batch -> {
                final var answers = new HashMap<String, Object>();
                answers.put(batch.getFirst().id(), answer);
                return answers;
            });
            assertTrue(
                    tool.execute(write("save", "tasks"), context(null)).output().contains("\"cancelled\":true"));
        }
        feedback.setGate(batch -> Map.of("other-question", "Confirm"));
        assertTrue(tool.execute(write("save", "tasks"), context(null)).output().contains("\"cancelled\":true"));
        feedback.setGate(null);
        assertTrue(tool.execute(write("save", "tasks"), context(null)).output().contains("\"cancelled\":true"));
        assertTrue(port.commands.isEmpty());
    }

    @Test
    void runNeedsSeparateSpendingAndBackgroundAdmissionConfirmation() {
        assertTrue(tool.execute(write("save", "tasks"), context(null)).success());
        feedback.setGate(batch -> {
            questions.addAll(batch);
            return Map.of(questions.getFirst().id(), "Confirm");
        });
        assertTrue(tool.execute(write("run", "tasks"), context(null)).output().contains("\"cancelled\":true"));
        assertNotEquals(questions.get(0).id(), questions.get(1).id());
        final var prompt = questions.get(1).prompt();
        assertTrue(prompt.contains("RUN may spend money"));
        assertTrue(prompt.contains("background work"));
        assertTrue(prompt.contains("background runtime admission"));
        assertTrue(prompt.contains("\"action\":\"RUN\""));
        assertEquals(1, port.commands.size());
        feedback.setGate(batch -> Map.of(batch.getFirst().id(), "Confirm"));
        assertTrue(tool.execute(write("run", "tasks"), context(null)).success());
        assertEquals(BestieManagement.Action.RUN, port.commands.getLast().action());
    }

    @Test
    void runCancellationIsAlsoConfirmed() {
        port.page = "runs";
        assertTrue(tool.execute(write("cancel", "runs"), context(null)).success());
        assertEquals(BestieManagement.Action.CANCEL, port.commands.getFirst().action());
        assertEquals(1, questions.size());
    }

    @Test
    void cancellationBeforeAndDuringQuestionAndRevocationPreventDispatch() {
        cancelled.set(true);
        tool.execute(write("save", "tasks"), context(null));
        assertTrue(questions.isEmpty());
        cancelled.set(false);
        feedback.setGate(batch -> {
            cancelled.set(true);
            return Map.of(batch.getFirst().id(), "Confirm");
        });
        tool.execute(write("save", "tasks"), context(null));
        cancelled.set(false);
        feedback.setGate(batch -> {
            callCancelled.set(true);
            return Map.of(batch.getFirst().id(), "Confirm");
        });
        tool.execute(write("save", "tasks"), context(null));
        callCancelled.set(false);
        feedback.setGate(batch -> {
            revoked.set(true);
            return Map.of(batch.getFirst().id(), "Confirm");
        });
        final var result = tool.execute(write("save", "tasks"), context(null));
        assertTrue(result.error());
        assertFalse(result.output().contains("private authentication details"));
        assertTrue(port.commands.isEmpty());
    }

    @Test
    void changedOwnerAfterQuestionCannotReceiveOriginalConsent() {
        final var calls = new AtomicInteger();
        final var management = new BestieManagement(Map.of("tasks", port));
        final var changingOwner = new BestieTaskTool(
                mapper,
                () -> management,
                () -> new BestieManagement.Owner(calls.incrementAndGet() == 1 ? "owner" : "other"));
        assertTrue(changingOwner.execute(write("save", "tasks"), context(null)).error());
        assertTrue(port.commands.isEmpty());
    }

    @Test
    void unsupportedPagesActionsAliasesAndChildrenAreDenied() {
        for (final var args : List.of(
                write("save", "settings"),
                write("save", "runs"),
                write("cancel", "tasks"),
                write("run", "reports"),
                write("delete", "tasks"),
                write("SAVE", "tasks"),
                Map.<String, Object>of("operation", "read", "page", "secrets"),
                Map.<String, Object>of("action", "save", "page", "tasks"))) {
            assertTrue(tool.execute(args, context(null)).error());
        }
        for (final var alias : List.of("consent", "owner", "action")) {
            final var args = write("save", "tasks");
            args.put(alias, "Confirm");
            assertTrue(tool.execute(args, context(null)).error());
        }
        assertTrue(tool.execute(write("save", "tasks"), context("child")).error());
        assertTrue(tool.execute(Map.of("operation", "read", "page", "tasks"), context("child"))
                .error());
        assertTrue(questions.isEmpty());
        assertTrue(port.commands.isEmpty());
        assertEquals(0, port.reads);
    }

    @Test
    void invalidRequiredFieldsAndStrictJsonAreRejectedBeforePrompt() {
        for (final var field : List.of("target", "expected_revision", "target_revision", "request_id", "input")) {
            final var args = write("save", "tasks");
            args.remove(field);
            assertTrue(tool.execute(args, context(null)).error());
        }
        for (final var invalid : List.of("[]", "{\"a\":null}", "{\"a\":1,\"a\":2}", "not json")) {
            final var args = write("save", "tasks");
            args.put("input", invalid);
            assertTrue(tool.execute(args, context(null)).error());
        }
        assertTrue(questions.isEmpty());
        assertTrue(port.commands.isEmpty());
    }

    @Test
    void feedbackCannotChangeFrozenArgumentsOrNestedInput() {
        final var args = write("save", "tasks");
        feedback.setGate(batch -> {
            questions.addAll(batch);
            args.put("input", "{\"title\":\"changed\"}");
            args.put("target", "different");
            args.put("target_revision", "new-revision");
            args.put("expected_revision", "new-observation");
            args.put("request_id", "new-request");
            args.put("operation", "run");
            return Map.of(batch.getFirst().id(), "Confirm");
        });
        assertTrue(tool.execute(args, context(null)).success());
        final var command = port.commands.getFirst();
        assertEquals("original", command.input().get("title"));
        assertEquals("task1", command.target());
        assertEquals("definition-3", command.targetRevision());
        assertEquals("observation-7", command.expectedRevision());
        assertEquals("request-9", command.requestId());
        assertEquals(BestieManagement.Action.SAVE, command.action());
        assertThrows(UnsupportedOperationException.class, () -> command.input().put("title", "changed"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> ((Map<?, ?>) command.input().get("nested")).clear());
    }

    @Test
    void failedOrTimedOutMutationIsNeverRetriedAndHidesExceptionDetails() {
        port.completion = CompletableFuture.failedFuture(new IllegalStateException("private backend details"));
        final var failure = tool.execute(write("save", "tasks"), context(null));
        assertTrue(failure.error());
        assertFalse(failure.output().contains("private backend details"));
        final var timeout = new ImmediateTimeout();
        port.completion = timeout;
        final var result = tool.execute(write("save", "tasks"), context(null));
        assertTrue(result.error());
        assertEquals(failure.output(), result.output());
        assertTrue(result.output().contains("requestId"));
        assertTrue(result.output().contains("inspect the receipt"));
        assertEquals(2, port.commands.size());
        assertEquals(30, timeout.seconds);
    }

    @Test
    void interruptionRestoresFlagAndNeverRetries() {
        port.completion = new CompletableFuture<>() {
            @Override
            public BestieManagement.Result get(final long timeout, final TimeUnit unit) throws InterruptedException {
                throw new InterruptedException("private interruption details");
            }
        };
        try {
            final var result = tool.execute(write("save", "tasks"), context(null));
            assertTrue(result.error());
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(result.output().contains("private interruption details"));
            assertEquals(1, port.commands.size());
        } finally {
            Thread.interrupted();
        }
    }

    private Map<String, Object> write(final String operation, final String page) {
        return new HashMap<>(Map.of(
                "operation",
                operation,
                "page",
                page,
                "target",
                "task1",
                "expected_revision",
                "observation-7",
                "target_revision",
                "definition-3",
                "request_id",
                "request-9",
                "input",
                "{\"title\":\"original\",\"nested\":{\"values\":[\"a\",\"b\"]}}"));
    }

    private ToolContext context(final String child) {
        return new ToolContext(
                "session",
                child,
                child,
                null,
                feedback,
                null,
                null,
                null,
                null,
                cancelled::get,
                null,
                callCancelled::get,
                directory,
                new DisabledSandbox(directory));
    }

    private static final class ImmediateTimeout extends CompletableFuture<BestieManagement.Result> {
        private long seconds;

        @Override
        public BestieManagement.Result get(final long timeout, final TimeUnit unit) throws TimeoutException {
            seconds = unit.toSeconds(timeout);
            throw new TimeoutException("private timeout details");
        }
    }

    private static final class RecordingPort implements BestieManagement.Port {
        private String page = "tasks";
        private int reads;
        private final List<BestieManagement.Command> commands = new ArrayList<>();
        private final List<BestieManagement.Owner> owners = new ArrayList<>();
        private final BestieManagement.Result result = new BestieManagement.Result("saved", "Receipt", Map.of());
        private CompletionStage<BestieManagement.Result> completion = CompletableFuture.completedFuture(result);

        private BestieManagement.View view() {
            return new BestieManagement.View(page, "observation-7", "ready", "Projection", List.of(), List.of());
        }

        @Override
        public CompletionStage<BestieManagement.View> read(final BestieManagement.Owner owner, final String target) {
            reads++;
            return CompletableFuture.completedFuture(view());
        }

        @Override
        public CompletionStage<BestieManagement.Result> mutate(
                final BestieManagement.Owner owner, final BestieManagement.Command command) {
            owners.add(owner);
            commands.add(command);
            return completion;
        }
    }
}
