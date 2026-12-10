/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTuiActionsTest {
    @TempDir
    Path directory;

    private ArtifactTestSupport support;
    private JsonMapper mapper;

    @BeforeEach
    void setUp() {
        support = new ArtifactTestSupport(directory);
        mapper = support.mapper();
    }

    @AfterEach
    void tearDown() {
        support.close();
    }

    @Test
    void explicitTypedRunPreservesBothRevisionsAndDisplaysDurableDuplicateReceiptAsText() {
        final var commands = new ArrayList<BestieManagement.Command>();
        final var authorizations = new AtomicInteger();
        final var selected = new CompletableFuture<Optional<String>>();
        final var options = new AtomicReference<List<String>>();
        final var transcript = new AtomicReference<String>();
        final var io = io(selected, options, true);
        final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transcript")) {
                        transcript.set((String) args[0]);
                    }
                    return null;
                });
        final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return completedFuture(view());
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                assertEquals("owner", owner.id());
                commands.add(command);
                return completedFuture(new BestieManagement.Result(
                        "duplicate",
                        "Existing receipt, not a new dispatch",
                        Map.of("runId", "run1", "note", "<script>")));
            }
        }));
        final var contribution = new BestieTuiContribution(
                management,
                () -> {
                    authorizations.incrementAndGet();
                    return new BestieManagement.Owner("owner");
                },
                Runnable::run,
                mapper,
                (delay, action) -> fail("No live pane was selected"));
        assertEquals(0, authorizations.get());
        contribution.pages();
        assertEquals(0, authorizations.get());
        final var result = contribution
                .pages()
                .getFirst()
                .action()
                .open(new ShellEnv(frontend, io, null, null))
                .toCompletableFuture();
        assertEquals(0, commands.size());
        assertNotNull(transcript.get());
        selected.complete(Optional.of(options.get().getFirst()));
        final var command = commands.getFirst();
        assertEquals("config7", command.expectedRevision());
        assertEquals("definition3", command.targetRevision());
        assertEquals("task", command.target());
        assertEquals(
                Map.of("values", Map.of("flag", Map.of("type", "boolean", "booleanValue", true))), command.input());
        assertTrue(command.consent());
        assertEquals(2, authorizations.get());
        final var message =
                assertInstanceOf(ShellOutcome.Status.class, result.join()).message();
        assertTrue(message.contains("duplicate"));
        assertTrue(message.contains("run1"));
        assertTrue(message.contains(command.requestId()));
        assertFalse(message.contains("<script>"));
    }

    @Test
    void staleOrDeniedCommandFailsWithoutRetryOrSecondIdentity() {
        for (final var failure :
                List.of(new IllegalStateException("stale-revision"), new SecurityException("denied"))) {
            final var commands = new ArrayList<BestieManagement.Command>();
            final var selected = new CompletableFuture<Optional<String>>();
            final var options = new AtomicReference<List<String>>();
            final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner owner, final String target) {
                    return completedFuture(view());
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner owner, final BestieManagement.Command command) {
                    commands.add(command);
                    return CompletableFuture.failedFuture(failure);
                }
            }));
            final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> null);
            final var contribution = new BestieTuiContribution(
                    management,
                    () -> new BestieManagement.Owner("owner"),
                    Runnable::run,
                    mapper,
                    (delay, action) -> fail("No live pane was selected"));
            final var result = contribution
                    .pages()
                    .getFirst()
                    .action()
                    .open(new ShellEnv(frontend, io(selected, options, true), null, null))
                    .toCompletableFuture();
            selected.complete(Optional.of(options.get().getFirst()));
            assertTrue(assertInstanceOf(ShellOutcome.Error.class, result.join())
                    .message()
                    .contains("nothing was automatically retried"));
            assertEquals(1, commands.size());
            assertTrue(assertInstanceOf(ShellOutcome.Error.class, result.join())
                    .message()
                    .contains(commands.getFirst().requestId()));
        }
    }

    @Test
    void decliningConsentNeverAuthenticatesAMutationOrStartsWork() {
        final var selected = new CompletableFuture<Optional<String>>();
        final var options = new AtomicReference<List<String>>();
        final var authorizations = new AtomicInteger();
        final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return completedFuture(view());
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                fail("Declining consent must not mutate");
                return null;
            }
        }));
        final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> null);
        final var contribution = new BestieTuiContribution(
                management,
                () -> {
                    authorizations.incrementAndGet();
                    return new BestieManagement.Owner("owner");
                },
                Runnable::run,
                mapper,
                (delay, action) -> fail("No live pane was selected"));
        final var result = contribution
                .pages()
                .getFirst()
                .action()
                .open(new ShellEnv(frontend, io(selected, options, false), null, null))
                .toCompletableFuture();
        selected.complete(Optional.of(options.get().getFirst()));
        assertEquals(ShellOutcome.none(), result.join());
        assertEquals(1, authorizations.get());
    }

    private BestieManagement.View view() {
        return new BestieManagement.View(
                "tasks",
                "config7",
                "available",
                "Read only until explicit action",
                List.of(new BestieManagement.Row(
                        "task", "definition3", "Task", Map.of(), List.of(BestieManagement.Action.RUN))),
                List.of());
    }

    private ShellIO io(
            final CompletableFuture<Optional<String>> selected,
            final AtomicReference<List<String>> options,
            final boolean consent) {
        return new ShellIO() {
            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                return completedFuture(
                        Optional.of("{\"values\":{\"flag\":{\"type\":\"boolean\",\"booleanValue\":true}}}"));
            }

            @Override
            public CompletionStage<Boolean> confirm(final String question) {
                return completedFuture(consent);
            }

            @Override
            public CompletionStage<Optional<String>> pick(final String title, final List<String> choices) {
                options.set(choices);
                return selected;
            }

            @Override
            public ApprovalGate approvalGate() {
                return null;
            }

            @Override
            public FeedbackGate feedbackGate() {
                return null;
            }
        };
    }
}
