/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.ui;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.cli.BestieControllerCommand;
import io.yupiik.ia.agent.core.permissions.ApprovalGate;
import io.yupiik.ia.agent.core.question.FeedbackGate;
import io.yupiik.ia.agent.core.shell.ShellEnv;
import io.yupiik.ia.agent.core.shell.ShellFrontend;
import io.yupiik.ia.agent.core.shell.ShellIO;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BestieTuiRunControlsTest {
    @TempDir
    Path home;

    @Test
    void typedDraftDistinguishesFalseEmptyAndOmittedAndKeepsLongsExact() throws Exception {
        try (final var support = new UiTestSupport(home)) {
            final var script = new Script(
                    true,
                    "Run task item [PAID - explicit consent]",
                    "Input note - string, optional (unset)",
                    "Enter literal",
                    "",
                    "Input count - integer, optional (unset)",
                    "Enter literal",
                    "1.5",
                    "9223372036854775807",
                    "Input flag - boolean, optional (unset)",
                    "False",
                    "Review exact run request");
            final var inputs = Map.of(
                    "note", Map.of("type", "string", "maxBytes", 8),
                    "flag", Map.of("type", "boolean"),
                    "count", Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE),
                    "defaulted",
                            Map.of(
                                    "type",
                                    "string",
                                    "required",
                                    true,
                                    "defaultValue",
                                    Map.of("type", "string", "stringValue", "use me")));
            final var command = open(support, script, "tasks", BestieManagement.Action.RUN, Map.of("inputs", inputs))
                    .getFirst();
            final var values = support.mapper()
                    .fromString(
                            BestieControllerCommand.Inputs.class,
                            support.mapper().toString(command.input()))
                    .values();
            assertEquals("", values.get("note").stringValue());
            assertEquals(Long.MAX_VALUE, values.get("count").integerValue());
            assertEquals(false, values.get("flag").booleanValue());
            assertFalse(values.containsKey("defaulted"));
            assertEquals("observed", command.expectedRevision());
            assertEquals("target-revision", command.targetRevision());
            assertTrue(script.output.stream().anyMatch(text -> text.contains("Invalid literal")));
            assertTrue(script.question.contains("Admission is not execution or delivery"));
        }
    }

    @Test
    void declaredInputsCanUseAdvancedJsonButEscAndNegativeConfirmationNeverSubmit() throws Exception {
        try (final var support = new UiTestSupport(home)) {
            final var fields = Map.<String, Object>of("inputs", Map.of("note", Map.of("type", "string")));
            final var command = open(
                            support,
                            new Script(
                                    true,
                                    "Run task item [PAID - explicit consent]",
                                    "Advanced JSON",
                                    "[invalid",
                                    "{\"values\":{\"note\":{\"type\":\"string\",\"stringValue\":\" first\\nsecond \"}}}"),
                            "tasks",
                            BestieManagement.Action.RUN,
                            fields)
                    .getFirst();
            final var values = support.mapper()
                    .fromString(
                            BestieControllerCommand.Inputs.class,
                            support.mapper().toString(command.input()))
                    .values();
            assertEquals(" first\nsecond ", values.get("note").stringValue());
            assertTrue(open(
                            support,
                            new Script(true, "Run task item [PAID - explicit consent]", "Advanced JSON", "<esc>"),
                            "tasks",
                            BestieManagement.Action.RUN,
                            fields)
                    .isEmpty());
            assertTrue(open(
                            support,
                            new Script(false, "Run task item [PAID - explicit consent]", "Review exact run request"),
                            "tasks",
                            BestieManagement.Action.RUN,
                            fields)
                    .isEmpty());
        }
    }

    @Test
    void recoveryCheckNeedsOnlyAnExactHeldAttemptSelectionAndShowsBackendGuidance() throws Exception {
        try (final var support = new UiTestSupport(home)) {
            final var generation = Long.toString(Long.MAX_VALUE);
            final var script = new Script(false, "Check recovery for run item (generation " + generation + ")");
            final var result = new BestieManagement.Result(
                    "held",
                    "Claims remain held.",
                    Map.of(
                            "runId",
                            "item",
                            "generation",
                            generation,
                            "blockers",
                            List.of("git-effects-unsettled", "report-staging-cleanup-unverified"),
                            "guidance",
                            List.of("Use verified Git reconciliation.", "Check report cleanup diagnostics.")));
            final var command = open(
                            support,
                            script,
                            "runs",
                            BestieManagement.Action.CHECK_RECOVERY,
                            Map.of("status", "reconciliation-required", "claimsHeld", true),
                            generation,
                            result)
                    .getFirst();
            assertNull(script.question);
            assertEquals(BestieManagement.Action.CHECK_RECOVERY, command.action());
            assertEquals("item", command.target());
            assertEquals("observed", command.expectedRevision());
            assertEquals(generation, command.targetRevision());
            assertFalse(command.consent());
            assertTrue(command.input().isEmpty());
            final var output = script.output.getLast();
            assertTrue(output.contains("- git-effects-unsettled: Use verified Git reconciliation."), output);
            assertTrue(
                    output.contains("- report-staging-cleanup-unverified: Check report cleanup diagnostics."), output);
            assertTrue(output.contains("This check did not release claims or verify external effects."), output);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "runs,CANCEL,Cancel run item,Cancellation does not prove remote effects stopped",
        "runs,RESUME,Resume run item [PAID - explicit consent],not a new task run",
        "runs,ACKNOWLEDGE_UNKNOWN_EFFECTS,Acknowledge unknown effects for run item [changes/deletes data],Owner acknowledgment is not safety evidence",
        "inbox,ACKNOWLEDGE,Mark as read item,does not resolve attention or outcomes",
        "reports,PURGE,Privacy purge report item [changes/deletes data],does not delete external copies"
    })
    void routineControlsConfirmExactTargetWithNoJsonInput(
            final String page, final BestieManagement.Action action, final String label, final String consequence)
            throws Exception {
        try (final var support = new UiTestSupport(home)) {
            final var declined = new Script(false, label);
            assertTrue(open(support, declined, page, action, Map.of()).isEmpty());
            final var accepted = new Script(true, label);
            final var command = open(support, accepted, page, action, Map.of()).getFirst();
            assertTrue(accepted.question.contains(consequence), accepted.question);
            assertTrue(command.consent());
            assertEquals(action, command.action());
            assertEquals("item", command.target());
            assertEquals("observed", command.expectedRevision());
            assertEquals("target-revision", command.targetRevision());
            assertTrue(command.input().isEmpty());
        }
    }

    private List<BestieManagement.Command> open(
            final UiTestSupport support,
            final Script script,
            final String page,
            final BestieManagement.Action action,
            final Map<String, Object> fields) {
        return open(
                support,
                script,
                page,
                action,
                fields,
                "target-revision",
                new BestieManagement.Result("recorded", "test fixture", Map.of()));
    }

    private List<BestieManagement.Command> open(
            final UiTestSupport support,
            final Script script,
            final String page,
            final BestieManagement.Action action,
            final Map<String, Object> fields,
            final String revision,
            final BestieManagement.Result result) {
        final var commands = new ArrayList<BestieManagement.Command>();
        final var port = new BestieManagement.Port() {
            @Override
            public CompletionStage<BestieManagement.View> read(
                    final BestieManagement.Owner owner, final String target) {
                return completedFuture(new BestieManagement.View(
                        page,
                        "observed",
                        "available",
                        "",
                        List.of(new BestieManagement.Row("item", revision, "Item", fields, List.of(action))),
                        List.of()));
            }

            @Override
            public CompletionStage<BestieManagement.Result> mutate(
                    final BestieManagement.Owner owner, final BestieManagement.Command command) {
                assertEquals("owner", owner.id());
                commands.add(command);
                return completedFuture(result);
            }
        };
        final var frontend = (ShellFrontend) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {ShellFrontend.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transcript")) {
                        script.output.add((String) args[0]);
                    }
                    return null;
                });
        new BestieTuiContribution(
                        new BestieManagement(Map.of(page, port)),
                        () -> new BestieManagement.Owner("owner"),
                        Runnable::run,
                        support.mapper(),
                        (delay, callback) -> fail("No activity polling expected"))
                .pages().stream()
                        .filter(entry -> entry.id().equals(page))
                        .findFirst()
                        .orElseThrow()
                        .action()
                        .open(new ShellEnv(frontend, script, null, null))
                        .toCompletableFuture()
                        .join()
                        .applyTo(frontend);
        assertTrue(script.steps.isEmpty(), script.steps::toString);
        return commands;
    }

    private static final class Script implements ShellIO {
        private final ArrayDeque<String> steps;
        private final boolean consent;
        private final List<String> output = new ArrayList<>();
        private String question;

        private Script(final boolean consent, final String... steps) {
            this.consent = consent;
            this.steps = new ArrayDeque<>(List.of(steps));
        }

        @Override
        public CompletionStage<Optional<String>> readLine(final String prompt) {
            final var text = steps.removeFirst();
            return completedFuture("<esc>".equals(text) ? Optional.empty() : Optional.of(text));
        }

        @Override
        public CompletionStage<Optional<String>> pick(final String title, final List<String> choices) {
            final var choice = steps.removeFirst();
            assertTrue(choices.contains(choice), () -> choice + " not offered: " + choices);
            return completedFuture(Optional.of(choice));
        }

        @Override
        public CompletionStage<Boolean> confirm(final String prompt) {
            question = prompt;
            return completedFuture(consent);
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
