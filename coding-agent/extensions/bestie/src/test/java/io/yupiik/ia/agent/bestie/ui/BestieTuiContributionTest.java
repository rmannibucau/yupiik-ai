/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.bestie.observability.BestieEvents;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.secrets.Pkcs12Vault;
import io.yupiik.ia.agent.bestie.secrets.VaultUnlock;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import io.yupiik.ia.agent.core.shell.ShellOutcome;
import io.yupiik.ia.agent.tui.TuiUiContribution.ManagementFrontend;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BestieTuiContributionTest {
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void searchesRetainedRunsAndShowsTheCopyableCorrelation(final boolean logField) {
        final var correlation = BestieEvents.id("older-run");
        final var reads = new ArrayList<String>();
        final var port = new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                reads.add(target);
                return CompletableFuture.completedFuture(
                        new BestieManagement.View("runs", "2", "last-recorded", "Recorded only", List.of(), List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.View> runsByLogCorrelation(
                    final BestieManagement.Owner owner, final String id) {
                reads.add(id);
                return CompletableFuture.completedFuture(new BestieManagement.View(
                        "runs",
                        "2",
                        "last-recorded",
                        "Recorded only",
                        List.of(new BestieManagement.Row(
                                "older-run", "1", "Older run", Map.of("logCorrelationId", correlation), List.of())),
                        List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                return fail("Log correlation lookup cannot mutate a run");
            }
        };
        final var rendered = new AtomicReference<String>();
        final var frontend = (ManagementFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ManagementFrontend.class}, (proxy, method, args) -> {
                    assertEquals("management", method.getName());
                    rendered.set((String) args[0]);
                    return null;
                });
        final var input = new SecretsInput(false);
        final var contribution = new BestieTuiContribution(
                new BestieManagement(Map.of("runs", port)),
                () -> new BestieManagement.Owner("owner"),
                Runnable::run,
                mapper,
                (delay, action) -> fail());
        final var result = contribution.pages().stream()
                .filter(page -> page.id().equals("runs"))
                .findFirst()
                .orElseThrow()
                .action()
                .open(new ShellEnv(frontend, input, null, null))
                .toCompletableFuture();
        input.line.complete(Optional.of(""));
        input.choose("Search Runs");
        assertTrue(rendered.get().contains("to search all retained runs"));
        input.line.complete(Optional.of(" " + (logField ? "run=" : "") + correlation + " "));
        assertEquals(List.of("", correlation), reads);
        assertTrue(rendered.get().contains("## Older run"));
        assertTrue(rendered.get().contains("Log correlation ID:\n\n```text\n" + correlation + "\n```"));
        input.line.complete(Optional.of(""));
        input.choose("Inspect run older-run");
        assertEquals(List.of("", correlation, "older-run"), reads);
        input.line.complete(Optional.empty());
        result.join();
    }

    @ParameterizedTest
    @ValueSource(strings = {"runs", "automations"})
    void nativePaneShowsSummaryAndKeepsExactObservationOptIn(final String pageId) {
        final var automation = pageId.equals("automations");
        final var view = new BestieManagement.View(
                pageId,
                "1",
                "partial",
                "Recorded only",
                List.of(new BestieManagement.Row(
                        "run1",
                        "1",
                        "Run one",
                        automation
                                ? Map.of(
                                        "enabled",
                                        true,
                                        "extendedObservation",
                                        "exact-only",
                                        "triggerDetails",
                                        Map.of(
                                                "type",
                                                "interval",
                                                "interval",
                                                "PT1H",
                                                "anchor",
                                                "2026-12-01T10:00:00Z"),
                                        "scheduleForecast",
                                        Map.of("status", "calculated", "nextInstant", "2026-12-01T12:00:00Z"),
                                        "scheduleObservation",
                                        Map.of("pendingOccurrence", "pending-id"))
                                : Map.of(
                                        "status", "waiting",
                                        "extendedObservation", "exact-only",
                                        "pendingRetention",
                                                Map.of(
                                                        "trigger",
                                                        "task-deletion",
                                                        "holds",
                                                        List.of("claims-held", "terminal-transition-required"))),
                        List.of())),
                List.of());
        final var port = new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner caller, final String target) {
                return CompletableFuture.completedFuture(view);
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner caller, final BestieManagement.Command command) {
                return fail("Reading the exact observation cannot mutate a run");
            }
        };
        final var rendered = new AtomicReference<String>();
        final var frontend = (ManagementFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ManagementFrontend.class}, (proxy, method, args) -> {
                    assertEquals("management", method.getName());
                    rendered.set((String) args[0]);
                    return null;
                });
        final var input = new SecretsInput(false);
        final var contribution = new BestieTuiContribution(
                new BestieManagement(Map.of(pageId, port)),
                () -> new BestieManagement.Owner("owner"),
                Runnable::run,
                mapper,
                (delay, action) -> fail());
        final var env = new ShellEnv(frontend, input, null, null);
        final var result = contribution.pages().stream()
                .filter(page -> page.id().equals(pageId))
                .findFirst()
                .orElseThrow()
                .action()
                .open(env)
                .toCompletableFuture();
        if (automation) {
            assertTrue(rendered.get().contains("Trigger: interval every PT1H"));
            assertTrue(rendered.get()
                    .contains("Next scheduled occurrence: " + BestieTuiContribution.escape("2026-12-01T12:00:00Z")));
            assertTrue(rendered.get().contains("Recorded pending occurrence: pending-id"));
        } else {
            assertTrue(rendered.get().contains("status: waiting"));
            assertTrue(rendered.get().contains("Pending retention: task deletion queued a retention check"));
            assertTrue(rendered.get().contains("Run claims still held"));
            assertTrue(rendered.get().contains("Verified terminal transition required"));
        }
        assertFalse(rendered.get().contains("exact-only"));
        input.line.complete(Optional.of(""));
        input.choose("Show exact management observation");
        assertTrue(rendered.get().contains("exact-only"));
        if (automation) {
            assertTrue(rendered.get().contains("Trigger: interval every PT1H"));
        }
        input.line.complete(Optional.of(""));
        assertFalse(rendered.get().contains("exact-only"));
        input.line.complete(Optional.empty());
        assertEquals(ShellOutcome.none(), result.getNow(null));
        assertNull(rendered.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unlockOffersSaveAndCancellingDoesNotCreateAnEntry(final boolean nativeForm) throws Exception {
        final var home = Files.createDirectory(
                directory.resolve("vault"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        final var owner = new BestieManagement.Owner("owner");
        final var pane = new AtomicReference<String>();
        final var frontend = (ManagementFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ManagementFrontend.class}, (proxy, method, args) -> {
                    assertEquals("management", method.getName());
                    pane.set((String) args[0]);
                    return null;
                });
        final var input = new SecretsInput(nativeForm);
        final var scheduled = new ArrayDeque<Runnable>();
        final var password = "disposable-password".toCharArray();
        try (final var prompts = new BestieVaultPrompts();
                final var vault = new Pkcs12Vault(
                        home, VaultUnlock.interactive(prompts), new VaultUnlock.Policy(true), () -> {})) {
            final var page = BestieSecretsPage.standalone(
                    owner,
                    () -> vault,
                    prompts,
                    Runnable::run,
                    ignored -> fail("Cancelled value must not reach secret registration"));
            final var contribution = new BestieTuiContribution(
                    new BestieManagement(Map.of("secrets", page)),
                    () -> owner,
                    Runnable::run,
                    mapper,
                    (delay, action) -> scheduled.add(action));
            final var open = contribution.pages().stream()
                    .filter(candidate -> candidate.id().equals("secrets"))
                    .findFirst()
                    .orElseThrow()
                    .action();
            final var env = new ShellEnv(frontend, input, null, null);
            final var cancelledUnlock = open.open(env).toCompletableFuture();
            input.line.complete(Optional.of(""));
            input.choose("Unlock vault");
            input.choose("Confirm UNLOCK");
            input.hidden.complete(Optional.empty());
            assertInstanceOf(ShellOutcome.Status.class, cancelledUnlock.getNow(null));
            assertFalse(vault.isUnlocked());
            assertNull(input.picker);
            assertTrue(scheduled.isEmpty());

            final var flow = open.open(env).toCompletableFuture();
            assertTrue(pane.get().contains("Vault locked"));
            input.line.complete(Optional.of(""));
            input.choose("Unlock vault");
            input.choose("Confirm UNLOCK");
            input.hidden.complete(Optional.of(password));
            assertArrayEquals(new char[password.length], password);
            scheduled.removeFirst().run();
            assertTrue(vault.isUnlocked());
            if (nativeForm) {
                assertNull(input.picker, "Unlock stays on the observation, not another picker");
                assertTrue(pane.get().contains("Choose Add secret"));
                input.line.complete(Optional.of(""));
                input.choose("Add secret");
                assertEquals("Add secret", input.form.submitLabel());
                input.draft.complete(Optional.empty());
                assertTrue(pane.get().contains("Choose Add secret"));
                assertFalse(flow.isDone());
                input.line.complete(Optional.empty());
                assertEquals(ShellOutcome.none(), flow.getNow(null));
            } else {
                assertNotNull(input.picker, "Legacy unlock opens the action picker");
                assertTrue(input.title.contains("Vault unlocked"));
                input.choose("Add secret");
                assertTrue(pane.get().contains("New secret name"));
                input.line.complete(Optional.of("CANCELLED_ENTRY"));
                input.choose("Confirm SAVE " + BestieTuiContribution.escape("CANCELLED_ENTRY"));
                assertTrue(pane.get().contains("Secrets / Add secret"));
                assertTrue(pane.get().contains("Value: hidden input"));
                input.hidden.complete(Optional.empty());
                assertTrue(assertInstanceOf(ShellOutcome.Status.class, flow.getNow(null))
                        .message()
                        .contains("No value was saved"));
            }
            assertNull(pane.get());
            assertTrue(scheduled.isEmpty());
            assertTrue(page.read(owner, "names")
                    .toCompletableFuture()
                    .join()
                    .rows()
                    .isEmpty());
            assertFalse(Files.exists(home.resolve("vault.p12")));
        }
    }

    private static final class SecretsInput implements ShellIO {
        private final boolean nativeForm;
        private SecretForm form;
        private CompletableFuture<Optional<SecretDraft>> draft;
        private CompletableFuture<Optional<String>> line;
        private CompletableFuture<Optional<String>> picker;
        private CompletableFuture<Optional<char[]>> hidden;
        private List<String> choices;
        private String title;

        private SecretsInput(final boolean nativeForm) {
            this.nativeForm = nativeForm;
        }

        @Override
        public boolean secretFormAvailable() {
            return nativeForm;
        }

        @Override
        public CompletionStage<Optional<SecretDraft>> readSecretForm(final SecretForm form) {
            this.form = form;
            draft = new CompletableFuture<>();
            return draft;
        }

        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            line = new CompletableFuture<>();
            return line;
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> choices) {
            this.title = title;
            this.choices = choices;
            picker = new CompletableFuture<>();
            return picker;
        }

        private void choose(final String prefix) {
            final var pending = picker;
            final var choice = choices.stream()
                    .filter(value -> value.startsWith(prefix))
                    .findFirst()
                    .orElseThrow();
            picker = null;
            assertTrue(pending.complete(Optional.of(choice)));
        }

        @Override
        public boolean hiddenInputAvailable() {
            return true;
        }

        @Override
        public CompletionStage<Optional<char[]>> readHidden(final String prompt) {
            hidden = new CompletableFuture<>();
            return hidden;
        }

        @Override
        public CompletionStage<Boolean> confirm(final String question) {
            return fail("Secrets must use an explicit confirmation choice");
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

    @Test
    void asynchronousPickerAndConsentDoNotDispatchOnReadOrCancel() {
        final var read = new CompletableFuture<BestieManagement.View>();
        final var selected = new CompletableFuture<Optional<String>>();
        final var confirmed = new CompletableFuture<Boolean>();
        final var options = new AtomicReference<List<String>>();
        final var mutations = new AtomicInteger();
        final var authorizations = new AtomicInteger();
        final var displayed = new AtomicReference<String>();
        final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transcript")) {
                        displayed.set((String) args[0]);
                    }
                    return null;
                });
        final var io = new ShellIO() {
            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                return CompletableFuture.completedFuture(Optional.of("{\"values\":{}}"));
            }

            @Override
            public CompletionStage<Boolean> confirm(final String question) {
                assertTrue(question.contains("paid"));
                return confirmed;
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
        final var management = new BestieManagement(Map.of("tasks", new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return read;
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                mutations.incrementAndGet();
                return CompletableFuture.completedFuture(
                        new BestieManagement.Result("queued", "Explicit action", Map.of()));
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
        assertEquals(
                BestieManagement.PAGES,
                contribution.pages().stream().map(page -> page.id()).toList());
        final var result = contribution
                .pages()
                .getFirst()
                .action()
                .open(new ShellEnv(frontend, io, null, null))
                .toCompletableFuture();
        assertFalse(result.isDone());
        assertEquals(0, mutations.get());
        read.complete(new BestieManagement.View(
                "tasks",
                "r1",
                "available",
                "No automatic work",
                List.of(new BestieManagement.Row(
                        "task",
                        "t1",
                        "\u001b[31m<script>[link](https://evil)",
                        Map.of("body", "```danger```"),
                        List.of(BestieManagement.Action.RUN))),
                List.of()));
        assertNotNull(displayed.get());
        assertTrue(displayed.get().contains("Saving does not run a task"));
        assertFalse(displayed.get().contains("\u001b"));
        assertFalse(displayed.get().contains("<script>"));
        assertFalse(displayed.get().contains("[link]("));
        assertFalse(displayed.get().contains("```"));
        assertEquals(0, mutations.get());
        assertFalse(result.isDone());
        assertEquals("Run task task [PAID - explicit consent]", options.get().getFirst());
        selected.complete(Optional.of(options.get().getFirst()));
        assertFalse(result.isDone());
        assertEquals(0, mutations.get());
        confirmed.complete(false);
        assertTrue(result.isDone());
        assertEquals(0, mutations.get());
        assertEquals(1, authorizations.get());
    }

    @Test
    void terminalRenderingNeutralizesControlAndMarkup() {
        final var escaped =
                BestieTuiContribution.escape("<img src=x>\u001b]8;;https://evil\u0007[open](javascript:x)\u202e```\n");
        assertFalse(escaped.contains("\u001b"));
        assertFalse(escaped.contains("\u0007"));
        assertFalse(escaped.contains("\u202e"));
        assertFalse(escaped.contains("<img"));
        assertFalse(escaped.contains("[open]"));
        assertFalse(escaped.contains("```"));
    }

    @Test
    void readOnlyPagesCanRefreshSearchAndDrillDownWithoutMutation() {
        final var reads = new ArrayList<String>();
        final var selections = new ArrayDeque<String>(List.of(
                "Refresh observation (model-free)",
                "Search this bounded projection",
                "Open Diagnostics",
                "Load diagnostics by run ID",
                "Inspect diagnostics for run1",
                "Filter loaded events (optional)",
                "Filter loaded events (optional)"));
        final var diagnosticFilters = new ArrayDeque<>(List.of("missing reason", ""));
        final var renders = new ArrayList<String>();
        final var ports = new LinkedHashMap<String, BestieManagement.Port>();
        for (final var page : List.of("activity", "runs", "diagnostics")) {
            ports.put(page, new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner caller, final String target) {
                    reads.add(page + ":" + target);
                    return CompletableFuture.completedFuture(new BestieManagement.View(
                            page,
                            "1",
                            "partial",
                            "Recorded only",
                            page.equals("diagnostics") && target.isEmpty()
                                    ? List.of()
                                    : List.of(new BestieManagement.Row(
                                            page.equals("runs") ? "run1" : "observation",
                                            "1",
                                            "Safe metadata",
                                            page.equals("activity")
                                                    ? Map.of(
                                                            "budgets",
                                                            Map.of(
                                                                    "learning",
                                                                    Map.of(
                                                                            "sources",
                                                                            Map.of(
                                                                                    "status",
                                                                                    "last-recorded",
                                                                                    "freshness",
                                                                                    "stale",
                                                                                    "items",
                                                                                    List.of(
                                                                                            Map.of(
                                                                                                    "sourceId",
                                                                                                    "safe-source-reference",
                                                                                                    "contentRevision",
                                                                                                    "observed-chunk-revision",
                                                                                                    "state",
                                                                                                    "waiting-for-stable-source"))))))
                                                    : page.equals("runs")
                                                            ? Map.of(
                                                                    "admittedAt", "2026-12-03T00:00:00Z",
                                                                    "expiresAt", "2026-12-03T00:30:00Z",
                                                                    "reason", "worker-failed")
                                                            : Map.of(
                                                                    "phase", "provider",
                                                                    "outcome", "failed",
                                                                    "detail", "Check the selected provider in Bestie."),
                                            List.of())),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner caller, final BestieManagement.Command command) {
                    fail("Navigation is not a management mutation");
                    return null;
                }
            });
        }
        final var io = new ShellIO() {
            @Override
            public CompletionStage<Optional<String>> readLine(final String prompt) {
                if (prompt.startsWith("Enter an exact run ID")) {
                    assertTrue(prompt.contains("Enter on blank to browse Runs"));
                    return CompletableFuture.completedFuture(Optional.of(""));
                }
                if (prompt.startsWith("Filter loaded events")) {
                    assertTrue(prompt.contains("Enter on blank shows all loaded events"));
                    return CompletableFuture.completedFuture(Optional.of(diagnosticFilters.removeFirst()));
                }
                return CompletableFuture.completedFuture(Optional.of("no match"));
            }

            @Override
            public CompletionStage<Boolean> confirm(final String prompt) {
                fail("Navigation requires no action consent");
                return null;
            }

            @Override
            public CompletionStage<Optional<String>> pick(final String prompt, final List<String> choices) {
                if (selections.isEmpty()) {
                    return CompletableFuture.completedFuture(Optional.empty());
                }
                final var choice = selections.removeFirst();
                assertTrue(choices.contains(choice), choice);
                return CompletableFuture.completedFuture(Optional.of(choice));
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
        final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transcript")) {
                        renders.add((String) args[0]);
                    }
                    return null;
                });
        final var authorizations = new AtomicInteger();
        final var contribution = new BestieTuiContribution(
                new BestieManagement(ports),
                () -> {
                    authorizations.incrementAndGet();
                    return new BestieManagement.Owner("owner");
                },
                Runnable::run,
                mapper,
                (delay, action) -> fail("No live pane was selected"));
        contribution.pages().stream()
                .filter(page -> page.id().equals("activity"))
                .findFirst()
                .orElseThrow()
                .action()
                .open(new ShellEnv(frontend, io, null, null))
                .toCompletableFuture()
                .join();
        assertEquals(List.of("activity:", "activity:", "diagnostics:", "runs:", "diagnostics:run1"), reads);
        assertEquals(5, authorizations.get());
        assertEquals(8, renders.size());
        assertTrue(renders.getFirst().contains("safe-source-reference"));
        assertTrue(renders.getFirst().contains("observed-chunk-revision"));
        assertTrue(renders.getFirst().contains("waiting-for-stable-source"));
        assertTrue(renders.getFirst().contains("Queued, staged or assessing work is not successful retention"));
        assertTrue(renders.getFirst().contains("15-minute grace"));
        assertTrue(renders.getFirst().contains("model-free explicit remember action"));
        assertTrue(renders.getFirst().contains("an unrelated active prompt keeps its existing pin"));
        assertFalse(renders.get(2).contains("Safe metadata"));
        assertTrue(renders.get(3).contains("Open Runs"));
        assertTrue(renders.get(5).contains("## Safe metadata"));
        assertTrue(renders.get(5).contains("Check the selected provider in Bestie."));
        assertTrue(renders.get(6).contains("No loaded events match"));
        assertFalse(renders.get(6).contains("## Safe metadata"));
        assertTrue(renders.getLast().contains("## Safe metadata"));
        assertTrue(renders.getLast().contains("Check the selected provider in Bestie."));
        assertTrue(renders.stream()
                .anyMatch(render -> render.contains("2026-12-03T00&#58;00&#58;00Z")
                        && render.contains("2026-12-03T00&#58;30&#58;00Z")
                        && render.contains("worker-failed")));
    }

    @Test
    void reportOpeningRevalidatesReadinessAndNeverPassesCredentialsToBrowser() {
        for (final var scenario : List.of("ready", "revoked", "hostile")) {
            final var reads = new AtomicInteger();
            final var opened = new ArrayList<String>();
            final var management = new BestieManagement(Map.of("reports", new BestieManagement.Port() {
                @Override
                public CompletionStage<BestieManagement.View> read(
                        final BestieManagement.Owner caller, final String target) {
                    final var index = reads.incrementAndGet();
                    final var fields = Map.<String, Object>of(
                            "status",
                            "published",
                            "expiresAt",
                            Long.MAX_VALUE,
                            "location",
                            Map.of(
                                    "servingStatus",
                                    scenario.equals("revoked") && index > 1 ? "unavailable" : "ready",
                                    "viewerUrl",
                                    "http://127.0.0.1:6062/reports/report"
                                            + (scenario.equals("hostile") ? "?token=secret" : "")));
                    return CompletableFuture.completedFuture(new BestieManagement.View(
                            "reports",
                            "1",
                            "available",
                            "Separate pairing",
                            List.of(new BestieManagement.Row("report", "1", "Unverified", fields, List.of())),
                            List.of()));
                }

                @Override
                public CompletionStage<BestieManagement.Result> mutate(
                        final BestieManagement.Owner caller, final BestieManagement.Command command) {
                    fail("Opening a report cannot mutate or activate a listener");
                    return null;
                }
            }));
            final var io = (ShellIO) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ShellIO.class}, (proxy, method, args) -> {
                        if (method.getName().equals("pick")) {
                            final var choices = (List<?>) args[1];
                            return CompletableFuture.completedFuture(choices.stream()
                                    .filter(item -> item.toString().startsWith("Open separately paired report viewer"))
                                    .map(Object::toString)
                                    .findFirst());
                        }
                        fail("Opening a report must not request input or consent to execution");
                        return null;
                    });
            final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                        if (method.getName().equals("openExternalUrl")) {
                            opened.add((String) args[0]);
                        }
                        return null;
                    });
            final var contribution = new BestieTuiContribution(
                    management,
                    () -> new BestieManagement.Owner("owner"),
                    Runnable::run,
                    mapper,
                    (delay, action) -> fail("No live pane was selected"));
            contribution.pages().stream()
                    .filter(page -> page.id().equals("reports"))
                    .findFirst()
                    .orElseThrow()
                    .action()
                    .open(new ShellEnv(frontend, io, null, null))
                    .toCompletableFuture()
                    .join();
            assertEquals(
                    scenario.equals("ready") ? List.of("http://127.0.0.1:6062/reports/report") : List.of(), opened);
            assertEquals(scenario.equals("hostile") ? 1 : 2, reads.get());
        }
    }

    @Test
    void activityPollIsSequentialReauthenticatesAndClosesWithTheVisiblePane() {
        final var selected = new CompletableFuture<Optional<String>>();
        final var second = new CompletableFuture<BestieManagement.View>();
        final var late = new CompletableFuture<BestieManagement.View>();
        final var queue = new ArrayDeque<Runnable>();
        final var rendered = new ArrayList<String>();
        final var reads = new AtomicInteger();
        final var authorizations = new AtomicInteger();
        final var initial = new BestieManagement.View(
                "activity",
                "1",
                "partial",
                "Recorded, not readiness",
                List.of(new BestieManagement.Row(
                        "activity",
                        "1",
                        "Activity",
                        Map.of(
                                "refreshIntervalMillis",
                                3000,
                                "journalStorage",
                                Map.of(
                                        "status", "measured",
                                        "usedBytes", 100,
                                        "limitBytes", 200,
                                        "reservedBytes", 30,
                                        "reclaimableBytes", 4)),
                        List.of())),
                List.of());
        final var management = new BestieManagement(Map.of("activity", new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner caller, final String target) {
                return switch (reads.incrementAndGet()) {
                    case 1 -> CompletableFuture.completedFuture(initial);
                    case 2 -> second;
                    case 4 -> late;
                    default -> CompletableFuture.failedFuture(new IllegalStateException("offline"));
                };
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner caller, final BestieManagement.Command command) {
                fail("Polling cannot dispatch");
                return null;
            }
        }));
        final var io = (ShellIO) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellIO.class}, (proxy, method, args) -> selected);
        final var frontend = (ManagementFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ManagementFrontend.class}, (proxy, method, args) -> {
                    if (method.getName().equals("management")) {
                        rendered.add((String) args[0]);
                    }
                    if (method.getName().equals("transcript")) {
                        fail("Live observations must not append conversation content");
                    }
                    return null;
                });
        final var contribution = new BestieTuiContribution(
                management,
                () -> {
                    authorizations.incrementAndGet();
                    return new BestieManagement.Owner("owner");
                },
                Runnable::run,
                mapper,
                (delay, action) -> {
                    assertEquals(3000L, delay);
                    queue.add(action);
                });
        final var result = contribution.pages().stream()
                .filter(page -> page.id().equals("activity"))
                .findFirst()
                .orElseThrow()
                .action()
                .open(new ShellEnv(frontend, io, null, null))
                .toCompletableFuture();
        assertEquals(1, queue.size());
        assertTrue(rendered.getLast().contains("Journal storage: 100 bytes used of 200 bytes; 30 bytes reserved"));
        queue.removeFirst().run();
        assertEquals(2, reads.get());
        assertTrue(queue.isEmpty(), "In-flight read cannot queue another refresh");
        second.complete(initial);
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        assertTrue(rendered.getLast().contains("stale"));
        queue.removeFirst().run();
        assertTrue(queue.isEmpty());
        selected.complete(Optional.empty());
        assertTrue(result.isDone());
        assertNull(rendered.getLast());
        late.complete(initial);
        assertTrue(queue.isEmpty());
        assertEquals(4, reads.get());
        assertEquals(4, authorizations.get());
        assertNull(rendered.getLast());
    }
}
