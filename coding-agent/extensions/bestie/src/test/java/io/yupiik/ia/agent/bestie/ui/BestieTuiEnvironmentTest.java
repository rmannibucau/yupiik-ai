/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieTuiEnvironmentTest {
    private static final String SET = "Set/edit field";
    private static final String DONE = "Done - review draft";

    @TempDir
    Path home;

    @Test
    void namesAreLazySortedDeduplicatedAndOnlyWholeReferencesAreStored() throws Exception {
        final var calls = new AtomicInteger();
        final var script = new Script(
                "Structured fields (model-free)",
                "Field restrictions",
                SET,
                "Field environment",
                SET,
                "Add named entry",
                "GH_TOKEN",
                SET,
                "${secrets.TOKEN}",
                DONE,
                DONE,
                DONE);
        final var result = edit(script, () -> {
            calls.incrementAndGet();
            return completedFuture(List.of("Z", "TOKEN", "TOKEN", "<secret-value>", "x.y"));
        });
        assertEquals(1, calls.get());
        assertEquals(List.of("Enter whole reference manually", "${secrets.TOKEN}", "${secrets.Z}"), script.suggestions);
        assertEquals(
                Map.of(
                        "definition",
                        Map.of("restrictions", Map.of("environment", Map.of("GH_TOKEN", "${secrets.TOKEN}")))),
                result.orElseThrow());
        assertTrue(script.steps.isEmpty());
        assertFalse(String.join("\n", script.output).contains("<secret-value>"));
    }

    @Test
    void ordinaryDraftNavigationNeverLoadsSecretMetadata() throws Exception {
        final var script = new Script("Structured fields (model-free)", DONE);
        assertEquals(
                Map.of("definition", Map.of()),
                edit(script, () -> {
                            fail("Navigation must not load secret metadata");
                            return completedFuture(List.of());
                        })
                        .orElseThrow());
    }

    @Test
    void unavailableCatalogAllowsManualWholeReferenceButNeverLiteralValues() throws Exception {
        for (final var text : List.of("${secrets.NOT_LISTED}", "literal-password", "prefix-${secrets.TOKEN}")) {
            final var script = new Script(
                    "Structured fields (model-free)",
                    "Field restrictions",
                    SET,
                    "Field environment",
                    SET,
                    "Add named entry",
                    "GH_TOKEN",
                    SET,
                    "Enter whole reference manually",
                    text,
                    DONE,
                    DONE,
                    DONE);
            final Supplier<CompletionStage<List<String>>> unavailable =
                    () -> CompletableFuture.failedFuture(new IllegalStateException("Unavailable"));
            if (text.startsWith("${")) {
                assertEquals(
                        Map.of("definition", Map.of("restrictions", Map.of("environment", Map.of("GH_TOKEN", text)))),
                        edit(script, unavailable).orElseThrow());
            } else {
                assertThrows(CompletionException.class, () -> edit(script, unavailable));
            }
        }
    }

    @Test
    void cancellingReferenceSelectionDiscardsTheDraft() throws Exception {
        final var script = new Script(
                "Structured fields (model-free)",
                "Field restrictions",
                SET,
                "Field environment",
                SET,
                "Add named entry",
                "GH_TOKEN",
                SET,
                "<cancel>");
        assertTrue(edit(script, () -> completedFuture(List.of("TOKEN"))).isEmpty());
        assertTrue(script.steps.isEmpty());
    }

    @Test
    void environmentNamesUseTheirOwnGrammarBeforeCatalogLookup() throws Exception {
        final var calls = new AtomicInteger();
        for (final var name : List.of("_TOKEN", "1TOKEN", "bad.name", "bad-name")) {
            final var script = new Script(
                    "Structured fields (model-free)",
                    "Field restrictions",
                    SET,
                    "Field environment",
                    SET,
                    "Add named entry",
                    name,
                    SET,
                    "${secrets.TOKEN}",
                    DONE,
                    DONE,
                    DONE);
            final Supplier<CompletionStage<List<String>>> names = () -> {
                calls.incrementAndGet();
                return completedFuture(List.of("TOKEN"));
            };
            if ("_TOKEN".equals(name)) {
                assertEquals(
                        Map.of(
                                "definition",
                                Map.of("restrictions", Map.of("environment", Map.of(name, "${secrets.TOKEN}")))),
                        edit(script, names).orElseThrow());
            } else {
                assertThrows(CompletionException.class, () -> edit(script, names));
            }
        }
        assertEquals(1, calls.get(), "Invalid destinations must fail before loading names");
    }

    @Test
    void contributionFetchesOnlyAuthenticatedNamesAndCancellationNeverMutates() throws Exception {
        final var authentications = new AtomicInteger();
        final var reads = new AtomicInteger();
        final var script = new Script(
                "Save task by identity [changes/deletes data]",
                "task",
                "Structured fields (model-free)",
                "Field restrictions",
                SET,
                "Field environment",
                SET,
                "Add named entry",
                "GH_TOKEN",
                SET,
                "${secrets.TOKEN}",
                DONE,
                DONE,
                DONE,
                "Cancel - no changes");
        try (final var support = new UiTestSupport(home)) {
            final BestieManagement.Port tasks = new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner owner, final String target) {
                    assertEquals("owner", owner.id());
                    return completedFuture(new BestieManagement.View(
                            "tasks", "r1", "available", "", List.of(), List.of(BestieManagement.Action.SAVE)));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner owner, final BestieManagement.Command command) {
                    throw new AssertionError("Cancelled draft cannot mutate");
                }
            };
            final BestieManagement.Port secrets = new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner owner, final String target) {
                    assertEquals("owner", owner.id());
                    assertEquals("names", target, "Completion must not request the preview catalog");
                    reads.incrementAndGet();
                    return completedFuture(new BestieManagement.View(
                            "secrets",
                            "v1",
                            "available",
                            "",
                            List.of(new BestieManagement.Row("TOKEN", "s1", "TOKEN", Map.of(), List.of())),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner owner, final BestieManagement.Command command) {
                    throw new AssertionError("Suggestions cannot unlock or write");
                }
            };
            final var management = new BestieManagement(Map.of("tasks", tasks, "secrets", secrets));
            final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                        if (method.getName().equals("transcript")) {
                            script.output.add((String) args[0]);
                        }
                        return null;
                    });
            new BestieTuiContribution(
                            management,
                            () -> {
                                authentications.incrementAndGet();
                                return new BestieManagement.Owner("owner");
                            },
                            Runnable::run,
                            support.mapper(),
                            (delay, callback) -> fail("Editor must not start polling"))
                    .pages().stream()
                            .filter(page -> page.id().equals("tasks"))
                            .findFirst()
                            .orElseThrow()
                            .action()
                            .open(new ShellEnv(frontend, script, null, null))
                            .toCompletableFuture()
                            .join();
            assertEquals(2, authentications.get());
            assertEquals(1, reads.get());
            assertEquals(List.of("Enter whole reference manually", "${secrets.TOKEN}"), script.suggestions);
            assertTrue(script.steps.isEmpty());
        }
    }

    private Optional<Map<String, Object>> edit(final Script script, final Supplier<CompletionStage<List<String>>> names)
            throws Exception {
        try (final var support = new UiTestSupport(home)) {
            final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                        if (method.getName().equals("transcript")) {
                            script.output.add((String) args[0]);
                        }
                        return null;
                    });
            return new BestieTuiEditor(support.mapper())
                    .edit(new ShellEnv(frontend, script, null, null), "tasks", Map.of(), names)
                    .toCompletableFuture()
                    .join();
        }
    }

    private static final class Script implements ShellIO {
        private final ArrayDeque<String> steps;
        private final List<String> output = new ArrayList<>();
        private List<String> suggestions = List.of();

        private Script(final String... steps) {
            this.steps = new ArrayDeque<>(Arrays.asList(steps));
        }

        private Optional<String> next() {
            final var next = steps.removeFirst();
            return "<cancel>".equals(next) ? Optional.empty() : Optional.of(next);
        }

        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            return completedFuture(next());
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> choices) {
            if (title.contains("names only")) {
                suggestions = List.copyOf(choices);
            }
            final var next = next().map(value -> choices.stream()
                    .filter(choice -> choice.equals(value) || choice.startsWith(value + " - "))
                    .findFirst()
                    .orElse(value));
            next.ifPresent(value -> assertTrue(choices.contains(value), () -> title + ": " + choices));
            return completedFuture(next);
        }

        @Override
        public CompletionStage<Boolean> confirm(final String prompt) {
            throw new AssertionError("Draft editor must not admit writes");
        }

        @Override
        public ApprovalGate approvalGate() {
            return null;
        }

        @Override
        public FeedbackGate feedbackGate() {
            return null;
        }
    }
}
